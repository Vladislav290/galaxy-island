package app.galaxyisland

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import app.galaxyisland.core.Content
import app.galaxyisland.core.FrameStats
import app.galaxyisland.core.GeometryEngine
import app.galaxyisland.core.IdleStyle
import app.galaxyisland.core.IslandAction
import app.galaxyisland.core.IslandActivity
import app.galaxyisland.core.IslandMetrics
import app.galaxyisland.core.IslandMotion
import app.galaxyisland.core.IslandTarget
import app.galaxyisland.core.Presentation
import app.galaxyisland.core.Scene
import app.galaxyisland.core.Spring
import kotlin.math.max

/**
 * Draws the island on one hardware-accelerated canvas. The view never changes size: only the path
 * inside it does, so window relayouts cannot make it stutter. It draws frames only while a spring is
 * moving, plus slow ticks for the sound wave and clocks.
 */
@SuppressLint("ViewConstructor")
class IslandView(context: Context) : View(context), Choreographer.FrameCallback {
    enum class Role { CAPSULE, CIRCLE, PANEL }

    /** One piece of content fading in or out. Re-used if the scene flips back mid-fade. */
    class Layer(val key: String, val role: Role, var activity: IslandActivity) {
        val alpha = Spring(0f, 0.34f, 1f, epsilon = 0.004f)
        /** Progress-like value (battery, download), animated from empty. */
        val fill = Spring(0f, 0.9f, 1f, epsilon = 0.002f)
        /** Wave amplitude: 1 while playing, 0 while paused. */
        val energy = Spring(0f, 0.5f, 1f, epsilon = 0.004f)
        /** 1 while the torch brightness is being dragged. */
        val adjust = Spring(0f, 0.3f, 1f, epsilon = 0.004f)
        val texts = Array(10) { ContentPainter.TextSlot() }
        val art = ContentPainter.ArtSlot()
        var width = 0f
        var height = 0f
    }

    val motion = IslandMotion()
    val stats = FrameStats()
    var onTarget: ((IslandTarget, Scene) -> Unit)? = null

    var metrics: IslandMetrics? = null
        private set
    var scene = Scene(Presentation.HIDDEN)
        private set
    private var idle = IdleStyle.CAPSULE

    private val main = ArrayList<Layer>(4)
    private val side = ArrayList<Layer>(4)
    private val painter = ContentPainter(context)
    private val shape = Path()
    private val bridge = FloatArray(16)
    private val black = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }

    private var running = false
    private var lastFrame = 0L
    private val tick = Runnable { invalidate(); scheduleTick() }
    private var reducedMotion = false

    /** Live value while the user drags a slider, else -1. */
    var dragFraction = -1f
        set(v) {
            field = v
            for (l in main) if (v >= 0f) l.adjust.animateTo(1f, 0.25f) else l.adjust.animateTo(0f, 0.9f)
            start()
            invalidate()
        }

    init {
        setWillNotDraw(false)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun configure(metrics: IslandMetrics, idle: IdleStyle, speed: Float, coloredWave: Boolean, reducedMotion: Boolean) {
        this.metrics = metrics
        this.idle = idle
        this.reducedMotion = reducedMotion
        motion.speed = speed
        painter.coloredWave = coloredWave
        retarget(snap = false)
    }

    /** New screen geometry after a rotation or fold: springs from the old coordinates are meaningless. */
    fun reconfigureScreen(metrics: IslandMetrics) {
        this.metrics = metrics
        retarget(snap = true)
    }

    fun setScene(scene: Scene) {
        val previous = this.scene
        this.scene = scene
        sync(main, scene.primary, roleOf(scene))
        sync(side, scene.secondary, Role.CIRCLE)
        if (previous.presentation != scene.presentation || previous.primary?.id != scene.primary?.id) dragFraction = -1f
        retarget(snap = false)
        if (Build.VERSION.SDK_INT >= 35) {
            requestedFrameRate = REQUESTED_FRAME_RATE_CATEGORY_HIGH
        }
    }

    private fun roleOf(s: Scene): Role = when (s.presentation) {
        Presentation.EXPANDED -> Role.PANEL
        Presentation.MINIMAL -> Role.CIRCLE
        Presentation.TRANSIENT ->
            if (GeometryEngine.panelPt(s.primary!!.content, transient = true) != null) Role.PANEL else Role.CAPSULE
        else -> Role.CAPSULE
    }

    private fun sync(layers: ArrayList<Layer>, a: IslandActivity?, role: Role) {
        val key = a?.let { "${it.id}|$role" }
        var found = false
        for (l in layers) {
            if (l.key == key) {
                found = true
                l.activity = a
                l.alpha.animateTo(1f, 0.34f)
            } else {
                // Old content leaves faster than new content arrives, so they do not overlap visibly.
                l.alpha.animateTo(0f, 0.2f)
            }
        }
        if (!found && a != null) layers += Layer(key!!, role, a).apply { alpha.animateTo(1f) }
        for (l in layers) {
            val c = l.activity.content
            val fill = painter.fillOf(c)
            if (fill != l.fill.target) l.fill.animateTo(fill)
            l.energy.animateTo(if (c is Content.Media && c.playing || c is Content.Torch && c.on) 1f else 0f)
            // The light takes a few milliseconds to compute: have it ready before the panel opens.
            if (c is Content.Torch) TorchLight.warmUp()
        }
    }

    private fun retarget(snap: Boolean) {
        val m = metrics ?: return
        val t = GeometryEngine.target(scene, m, idle)
        for (l in main) if (l.alpha.target > 0f) {
            l.width = t.width
            l.height = t.height
        }
        motion.apply(t)
        if (snap) motion.snap(t)
        onTarget?.invoke(t, scene)
        start()
        scheduleTick()
    }

    fun press(down: Boolean) {
        motion.press.animateTo(if (down) 1f else 0f)
        start()
    }

    private fun start() {
        if (running || !isAttachedToWindow) return
        running = true
        lastFrame = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        // First frame after rest has no predecessor: one refresh period is the right step for it.
        val period = 1f / (display?.refreshRate ?: 60f)
        val dt = if (lastFrame == 0L) period else (frameTimeNanos - lastFrame) / 1e9f
        if (lastFrame != 0L) stats.add(dt * 1000f)
        lastFrame = frameTimeNanos
        var moving = motion.step(dt)
        moving = stepLayers(main, dt * motion.speed) or moving
        moving = stepLayers(side, dt * motion.speed) or moving
        invalidate()
        running = moving
        if (moving) {
            Choreographer.getInstance().postFrameCallback(this)
        } else if (Build.VERSION.SDK_INT >= 35) {
            requestedFrameRate = REQUESTED_FRAME_RATE_CATEGORY_LOW
        }
    }

    private fun stepLayers(layers: ArrayList<Layer>, dt: Float): Boolean {
        var moving = false
        var i = 0
        while (i < layers.size) {
            val l = layers[i]
            moving = l.alpha.step(dt) or l.fill.step(dt) or l.energy.step(dt) or l.adjust.step(dt) or moving
            if (l.alpha.target == 0f && l.alpha.settled) layers.removeAt(i) else i++
        }
        return moving
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        start()
        scheduleTick()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        Choreographer.getInstance().removeFrameCallback(this)
        removeCallbacks(tick)
        running = false
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) scheduleTick() else removeCallbacks(tick)
    }

    /** Wakes up only as often as something on screen changes; never while idle or hidden. */
    private fun scheduleTick() {
        removeCallbacks(tick)
        if (!isAttachedToWindow || !isShown || scene.presentation == Presentation.HIDDEN) return
        val now = SystemClock.elapsedRealtime()
        var delay = Long.MAX_VALUE
        scene.primary?.let { delay = minOf(delay, painter.nextChange(it.content, now, reducedMotion)) }
        scene.secondary?.let { delay = minOf(delay, painter.nextChange(it.content, now, reducedMotion)) }
        if (delay != Long.MAX_VALUE) postDelayed(tick, delay)
    }

    override fun onDraw(canvas: Canvas) {
        val m = metrics ?: return
        val presence = motion.presence.value
        if (presence <= 0.01f) return
        val now = SystemClock.elapsedRealtime()
        val w = motion.width.value
        val h = motion.height.value
        val cx = GeometryEngine.centerX(m, w)
        val left = cx - w / 2f
        val right = cx + w / 2f
        val top = m.top
        val bottom = top + h

        canvas.save()
        val scale = (0.5f + 0.5f * presence) * (1f + 0.025f * motion.press.value)
        canvas.scale(scale, scale, cx, top + m.baseHeight / 2f)
        val fade = presence.coerceIn(0f, 1f)
        black.alpha = (255 * fade).toInt()

        drawSide(canvas, m, right, h, fade, now)

        buildShape(left, top, right, bottom, motion.radius.value)
        canvas.drawPath(shape, black)
        canvas.clipPath(shape)
        for (i in main.indices) {
            val l = main[i]
            val a = l.alpha.value.coerceIn(0f, 1f) * fade
            if (a <= 0.01f) continue
            when (l.role) {
                Role.PANEL -> {
                    val s = if (l.width > 0f) w / l.width else 1f
                    canvas.save()
                    canvas.translate(left, top)
                    canvas.scale(s, s)
                    painter.panel(canvas, l, l.width, max(l.height, 1f), m.pt, a, now, dragFraction, l.alpha.target > 0f)
                    canvas.restore()
                }
                Role.CAPSULE -> painter.capsule(canvas, l, left, right, top, m.baseHeight, m.capsuleUnit, a, now)
                Role.CIRCLE -> painter.circle(canvas, l, cx, top + m.baseHeight / 2f, m.baseHeight, m.capsuleUnit, a, now)
            }
        }
        canvas.restore()
    }

    private fun drawSide(canvas: Canvas, m: IslandMetrics, right: Float, h: Float, fade: Float, now: Long) {
        val split = motion.split.value
        if (split <= 0.01f) return
        val r1 = h.coerceAtMost(m.baseHeight) / 2f
        val r2 = m.baseHeight / 2f * (0.72f + 0.28f * split)
        val cy = m.top + m.baseHeight / 2f
        val inside = right - r2
        val outside = right + m.gap + r2
        val x2 = inside + (outside - inside) * split
        shape.rewind()
        shape.addCircle(x2, cy, r2, Path.Direction.CW)
        canvas.drawPath(shape, black)
        if (GeometryEngine.bridge(right - r1, r1, x2, r2, cy, r1 + r2 + m.gap * 0.92f, bridge)) {
            val b = bridge
            shape.rewind()
            shape.moveTo(b[0], b[1])
            shape.cubicTo(b[2], b[3], b[4], b[5], b[6], b[7])
            shape.lineTo(b[8], b[9])
            shape.cubicTo(b[10], b[11], b[12], b[13], b[14], b[15])
            shape.close()
            canvas.drawPath(shape, black)
        }
        for (i in side.indices) {
            val l = side[i]
            val a = l.alpha.value.coerceIn(0f, 1f) * fade * ((split - 0.35f) / 0.65f).coerceIn(0f, 1f)
            if (a > 0.01f) painter.circle(canvas, l, x2, cy, r2 * 2f, m.capsuleUnit, a, now)
        }
    }

    /** Rounded rectangle whose corners ease into the edges (a "continuous" corner) where there is room. */
    private fun buildShape(l: Float, t: Float, r: Float, b: Float, radius: Float) {
        val p = shape
        p.rewind()
        val rad = radius.coerceIn(0f, minOf(r - l, b - t) / 2f)
        val xi = GeometryEngine.smoothing(r - l, b - t, rad)
        if (xi < 0.02f) {
            p.addRoundRect(l, t, r, b, rad, rad, Path.Direction.CW)
            return
        }
        val theta = 90f * (1 - xi)
        val arc = (Math.sin(Math.toRadians(theta / 2.0)) * rad * Math.sqrt(2.0)).toFloat()
        val alpha = Math.toRadians((90.0 - theta) / 2.0)
        val p34 = rad * Math.tan(alpha / 2).toFloat()
        val beta = Math.toRadians(45.0 * xi)
        val c = p34 * Math.cos(beta).toFloat()
        val d = c * Math.tan(beta).toFloat()
        val len = (1 + xi) * rad
        val bb = (len - arc - c - d) / 3f
        val a = 2 * bb
        val off = (90f - theta) / 2f
        p.moveTo(l + len, t)
        p.lineTo(r - len, t)
        p.rCubicTo(a, 0f, a + bb, 0f, a + bb + c, d)
        p.arcTo(r - 2 * rad, t, r, t + 2 * rad, -90f + off, theta, false)
        p.cubicTo(r, t + len - a - bb, r, t + len - a, r, t + len)
        p.lineTo(r, b - len)
        p.rCubicTo(0f, a, 0f, a + bb, -d, a + bb + c)
        p.arcTo(r - 2 * rad, b - 2 * rad, r, b, off, theta, false)
        p.cubicTo(r - len + a + bb, b, r - len + a, b, r - len, b)
        p.lineTo(l + len, b)
        p.rCubicTo(-a, 0f, -a - bb, 0f, -a - bb - c, -d)
        p.arcTo(l, b - 2 * rad, l + 2 * rad, b, 90f + off, theta, false)
        p.cubicTo(l, b - len + a + bb, l, b - len + a, l, b - len)
        p.lineTo(l, t + len)
        p.rCubicTo(0f, -a, 0f, -a - bb, d, -a - bb - c)
        p.arcTo(l, t, l + 2 * rad, t + 2 * rad, 180f + off, theta, false)
        p.cubicTo(l + len - a - bb, t, l + len - a, t, l + len, t)
        p.close()
    }

    /** The control under a point in view coordinates, or null. Only the open panel has controls. */
    fun hitAt(x: Float, y: Float): ContentPainter.Hit? = find(x, y, painter::hitAt)

    /** The slider under a point, even where a button lies on top of it. */
    fun sliderAt(x: Float, y: Float): ContentPainter.Hit? = find(x, y, painter::sliderAt)

    private inline fun find(x: Float, y: Float, search: (Float, Float) -> ContentPainter.Hit?): ContentPainter.Hit? {
        val m = metrics ?: return null
        val l = main.lastOrNull { it.role == Role.PANEL && it.alpha.target > 0f } ?: return null
        if (l.width <= 0f) return null
        val w = motion.width.value
        val s = w / l.width
        return search((x - (GeometryEngine.centerX(m, w) - w / 2f)) / s, (y - m.top) / s)
    }

    /** Horizontal position inside a slider, 0..1. */
    fun fractionIn(hit: RectF, x: Float): Float {
        val m = metrics ?: return 0f
        val l = main.lastOrNull { it.role == Role.PANEL && it.alpha.target > 0f } ?: return 0f
        val w = motion.width.value
        val local = (x - (GeometryEngine.centerX(m, w) - w / 2f)) / (w / l.width)
        return ((local - hit.left) / hit.width()).coerceIn(0f, 1f)
    }

    /** Whether the point is on the small detached circle. */
    fun isSecondary(x: Float): Boolean {
        val m = metrics ?: return false
        if (scene.secondary == null) return false
        val w = motion.width.value
        return x > GeometryEngine.centerX(m, w) + w / 2f + m.gap / 2f
    }

    companion object {
        val notificationActions = Array(10) { IslandAction.Notification(it) }
    }
}

/** Runs [TorchArt.prepare] once, off the main thread. */
private object TorchLight {
    private var started = false
    fun warmUp() {
        if (started) return
        started = true
        Thread(TorchArt::prepare, "torch-light").start()
    }
}
