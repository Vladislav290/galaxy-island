package app.galaxyisland

import android.app.UiAutomation
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.galaxyisland.core.ChargeEvent
import app.galaxyisland.core.Content
import app.galaxyisland.core.GeometryEngine
import app.galaxyisland.core.IslandAction
import app.galaxyisland.core.IslandEvent
import app.galaxyisland.core.Kind
import app.galaxyisland.core.Presentation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The installed service with the real overlay, driven by real system events. It switches permissions
 * and simulates the battery through the shell, so it only runs on an emulator.
 */
@RunWith(AndroidJUnit4::class)
class LiveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.island
    // By default UiAutomation switches other accessibility services off, including ours.
    private val ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    private fun sh(c: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(c)).use { it.readBytes().decodeToString() }

    private fun waitFor(what: String, seconds: Int = 40, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + seconds * 1000
        while (SystemClock.elapsedRealtime() < end) {
            if (check()) return
            SystemClock.sleep(50)
        }
        throw AssertionError("Timed out: $what. Scene: ${app.core.state.value.scene}, hidden: ${app.core.state.value.hidden}")
    }

    private val scene get() = app.core.state.value.scene

    private fun shot(name: String) {
        SystemClock.sleep(1500)
        val b = ui.takeScreenshot() ?: return
        val dir = File(app.getExternalFilesDir(null), "live").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Before fun enable() {
        assumeTrue("emulator only", Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val p = app.packageName
        sh("input keyevent KEYCODE_WAKEUP")
        sh("wm dismiss-keyguard")
        sh("cmd notification allow_listener $p/$p.IslandNotificationListener")
        sh("settings put secure enabled_accessibility_services $p/$p.IslandService")
        sh("settings put secure accessibility_enabled 1")
        waitFor("service and listener start", 90) { app.diagnostics.overlayAttached && app.diagnostics.listenerConnected }
        waitFor("island visible") { app.core.state.value.hidden.isEmpty() }
    }

    @After fun restore() { sh("cmd battery reset") }

    @Test fun musicChargingAndTimerTogether() {
        lateinit var session: MediaSession
        val calls = ArrayList<String>()
        fun meta(title: String) = MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "Test artist").putLong(MediaMetadata.METADATA_KEY_DURATION, 200_000)
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF2266EE.toInt()) })
            .build()
        fun state(s: Int) = PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_SKIP_TO_NEXT)
            .setState(s, 30_000, 1f).build()
        instrumentation.runOnMainSync {
            session = MediaSession(app, "test")
            session.setCallback(object : MediaSession.Callback() {
                override fun onPause() { calls += "pause"; session.setPlaybackState(state(PlaybackState.STATE_PAUSED)) }
                override fun onSeekTo(pos: Long) { calls += "seek $pos" }
                override fun onSkipToNext() { calls += "next"; session.setMetadata(meta("Second track")) }
            })
            session.setMetadata(meta("First track"))
            session.setPlaybackState(state(PlaybackState.STATE_PLAYING))
            session.isActive = true
        }
        try {
            fun media() = app.core.state.value.activities["media"]?.content as? Content.Media
            waitFor("music appears") { scene.presentation == Presentation.COMPACT && media()?.title == "First track" && media()?.art != null }
            shot("music")

            instrumentation.runOnMainSync { app.media.perform(IslandAction.Next) }
            waitFor("track changes") { media()?.title == "Second track" }
            instrumentation.runOnMainSync { app.media.perform(IslandAction.Seek(0.5f)) }
            waitFor("seek reaches the player") { "seek 100000" in calls }

            sh("cmd battery unplug")
            waitFor("unplugged bubble") { (scene.primary?.content as? Content.Charging)?.event == ChargeEvent.DISCONNECTED }
            sh("cmd battery set ac 1")
            waitFor("charging bubble") { (scene.primary?.content as? Content.Charging)?.event == ChargeEvent.CONNECTED }
            shot("charging")
            waitFor("music is back after charging") { scene.presentation == Presentation.COMPACT && scene.primary?.id == "media" }

            instrumentation.runOnMainSync { app.timers.startTimer(20_000) }
            waitFor("split") { scene.presentation == Presentation.SPLIT && scene.primary?.kind == Kind.CLOCK && scene.secondary?.id == "media" }
            shot("split")
            app.core.send(IslandEvent.Expand("media"))
            waitFor("player opens") { scene.presentation == Presentation.EXPANDED }
            shot("player")
            waitFor("timer rings", 60) { scene.primary?.kind == Kind.TIMER_DONE }
            shot("timer_done")
            instrumentation.runOnMainSync { app.timers.dismissFinished() }
            waitFor("timer dismissed") { scene.primary?.id == "media" }

            instrumentation.runOnMainSync { app.media.perform(IslandAction.PlayPause) }
            waitFor("pause reaches the player") { "pause" in calls && media()?.playing == false }
        } finally {
            instrumentation.runOnMainSync {
                session.release()
                app.timers.state.value.timers.forEach { app.timers.cancelTimer(it.id) }
            }
        }
        waitFor("music leaves with its session") { "media" !in app.core.state.value.activities }
    }

    @Test fun touchesOutsideTheIslandPassThrough() {
        instrumentation.runOnMainSync { app.timers.startTimer(600_000) }
        try {
            waitFor("timer shown") { scene.presentation == Presentation.COMPACT }
            SystemClock.sleep(1500)
            val s = ScreenProbe.read(app)
            val windows = sh("dumpsys window windows")
            val block = windows.substringAfter("Galaxy Island touch}", "")
            assertTrue("touch window exists", block.isNotEmpty())
            // Long press opens the panel; a touch far below it closes the panel again.
            val m = GeometryEngine.metrics(s)
            val x = m.anchorX.toInt()
            val y = (m.top + m.baseHeight / 2).toInt()
            sh("input swipe $x $y $x $y 1500")
            waitFor("long press expands") { scene.presentation == Presentation.EXPANDED }
            sh("input tap ${s.widthPx / 2} ${s.heightPx * 2 / 3}")
            waitFor("outside tap collapses") { scene.presentation == Presentation.COMPACT }
            val x0 = m.anchorX.toInt()
            sh("input swipe $x0 $y ${x0 + s.widthPx / 4} $y 300")
            waitFor("sideways swipe hides") { scene.presentation == Presentation.IDLE }
            assertEquals(1, app.core.state.value.dismissed.size)
        } finally {
            instrumentation.runOnMainSync { app.timers.state.value.timers.forEach { app.timers.cancelTimer(it.id) } }
        }
    }

    @Test fun fullscreenHidesTheIsland() {
        // Immersive mode through the same flag video players use, in our own activity.
        val i = android.content.Intent(app, SettingsActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        val a = instrumentation.startActivitySync(i)
        try {
            fun bars(show: Boolean) = instrumentation.runOnMainSync {
                val c = androidx.core.view.WindowCompat.getInsetsController(a.window, a.window.decorView)
                val t = androidx.core.view.WindowInsetsCompat.Type.statusBars()
                if (show) c.show(t) else c.hide(t)
            }
            bars(false)
            waitFor("hidden in full screen") { scene.presentation == Presentation.HIDDEN }
            bars(true)
            waitFor("back after full screen") { scene.presentation != Presentation.HIDDEN }
        } finally {
            instrumentation.runOnMainSync { a.finish() }
        }
    }
}
