package app.galaxyisland

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * The torch panel in the style of iOS 18. All coordinates are points inside a 244 x 341 panel,
 * measured from Apple's published screenshots.
 *
 * The light is computed per pixel once and kept as two small bitmaps. Being blurry by nature it needs
 * only one pixel per point, and a frame then costs two textured quads instead of a live blur.
 */
object TorchArt {
    const val W = 244
    const val H = 341
    private const val CX = 122f
    private const val APEX = 229f

    /** Brightness bar, top and bottom. */
    private const val BAR_TOP = 136f
    private const val BAR_BOTTOM = 209f

    val beam: Bitmap by lazy { render(::beamPixel) }
    private val glow: Bitmap by lazy { render(::glowPixel) }

    /** Computes the light ahead of time on the calling (background) thread. */
    fun prepare() {
        beam
        glow
    }

    private fun render(pixel: (Float, Float, FloatArray) -> Unit): Bitmap {
        val out = IntArray(W * H)
        val c = FloatArray(4) // r, g, b (straight), alpha
        var seed = 1
        for (y in 0 until H) for (x in 0 until W) {
            pixel(x + 0.5f, y + 0.5f, c)
            // Half a step of noise hides the banding dark gradients show on AMOLED.
            seed = seed * 1103515245 + 12345
            val noise = (seed ushr 16 and 255) / 255f - 0.5f
            val a = (c[3].coerceIn(0f, 1f) * 255f + noise).toInt().coerceIn(0, 255)
            out[y * W + x] = (a shl 24) or (channel(c[0]) shl 16) or (channel(c[1]) shl 8) or channel(c[2])
        }
        return Bitmap.createBitmap(out, W, H, Bitmap.Config.ARGB_8888)
    }

    private fun channel(v: Float) = (v.coerceIn(0f, 1f) * 255f).toInt()
    private fun smooth(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }
    private fun bell(x: Float, mid: Float, width: Float): Float { val t = (x - mid) / width; return exp(-t * t) }

    private fun beamPixel(x: Float, y: Float, c: FloatArray) {
        val dx = x - CX
        val dy = APEX - y
        val d = hypot(dx, dy)
        val angle = Math.toDegrees(atan2(abs(dx), dy).toDouble()).toFloat()
        // The apex is rounded, so the cone is wider than its asymptote close to the lens.
        val edge = 44f + 52f * exp(-d / 13f)
        val cone = 1f - smooth(edge - 24f, edge + 9f, angle)
        val falloff = exp(-(d / 64f).pow(1.6f))
        val hot = bell(d, 13f, 11f) * bell(angle, 0f, 48f)
        val body = cone * falloff * 0.82f + hot * 0.34f

        // Lens dispersion along the rim: blue inside, then green, then orange outside.
        val rim = bell(d, 68f, 32f) * smooth(18f, 52f, d)
        val blue = bell(angle, 39f, 8f) * rim * 0.19f
        val green = bell(angle, 45f, 5f) * rim * 0.10f
        val red = bell(angle, 51f, 6f) * rim * 0.15f

        val r = body * 0.90f + blue * 0.25f + green * 0.35f + red * 1.0f
        val g = body * 0.90f + blue * 0.55f + green * 0.95f + red * 0.55f
        val b = body * 1.00f + blue * 1.00f + green * 0.55f + red * 0.30f
        light(r, g, b, c)
    }

    private fun glowPixel(x: Float, y: Float, c: FloatArray) {
        val room = exp(-((x - CX) / 88f).pow(2) - ((y - 236f) / 92f).pow(2)) * 0.27f
        // Halo around the body of the torch.
        val ny = y.coerceIn(246f, 298f)
        val halo = exp(-(hypot(x - CX, y - ny) / 19f).pow(2)) * 0.38f
        light(room * 0.88f + halo * 0.80f, room * 0.88f + halo * 0.78f, room + halo, c)
    }

    /** Light added to black: the strongest channel becomes coverage, the others keep their ratio. */
    private fun light(r: Float, g: Float, b: Float, c: FloatArray) {
        val m = max(r, max(g, b))
        if (m <= 0.0005f) { c.fill(0f); return }
        c[0] = r / m; c[1] = g / m; c[2] = b / m; c[3] = min(1f, m)
    }

    /** Draws the panel. One instance per view, because paints hold state. */
    class Painter {
        private val image = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        private val body = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 240f, 0f, 302f, intArrayOf(0xFFDAD8FF.toInt(), 0xFFF7F4FF.toInt(), 0xFFC9C8FB.toInt()), floatArrayOf(0f, 0.42f, 1f), Shader.TileMode.CLAMP,
            )
        }
        private val whole = RectF(0f, 0f, W.toFloat(), H.toFloat())
        private val cap = Path().apply {
            addRoundRect(CX - 14.3f, 240f, CX + 14.3f, 246.4f, floatArrayOf(5f, 5f, 5f, 5f, 0f, 0f, 0f, 0f), Path.Direction.CW)
        }
        private val handle = Path().apply {
            moveTo(CX - 14.3f, 249.6f)
            lineTo(CX + 14.3f, 249.6f)
            lineTo(CX + 14.3f, 252.5f)
            cubicTo(CX + 14.3f, 259f, CX + 8.5f, 260f, CX + 8.5f, 268f)
            lineTo(CX + 8.5f, 297.5f)
            quadTo(CX + 8.5f, 302f, CX + 4f, 302f)
            lineTo(CX - 4f, 302f)
            quadTo(CX - 8.5f, 302f, CX - 8.5f, 297.5f)
            lineTo(CX - 8.5f, 268f)
            cubicTo(CX - 8.5f, 260f, CX - 14.3f, 259f, CX - 14.3f, 252.5f)
            close()
        }

        /**
         * [light] 0..1 fades the beam in and out, [level] is the brightness, [adjust] 0..1 swaps the
         * resting hints for the brightness bar. The canvas is already scaled to points.
         */
        fun draw(c: Canvas, light: Float, level: Float, adjust: Float, adjustable: Boolean, a: Float) {
            if (light > 0.005f) {
                image.alpha = (255 * a * light * (0.55f + 0.45f * level)).toInt()
                c.drawBitmap(glow, null, whole, image)
                image.alpha = (255 * a * light * (0.24f + 0.76f * level)).toInt()
                c.drawBitmap(beam, null, whole, image)
            }

            val rest = a * (1f - adjust) * (0.35f + 0.65f * light)
            if (rest > 0.01f) {
                stroke.strokeWidth = 1.5f
                stroke.color = tint(rest * 0.85f)
                c.drawArc(CX - 70f, 152f, CX + 70f, 292f, -133f, 86f, false, stroke)
                if (adjustable) {
                    fill.color = tint(rest * 0.62f)
                    for (i in 0 until DOTS) {
                        val t = Math.toRadians(-38.0 + 76.0 * i / (DOTS - 1)).toFloat()
                        c.drawCircle(CX + 108f * sin(t), 223f - 108f * cos(t), 0.85f, fill)
                    }
                    stroke.strokeWidth = 0.95f
                    stroke.color = tint(rest * 0.75f)
                    c.drawCircle(182f, 184f, 4f, stroke)
                    for (i in 0 until 8) {
                        val t = (i * Math.PI / 4).toFloat()
                        c.drawCircle(182f + 8f * sin(t), 184f - 8f * cos(t), 0.75f, fill)
                    }
                }
            }
            val bar = a * adjust
            if (bar > 0.01f) {
                // The beam's fixed width, marked the way iOS marks it.
                stroke.strokeWidth = 3.6f
                stroke.color = tint(bar * (0.35f + 0.5f * level))
                c.drawLine(47f, 101.5f, 197f, 101.5f, stroke)
                stroke.strokeWidth = 3.4f
                stroke.color = tint(bar * 0.45f)
                c.drawLine(46.7f, 110f, 46.7f, 113.5f, stroke)
                c.drawLine(197.3f, 110f, 197.3f, 113.5f, stroke)

                stroke.strokeWidth = 5.4f
                stroke.color = (((255 * bar * 0.18f).toInt()) shl 24) or 0xFFFFFF
                c.drawLine(BAR_X, BAR_TOP + 2.7f, BAR_X, BAR_BOTTOM - 2.7f, stroke)
                stroke.color = (((255 * bar).toInt()) shl 24) or 0xFFFFFF
                val y = BAR_BOTTOM - 2.7f - (BAR_BOTTOM - BAR_TOP - 5.4f) * level.coerceIn(0f, 1f)
                c.drawLine(BAR_X, BAR_BOTTOM - 2.7f, BAR_X, y - 0.01f, stroke)
            }

            val lit = a * (0.36f + 0.64f * light)
            body.alpha = (255 * lit).toInt()
            c.drawPath(cap, body)
            c.drawPath(handle, body)
            fill.color = tint(lit * 0.42f)
            c.drawRect(CX - 14.3f, 246.4f, CX + 14.3f, 249.6f, fill)
        }

        private fun tint(a: Float) = ((255 * a.coerceIn(0f, 1f)).toInt() shl 24) or 0xD2D0EE

        private companion object {
            const val DOTS = 20
            const val BAR_X = 201.5f
        }
    }
}
