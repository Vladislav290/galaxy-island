package app.galaxyisland

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import app.galaxyisland.core.ChargeEvent
import app.galaxyisland.core.ChargeSpeed
import app.galaxyisland.core.Content
import app.galaxyisland.core.DeviceType
import app.galaxyisland.core.IslandAction
import app.galaxyisland.core.SystemEvent
import app.galaxyisland.core.TimeText
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Lays out and paints what is inside the island. Paints, rectangles and ellipsised strings are
 * cached, so a running animation allocates nothing; strings are rebuilt when their text changes.
 */
class ContentPainter(private val context: Context) {
    class TextSlot {
        private var source: String? = null
        private var maxWidth = -1f
        private var wanted = -1f
        private var medium = false
        var text: String = ""; private set
        var size = 0f; private set

        fun fit(s: String, size: Float, max: Float, minScale: Float, bold: Boolean, p: TextPaint) {
            if (s == source && max == maxWidth && size == wanted && bold == medium) return
            source = s; maxWidth = max; wanted = size; medium = bold
            p.textSize = size
            val w = p.measureText(s)
            // Shrink a little before cutting words off.
            this.size = if (w > max) max(size * minScale, size * max / w) else size
            p.textSize = this.size
            text = if (p.measureText(s) > max) TextUtils.ellipsize(s, p, max, TextUtils.TruncateAt.END).toString() else s
        }

        /** Caches a formatted clock value, rebuilt once per displayed second. */
        private var second = Long.MIN_VALUE
        private var clock = ""
        fun clock(ms: Long, roundUp: Boolean): String {
            val s = (if (roundUp) ms + 999 else ms) / 1000
            if (s != second) { second = s; clock = TimeText.format(ms, roundUp) }
            return clock
        }

        private var number = Int.MIN_VALUE
        private var percent = ""
        fun percent(v: Int): String {
            if (v != number) { number = v; percent = "$v%" }
            return percent
        }
    }

    class ArtSlot {
        private var source: Bitmap? = null
        private var shader: BitmapShader? = null
        private val matrix = Matrix()
        fun shader(b: Bitmap, left: Float, top: Float, size: Float): Shader {
            val s = shader.takeIf { source === b }
                ?: BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).also { shader = it; source = b }
            val k = size / min(b.width, b.height)
            matrix.setScale(k, k)
            matrix.postTranslate(left + (size - b.width * k) / 2f, top + (size - b.height * k) / 2f)
            s.setLocalMatrix(matrix)
            return s
        }
    }

    class Hit {
        val rect = RectF()
        var action: IslandAction = IslandAction.Open
        var slider = false
    }

    var coloredWave = true

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val image = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val regular = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL); fontFeatureSettings = "tnum"
    }
    private val medium = TextPaint(regular).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val rect = RectF()
    private val path = Path()
    private val torchArt = TorchArt.Painter()

    private val hits = Array(10) { Hit() }
    private var hitCount = 0

    fun hitAt(x: Float, y: Float): Hit? {
        for (i in 0 until hitCount) if (hits[i].rect.contains(x, y)) return hits[i]
        return null
    }

    fun sliderAt(x: Float, y: Float): Hit? {
        for (i in 0 until hitCount) if (hits[i].slider && hits[i].rect.contains(x, y)) return hits[i]
        return null
    }

    private fun hit(l: Float, t: Float, r: Float, b: Float, action: IslandAction, slider: Boolean = false) {
        if (!collecting || hitCount == hits.size) return
        val h = hits[hitCount++]
        h.rect.set(l, t, r, b); h.action = action; h.slider = slider
    }
    private var collecting = false

    /** Value behind the animated ring, bar or battery. */
    fun fillOf(c: Content): Float = when (c) {
        is Content.Charging -> c.percent / 100f
        is Content.Bluetooth -> (c.battery ?: 0) / 100f
        is Content.Live -> c.progress ?: 0f
        is Content.Torch -> c.level.toFloat() / c.maxLevel
        else -> 0f
    }

    /** Milliseconds until this content looks different without any event; MAX_VALUE if never. */
    fun nextChange(c: Content, now: Long, reduced: Boolean): Long = when (c) {
        is Content.Media -> if (c.playing) { if (reduced) 125L else 33L } else Long.MAX_VALUE
        is Content.Clock -> when {
            c.finished -> 33L
            !c.running -> Long.MAX_VALUE
            c.stopwatch -> 1000 - c.millis(now) % 1000
            else -> (c.millis(now) - 1) % 1000 + 1
        }.coerceAtLeast(8)
        is Content.Call -> c.startedAt?.let { 1000 - (now - it).mod(1000L) } ?: Long.MAX_VALUE
        is Content.Live -> when {
            c.indeterminate -> if (reduced) 125L else 33L
            c.chronoBase != null -> 1000 - (now - c.chronoBase!!).mod(1000L)
            else -> Long.MAX_VALUE
        }
        else -> Long.MAX_VALUE
    }

    // region primitives

    private fun alpha(color: Int, a: Float) = (color and 0xFFFFFF) or (((color ushr 24) * a).toInt().coerceIn(0, 255) shl 24)

    private fun text(
        canvas: Canvas, slot: TextSlot, s: String, x: Float, cy: Float, size: Float, color: Int, a: Float,
        max: Float, bold: Boolean = true, align: Paint.Align = Paint.Align.LEFT, minScale: Float = 0.74f,
    ) {
        if (s.isEmpty() || max <= 0f) return
        val p = if (bold) medium else regular
        slot.fit(s, size, max, minScale, bold, p)
        p.textSize = slot.size
        p.textAlign = align
        p.color = alpha(color, a)
        canvas.drawText(slot.text, x, cy + slot.size * 0.355f, p)
    }

    private fun glyph(c: Canvas, g: Glyph, cx: Float, cy: Float, size: Float, color: Int, a: Float, rotation: Float = 0f) {
        fill.color = alpha(color, a)
        g.draw(c, cx, cy, size, fill, rotation)
    }

    private fun art(c: Canvas, slot: ArtSlot, b: Any?, l: Float, t: Float, size: Float, radius: Float, a: Float, fallback: Glyph) {
        val bmp = b as? Bitmap
        if (bmp == null || bmp.isRecycled) {
            fill.color = alpha(0xFF2C2C2E.toInt(), a)
            c.drawRoundRect(l, t, l + size, t + size, radius, radius, fill)
            glyph(c, fallback, l + size / 2, t + size / 2, size * 0.6f, 0xFF98989F.toInt(), a)
            return
        }
        image.shader = slot.shader(bmp, l, t, size)
        image.alpha = (255 * a).toInt()
        c.drawRoundRect(l, t, l + size, t + size, radius, radius, image)
    }

    private fun button(
        c: Canvas, g: Glyph, cx: Float, cy: Float, r: Float, bg: Int, fg: Int, a: Float, action: IslandAction, rotation: Float = 0f,
    ) {
        fill.color = alpha(bg, a)
        c.drawCircle(cx, cy, r, fill)
        glyph(c, g, cx, cy, r * 1.05f, fg, a, rotation)
        hit(cx - r, cy - r, cx + r, cy + r, action)
    }

    private fun ring(c: Canvas, cx: Float, cy: Float, r: Float, w: Float, v: Float, color: Int, a: Float, start: Float = -90f) {
        stroke.strokeWidth = w
        stroke.color = alpha(color, a * 0.28f)
        c.drawCircle(cx, cy, r, stroke)
        if (v <= 0.005f) return
        stroke.color = alpha(color, a)
        c.drawArc(cx - r, cy - r, cx + r, cy + r, start, 360f * v.coerceIn(0f, 1f), false, stroke)
    }

    private fun battery(c: Canvas, right: Float, cy: Float, u: Float, v: Float, color: Int, a: Float) {
        val w = 25f * u
        val h = 12.5f * u
        val l = right - w - 2.5f * u
        fill.color = alpha(color, a * 0.36f)
        c.drawRoundRect(l, cy - h / 2, l + w, cy + h / 2, 4f * u, 4f * u, fill)
        c.drawRoundRect(l + w + 1f * u, cy - 2.2f * u, right, cy + 2.2f * u, 1f * u, 1f * u, fill)
        path.rewind()
        path.addRoundRect(l, cy - h / 2, l + w, cy + h / 2, 4f * u, 4f * u, Path.Direction.CW)
        c.save()
        c.clipPath(path)
        fill.color = alpha(color, a)
        c.drawRect(l, cy - h / 2, l + w * v.coerceIn(0f, 1f), cy + h / 2, fill)
        c.restore()
    }

    /**
     * Decorative sound wave. It shows that music is playing, not its spectrum: reading real audio
     * would need the microphone permission.
     */
    private fun wave(c: Canvas, cx: Float, cy: Float, u: Float, energy: Float, color: Int, a: Float, now: Long) {
        fill.color = alpha(color, a)
        val t = now % 600_000 / 1000f
        val bar = 2.4f * u
        val step = 4f * u
        for (i in 0 until 5) {
            val n = 0.5f + 0.28f * sin(t * (6.1f + i * 1.3f) + i * 1.9f) + 0.22f * sin(t * (9.7f - i * 0.9f) + i * 3.1f)
            val shape = 1f - 0.16f * kotlin.math.abs(i - 2)
            val h = bar + (17f * u * shape - bar) * n.coerceIn(0.08f, 1f) * energy
            val x = cx + (i - 2) * step
            c.drawRoundRect(x - bar / 2, cy - h / 2, x + bar / 2, cy + h / 2, bar / 2, bar / 2, fill)
        }
    }

    private fun accent(c: Content.Media) = if (coloredWave) c.accent else WHITE

    // endregion
    // region capsule

    fun capsule(canvas: Canvas, l: IslandView.Layer, left: Float, right: Float, top: Float, h: Float, u: Float, a: Float, now: Long) {
        val cy = top + h / 2
        // Content starts on the axis of the rounded end, so margins stay concentric with the outline.
        val lead = left + h / 2
        val trail = right - h / 2
        val edge = right - 13f * u
        val t = l.texts
        when (val c = l.activity.content) {
            is Content.Media -> {
                val s = 24f * u
                art(canvas, l.art, c.art, lead - s / 2 + 1f * u, cy - s / 2, s, 6f * u, a, Glyph.NOTE)
                wave(canvas, trail - 3f * u, cy, u, l.energy.value, accent(c), a, now)
            }
            is Content.Clock -> {
                val g = if (c.finished) Glyph.BELL else Glyph.TIMER
                glyph(canvas, g, lead + 1f * u, cy, 20f * u, ORANGE, a, if (c.finished) 14f * sin(now % 100_000 / 45f) else 0f)
                val s = c.rawText ?: t[0].clock(c.millis(now), !c.stopwatch)
                text(canvas, t[1], s, edge, cy, 15f * u, ORANGE, a, 52f * u, align = Paint.Align.RIGHT)
            }
            is Content.Torch -> {
                glyph(canvas, Glyph.TORCH, lead, cy, 20f * u, WHITE, a)
                if (c.maxLevel > 1) ring(canvas, trail, cy, 8f * u, 3f * u, l.fill.value, WHITE, a)
                else { fill.color = alpha(WHITE, a); canvas.drawCircle(trail, cy, 4f * u, fill) }
            }
            is Content.Charging -> {
                val color = chargeColor(c)
                text(canvas, t[0], chargeText(c), left + 14f * u, cy, 15f * u, WHITE, a, 82f * u)
                battery(canvas, edge, cy, u, l.fill.value, color, a)
                text(canvas, t[1], t[2].percent(c.percent), edge - 32f * u, cy, 15f * u, color, a, 44f * u, align = Paint.Align.RIGHT)
            }
            is Content.System -> {
                glyph(canvas, systemGlyph(c.event), lead + 1f * u, cy, 20f * u, systemColor(c.event), a)
                text(canvas, t[0], c.detail.ifEmpty { systemText(c.event) }, edge, cy, 15f * u, WHITE, a, 82f * u, align = Paint.Align.RIGHT)
            }
            is Content.Call -> {
                glyph(canvas, Glyph.PHONE, lead + 1f * u, cy, 20f * u, GREEN, a)
                if (c.startedAt != null) {
                    text(canvas, t[0], t[1].clock(now - c.startedAt!!, false), edge, cy, 15f * u, GREEN, a, 50f * u, align = Paint.Align.RIGHT)
                } else wave(canvas, trail - 3f * u, cy, u, 0f, GREEN, a, now)
            }
            is Content.Navigation -> {
                navIcon(canvas, l, c, lead + 1f * u, cy, 24f * u, a)
                text(canvas, t[0], c.distance.ifEmpty { c.eta }, edge, cy, 15f * u, WHITE, a, 62f * u, align = Paint.Align.RIGHT)
            }
            is Content.Live -> {
                art(canvas, l.art, c.icon, lead - 11f * u, cy - 11f * u, 22f * u, 6f * u, a, Glyph.BELL)
                when {
                    c.progress != null || c.indeterminate -> liveRing(canvas, l, c, trail, cy, u, a, now)
                    c.shortText.isNotEmpty() -> text(canvas, t[0], c.shortText, edge, cy, 15f * u, WHITE, a, 58f * u, align = Paint.Align.RIGHT)
                    c.chronoBase != null -> text(canvas, t[0], t[1].clock(chrono(c, now), c.countDown), edge, cy, 15f * u, WHITE, a, 58f * u, align = Paint.Align.RIGHT)
                }
            }
            is Content.Bluetooth, is Content.Message -> Unit // always shown as panels
        }
    }

    fun circle(canvas: Canvas, l: IslandView.Layer, cx: Float, cy: Float, d: Float, u: Float, a: Float, now: Long) {
        when (val c = l.activity.content) {
            is Content.Media -> {
                val s = d - 11f * u
                art(canvas, l.art, c.art, cx - s / 2, cy - s / 2, s, s / 2, a, Glyph.NOTE)
            }
            is Content.Clock -> {
                val v = if (c.stopwatch || c.totalMs <= 0) 1f else c.millis(now).toFloat() / c.totalMs
                ring(canvas, cx, cy, d / 2 - 7f * u, 2.6f * u, v, ORANGE, a)
                glyph(canvas, if (c.finished) Glyph.BELL else Glyph.TIMER, cx, cy, 12f * u, ORANGE, a)
            }
            is Content.Torch -> glyph(canvas, Glyph.TORCH, cx, cy, 19f * u, WHITE, a)
            is Content.Call -> glyph(canvas, Glyph.PHONE, cx, cy, 19f * u, GREEN, a)
            is Content.Navigation -> navIcon(canvas, l, c, cx, cy, 22f * u, a)
            is Content.Live ->
                if (c.progress != null || c.indeterminate) liveRing(canvas, l, c, cx, cy, u * 1.15f, a, now)
                else art(canvas, l.art, c.icon, cx - 11f * u, cy - 11f * u, 22f * u, 11f * u, a, Glyph.BELL)
            is Content.Charging -> glyph(canvas, Glyph.BOLT, cx, cy, 20f * u, GREEN, a)
            is Content.Bluetooth -> glyph(canvas, deviceGlyph(c.type), cx, cy, 19f * u, WHITE, a)
            is Content.System -> glyph(canvas, systemGlyph(c.event), cx, cy, 19f * u, WHITE, a)
            is Content.Message -> art(canvas, l.art, c.icon, cx - 11f * u, cy - 11f * u, 22f * u, 11f * u, a, Glyph.BELL)
        }
    }

    private fun liveRing(c: Canvas, l: IslandView.Layer, live: Content.Live, cx: Float, cy: Float, u: Float, a: Float, now: Long) {
        if (live.indeterminate) ring(c, cx, cy, 8f * u, 3f * u, 0.28f, BLUE, a, now % 1100 / 1100f * 360f)
        else ring(c, cx, cy, 8f * u, 3f * u, l.fill.value, BLUE, a)
    }

    private fun navIcon(c: Canvas, l: IslandView.Layer, n: Content.Navigation, cx: Float, cy: Float, s: Float, a: Float) {
        if (n.icon is Bitmap) art(c, l.art, n.icon, cx - s / 2, cy - s / 2, s, s * 0.2f, a, Glyph.NAVIGATION)
        else glyph(c, Glyph.NAVIGATION, cx, cy, s * 0.85f, GREEN, a)
    }

    private fun chrono(c: Content.Live, now: Long): Long {
        val base = c.chronoBase ?: return 0
        return max(0, if (c.countDown) base - now else now - base)
    }

    // endregion
    // region panel

    fun panel(
        canvas: Canvas, l: IslandView.Layer, w: Float, h: Float, u: Float, a: Float, now: Long, drag: Float, active: Boolean,
    ) {
        collecting = active
        if (active) hitCount = 0
        when (val c = l.activity.content) {
            is Content.Media -> mediaPanel(canvas, l, c, w, u, a, now, drag)
            is Content.Clock -> clockPanel(canvas, l, c, w, u, a, now)
            is Content.Torch -> torchPanel(canvas, l, c, w, h, a, drag)
            is Content.Call -> callPanel(canvas, l, c, w, h, u, a, now)
            is Content.Navigation -> navPanel(canvas, l, c, w, u, a)
            is Content.Live -> livePanel(canvas, l, c, w, u, a, now)
            is Content.Bluetooth -> bluetoothPanel(canvas, l, c, w, h, u, a)
            is Content.Message -> messagePanel(canvas, l, c, w, h, u, a)
            is Content.Charging, is Content.System -> Unit
        }
        collecting = false
    }

    private fun mediaPanel(c: Canvas, l: IslandView.Layer, m: Content.Media, w: Float, u: Float, a: Float, now: Long, drag: Float) {
        val t = l.texts
        val pad = 22f * u
        val size = 60f * u
        art(c, l.art, m.art, pad, pad, size, 13f * u, a, Glyph.NOTE)
        val tx = pad + size + 13f * u
        val tw = w - tx - 62f * u
        text(c, t[0], m.title, tx, pad + 22f * u, 16f * u, WHITE, a, tw, minScale = 0.95f)
        text(c, t[1], m.artist.ifEmpty { m.appName }, tx, pad + 43f * u, 14f * u, GREY, a, tw, bold = false, minScale = 0.95f)
        wave(c, w - 38f * u, pad + 30f * u, 1.15f * u, l.energy.value, accent(m), a, now)

        val barY = 106f * u
        val pos = m.positionAt(now)
        val known = m.durationMs > 0 && pos >= 0
        val dragging = drag >= 0f && m.canSeek
        val shown = if (dragging) (m.durationMs * drag).toLong() else pos
        val labelW = 42f * u
        val bl = pad + labelW + 4f * u
        val br = w - bl
        val bh = (if (dragging) 10f else 6f) * u
        fill.color = alpha(0xFF3A3A3C.toInt(), a)
        c.drawRoundRect(bl, barY - bh / 2, br, barY + bh / 2, bh / 2, bh / 2, fill)
        if (known) {
            val f = (shown.toFloat() / m.durationMs).coerceIn(0f, 1f)
            path.rewind()
            path.addRoundRect(bl, barY - bh / 2, br, barY + bh / 2, bh / 2, bh / 2, Path.Direction.CW)
            c.save()
            c.clipPath(path)
            fill.color = alpha(if (dragging) WHITE else 0xFFB8B8BE.toInt(), a)
            c.drawRect(bl, barY - bh / 2, bl + (br - bl) * f, barY + bh / 2, fill)
            c.restore()
            text(c, t[2], t[3].clock(shown, false), pad, barY, 12f * u, GREY, a, labelW)
            text(c, t[4], t[5].clock(m.durationMs, false), w - pad, barY, 12f * u, GREY, a, labelW, align = Paint.Align.RIGHT)
            if (m.canSeek) hit(bl, barY - 16f * u, br, barY + 16f * u, SEEK, slider = true)
        }

        val by = 156f * u
        val mid = w / 2
        val off = 74f * u
        glyph(c, Glyph.PREVIOUS, mid - off, by, 36f * u, WHITE, if (m.canPrevious) a else a * 0.3f)
        glyph(c, if (m.playing) Glyph.PAUSE else Glyph.PLAY, mid, by, 44f * u, WHITE, a)
        glyph(c, Glyph.NEXT, mid + off, by, 36f * u, WHITE, if (m.canNext) a else a * 0.3f)
        glyph(c, Glyph.HEADPHONES, w - 42f * u, by, 23f * u, GREY, a)
        val r = 30f * u
        if (m.canPrevious) hit(mid - off - r, by - r, mid - off + r, by + r, IslandAction.Previous)
        hit(mid - r, by - r, mid + r, by + r, IslandAction.PlayPause)
        if (m.canNext) hit(mid + off - r, by - r, mid + off + r, by + r, IslandAction.Next)
        hit(w - 68f * u, by - r, w - 14f * u, by + r, IslandAction.AudioOutput)
    }

    private fun clockPanel(c: Canvas, l: IslandView.Layer, k: Content.Clock, w: Float, u: Float, a: Float, now: Long) {
        val t = l.texts
        val cy = 44f * u
        val r = 25f * u
        var x = 18f * u + r
        if (k.ownId != null || (k.stopwatch && k.actions.isEmpty() && l.activity.notificationKey == null)) {
            if (k.finished) {
                button(c, Glyph.CLOSE, x, cy, r, ORANGE, BLACK, a, IslandAction.ClockCancel)
                x += 2 * r + 10f * u
            } else {
                button(c, if (k.running) Glyph.PAUSE else Glyph.PLAY, x, cy, r, 0xFF4A2F06.toInt(), ORANGE, a, IslandAction.ClockToggle)
                x += 2 * r + 10f * u
                if (k.stopwatch && k.running) button(c, Glyph.FLAG, x, cy, r, 0xFF3A3A3C.toInt(), WHITE, a, IslandAction.ClockLap)
                else button(c, Glyph.CLOSE, x, cy, r, 0xFF3A3A3C.toInt(), WHITE, a, IslandAction.ClockCancel)
                x += 2 * r + 10f * u
            }
        } else {
            x -= r
            for (i in k.actions.indices) {
                x = pill(c, t[6 + i], k.actions[i].title, x, cy, u, a, IslandView.notificationActions[k.actions[i].index.coerceIn(0, 9)]) + 8f * u
            }
        }
        val right = w - 22f * u
        val s = k.rawText ?: t[0].clock(k.millis(now), !k.stopwatch)
        val big = 34f * u
        val textW = min(right - x - 8f * u, 150f * u)
        text(c, t[1], s, right, cy + 4f * u, big, ORANGE, a, textW, bold = false, align = Paint.Align.RIGHT)
        val label = when {
            k.finished -> context.getString(R.string.timer_done)
            k.label.isNotEmpty() -> k.label
            k.stopwatch -> context.getString(R.string.stopwatch)
            else -> context.getString(R.string.timer)
        }
        text(c, t[2], label, right, 17f * u, 12f * u, ORANGE, a, 130f * u, align = Paint.Align.RIGHT)
        if (k.stopwatch && k.laps.isNotEmpty()) {
            val n = k.laps.size
            val lap = k.laps[n - 1] - (if (n > 1) k.laps[n - 2] else 0)
            text(c, t[3], lapLabel(n), 24f * u, 104f * u, 14f * u, GREY, a, 120f * u)
            text(c, t[4], t[5].clock(lap, false), right, 104f * u, 14f * u, WHITE, a, 90f * u, align = Paint.Align.RIGHT)
        }
    }
    private var lapNumber = -1
    private var lapText = ""
    private fun lapLabel(n: Int): String {
        if (n != lapNumber) { lapNumber = n; lapText = context.getString(R.string.lap_n, n) }
        return lapText
    }

    private fun pill(c: Canvas, slot: TextSlot, s: String, x: Float, cy: Float, u: Float, a: Float, action: IslandAction): Float {
        medium.textSize = 14f * u
        val tw = min(medium.measureText(s), 92f * u)
        val w = tw + 24f * u
        val r = 17f * u
        fill.color = alpha(0xFF3A3A3C.toInt(), a)
        c.drawRoundRect(x, cy - r, x + w, cy + r, r, r, fill)
        text(c, slot, s, x + 12f * u, cy, 14f * u, WHITE, a, tw + 1f)
        hit(x, cy - r, x + w, cy + r, action)
        return x + w
    }

    private fun torchPanel(c: Canvas, l: IslandView.Layer, k: Content.Torch, w: Float, h: Float, a: Float, drag: Float) {
        val s = w / TorchArt.W
        val adjustable = k.maxLevel > 1
        val level = if (drag >= 0f && adjustable) drag else l.fill.value
        c.save()
        c.scale(s, s)
        torchArt.draw(c, l.energy.value, level, l.adjust.value, adjustable, a)
        c.restore()
        hit(82f * s, 226f * s, 162f * s, 318f * s, IslandAction.TorchToggle)
        // The whole panel is the brightness control, dragged up and down.
        if (adjustable) hit(0f, 0f, w, h, TORCH_LEVEL, slider = true)
    }

    private fun callPanel(c: Canvas, l: IslandView.Layer, k: Content.Call, w: Float, h: Float, u: Float, a: Float, now: Long) {
        val t = l.texts
        val cy = h / 2
        val s = 52f * u
        art(c, l.art, k.avatar, 18f * u, cy - s / 2, s, s / 2, a, Glyph.PERSON)
        val r = 24f * u
        var x = w - 18f * u - r
        if (k.canAnswer) {
            button(c, Glyph.PHONE, x, cy, r, GREEN, WHITE, a, IslandAction.Answer)
            x -= 2 * r + 12f * u
        }
        if (k.canHangUp) {
            button(c, Glyph.PHONE, x, cy, r, RED, WHITE, a, IslandAction.HangUp, rotation = 135f)
            x -= 2 * r + 12f * u
        }
        val tx = 18f * u + s + 12f * u
        val tw = x + r - tx
        val sub = if (k.startedAt != null) t[2].clock(now - k.startedAt!!, false)
        else k.detail.ifEmpty { context.getString(if (k.incoming) R.string.call_incoming else R.string.call_active) }
        text(c, t[1], sub, tx, cy - 11f * u, 13f * u, GREY, a, tw, bold = false, minScale = 0.9f)
        text(c, t[0], k.name, tx, cy + 10f * u, 18f * u, WHITE, a, tw)
    }

    private fun navPanel(c: Canvas, l: IslandView.Layer, n: Content.Navigation, w: Float, u: Float, a: Float) {
        val t = l.texts
        navIcon(c, l, n, 50f * u, 62f * u, 56f * u, a)
        val tx = 94f * u
        val tw = w - tx - 22f * u
        text(c, t[0], n.distance.ifEmpty { n.instruction }, tx, 44f * u, 25f * u, WHITE, a, tw)
        if (n.distance.isNotEmpty()) text(c, t[1], n.instruction, tx, 71f * u, 16f * u, WHITE, a, tw, bold = false, minScale = 0.9f)
        text(c, t[2], n.eta, tx, 96f * u, 14f * u, GREEN, a, tw)
    }

    private fun livePanel(c: Canvas, l: IslandView.Layer, k: Content.Live, w: Float, u: Float, a: Float, now: Long) {
        val t = l.texts
        val pad = 22f * u
        val s = 44f * u
        art(c, l.art, k.icon, pad, 20f * u, s, 11f * u, a, Glyph.BELL)
        val tx = pad + s + 12f * u
        val side = k.shortText.ifEmpty { if (k.chronoBase != null) t[3].clock(chrono(k, now), k.countDown) else if (k.progress != null) t[3].percent((k.progress!! * 100).toInt()) else "" }
        val sideW = if (side.isEmpty()) 0f else 70f * u
        text(c, t[0], k.title, tx, 33f * u, 16f * u, WHITE, a, w - tx - pad - sideW, minScale = 0.9f)
        text(c, t[1], k.text, tx, 53f * u, 14f * u, GREY, a, w - tx - pad - sideW, bold = false, minScale = 0.95f)
        text(c, t[2], side, w - pad, 42f * u, 17f * u, WHITE, a, sideW, align = Paint.Align.RIGHT)
        val y = 82f * u
        val bw = w - 2 * pad
        if (k.progress != null || k.indeterminate) {
            val r = 3f * u
            fill.color = alpha(0xFF3A3A3C.toInt(), a)
            c.drawRoundRect(pad, y - r, w - pad, y + r, r, r, fill)
            fill.color = alpha(BLUE, a)
            if (k.indeterminate) {
                val p = now % 1400 / 1400f * 1.3f - 0.3f
                val from = pad + bw * p.coerceIn(0f, 1f)
                val to = pad + bw * (p + 0.3f).coerceIn(0f, 1f)
                if (to - from > 2 * r) c.drawRoundRect(from, y - r, to, y + r, r, r, fill)
            } else c.drawRoundRect(pad, y - r, pad + max(2 * r, bw * l.fill.value), y + r, r, r, fill)
        }
        var x = pad
        for (i in k.actions.indices) {
            if (x > w - 90f * u) break
            x = pill(c, t[5 + i], k.actions[i].title, x, 120f * u, u, a, IslandView.notificationActions[k.actions[i].index.coerceIn(0, 9)]) + 8f * u
        }
    }

    private fun bluetoothPanel(c: Canvas, l: IslandView.Layer, k: Content.Bluetooth, w: Float, h: Float, u: Float, a: Float) {
        val t = l.texts
        val cy = h / 2
        // The device slides in from the left while fading, and drops back out on disconnect.
        glyph(c, deviceGlyph(k.type), 48f * u - (1 - a) * 16f * u, cy, 38f * u, if (k.connected) WHITE else GREY, a)
        val tx = 86f * u
        val tw = w - tx - 78f * u
        text(c, t[0], context.getString(if (k.connected) R.string.connected else R.string.disconnected), tx, cy - 11f * u, 13f * u, GREY, a, tw, bold = false)
        text(c, t[1], k.name, tx, cy + 9f * u, 17f * u, WHITE, a, tw, minScale = 0.85f)
        val level = k.battery
        if (k.connected && level != null) {
            val color = if (level <= 20) RED else GREEN
            ring(c, w - 46f * u, cy, 21f * u, 4f * u, l.fill.value, color, a)
            text(c, t[2], t[3].percent(level), w - 46f * u, cy, 12f * u, color, a, 36f * u, align = Paint.Align.CENTER)
        }
    }

    private fun messagePanel(c: Canvas, l: IslandView.Layer, k: Content.Message, w: Float, h: Float, u: Float, a: Float) {
        val s = 48f * u
        val cy = h / 2
        art(c, l.art, k.icon, 18f * u, cy - s / 2, s, 12f * u, a, Glyph.BELL)
        val tx = 18f * u + s + 12f * u
        val tw = w - tx - 24f * u
        val single = k.text.isEmpty()
        text(c, l.texts[0], k.title, tx, if (single) cy else cy - 10f * u, 16f * u, WHITE, a, tw, minScale = 0.95f)
        text(c, l.texts[1], k.text, tx, cy + 11f * u, 14f * u, GREY, a, tw, bold = false, minScale = 1f)
    }

    // endregion

    private fun chargeColor(c: Content.Charging) = when (c.event) {
        ChargeEvent.LOW -> RED
        ChargeEvent.POWER_SAVE_ON -> YELLOW
        ChargeEvent.DISCONNECTED, ChargeEvent.POWER_SAVE_OFF -> if (c.percent <= 20) RED else WHITE
        else -> GREEN
    }

    fun chargeText(c: Content.Charging): String = context.getString(
        when (c.event) {
            ChargeEvent.CONNECTED -> when {
                c.speed == ChargeSpeed.SUPER_FAST -> R.string.charge_super
                c.speed == ChargeSpeed.FAST -> R.string.charge_fast
                c.wireless -> R.string.charge_wireless
                else -> R.string.charge_on
            }
            ChargeEvent.DISCONNECTED -> R.string.charge_off
            ChargeEvent.FULL -> R.string.charge_full
            ChargeEvent.LOW -> R.string.charge_low
            ChargeEvent.POWER_SAVE_ON, ChargeEvent.POWER_SAVE_OFF -> R.string.charge_saver
        },
    )

    private fun deviceGlyph(t: DeviceType) = when (t) {
        DeviceType.SPEAKER, DeviceType.CAR -> Glyph.SPEAKER
        DeviceType.WATCH -> Glyph.WATCH
        else -> Glyph.HEADPHONES
    }

    private fun systemGlyph(e: SystemEvent) = when (e) {
        SystemEvent.SILENT -> Glyph.BELL_OFF
        SystemEvent.VIBRATE -> Glyph.VIBRATE
        SystemEvent.RING -> Glyph.BELL
        SystemEvent.DND_ON, SystemEvent.DND_OFF -> Glyph.MOON
        SystemEvent.WIRED_AUDIO_ON, SystemEvent.WIRED_AUDIO_OFF -> Glyph.HEADPHONES
        SystemEvent.USB_DEVICE -> Glyph.USB
        SystemEvent.DISPLAY_ON, SystemEvent.DISPLAY_OFF -> Glyph.DISPLAY
        SystemEvent.NFC_ON, SystemEvent.NFC_OFF -> Glyph.NFC
        SystemEvent.HOTSPOT_ON, SystemEvent.HOTSPOT_OFF -> Glyph.WIFI
    }

    private fun systemColor(e: SystemEvent) = when (e) {
        SystemEvent.SILENT -> RED
        SystemEvent.DND_ON -> 0xFF7D7AFF.toInt()
        SystemEvent.HOTSPOT_ON -> GREEN
        SystemEvent.DND_OFF, SystemEvent.NFC_OFF, SystemEvent.HOTSPOT_OFF, SystemEvent.DISPLAY_OFF, SystemEvent.WIRED_AUDIO_OFF -> GREY
        else -> WHITE
    }

    fun systemText(e: SystemEvent): String = context.getString(
        when (e) {
            SystemEvent.SILENT -> R.string.sys_silent
            SystemEvent.VIBRATE -> R.string.sys_vibrate
            SystemEvent.RING -> R.string.sys_ring
            SystemEvent.DND_ON, SystemEvent.NFC_ON, SystemEvent.HOTSPOT_ON -> R.string.sys_on
            SystemEvent.DND_OFF, SystemEvent.NFC_OFF, SystemEvent.HOTSPOT_OFF -> R.string.sys_off
            SystemEvent.WIRED_AUDIO_ON, SystemEvent.DISPLAY_ON, SystemEvent.USB_DEVICE -> R.string.connected
            SystemEvent.WIRED_AUDIO_OFF, SystemEvent.DISPLAY_OFF -> R.string.disconnected
        },
    )

    companion object {
        const val WHITE = 0xFFFFFFFF.toInt()
        const val BLACK = 0xFF000000.toInt()
        const val GREY = 0xFF98989F.toInt()
        const val GREEN = 0xFF30D158.toInt()
        const val RED = 0xFFFF453A.toInt()
        const val ORANGE = 0xFFFF9F0A.toInt()
        const val YELLOW = 0xFFFFD60A.toInt()
        const val BLUE = 0xFF0A84FF.toInt()
        private val SEEK = IslandAction.Seek(0f)
        private val TORCH_LEVEL = IslandAction.TorchLevel(0f)
    }
}
