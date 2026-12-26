package com.vietink.keyboard.recognition

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class ToolKind { FINGER, STYLUS, ERASER, MOUSE, UNKNOWN }

data class PointerSample(
    val id: Int,
    val x: Float,
    val y: Float,
    val t: Long,
    val tool: ToolKind = ToolKind.FINGER,
    val touchMajor: Float = 0f
)

/** Thêm điểm hữu hạn; timestamp luôn tăng chặt. Trả false nếu bị loại. */
fun addPointIfDistinct(out: MutableList<InkPoint>, x: Float, y: Float, t: Long): Boolean {
    if (!x.isFinite() || !y.isFinite()) return false
    val last = out.lastOrNull()
    if (last != null && last.x == x && last.y == y && t <= last.t) return false
    val safeTime = if (last == null) t else max(t, last.t + 1L)
    out.add(InkPoint(x, y, safeTime))
    return true
}

/** Quản lý pointer, palm rejection và buffer nét. Chỉ dùng trên một thread. */
class StrokeCollector(private val density: Float) {
    private val strokes = ArrayList<InkStrokeData>()
    private var active: ArrayList<InkPoint>? = null
    private var activeTool = ToolKind.UNKNOWN
    private var activeSuspect = false
    var activePointerId: Int = NONE
        private set

    val hasInk: Boolean get() = strokes.isNotEmpty() || active != null
    val hasCommittedInk: Boolean get() = strokes.isNotEmpty()

    /** Trả true nếu pointer này trở thành pointer viết. */
    fun down(p: PointerSample, width: Float, height: Float): Boolean {
        val stylus = p.tool == ToolKind.STYLUS || p.tool == ToolKind.ERASER
        if (!stylus && p.touchMajor > PALM_REJECT_DP * density) return false
        val suspect = !stylus && isSuspect(p, width, height)
        val current = active
        if (current != null) {
            val short = pathLength(current) < TAKEOVER_MAX_PATH_DP * density
            val stylusTakeover = stylus && activeTool != ToolKind.STYLUS && activeTool != ToolKind.ERASER
            val palmTakeover = activeSuspect && !suspect && short
            if (!stylusTakeover && !palmTakeover) return false
            // Nét đầu nghi là lòng bàn tay thì bỏ; nét ngón tay dài, hợp lệ thì giữ lại.
            if (!activeSuspect && !short) strokes.add(InkStrokeData(current))
        }
        val previousEnd = strokes.lastOrNull()?.points?.lastOrNull()?.t
        val start = if (previousEnd == null) p.t else max(p.t, previousEnd + 1L)
        val points = ArrayList<InkPoint>(64)
        if (!addPointIfDistinct(points, p.x, p.y, start)) return false
        active = points
        activePointerId = p.id
        activeTool = p.tool
        activeSuspect = suspect
        return true
    }

    fun move(p: PointerSample) {
        if (p.id != activePointerId) return
        val points = active ?: return
        if (activeTool == ToolKind.FINGER && p.touchMajor > PALM_REJECT_DP * density) activeSuspect = true
        addPointIfDistinct(points, p.x, p.y, p.t)
    }

    /** Trả true nếu pointer đang viết vừa kết thúc. */
    fun up(p: PointerSample): Boolean {
        if (p.id != activePointerId) return false
        move(p)
        val points = active
        if (points != null && points.isNotEmpty()) {
            // Tì tay đứng yên lâu: không phải nét chữ.
            val restingPalm = activeSuspect &&
                pathLength(points) < 4f * density &&
                points.last().t - points.first().t > 300L
            if (!restingPalm) strokes.add(InkStrokeData(points))
        }
        resetActive()
        return true
    }

    /** Bỏ nét đang vẽ (ACTION_CANCEL); các nét đã xong vẫn giữ. */
    fun cancel(pointerId: Int = activePointerId): Boolean {
        if (active == null || pointerId != activePointerId) return false
        resetActive()
        return true
    }

    /** Bản chụp bất biến; không đụng tới pointer đang hoạt động. */
    fun snapshot(includeActive: Boolean): List<InkStrokeData> {
        val copy = ArrayList(strokes)
        val points = active
        if (includeActive && !points.isNullOrEmpty()) copy.add(InkStrokeData(ArrayList(points)))
        return copy
    }

    /** Lấy các nét đã xong; nét đang kéo dở thuộc về từ kế tiếp. */
    fun drainCompleted(): List<InkStrokeData> {
        val copy = ArrayList(strokes)
        strokes.clear()
        return copy
    }

    fun undoLast(): Boolean {
        if (active != null) {
            resetActive()
            return true
        }
        if (strokes.isEmpty()) return false
        strokes.removeAt(strokes.lastIndex)
        return true
    }

    fun clear() {
        strokes.clear()
        resetActive()
    }

    private fun resetActive() {
        active = null
        activePointerId = NONE
        activeSuspect = false
        activeTool = ToolKind.UNKNOWN
    }

    private fun isSuspect(p: PointerSample, width: Float, height: Float): Boolean {
        if (p.touchMajor > PALM_SUSPECT_DP * density) return true
        val margin = 8f * density
        val atEdge = width > 0f && height > 0f &&
            (p.x < margin || p.x > width - margin || p.y > height - margin)
        return atEdge && p.touchMajor > 20f * density
    }

    private fun pathLength(points: List<InkPoint>): Float {
        var sum = 0f
        for (i in 1 until points.size) {
            sum += hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y)
        }
        return sum
    }

    companion object {
        const val NONE = -1
        private const val PALM_SUSPECT_DP = 32f
        private const val PALM_REJECT_DP = 56f
        private const val TAKEOVER_MAX_PATH_DP = 24f
    }
}

/** Thời gian chờ auto-commit dựa trên hình học cả hai trục. */
object AdaptiveCommitTiming {
    private data class Box(val l: Float, val t: Float, val r: Float, val b: Float) {
        val w get() = r - l
        val h get() = b - t
        val cy get() = (t + b) / 2f
    }

    private fun box(s: InkStrokeData) = Box(
        s.points.minOf { it.x }, s.points.minOf { it.y },
        s.points.maxOf { it.x }, s.points.maxOf { it.y }
    )

    fun delayMs(
        strokes: List<InkStrokeData>,
        density: Float,
        baseMs: Long,
        backtrackMs: Long,
        firstMarkExtraMs: Long = 200L
    ): Long {
        val boxes = strokes.filter { it.points.isNotEmpty() }.map { box(it) }
        if (boxes.size < 2) return baseMs
        val last = boxes.last()
        val previous = boxes.dropLast(1)
        val letterH = max(previous.maxOf { it.h }, 16f * density)

        fun isMark(b: Box) = b.h <= 0.55f * letterH && b.w <= 0.9f * letterH
        fun near(a: Box, b: Box): Boolean {
            val slack = 0.3f * letterH
            val xOverlap = a.l <= b.r + slack && a.r >= b.l - slack
            val yGap = max(0f, max(a.t, b.t) - min(a.b, b.b))
            return xOverlap && yGap <= 0.8f * letterH
        }

        if (!isMark(last)) return baseMs
        // Thân chữ mà dấu bám vào: phải gần theo cả X lẫn Y (dòng mới sẽ không khớp).
        val host = previous.filter { !isMark(it) && near(last, it) }
            .minByOrNull { kotlin.math.abs((it.l + it.r) / 2f - (last.l + last.r) / 2f) }
            ?: return baseMs
        val above = last.cy < host.t + 0.3f * host.h
        val below = last.cy > host.b - 0.1f * host.h
        if (!above && !below) return backtrackMs
        val earlierMarks = previous.count { isMark(it) && near(last, it) }
        // Dấu đầu tiên có thể còn tầng thứ hai (ế, ệ, ắ, ậ, ớ, ợ...).
        return if (earlierMarks == 0) baseMs + firstMarkExtraMs else backtrackMs
    }
}
