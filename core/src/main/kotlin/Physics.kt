package app.galaxyisland.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A damped spring solved in closed form. The result depends only on elapsed time, so 60 Hz and 144 Hz
 * displays follow the same curve and a dropped frame cannot make it unstable. Retargeting keeps both
 * position and velocity, which is what makes every animation interruptible and reversible.
 *
 * [response] is the undamped period in seconds and [damping] the damping ratio (1 = no overshoot).
 */
class Spring(
    var value: Float,
    private var response: Float = 0.42f,
    private var damping: Float = 0.8f,
    private val epsilon: Float = 0.3f,
) {
    var target: Float = value
        private set
    var velocity: Float = 0f
        private set

    val settled: Boolean get() = value == target && velocity == 0f

    fun animateTo(target: Float, response: Float = this.response, damping: Float = this.damping) {
        this.target = target
        this.response = response
        this.damping = damping
    }

    fun snapTo(v: Float) {
        value = v
        target = v
        velocity = 0f
    }

    /** Advances by [dt] seconds. Returns true while still moving. Allocation-free. */
    fun step(dt: Float): Boolean {
        if (settled) return false
        if (dt <= 0f) return true
        val w = 2.0 * PI / response
        val z = damping.toDouble()
        val x0 = (value - target).toDouble()
        val v0 = velocity.toDouble()
        val t = dt.toDouble()
        val x: Double
        val v: Double
        if (z < 0.9999) {
            val wd = w * sqrt(1 - z * z)
            val e = exp(-z * w * t)
            val b = (v0 + z * w * x0) / wd
            val c = cos(wd * t)
            val s = sin(wd * t)
            x = e * (x0 * c + b * s)
            v = e * ((b * wd - z * w * x0) * c - (x0 * wd + z * w * b) * s)
        } else {
            val e = exp(-w * t)
            val b = v0 + w * x0
            x = (x0 + b * t) * e
            v = (b - w * (x0 + b * t)) * e
        }
        value = (target + x).toFloat()
        velocity = v.toFloat()
        if (abs(x) < epsilon && abs(v) < epsilon * 12) {
            value = target
            velocity = 0f
            return false
        }
        return true
    }
}

/** Every animated dimension of the island. Each has one spring, so two animations cannot fight over it. */
class IslandMotion(speed: Float = 1f) {
    var speed: Float = speed
        set(v) { field = v.coerceIn(0.5f, 2f) }

    val width = Spring(0f)
    val height = Spring(0f)
    val radius = Spring(0f)

    /** 0 = second island fully inside the first, 1 = fully detached. */
    val split = Spring(0f, epsilon = 0.002f)

    /** 0 = invisible, 1 = visible. Scales the whole island. */
    val presence = Spring(0f, epsilon = 0.002f)

    /** Extra size while a finger is down. */
    val press = Spring(0f, 0.28f, 0.7f, epsilon = 0.002f)

    private var placed = false

    fun apply(t: IslandTarget) {
        if (!placed) {
            // First placement only: appear in the right place instead of growing from nothing.
            width.snapTo(t.width); height.snapTo(t.height); radius.snapTo(t.radius)
            placed = true
        }
        val growing = t.height > height.value + 1f || t.width > width.value + 1f
        val response = if (growing) 0.44f else 0.40f
        val damping = if (growing) 0.76f else 0.84f
        width.animateTo(t.width, response, damping)
        height.animateTo(t.height, response, if (growing) 0.8f else 0.88f)
        radius.animateTo(t.radius, response, 1f)
        split.animateTo(if (t.secondary) 1f else 0f, 0.46f, if (t.secondary) 0.74f else 0.95f)
        presence.animateTo(if (t.visible) 1f else 0f, 0.36f, if (t.visible) 0.8f else 1f)
    }

    /** Jumps to new geometry, for a rotation or fold where the old coordinates mean nothing. */
    fun snap(t: IslandTarget) {
        width.snapTo(t.width); height.snapTo(t.height); radius.snapTo(t.radius)
        split.snapTo(if (t.secondary) 1f else 0f)
        placed = true
    }

    fun step(dtSeconds: Float): Boolean {
        val dt = dtSeconds * speed
        // `or`, not `||`: every spring has to advance on every frame.
        return width.step(dt) or height.step(dt) or radius.step(dt) or
            split.step(dt) or presence.step(dt) or press.step(dt)
    }
}
