package com.vietink.keyboard.recognition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor
import kotlin.math.cos
import kotlin.math.sin

private fun stroke(vararg xy: Pair<Int, Int>, t0: Long = 0L) = InkStrokeData(
    xy.mapIndexed { i, (x, y) -> InkPoint(x.toFloat(), y.toFloat(), t0 + i * 20L) }
)

private fun circle(cx: Float, cy: Float, r: Float, t0: Long = 0L) = InkStrokeData(
    (0..20).map { InkPoint(cx + r * cos(it * 0.314f), cy + r * sin(it * 0.314f), t0 + it * 10L) }
)

private class FakeScheduler : Scheduler {
    private var now = 0L
    private val tasks = ArrayList<Pair<Long, Runnable>>()
    override fun schedule(delayMs: Long, task: Runnable) {
        tasks.add(now + delayMs to task)
    }
    override fun cancel(task: Runnable) {
        tasks.removeAll { it.second === task }
    }
    fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = tasks.filter { it.first <= end }.minByOrNull { it.first } ?: break
            tasks.remove(next)
            now = next.first
            next.second.run()
        }
        now = end
    }
}

private class FakeEngine : RecognitionEngine {
    override var isReady = true
    val calls = ArrayList<(Result<List<Candidate>>) -> Unit>()
    override fun recognize(
        input: StrokePreprocessor.ProcessedInput,
        preContext: String,
        callback: (Result<List<Candidate>>) -> Unit
    ) {
        calls.add(callback)
    }
    fun answer(index: Int, vararg texts: String) = calls[index](Result.success(texts.map { Candidate(it) }))
}

private class Harness {
    val scheduler = FakeScheduler()
    val engine = FakeEngine()
    val results = ArrayList<RecognitionOutput>()
    val errors = ArrayList<String>()
    private val direct = Executor { it.run() }
    val session = InkSessionController(
        InkConfig(density = 1f), engine, DefaultVietnameseLanguageModel(), scheduler, direct, direct,
        object : RecognitionListener {
            override fun onResult(output: RecognitionOutput) {
                results.add(output)
            }
            override fun onError(message: String) {
                errors.add(message)
            }
        }
    ).apply { setCanvas(1000f, 400f) }

    private var time = 0L

    fun write(x: Float = 100f) {
        val points = circle(x, 150f, 30f, time).points
        time += 1000
        session.pointerDown(PointerSample(0, points[0].x, points[0].y, points[0].t))
        points.drop(1).forEach { session.pointerMove(PointerSample(0, it.x, it.y, it.t)) }
        session.pointerUp(PointerSample(0, points.last().x, points.last().y, points.last().t + 1))
    }
}

class SessionTest {
    @Test fun slowerFirstCommitIsStillEmittedFirst() {
        val h = Harness()
        h.write(); h.session.recognizeNow()
        h.write(); h.session.recognizeNow()
        h.engine.answer(0, "múch")          // đáng ngờ -> pass 2 của commit 1 (call index 2)
        h.engine.answer(1, "chào")          // commit 2 xong trước
        assertTrue(h.results.isEmpty())
        h.engine.answer(2, "xin")
        assertEquals(listOf(1L, 2L), h.results.map { it.commitId })
        assertEquals("chào", h.results[1].bestText)
        assertTrue(h.results[0].usedRescuePass)
    }

    @Test fun clearKeepsConfirmedCommit() {
        val h = Harness()
        h.write(); h.session.recognizeNow()
        h.write(); h.session.clear()
        h.engine.answer(0, "xin")
        assertEquals(listOf("xin"), h.results.map { it.bestText })
    }

    @Test fun clearAllPendingDropsCommit() {
        val h = Harness()
        h.write(); h.session.recognizeNow()
        h.session.clearAllPending()
        h.engine.answer(0, "xin")
        assertTrue(h.results.isEmpty())
    }

    @Test fun cancelReschedulesRemainingInk() {
        val h = Harness()
        h.write()
        h.session.pointerDown(PointerSample(0, 300f, 150f, 5000))
        h.session.pointerCancel()
        h.scheduler.advance(2000)
        assertEquals(1, h.session.pendingCommits)
        assertFalse(h.session.hasPendingInk)
    }

    @Test fun inkIsKeptUntilModelReady() {
        val h = Harness()
        h.engine.isReady = false
        h.write()
        assertFalse(h.session.recognizeNow())
        assertTrue(h.session.hasPendingInk)
        assertEquals(1, h.errors.size)
        h.engine.isReady = true
        h.session.onEngineReady()
        h.scheduler.advance(2000)
        assertEquals(1, h.session.pendingCommits)
    }

    @Test fun previewOnlyDoesNotCutActiveStroke() {
        val h = Harness()
        h.session.pointerDown(PointerSample(7, 100f, 100f, 0))
        h.session.pointerMove(PointerSample(7, 140f, 140f, 20))
        assertTrue(h.session.recognizeNow(clearAfter = false))
        assertEquals(7, h.session.activePointerId)
    }

    @Test fun onlyOnePreviewInFlight() {
        val h = Harness()
        h.write()
        h.session.recognizeNow(false)
        h.session.recognizeNow(false)
        assertEquals(1, h.engine.calls.size)
        h.engine.answer(0, "xin")
        assertEquals(2, h.engine.calls.size)
    }
}

class StrokeCollectorTest {
    @Test fun identicalTimestampsBecomeStrictlyIncreasing() {
        val out = ArrayList<InkPoint>()
        addPointIfDistinct(out, 0f, 0f, 100)
        addPointIfDistinct(out, 1f, 0f, 100)
        addPointIfDistinct(out, 2f, 0f, 100)
        addPointIfDistinct(out, 3f, 0f, 100)
        assertFalse(addPointIfDistinct(out, Float.NaN, 0f, 200))
        assertFalse(addPointIfDistinct(out, Float.POSITIVE_INFINITY, 0f, 200))
        assertEquals(listOf(100L, 101L, 102L, 103L), out.map { it.t })
    }

    @Test fun cleanFingerTakesOverFromPalm() {
        val c = StrokeCollector(1f)
        assertTrue(c.down(PointerSample(0, 2f, 390f, 0, touchMajor = 40f), 1000f, 400f))
        assertTrue(c.down(PointerSample(1, 200f, 200f, 10, touchMajor = 8f), 1000f, 400f))
        assertEquals(1, c.activePointerId)
        assertTrue(c.snapshot(false).isEmpty())
    }

    private val letter = circle(20f, 120f, 20f)
    private fun delay(vararg s: InkStrokeData) = AdaptiveCommitTiming.delayMs(s.toList(), 1f, 900, 620)

    @Test fun twoTierDiacriticOnLastLetter() {
        val hat = stroke(10 to 95, 20 to 85, 30 to 95)
        val acute = stroke(22 to 82, 30 to 72)
        assertEquals(1100L, delay(letter, hat))
        assertEquals(620L, delay(letter, hat, acute))
    }

    @Test fun newLineOnTheLeftIsNotADiacritic() {
        assertEquals(900L, delay(letter, circle(200f, 120f, 20f), circle(20f, 220f, 20f)))
    }
}

class StrokePreprocessorTest {
    private fun process(s: InkStrokeData) = StrokePreprocessor.preprocess(listOf(s), 1000f, 400f, 1f)!!

    @Test fun dashIsNotCropped() {
        val p = process(stroke(100 to 200, 160 to 201, 220 to 200))
        assertTrue(p.isPunctuation)
        assertFalse(p.usedTightCrop)
    }

    @Test fun longSmallPhraseIsNotADash() {
        val xy = (0..65).map { (100 + it * 10) to (if (it % 2 == 0) 180 else 222) }
        val p = process(stroke(*xy.toTypedArray()))
        assertFalse(p.isPunctuation)
        assertTrue(p.usedTightCrop)
    }

    @Test fun smallRoundLetterIsCroppedWithSafeRatio() {
        val p = process(circle(100f, 100f, 6f))
        assertTrue(p.usedTightCrop)
        val ys = p.strokes.flatMap { it.points }.map { it.y }
        assertTrue((ys.maxOrNull()!! - ys.minOrNull()!!) / p.areaHeight in 0.30f..0.42f)
    }

    @Test fun timestampsStayIncreasingAcrossStrokes() {
        val p = StrokePreprocessor.preprocess(
            listOf(stroke(0 to 0, 200 to 90, 400 to 0), stroke(0 to 50, 300 to 50, t0 = 40)), 1000f, 400f, 1f
        )!!
        val t = p.strokes.flatMap { it.points }.map { it.t }
        assertTrue(t.zipWithNext().all { (a, b) -> b > a })
    }

    @Test fun inkOutsideCanvasIsContained() {
        val p = process(circle(1000f, 400f, 150f))
        assertTrue(p.strokes.flatMap { it.points }.all { it.x <= p.areaWidth && it.y <= p.areaHeight })
    }
}

class VietnameseTextTest {
    @Test fun rejectsImpossibleSyllables() {
        "múch bónh hănh mâch têng mỉng màin báoc cáong ngý cỳ quu".split(' ')
            .forEach { assertFalse(it, VietnameseSyllableValidator.isValidSyllable(it)) }
    }

    @Test fun acceptsRealSyllables() {
        ("cám ơn gì gìn giết giữ quốc quỳnh quyết khuỷu thuở nghiêng yêu hươu ngoằn xẻng " +
            "hòa hoà thủy kỳ mỹ ghế kể").split(' ')
            .forEach { assertTrue(it, VietnameseSyllableValidator.isValidSyllable(it)) }
    }

    @Test fun exemptionsAreNotPenalized() {
        listOf("Việt-Nam", "làm-việc", "ĐH", "đc", "đt", "TP.HCM", "Đắk", "Lắk", "Krông", "Pắc", "hello")
            .forEach { assertEquals(it, 0f, VietnameseSyllableValidator.orthographyPenalty(it), 0f) }
    }

    @Test fun preContextRespectsUtf16AndBoundaries() {
        val emoji = VietnameseContextProcessor.extractSafePreContext("a" + "😀".repeat(15), 19)
        assertEquals("😀".repeat(9), emoji)
        val words = VietnameseContextProcessor.extractSafePreContext("một hai ba bốn năm sáu bảy tám", 20)
        assertTrue(words.length <= 20)
        assertTrue(words.startsWith("bốn") || words.startsWith("năm"))
    }

    @Test fun lastWordStopsAtStrongBreaks() {
        assertEquals("cảm", VietnameseContextProcessor.extractLastCompleteWord("Xin cảm\u00A0"))
        assertEquals("cảm", VietnameseContextProcessor.extractLastCompleteWord("cảm\t"))
        listOf("cảm. ", "cảm, ", "cảm… ", "cảm\n", "cảm").forEach {
            assertEquals(null, VietnameseContextProcessor.extractLastCompleteWord(it))
        }
    }

    @Test fun smartSpacing() {
        assertEquals(SmartSpacing.Edit(1, ","), SmartSpacing.edit("chào ", ","))
        assertEquals(SmartSpacing.Edit(0, " bạn"), SmartSpacing.edit("chào,", "bạn"))
        assertEquals(SmartSpacing.Edit(0, "14"), SmartSpacing.edit("3.", "14"))
    }
}

class RerankerTest {
    private val reranker = VietnameseCandidateReranker(DefaultVietnameseLanguageModel())
    private fun rank(context: String, vararg t: String) = reranker.rerank(t.map { Candidate(it) }, context, 5)

    @Test fun toneStylesAreDeduplicated() {
        assertEquals(listOf("hòa"), rank("", "hoà", "hòa").map { it.text.lowercase(VI_LOCALE) })
        val new = VietnameseCandidateReranker(DefaultVietnameseLanguageModel(), TonePlacementStyle.NEW)
        assertEquals(1, new.rerank(listOf(Candidate("thủy"), Candidate("thuỷ")), "", 5).size)
    }

    @Test fun contextResolvesOnlyCloseCalls() {
        assertEquals("ơn", rank("cảm ", "on", "ơn").first().text)
        assertEquals("om", rank("cảm ", "om", "cm", "am", "ơn").first().text)
    }

    @Test fun twoJunkWordsDoNotGetDoubleCredit() {
        assertEquals("trường", rank("", "trường", "và là").first().text)
    }

    @Test fun properNameIsKept() {
        assertEquals("Lâm", rank("anh ", "Lâm", "lâm").first().text)
    }

    @Test fun fusionPrefersValidSpelling() {
        val fused = reranker.fuse(rank("", "múch"), rank("", "mục"), 5)
        assertEquals("mục", fused.first().text)
    }
}
