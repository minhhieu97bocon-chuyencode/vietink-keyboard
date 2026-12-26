package com.vietink.keyboard.recognition

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** Hẹn giờ trên thread chính. */
interface Scheduler {
    fun schedule(delayMs: Long, task: Runnable)
    fun cancel(task: Runnable)
}

interface RecognitionEngine {
    val isReady: Boolean
    /** callback PHẢI được gọi trên thread chính, đúng một lần. */
    fun recognize(
        input: StrokePreprocessor.ProcessedInput,
        preContext: String,
        callback: (Result<List<Candidate>>) -> Unit
    )
}

interface RecognitionListener {
    fun onResult(output: RecognitionOutput)
    fun onError(message: String)
    /** Commit đã chốt nhưng không nhận diện được; strokes để UI vẽ lại/cho thử lại. */
    fun onCommitFailed(commitId: Long, message: String, strokes: List<InkStrokeData>) = onError(message)
    fun onPreviewCleared() {}
    /** Buffer vừa được chốt (kể cả auto-commit): UI cần vẽ lại. */
    fun onInkCommitted(commitId: Long) {}
}

/** Phát kết quả đúng thứ tự commitId dù hoàn tất lộn xộn. */
class CommitSequencer<T>(private val emit: (Long, T) -> Unit) {
    private var nextId = 1L
    private var nextToEmit = 1L
    private val done = HashMap<Long, T>()
    private var draining = false

    val pending: Int get() = (nextId - nextToEmit).toInt()

    fun reserve(): Long = nextId++

    fun complete(id: Long, value: T) {
        if (id < nextToEmit || id >= nextId) return
        done[id] = value
        if (draining) return
        draining = true
        try {
            while (true) {
                val ready = done.remove(nextToEmit) ?: break
                val readyId = nextToEmit++
                emit(readyId, ready)
            }
        } finally {
            draining = false
        }
    }

    fun cancelAll() {
        done.clear()
        nextToEmit = nextId
    }
}

data class InkConfig(
    val density: Float = 2.0f,
    val previewDelayMs: Long = 260L,
    val baseCommitDelayMs: Long = 900L,
    val backtrackCommitDelayMs: Long = 620L,
    val autoCommitAfterIdle: Boolean = true,
    val enableTwoPassRescue: Boolean = true,
    val maxCandidates: Int = 5,
    val toneStyle: TonePlacementStyle = TonePlacementStyle.OLD,
    val commitTimeoutMs: Long = 8_000L
)

/** Toàn bộ logic phiên viết, không phụ thuộc Android. Mọi hàm public gọi từ thread chính. */
class InkSessionController(
    private val config: InkConfig,
    private val engine: RecognitionEngine,
    languageModel: VietnameseLanguageModel,
    private val scheduler: Scheduler,
    private val worker: Executor,
    private val main: Executor,
    private val listener: RecognitionListener
) {
    private sealed interface Outcome {
        data class Ok(val texts: List<String>, val rescued: Boolean) : Outcome
        data class Fail(val message: String) : Outcome
    }

    private class Finished(val outcome: Outcome, val strokes: List<InkStrokeData>)

    private val collector = StrokeCollector(config.density)
    private val reranker = VietnameseCandidateReranker(languageModel, config.toneStyle)
    private val sequencer = CommitSequencer<Finished> { id, f -> deliverCommit(id, f) }
    private val timeouts = HashMap<Long, Runnable>()

    private var closed = false
    private var epoch = 0L
    private var previewGeneration = 0L
    private var previewInFlight = false
    private var previewDirty = false
    private var heldPreview: Pair<Long, RecognitionOutput>? = null
    private var width = 0f
    private var height = 0f
    private var preContext = ""

    private val previewTask = Runnable { runPreview(includeActive = false) }
    private val autoCommitTask = Runnable { commitBuffer() }

    val hasPendingInk: Boolean get() = collector.hasInk
    val pendingCommits: Int get() = sequencer.pending
    val activePointerId: Int get() = collector.activePointerId
    fun inkSnapshot(): List<InkStrokeData> = collector.snapshot(includeActive = true)

    fun setCanvas(canvasWidth: Float, canvasHeight: Float) {
        if (canvasWidth > 0f && canvasHeight > 0f) {
            width = canvasWidth
            height = canvasHeight
        }
    }

    /** Gọi khi đổi ô nhập, Backspace, di chuyển con trỏ và sau mỗi lần commit. */
    fun updatePreContext(text: String) {
        if (text == preContext) return
        preContext = text
        // Preview tính theo ngữ cảnh cũ không còn đúng.
        previewGeneration++
        heldPreview = null
        if (!closed && collector.hasCommittedInk && collector.activePointerId == StrokeCollector.NONE) {
            scheduler.cancel(previewTask)
            scheduler.schedule(config.previewDelayMs, previewTask)
        }
    }

    fun pointerDown(p: PointerSample): Boolean {
        if (closed || !collector.down(p, width, height)) return false
        cancelTimers()
        previewGeneration++
        heldPreview = null
        return true
    }

    fun pointerMove(p: PointerSample) {
        if (!closed) collector.move(p)
    }

    fun pointerUp(p: PointerSample) {
        if (!closed && collector.up(p)) scheduleIdle()
    }

    fun pointerCancel(pointerId: Int = collector.activePointerId) {
        if (!closed && collector.cancel(pointerId)) scheduleIdle()
    }

    fun undoLastStroke(): Boolean {
        if (closed || !collector.undoLast()) return false
        previewGeneration++
        heldPreview = null
        listener.onPreviewCleared()
        scheduleIdle()
        return true
    }

    /** clearAfter=false chỉ xem trước (gồm cả nét đang kéo), không cắt ngang pointer. */
    fun recognizeNow(clearAfter: Boolean = true): Boolean {
        if (closed) return false
        if (clearAfter) return commitBuffer()
        if (!engine.isReady || !collector.hasInk) return false
        runPreview(includeActive = true)
        return true
    }

    /** Khi model vừa sẵn sàng: xử lý tiếp nét đang giữ. */
    fun onEngineReady() {
        if (!closed && collector.activePointerId == StrokeCollector.NONE) scheduleIdle()
    }

    /** Chỉ hủy nét và preview hiện tại. Commit đã chốt vẫn được trả về. */
    fun clear() {
        cancelTimers()
        previewGeneration++
        heldPreview = null
        previewDirty = false
        collector.clear()
        listener.onPreviewCleared()
    }

    /** Hủy cả commit đang bay (đổi ô nhập, đóng phiên). */
    fun clearAllPending() {
        clear()
        epoch++
        timeouts.values.forEach { scheduler.cancel(it) }
        timeouts.clear()
        sequencer.cancelAll()
    }

    fun close() {
        if (closed) return
        clearAllPending()
        closed = true
    }

    private fun cancelTimers() {
        scheduler.cancel(previewTask)
        scheduler.cancel(autoCommitTask)
    }

    private fun scheduleIdle() {
        cancelTimers()
        if (!collector.hasCommittedInk) return
        scheduler.schedule(config.previewDelayMs, previewTask)
        if (config.autoCommitAfterIdle) {
            val delay = AdaptiveCommitTiming.delayMs(
                collector.snapshot(false), config.density,
                config.baseCommitDelayMs, config.backtrackCommitDelayMs
            )
            scheduler.schedule(delay, autoCommitTask)
        }
    }

    private fun commitBuffer(): Boolean {
        if (closed || !collector.hasCommittedInk) return false
        if (!engine.isReady) {
            // Giữ nguyên nét; onEngineReady() sẽ lên lịch lại.
            listener.onError("Model tiếng Việt chưa sẵn sàng, nét viết vẫn được giữ.")
            return false
        }
        cancelTimers()
        previewGeneration++
        heldPreview = null
        previewDirty = false
        val strokes = collector.drainCompleted()
        val id = sequencer.reserve()
        listener.onInkCommitted(id)
        val myEpoch = epoch
        val timeout = Runnable {
            finishCommit(id, myEpoch, Outcome.Fail("Nhận diện quá thời gian."), strokes)
        }
        timeouts[id] = timeout
        scheduler.schedule(config.commitTimeoutMs, timeout)
        recognize(strokes, rescue = config.enableTwoPassRescue, alive = { !closed && epoch == myEpoch }) {
            finishCommit(id, myEpoch, it, strokes)
        }
        return true
    }

    private fun finishCommit(id: Long, myEpoch: Long, outcome: Outcome, strokes: List<InkStrokeData>) {
        if (closed || epoch != myEpoch) return
        // Đã timeout hoặc đã xong thì bỏ qua kết quả muộn.
        val timeout = timeouts.remove(id) ?: return
        scheduler.cancel(timeout)
        sequencer.complete(id, Finished(outcome, strokes))
    }

    private fun deliverCommit(id: Long, finished: Finished) {
        when (val o = finished.outcome) {
            is Outcome.Ok -> listener.onResult(RecognitionOutput(o.texts.first(), o.texts, true, id, o.rescued))
            is Outcome.Fail -> listener.onCommitFailed(id, o.message, finished.strokes)
        }
        // Preview của từ mới chỉ được hiện SAU khi mọi từ trước đã commit.
        val held = heldPreview
        if (sequencer.pending == 0 && held != null) {
            heldPreview = null
            if (held.first == previewGeneration) listener.onResult(held.second)
        }
    }

    private fun runPreview(includeActive: Boolean) {
        if (closed || !engine.isReady) return
        if (previewInFlight) {
            previewDirty = true
            return
        }
        val strokes = collector.snapshot(includeActive)
        if (strokes.isEmpty()) return
        val generation = previewGeneration
        previewInFlight = true
        recognize(strokes, rescue = false, alive = { !closed && generation == previewGeneration }) { outcome ->
            previewInFlight = false
            if (!closed && generation == previewGeneration && outcome is Outcome.Ok) {
                val output = RecognitionOutput(outcome.texts.first(), outcome.texts, false)
                if (sequencer.pending == 0) listener.onResult(output) else heldPreview = generation to output
            }
            if (previewDirty) {
                previewDirty = false
                runPreview(includeActive = false)
            }
        }
    }

    /** done được gọi đúng một lần trên thread chính. */
    private fun recognize(
        strokes: List<InkStrokeData>,
        rescue: Boolean,
        alive: () -> Boolean,
        done: (Outcome) -> Unit
    ) {
        val w = width
        val h = height
        val rawContext = preContext
        val context = VietnameseContextProcessor.extractSafePreContext(rawContext, 20)
        fun build(mode: CropMode) = StrokePreprocessor.preprocess(strokes, w, h, config.density, mode)
        try {
            worker.execute {
                val prepared = runCatching {
                    val primary = build(CropMode.AUTO)
                    val alternative = if (rescue && primary != null && !primary.isPunctuation) {
                        build(if (primary.usedTightCrop) CropMode.FORCE_FULL else CropMode.FORCE_TIGHT)
                    } else null
                    primary to alternative
                }
                main.execute {
                    val primary = prepared.getOrNull()?.first
                    if (!alive() || primary == null) {
                        done(Outcome.Fail("Không xử lý được nét viết."))
                    } else {
                        runPasses(primary, prepared.getOrNull()?.second, context, rawContext, strokes.size, alive, done)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            done(Outcome.Fail("Bộ xử lý đã đóng."))
        }
    }

    private fun runPasses(
        primary: StrokePreprocessor.ProcessedInput,
        alternative: StrokePreprocessor.ProcessedInput?,
        context: String,
        rawContext: String,
        strokeCount: Int,
        alive: () -> Boolean,
        done: (Outcome) -> Unit
    ) {
        fun ok(list: List<VietnameseCandidateReranker.RankedCandidate>, rescued: Boolean): Outcome =
            if (list.isEmpty()) Outcome.Fail("Không nhận ra chữ.") else Outcome.Ok(list.map { it.text }, rescued)

        safeRecognize(primary, context) { first ->
            val ranked = reranker.rerank(first.getOrDefault(emptyList()), rawContext, config.maxCandidates)
            val needsRescue = alternative != null && alive() &&
                reranker.isSuspicious(ranked, primary.isSmallRelativeToCanvas, strokeCount)
            if (!needsRescue || alternative == null) {
                val error = first.exceptionOrNull()
                done(if (error != null) Outcome.Fail("Lỗi nhận diện: ${error.message}") else ok(ranked, false))
            } else {
                safeRecognize(alternative, context) { second ->
                    val other = reranker.rerank(second.getOrDefault(emptyList()), rawContext, config.maxCandidates)
                    done(ok(reranker.fuse(ranked, other, config.maxCandidates), second.isSuccess))
                }
            }
        }
    }

    private fun safeRecognize(
        input: StrokePreprocessor.ProcessedInput,
        context: String,
        callback: (Result<List<Candidate>>) -> Unit
    ) {
        var called = false
        val once: (Result<List<Candidate>>) -> Unit = {
            if (!called) {
                called = true
                callback(it)
            }
        }
        try {
            engine.recognize(input, context, once)
        } catch (e: RuntimeException) {
            if (called) throw e
            once(Result.failure(e))
        }
    }
}
