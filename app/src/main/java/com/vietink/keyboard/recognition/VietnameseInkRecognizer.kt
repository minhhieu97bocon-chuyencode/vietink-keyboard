package com.vietink.keyboard.recognition

import android.content.res.AssetManager
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import com.google.mlkit.common.MlKitException
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizer
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.recognition.Ink
import com.google.mlkit.vision.digitalink.recognition.RecognitionContext
import com.google.mlkit.vision.digitalink.recognition.WritingArea
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** Đọc assets ở thread nền; trong lúc chờ (hoặc lỗi) dùng fallback. Nên tạo MỘT lần mỗi process. */
class AssetVietnameseLanguageModel(
    assets: AssetManager,
    unigramPath: String = "vi_unigrams.tsv",
    bigramPath: String = "vi_bigrams.tsv",
    private val fallback: VietnameseLanguageModel = DefaultVietnameseLanguageModel()
) : VietnameseLanguageModel {
    @Volatile private var loaded: VietnameseLanguageModel? = null
    @Volatile var loadError: Throwable? = null
        private set

    init {
        Thread({
            try {
                assets.open(unigramPath).use { u ->
                    assets.open(bigramPath).use { b -> loaded = TsvVietnameseLanguageModel.load(u, b) }
                }
            } catch (e: Exception) {
                loadError = e
            }
        }, "vi-lm-loader").start()
    }

    override fun unigramScore(wordLowerNfc: String) = (loaded ?: fallback).unigramScore(wordLowerNfc)

    override fun bigramScore(prevWordLowerNfc: String, currentWordLowerNfc: String) =
        (loaded ?: fallback).bigramScore(prevWordLowerNfc, currentWordLowerNfc)
}

/** Adapter Android + ML Kit 19.0.0. Mọi hàm public gọi trên Main Thread. */
class VietnameseInkRecognizer(
    config: InkConfig,
    languageModel: VietnameseLanguageModel = DefaultVietnameseLanguageModel(),
    private val onModelStateChanged: (ModelState) -> Unit,
    listener: RecognitionListener
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExecutor = Executors.newSingleThreadExecutor()
    private val modelManager = RemoteModelManager.getInstance()

    private var model: DigitalInkRecognitionModel? = null
    private var recognizer: DigitalInkRecognizer? = null
    private var modelRequestInFlight = false
    private var closed = false

    var modelState: ModelState = ModelState.Idle
        private set

    private val engine = object : RecognitionEngine {
        override val isReady: Boolean
            get() = !closed && recognizer != null && modelState is ModelState.Ready

        override fun recognize(
            input: StrokePreprocessor.ProcessedInput,
            preContext: String,
            callback: (Result<List<Candidate>>) -> Unit
        ) {
            val active = recognizer
            if (active == null) {
                callback(Result.failure(IllegalStateException("Recognizer chưa sẵn sàng")))
                return
            }
            val ink = Ink.builder()
            for (stroke in input.strokes) {
                val builder = Ink.Stroke.builder()
                stroke.points.forEach { builder.addPoint(Ink.Point.create(it.x, it.y, it.t)) }
                ink.addStroke(builder.build())
            }
            val context = RecognitionContext.builder()
                .setPreContext(preContext)
                .setWritingArea(WritingArea(input.areaWidth, input.areaHeight))
                .build()
            active.recognize(ink.build(), context)
                .addOnSuccessListener { result ->
                    callback(Result.success(result.candidates.map { Candidate(it.text, it.score) }))
                }
                .addOnFailureListener { callback(Result.failure(it)) }
        }
    }

    private val session = InkSessionController(
        config = config,
        engine = engine,
        languageModel = languageModel,
        scheduler = object : Scheduler {
            override fun schedule(delayMs: Long, task: Runnable) {
                mainHandler.postDelayed(task, delayMs)
            }

            override fun cancel(task: Runnable) {
                mainHandler.removeCallbacks(task)
            }
        },
        worker = Executor { task ->
            if (workerExecutor.isShutdown) throw RejectedExecutionException("closed")
            workerExecutor.execute(task)
        },
        main = Executor { mainHandler.post(it) },
        listener = listener
    )

    /** Single-flight: gọi lặp trong lúc đang kiểm tra/tải không tạo request mới. */
    fun ensureModelReady(requireWifi: Boolean = false) {
        if (closed || modelRequestInFlight || modelState is ModelState.Ready) return
        val target = model ?: createModel().also { model = it }
        if (target == null) {
            update(ModelState.Error("Không khởi tạo được model tiếng Việt (vi)."))
            return
        }
        modelRequestInFlight = true
        modelManager.isModelDownloaded(target)
            .addOnSuccessListener { downloaded ->
                if (closed) return@addOnSuccessListener
                if (downloaded) {
                    finishInit(target)
                    return@addOnSuccessListener
                }
                update(ModelState.Downloading)
                val conditions = DownloadConditions.Builder()
                if (requireWifi) conditions.requireWifi()
                modelManager.download(target, conditions.build())
                    .addOnSuccessListener { if (!closed) finishInit(target) }
                    .addOnFailureListener { fail("Tải model thất bại: ${it.localizedMessage}") }
            }
            .addOnFailureListener { fail("Không kiểm tra được model: ${it.localizedMessage}") }
    }

    private fun createModel(): DigitalInkRecognitionModel? = try {
        DigitalInkRecognitionModelIdentifier.fromLanguageTag("vi")
            ?.let { DigitalInkRecognitionModel.builder(it).build() }
    } catch (_: MlKitException) {
        null
    }

    private fun finishInit(ready: DigitalInkRecognitionModel) {
        modelRequestInFlight = false
        if (recognizer == null) {
            recognizer = DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(ready).build())
        }
        update(ModelState.Ready)
        session.onEngineReady()
    }

    private fun fail(message: String) {
        modelRequestInFlight = false
        if (!closed) update(ModelState.Error(message))
    }

    private fun update(state: ModelState) {
        modelState = state
        onModelStateChanged(state)
    }

    /** Trả true để View tiếp tục nhận cả gesture (kể cả khi ngón đầu bị loại là lòng bàn tay). */
    fun onTouchEvent(event: MotionEvent, writingWidth: Float, writingHeight: Float): Boolean {
        if (closed) return false
        session.setCanvas(writingWidth, writingHeight)
        val index = event.actionIndex
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                session.pointerDown(sample(event, index))

            MotionEvent.ACTION_MOVE -> {
                val i = event.findPointerIndex(session.activePointerId)
                if (i >= 0) {
                    for (h in 0 until event.historySize) {
                        session.pointerMove(
                            PointerSample(
                                event.getPointerId(i), event.getHistoricalX(i, h), event.getHistoricalY(i, h),
                                event.getHistoricalEventTime(h), tool(event, i), event.getHistoricalTouchMajor(i, h)
                            )
                        )
                    }
                    session.pointerMove(sample(event, i))
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                // FLAG_CANCELED (API 33+): hệ thống xác định đây là lòng bàn tay.
                if (event.flags and MotionEvent.FLAG_CANCELED != 0) {
                    session.pointerCancel(event.getPointerId(index))
                } else {
                    session.pointerUp(sample(event, index))
                }
            }

            MotionEvent.ACTION_CANCEL -> session.pointerCancel()
        }
        return true
    }

    private fun sample(e: MotionEvent, i: Int) = PointerSample(
        e.getPointerId(i), e.getX(i), e.getY(i), e.eventTime, tool(e, i), e.getTouchMajor(i)
    )

    private fun tool(e: MotionEvent, i: Int) = when (e.getToolType(i)) {
        MotionEvent.TOOL_TYPE_FINGER -> ToolKind.FINGER
        MotionEvent.TOOL_TYPE_STYLUS -> ToolKind.STYLUS
        MotionEvent.TOOL_TYPE_ERASER -> ToolKind.ERASER
        MotionEvent.TOOL_TYPE_MOUSE -> ToolKind.MOUSE
        else -> ToolKind.UNKNOWN
    }

    fun updatePreContext(preContext: String) = session.updatePreContext(preContext)
    fun recognizeNow(clearAfter: Boolean = true) = session.recognizeNow(clearAfter)
    fun undoLastStroke() = session.undoLastStroke()
    fun clear() = session.clear()
    fun clearAllPending() = session.clearAllPending()
    fun hasPendingInk() = session.hasPendingInk
    fun inkSnapshot() = session.inkSnapshot()

    fun close() {
        if (closed) return
        closed = true
        session.close()
        workerExecutor.shutdownNow()
        recognizer?.close()
        recognizer = null
    }
}
