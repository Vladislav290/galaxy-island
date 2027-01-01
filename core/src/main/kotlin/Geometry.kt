package app.galaxyisland.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** The camera hole in screen pixels. */
data class CameraHole(val cx: Float, val cy: Float, val diameter: Float)

/** What the device tells us about its screen. Nothing here is hard-coded per model. */
data class ScreenInfo(
    val widthPx: Int,
    val heightPx: Int,
    val density: Float,
    val statusBarPx: Int,
    val hole: CameraHole?,
)

/** Manual calibration on top of the automatic result. Offsets are in dp. */
data class Adjustments(
    val widthScale: Float = 1f,
    val heightScale: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val topMargin: Float = 4f,
)

/** Resolved geometry, in pixels. [pt] is one iOS point on this screen. */
data class IslandMetrics(
    val screenWidth: Float,
    val pt: Float,
    val anchorX: Float,
    val top: Float,
    val baseHeight: Float,
    val idleWidth: Float,
    val edgeMargin: Float,
    /** Gap between the main capsule and the detached circle. */
    val gap: Float,
) {
    /** Unit for content inside the collapsed capsule: 1 when it is exactly as tall as on an iPhone. */
    val capsuleUnit: Float get() = baseHeight / GeometryEngine.BASE_HEIGHT_PT
}

data class IslandTarget(
    val width: Float,
    val height: Float,
    val radius: Float,
    val secondary: Boolean,
    val visible: Boolean,
)

object GeometryEngine {
    // Apple HIG, 393 pt wide iPhone: compact is 52.33 + sensor + 52.33 wide and 36.67 high.
    const val REFERENCE_WIDTH_PT = 393f
    const val BASE_HEIGHT_PT = 36.67f
    const val IDLE_WIDTH_PT = 125f
    const val EXPANDED_WIDTH_PT = 371f
    const val EXPANDED_RADIUS_PT = 44f

    // The torch panel is the one narrow, tall panel, as in iOS 18.
    const val TORCH_WIDTH_PT = 244f
    const val TORCH_HEIGHT_PT = 341f
    const val TORCH_RADIUS_PT = 58f
    const val MAX_PANEL_PT = TORCH_HEIGHT_PT

    fun metrics(s: ScreenInfo, a: Adjustments = Adjustments()): IslandMetrics {
        val shortDp = min(s.widthPx, s.heightPx) / s.density
        // Small phones shrink; tablets and unfolded screens do not grow into a billboard.
        val fit = (shortDp / REFERENCE_WIDTH_PT).coerceIn(0.84f, 1.15f)
        val pt = s.density * fit
        val minTop = a.topMargin * s.density
        val status = if (s.statusBarPx > 0) s.statusBarPx.toFloat() else 28f * s.density
        val hole = s.hole
        val cy = hole?.cy ?: max(status / 2f, minTop + 14f * pt)

        // Centre on the camera without leaving the screen: the nearer the camera is to the top edge,
        // the flatter the capsule, but it always covers the hole with a margin.
        val holeCover = if (hole != null) hole.diameter + 10f * s.density else 0f
        val centred = 2f * (cy - minTop)
        val height = centred.coerceIn(28f * pt, BASE_HEIGHT_PT * pt).coerceAtLeast(holeCover) * a.heightScale
        var top = max(cy - height / 2f, minTop)
        if (hole != null) {
            // Covering the camera wins over the top margin.
            top = min(top, hole.cy - hole.diameter / 2f - 2f * s.density)
            val bottomNeeded = hole.cy + hole.diameter / 2f + 2f * s.density
            top = max(top, bottomNeeded - height)
        }
        top = max(0f, top + a.offsetY * s.density)

        val unit = min(height / BASE_HEIGHT_PT, pt)
        val idle = max(IDLE_WIDTH_PT * (unit + pt) / 2f * a.widthScale, height)
        val edge = 8f * pt
        val half = idle / 2f
        val anchor = ((hole?.cx ?: (s.widthPx / 2f)) + a.offsetX * s.density)
            .coerceIn(half + edge, max(half + edge, s.widthPx - half - edge))
        return IslandMetrics(s.widthPx.toFloat(), pt, anchor, top, height, idle, edge, 7f * pt)
    }

    /**
     * Centre of a shape of [width]. It is the camera unless that would push the shape off the screen
     * (corner cameras, unfolded displays). Continuous in [width], so resizing never jumps sideways.
     */
    fun centerX(m: IslandMetrics, width: Float): Float {
        val lo = width / 2f + m.edgeMargin
        val hi = m.screenWidth - lo
        return if (lo > hi) m.screenWidth / 2f else m.anchorX.coerceIn(lo, hi)
    }

    fun target(scene: Scene, m: IslandMetrics, idle: IdleStyle = IdleStyle.CAPSULE): IslandTarget {
        val maxWidth = m.screenWidth - 2 * m.edgeMargin
        val capsuleRadius = m.baseHeight / 2f
        fun capsule(w: Float, secondary: Boolean = false) =
            IslandTarget(min(w, maxWidth), m.baseHeight, capsuleRadius, secondary, true)
        fun panel(heightPt: Float, widthPt: Float = EXPANDED_WIDTH_PT, radiusPt: Float = EXPANDED_RADIUS_PT): IslandTarget {
            val h = heightPt * m.pt
            return IslandTarget(
                min(widthPt * m.pt, maxWidth), h, min(radiusPt * m.pt, h / 2f), false, true,
            )
        }

        val primary = scene.primary
        return when (scene.presentation) {
            Presentation.HIDDEN -> IslandTarget(m.idleWidth, m.baseHeight, capsuleRadius, false, false)
            Presentation.IDLE -> when (idle) {
                IdleStyle.CAPSULE -> capsule(m.idleWidth)
                IdleStyle.CAMERA_ONLY -> capsule(m.baseHeight)
                IdleStyle.HIDDEN -> IslandTarget(m.idleWidth, m.baseHeight, capsuleRadius, false, false)
            }
            Presentation.MINIMAL -> capsule(m.baseHeight)
            Presentation.COMPACT -> capsule(m.idleWidth + 2 * sidePt(primary!!.content) * m.capsuleUnit)
            Presentation.SPLIT -> {
                // The circle must fit to the right of the capsule without moving the capsule.
                val circle = m.gap + m.baseHeight
                val room = m.screenWidth - m.edgeMargin - m.anchorX - circle
                val wanted = m.idleWidth / 2 + sidePt(primary!!.content) * m.capsuleUnit
                capsule(2 * min(wanted, max(room, m.idleWidth / 2)), secondary = true)
            }
            Presentation.TRANSIENT -> panelPt(primary!!.content, transient = true)?.let(::panel)
                ?: capsule(m.idleWidth + 2 * sidePt(primary.content) * m.capsuleUnit)
            Presentation.EXPANDED ->
                if (primary!!.content is Content.Torch) panel(TORCH_HEIGHT_PT, TORCH_WIDTH_PT, TORCH_RADIUS_PT)
                else panel(panelPt(primary.content, transient = false) ?: 84f)
        }
    }

    /** Width of the content on each side of the camera, in points. */
    fun sidePt(c: Content): Float = when (c) {
        is Content.Media, is Content.Torch -> 44f
        is Content.Clock -> if (c.totalMs >= 3_600_000 || c.stopwatch) 64f else 54f
        is Content.Call -> 54f
        is Content.Navigation -> 66f
        is Content.Live -> if (c.progress != null || c.indeterminate) 44f else 60f
        is Content.Charging, is Content.System -> 88f
        is Content.Bluetooth, is Content.Message -> 52f
    }

    /** Panel height in points, or null when the content stays a capsule. */
    fun panelPt(c: Content, transient: Boolean): Float? = when (c) {
        is Content.Media -> 196f
        is Content.Clock -> if (c.stopwatch && c.laps.isNotEmpty()) 128f else 88f
        is Content.Torch -> TORCH_HEIGHT_PT
        is Content.Call -> 88f
        is Content.Navigation -> 124f
        is Content.Live -> if (c.actions.isEmpty()) 104f else 152f
        is Content.Bluetooth, is Content.Message -> 84f
        is Content.Charging, is Content.System -> if (transient) null else 84f
    }

    /**
     * The liquid bridge between two circles on one horizontal line: 4 contact points and 4 Bézier
     * controls as x,y pairs, in the order p1, c1, c2, p2 (top edge) then p3, c3, c4, p4 (bottom edge,
     * right to left). Returns false, leaving [out] untouched, when the circles are too far apart or
     * one contains the other.
     */
    fun bridge(
        x1: Float, r1: Float, x2: Float, r2: Float, cy: Float, maxDistance: Float, out: FloatArray,
    ): Boolean {
        val d = abs(x2 - x1)
        if (r1 <= 0f || r2 <= 0f || d <= abs(r1 - r2) || d >= maxDistance) return false
        val halfPi = (PI / 2).toFloat()
        val u1: Float
        val u2: Float
        if (d < r1 + r2) {
            u1 = acos(((r1 * r1 + d * d - r2 * r2) / (2 * r1 * d)).coerceIn(-1f, 1f))
            u2 = acos(((r2 * r2 + d * d - r1 * r1) / (2 * r2 * d)).coerceIn(-1f, 1f))
        } else {
            u1 = 0f
            u2 = 0f
        }
        val spread = acos(((r1 - r2) / d).coerceIn(-1f, 1f))
        val v = 0.5f * (1f - ((d - r1 - r2) / (maxDistance - r1 - r2)).coerceIn(0f, 1f))
        val a1 = u1 + (spread - u1) * v
        val pi = PI.toFloat()
        val a2 = pi - u2 - (pi - u2 - spread) * v
        val dir = if (x2 >= x1) 1f else -1f
        val p1x = x1 + dir * r1 * cos(a1)
        val p1y = r1 * sin(a1)
        val p2x = x2 + dir * r2 * cos(a2)
        val p2y = r2 * sin(a2)
        val reach = min(v * 2.4f, hypot(p1x - p2x, p1y - p2y) / (r1 + r2)) *
            min(1f, d * 2f / (r1 + r2))
        val h1 = r1 * reach
        val h2 = r2 * reach
        val c1x = p1x + dir * h1 * cos(a1 - halfPi)
        val c1y = p1y + h1 * sin(a1 - halfPi)
        val c2x = p2x + dir * h2 * cos(a2 + halfPi)
        val c2y = p2y + h2 * sin(a2 + halfPi)
        out[0] = p1x; out[1] = cy - p1y; out[2] = c1x; out[3] = cy - c1y
        out[4] = c2x; out[5] = cy - c2y; out[6] = p2x; out[7] = cy - p2y
        out[8] = p2x; out[9] = cy + p2y; out[10] = c2x; out[11] = cy + c2y
        out[12] = c1x; out[13] = cy + c1y; out[14] = p1x; out[15] = cy + p1y
        return true
    }

    /**
     * How much corner smoothing (0..1) fits. A capsule has none because its ends are half circles;
     * the large panel gets the full continuous curve.
     */
    fun smoothing(width: Float, height: Float, radius: Float): Float {
        if (radius <= 0f) return 0f
        return (min(width, height) / 2f / radius - 1f).coerceIn(0f, 0.6f)
    }

    /** Hole position when Android only gives a bounding box, which usually starts at the screen edge. */
    fun holeFromBounds(left: Float, top: Float, right: Float, bottom: Float): CameraHole {
        val w = right - left
        val h = bottom - top
        val d = min(w, h)
        return CameraHole((left + right) / 2f, bottom - d / 2f, d)
    }
}

enum class IdleStyle { CAPSULE, CAMERA_ONLY, HIDDEN }
