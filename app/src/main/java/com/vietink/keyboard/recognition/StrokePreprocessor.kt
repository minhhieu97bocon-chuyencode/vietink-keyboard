package com.vietink.keyboard.recognition

import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class CropMode { AUTO, FORCE_TIGHT, FORCE_FULL }

object StrokePreprocessor {
    data class ProcessedInput(
        val strokes: List<InkStrokeData>,
        val areaWidth: Float,
        val areaHeight: Float,
        val usedTightCrop: Boolean,
        val isSmallRelativeToCanvas: Boolean,
        val isPunctuation: Boolean
    )

    private data class Box(val l: Float, val t: Float, val r: Float, val b: Float) {
        val w get() = r - l
        val h get() = b - t
        val size get() = max(w, h)
    }

    fun preprocess(
        rawStrokes: List<InkStrokeData>,
        canvasWidth: Float,
        canvasHeight: Float,
        density: Float = 2.0f,
        mode: CropMode = CropMode.AUTO
    ): ProcessedInput? {
        val dp = if (density.isFinite() && density > 0f) density else 2.0f
        val cleaned = monotonic(rawStrokes).map { refine(it, dp) }
        if (cleaned.isEmpty()) return null
        val box = boxOf(cleaned.flatten())
        val punctuation = isPunctuation(cleaned, box, dp)
        val small = !punctuation &&
            if (canvasHeight > 0f) box.h < canvasHeight * 0.34f else box.h < 64f * dp
        val tight = !punctuation && when (mode) {
            CropMode.AUTO -> small
            CropMode.FORCE_TIGHT -> true
            CropMode.FORCE_FULL -> false
        }

        val scale: Float
        val dx: Float
        val dy: Float
        val areaW: Float
        val areaH: Float
        if (tight) {
            val rawH = max(box.h, 1f)
            scale = (48f * dp / rawH).coerceIn(1f, 4.5f)
            val h = max(box.h * scale, 12f * dp)
            val w = box.w * scale
            // Chiều cao mực chiếm 36% (cụm ngắn) hoặc 40% (cụm dài) chiều cao WritingArea.
            val ratio = if (box.w < box.h * 3f) 0.36f else 0.40f
            areaH = h / ratio
            val padX = areaH * 0.2f
            areaW = w + 2f * padX
            dx = padX - box.l * scale
            dy = (areaH - box.h * scale) / 2f - box.t * scale
        } else {
            scale = 1f
            val margin = 4f * dp
            dx = if (box.l < 0f) margin - box.l else 0f
            dy = if (box.t < 0f) margin - box.t else 0f
            // Nét vượt mép phải/dưới thì nới WritingArea cho bao trọn.
            areaW = if (canvasWidth > 0f) {
                max(canvasWidth + dx, box.r + dx + if (box.r > canvasWidth) margin else 0f)
            } else box.r + dx + 30f * dp
            areaH = if (canvasHeight > 0f) {
                max(canvasHeight + dy, box.b + dy + if (box.b > canvasHeight) margin else 0f)
            } else box.b + dy + 30f * dp
        }
        val out = cleaned.map { s ->
            InkStrokeData(s.map { InkPoint(it.x * scale + dx, it.y * scale + dy, it.t) })
        }
        return ProcessedInput(out, max(areaW, 1f), max(areaH, 1f), tight, small, punctuation)
    }

    /** Lọc NaN và ép timestamp tăng chặt trên TOÀN BỘ chuỗi nét. */
    private fun monotonic(strokes: List<InkStrokeData>): List<List<InkPoint>> {
        var last: Long? = null
        return strokes.mapNotNull { s ->
            val points = s.points.filter { it.x.isFinite() && it.y.isFinite() }.map { p ->
                val t = last?.let { max(p.t, it + 1L) } ?: p.t
                last = t
                p.copy(t = t)
            }
            points.ifEmpty { null }
        }
    }

    /** Decimate -> giữ góc (Douglas-Peucker) -> làm mượt -> Catmull-Rom cho đoạn thưa. */
    private fun refine(points: List<InkPoint>, dp: Float): List<InkPoint> {
        val slim = ArrayList<InkPoint>(points.size)
        points.forEachIndexed { i, p ->
            val prev = slim.lastOrNull()
            if (prev == null || i == points.lastIndex || dist(prev, p) >= 0.75f * dp) slim.add(p)
        }
        if (slim.size < 3) return densify(slim, BooleanArray(slim.size) { true }, dp)
        val corners = corners(slim, 1.5f * dp)
        val smooth = slim.mapIndexed { i, p ->
            if (corners[i]) p else {
                val a = slim[i - 1]
                val b = slim[i + 1]
                p.copy(x = 0.2f * a.x + 0.6f * p.x + 0.2f * b.x, y = 0.2f * a.y + 0.6f * p.y + 0.2f * b.y)
            }
        }
        return densify(smooth, corners, dp)
    }

    /** Góc thật = điểm Douglas-Peucker giữ lại VÀ đổi hướng hơn khoảng 60 độ. */
    private fun corners(p: List<InkPoint>, epsilon: Float): BooleanArray {
        val keep = BooleanArray(p.size)
        keep[0] = true
        keep[p.lastIndex] = true
        val stack = ArrayDeque<Pair<Int, Int>>()
        stack.addLast(0 to p.lastIndex)
        while (stack.isNotEmpty()) {
            val (from, to) = stack.removeLast()
            var best = -1
            var bestD = epsilon
            for (i in from + 1 until to) {
                val d = segmentDistance(p[i], p[from], p[to])
                if (d > bestD) {
                    bestD = d
                    best = i
                }
            }
            if (best >= 0) {
                keep[best] = true
                stack.addLast(from to best)
                stack.addLast(best to to)
            }
        }
        val idx = p.indices.filter { keep[it] }
        val result = BooleanArray(p.size)
        result[0] = true
        result[p.lastIndex] = true
        for (k in 1 until idx.size - 1) {
            val a = p[idx[k - 1]]
            val b = p[idx[k]]
            val c = p[idx[k + 1]]
            val l1 = dist(a, b)
            val l2 = dist(b, c)
            if (l1 > 0f && l2 > 0f) {
                val cos = ((b.x - a.x) * (c.x - b.x) + (b.y - a.y) * (c.y - b.y)) / (l1 * l2)
                if (cos < 0.5f) result[idx[k]] = true
            }
        }
        return result
    }

    /** Chỉ chèn điểm có t nằm CHẶT giữa hai đầu mút, nên không bao giờ lấn sang nét sau. */
    private fun densify(p: List<InkPoint>, corner: BooleanArray, dp: Float): List<InkPoint> {
        if (p.size < 2) return p
        val maxGap = 10f * dp
        val out = ArrayList<InkPoint>(p.size * 2)
        out.add(p[0])
        for (i in 0 until p.lastIndex) {
            val a = p[i]
            val b = p[i + 1]
            val d = dist(a, b)
            val dt = b.t - a.t
            val steps = min(min(ceil(d / maxGap).toInt(), 8).toLong(), dt).toInt()
            if (steps > 1) {
                val before = if (i == 0 || corner[i]) a else p[i - 1]
                val after = if (i + 1 == p.lastIndex || corner[i + 1]) b else p[i + 2]
                val slack = 0.15f * d
                for (k in 1 until steps) {
                    val u = k.toFloat() / steps
                    val x = catmull(before.x, a.x, b.x, after.x, u)
                        .coerceIn(min(a.x, b.x) - slack, max(a.x, b.x) + slack)
                    val y = catmull(before.y, a.y, b.y, after.y, u)
                        .coerceIn(min(a.y, b.y) - slack, max(a.y, b.y) + slack)
                    out.add(InkPoint(x, y, a.t + dt * k / steps))
                }
            }
            out.add(b)
        }
        return out
    }

    private fun catmull(p0: Float, p1: Float, p2: Float, p3: Float, u: Float): Float =
        0.5f * (2f * p1 + (p2 - p0) * u + (2f * p0 - 5f * p1 + 4f * p2 - p3) * u * u +
            (3f * p1 - p0 - 3f * p2 + p3) * u * u * u)

    private fun isPunctuation(strokes: List<List<InkPoint>>, box: Box, dp: Float): Boolean {
        val boxes = strokes.map { boxOf(it) }
        fun dot(b: Box) = b.size < 7f * dp
        fun straight(i: Int): Boolean {
            val s = strokes[i]
            var length = 0f
            for (k in 1 until s.size) length += dist(s[k - 1], s[k])
            return length <= max(hypot(boxes[i].w, boxes[i].h), 1f) * 1.2f
        }
        fun tick(i: Int) = boxes[i].size <= 14f * dp && straight(i)
        fun flat(i: Int) = boxes[i].w > max(boxes[i].h, 1f) * 4f && straight(i)

        return when (strokes.size) {
            1 -> dot(boxes[0]) || tick(0) || flat(0) // . , ' - —
            2 -> {
                val (a, b) = boxes
                val stacked = min(a.r, b.r) - max(a.l, b.l) > -4f * dp
                val marks = (dot(a) || tick(0)) && (dot(b) || tick(1)) &&
                    box.w <= 24f * dp && box.h <= 40f * dp // : ; "
                val equals = flat(0) && flat(1) && stacked && box.h < box.w
                marks || equals
            }
            else -> false
        }
    }

    private fun boxOf(p: List<InkPoint>) =
        Box(p.minOf { it.x }, p.minOf { it.y }, p.maxOf { it.x }, p.maxOf { it.y })

    private fun dist(a: InkPoint, b: InkPoint) = hypot(a.x - b.x, a.y - b.y)

    private fun segmentDistance(p: InkPoint, a: InkPoint, b: InkPoint): Float {
        val vx = b.x - a.x
        val vy = b.y - a.y
        val len2 = vx * vx + vy * vy
        if (len2 == 0f) return dist(p, a)
        val u = (((p.x - a.x) * vx + (p.y - a.y) * vy) / len2).coerceIn(0f, 1f)
        return hypot(p.x - (a.x + u * vx), p.y - (a.y + u * vy))
    }
}
