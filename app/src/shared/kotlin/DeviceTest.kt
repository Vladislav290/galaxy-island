package app.galaxyisland

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.galaxyisland.core.CameraHole
import app.galaxyisland.core.ChargeEvent
import app.galaxyisland.core.ChargeSpeed
import app.galaxyisland.core.ActionLabel
import app.galaxyisland.core.ClockState
import app.galaxyisland.core.Content
import app.galaxyisland.core.DeviceType
import app.galaxyisland.core.GeometryEngine
import app.galaxyisland.core.IdleStyle
import app.galaxyisland.core.IslandAction
import app.galaxyisland.core.IslandActivity
import app.galaxyisland.core.Kind
import app.galaxyisland.core.LiveType
import app.galaxyisland.core.Presentation
import app.galaxyisland.core.Scene
import app.galaxyisland.core.ScreenInfo
import app.galaxyisland.core.SystemEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.random.Random

/** Draws the real view into a bitmap. Runs on a device and, through Robolectric, on a computer. */
@RunWith(AndroidJUnit4::class)
class RenderTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val hole = CameraHole(540f, 48f, 36f)
    private val metrics = GeometryEngine.metrics(ScreenInfo(1080, 2340, 3f, 100, hole))
    private val now = SystemClock.elapsedRealtime()

    private val cover = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFFE2572B.toInt()) }
    private val media = IslandActivity("media", Kind.MEDIA, Content.Media("A fairly long song title that has to be cut", "Some Artist", true, 42_000, now, 1f, 201_000, true, true, true, cover, 0xFFFF7A45.toInt(), "SoundCloud"))
    private val timer = IslandActivity("t", Kind.CLOCK, Content.Clock(false, "", true, now + 299_000, 0, 300_000, ownId = "t"))
    private val done = IslandActivity("d", Kind.TIMER_DONE, Content.Clock(false, "", false, 0, 0, 300_000, finished = true, ownId = "d"))
    private val watch = IslandActivity("w", Kind.CLOCK, Content.Clock(true, "", true, now - 75_000, 0, laps = listOf(20_000, 50_000)))
    private val torch = IslandActivity("torch", Kind.TORCH, Content.Torch(true, 3, 5))
    private val call = IslandActivity("c", Kind.INCOMING_CALL, Content.Call("Анна Петрова", "Phone", true, null, true, true, null))
    private val talk = IslandActivity("c2", Kind.ACTIVE_CALL, Content.Call("Анна Петрова", "Phone", false, now - 65_000, false, true, null))
    private val nav = IslandActivity("n", Kind.NAVIGATION, Content.Navigation("350 м", "ул. Большая Садовая", "12 мин · 3,4 км · 14:20", null))
    private val load = IslandActivity("l", Kind.LIVE, Content.Live(LiveType.DOWNLOAD, "archive.zip", "42 из 100 МБ", "", 0.42f, false, null, false, null, listOf(ActionLabel(0, "Отмена"), ActionLabel(1, "Пауза"))))
    private val charge = IslandActivity("charge", Kind.CHARGING, Content.Charging(ChargeEvent.CONNECTED, 64, false, ChargeSpeed.SUPER_FAST))
    private val buds = IslandActivity("bt", Kind.BLUETOOTH, Content.Bluetooth("Galaxy Buds3 Pro", true, DeviceType.EARBUDS, 82))
    private val silent = IslandActivity("sys", Kind.SYSTEM, Content.System(SystemEvent.SILENT))
    private val message = IslandActivity("m", Kind.NOTIFICATION, Content.Message("Telegram", "Иван", "Привет! Ты сегодня свободен вечером?", cover))

    private val scenes = linkedMapOf(
        "idle" to Scene(Presentation.IDLE),
        "music" to Scene(Presentation.COMPACT, media),
        "music_open" to Scene(Presentation.EXPANDED, media),
        "split" to Scene(Presentation.SPLIT, timer, media),
        "timer_open" to Scene(Presentation.EXPANDED, timer),
        "timer_done" to Scene(Presentation.EXPANDED, done),
        "stopwatch_open" to Scene(Presentation.EXPANDED, watch),
        "torch" to Scene(Presentation.COMPACT, torch),
        "torch_open" to Scene(Presentation.EXPANDED, torch),
        "call_in" to Scene(Presentation.EXPANDED, call),
        "call_talk" to Scene(Presentation.COMPACT, talk),
        "nav" to Scene(Presentation.COMPACT, nav),
        "nav_open" to Scene(Presentation.EXPANDED, nav),
        "live" to Scene(Presentation.COMPACT, load),
        "live_open" to Scene(Presentation.EXPANDED, load),
        "charge" to Scene(Presentation.TRANSIENT, charge),
        "buds" to Scene(Presentation.TRANSIENT, buds),
        "silent" to Scene(Presentation.TRANSIENT, silent),
        "message" to Scene(Presentation.TRANSIENT, message),
        "minimal" to Scene(Presentation.MINIMAL, media),
    )

    private var clock = 1_000_000_000L

    private fun view() = IslandView(context).apply {
        measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1150, View.MeasureSpec.EXACTLY))
        layout(0, 0, 1080, 1150)
        configure(this@RenderTest.metrics, IdleStyle.CAPSULE, 1f, coloredWave = true, reducedMotion = false)
    }

    private fun IslandView.frames(n: Int) = repeat(n) { clock += 8_333_333; doFrame(clock) }

    private fun IslandView.picture(background: Int = Color.WHITE): Bitmap =
        Bitmap.createBitmap(1080, 1150, Bitmap.Config.ARGB_8888).also { Canvas(it).apply { drawColor(background); draw(this) } }

    private fun onMain(block: () -> Unit) {
        var error: Throwable? = null
        instrumentation.runOnMainSync { runCatching(block).onFailure { error = it } }
        error?.let { throw it }
    }

    @Test fun everySceneCoversTheCameraAndStaysInside() = onMain {
        val dir = (System.getProperty("island.shots")?.let(::File) ?: File(context.getExternalFilesDir(null), "scenes")).apply { mkdirs() }
        for ((name, scene) in scenes) {
            val v = view()
            v.setScene(scene)
            v.frames(400)
            val b = v.picture(0xFFB9C6DA.toInt())
            // A ring just outside the lens: these pixels have to be the island's own black.
            // The minimal circle is used only in landscape, where no camera is under it, and centres its icon.
            if (scene.presentation != Presentation.MINIMAL) for ((dx, dy) in listOf(0 to 0, 19 to 0, -19 to 0, 0 to 19, 0 to -19)) {
                assertEquals("$name does not cover the camera", Color.BLACK, b.getPixel(hole.cx.toInt() + dx, hole.cy.toInt() + dy))
            }
            val t = GeometryEngine.target(scene, metrics)
            val left = (540 - t.width / 2).toInt()
            val mid = (metrics.top + t.height / 2).toInt()
            assertEquals("$name leaks to the left", 0xFFB9C6DA.toInt(), b.getPixel((left - 4).coerceAtLeast(0), mid))
            assertEquals("$name leaks below", 0xFFB9C6DA.toInt(), b.getPixel(540, (metrics.top + t.height).toInt() + 4))
            File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    /** 150 chained transitions, usually interrupted, with a drawing pass after each. */
    @Test fun chainedTransitions() = onMain {
        val v = view()
        val rnd = Random(11)
        val list = scenes.values.toList()
        repeat(150) {
            v.setScene(list.random(rnd))
            v.frames(rnd.nextInt(1, 45))
            val w = v.motion.width.value
            assertTrue(w.isFinite() && w > 0)
            if (it % 10 == 0) v.picture().recycle()
        }
        v.setScene(Scene(Presentation.IDLE))
        v.frames(600)
        assertEquals(metrics.idleWidth, v.motion.width.value, 0.01f)
        assertTrue(v.motion.width.settled && v.motion.height.settled)
    }

    @Test fun panelControlsAreHittable() = onMain {
        val v = view()
        v.setScene(Scene(Presentation.EXPANDED, media))
        v.frames(400)
        v.picture().recycle()
        val y = metrics.top + 156 * metrics.pt
        assertEquals(IslandAction.PlayPause, v.hitAt(540f, y)?.action)
        assertEquals(IslandAction.Next, v.hitAt(540 + 74 * metrics.pt, y)?.action)
        assertEquals(IslandAction.Previous, v.hitAt(540 - 74 * metrics.pt, y)?.action)
        assertTrue(v.hitAt(540f, metrics.top + 106 * metrics.pt)!!.slider)
        assertNull(v.hitAt(540f, metrics.top + 30 * metrics.pt))
        v.setScene(Scene(Presentation.COMPACT, media))
        assertNull("a closed panel must not keep its buttons", v.hitAt(540f, y))
    }

    @Test fun torchStatesAndControls() = onMain {
        fun torch(on: Boolean, level: Int, max: Int = 5) =
            Scene(Presentation.EXPANDED, IslandActivity("torch", Kind.TORCH, Content.Torch(on, level, max)))
        val dir = (System.getProperty("island.shots")?.let(::File) ?: File(context.getExternalFilesDir(null), "scenes")).apply { mkdirs() }
        fun IslandView.save(name: String): Bitmap = picture(0xFFB9C6DA.toInt()).also { b ->
            File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        fun Bitmap.beam() = Color.red(getPixel(540, (metrics.top + 200 * metrics.pt).toInt()))
        val v = view()
        v.setScene(torch(true, 5)); v.frames(400)
        val bright = v.save("torch_max").beam()
        v.setScene(torch(true, 1)); v.frames(400)
        val dim = v.save("torch_min").beam()
        v.dragFraction = 0.4f; v.frames(200)
        v.save("torch_drag")
        v.dragFraction = -1f
        v.setScene(torch(false, 1)); v.frames(400)
        val off = v.save("torch_off").beam()
        assertTrue("brightness must be visible: $bright > $dim > $off", bright > dim + 40 && dim > off + 15)

        v.setScene(torch(true, 3)); v.frames(400); v.picture().recycle()
        val y = metrics.top + 270 * metrics.pt
        assertEquals(IslandAction.TorchToggle, v.hitAt(540f, y)?.action)
        assertTrue("dragging may start on the torch too", v.sliderAt(540f, y)?.action is IslandAction.TorchLevel)
        v.setScene(torch(true, 1, max = 1)); v.frames(10); v.picture().recycle()
        assertNull("no brightness control without hardware support", v.sliderAt(540f, y))
    }

    @Test fun hiddenDrawsNothing() = onMain {
        val v = view()
        v.setScene(Scene(Presentation.COMPACT, media)); v.frames(200)
        v.setScene(Scene(Presentation.HIDDEN)); v.frames(400)
        val b = v.picture()
        for (x in 0 until 1080 step 7) assertEquals(Color.WHITE, b.getPixel(x, 48))
    }
}

@RunWith(AndroidJUnit4::class)
class EngineTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.island

    private fun <T> onMain(block: () -> T): T {
        var r: Result<T>? = null
        instrumentation.runOnMainSync { r = runCatching(block) }
        return r!!.getOrThrow()
    }

    @Test fun timerRunsPausesAndPersists() {
        onMain { app.timers.startTimer(60_000) }
        val t = app.timers.state.value.timers.last()
        try {
            SystemClock.sleep(1200)
            val left = t.remaining(app.timers.now())
            assertTrue("$left", left in 57_000..58_900)
            onMain { app.timers.toggleTimer(t.id) }
            val saved = app.getSharedPreferences("clock", 0).getString("state", "")!!
            val restored = ClockState.decode(saved).timers.first { it.id == t.id }
            assertNotNull(restored.pausedRemaining)
        } finally {
            onMain { app.timers.cancelTimer(t.id) }
        }
        assertTrue(app.timers.state.value.timers.none { it.id == t.id })
    }

    @Test fun screenProbeReadsARealScreen() = onMain<Unit> {
        val s = ScreenProbe.read(app)
        assertTrue(s.widthPx > 0 && s.heightPx > 0 && s.density > 0)
        s.hole?.let { assertTrue(it.cx in 0f..s.widthPx.toFloat() && it.cy in 0f..s.heightPx / 4f) }
    }
}
