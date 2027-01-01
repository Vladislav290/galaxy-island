package app.galaxyisland

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.content.Intent
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.galaxyisland.core.ChargeEvent
import app.galaxyisland.core.ChargeSpeed
import app.galaxyisland.core.Content
import app.galaxyisland.core.IslandAction
import app.galaxyisland.core.Kind
import app.galaxyisland.core.Presentation
import app.galaxyisland.core.SystemEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/** Engines fed with genuine framework objects: notifications built by Android, battery broadcasts. */
@RunWith(AndroidJUnit4::class)
class IntegrationTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.island
    private val scene get() = app.core.state.value.scene

    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (System.nanoTime() < end) {
            idle()
            if (check()) return
            Thread.sleep(10)
        }
        throw AssertionError("$what; scene $scene")
    }

    private fun pending(name: String): PendingIntent =
        PendingIntent.getBroadcast(app, name.hashCode(), Intent(name).setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE)

    private fun post(pkg: String, id: Int, n: Notification): String {
        val sbn = StatusBarNotification(pkg, pkg, id, null, 10_123, 0, 0, n, Process.myUserHandle(), System.currentTimeMillis())
        app.notifications.posted(sbn, highImportance = false, initial = false)
        return "n:${sbn.key}"
    }

    private fun builder() = Notification.Builder(app, "c").setSmallIcon(R.drawable.ic_notification).setOngoing(true)

    @Test fun downloadProgressAndRemoval() {
        val id = post("com.android.providers.downloads", 1, builder().setContentTitle("file.zip").setProgress(200, 50, false).build())
        waitFor("download shown") { scene.primary?.id == id }
        assertEquals(0.25f, (scene.primary!!.content as Content.Live).progress)
        app.notifications.clear()
        waitFor("download gone") { scene.presentation == Presentation.IDLE }
    }

    @Test fun android16ProgressStyleIsRead() {
        val style = Notification.ProgressStyle().addProgressSegment(Notification.ProgressStyle.Segment(100)).setProgress(40)
        val id = post("com.example.food", 2, builder().setContentTitle("On the way").setShortCriticalText("7 min").setStyle(style).build())
        waitFor("live update shown") { scene.primary?.id == id }
        val c = scene.primary!!.content as Content.Live
        assertEquals(0.4f, c.progress!!, 0.001f)
        assertEquals("7 min", c.shortText)
        app.notifications.clear()
        waitFor("gone") { scene.presentation == Presentation.IDLE }
    }

    @Test fun callStyleOpensAndAnswers() {
        val person = Person.Builder().setName("Anna").build()
        val ring = builder().setContentTitle("Anna").setCategory(Notification.CATEGORY_CALL)
            .setFullScreenIntent(pending("full"), true).setStyle(Notification.CallStyle.forIncomingCall(person, pending("no"), pending("yes"))).build()
        val id = post("com.example.call", 3, ring)
        waitFor("incoming call opens") { scene.presentation == Presentation.EXPANDED && scene.primary?.id == id }
        val c = scene.primary!!.content as Content.Call
        assertEquals("Anna", c.name)
        assertTrue(c.incoming && c.canAnswer && c.canHangUp)

        app.notifications.perform(scene.primary!!, IslandAction.Answer)
        assertTrue(shadowOf(app).broadcastIntents.any { it.action == "yes" })

        val talk = builder().setContentTitle("Anna").setCategory(Notification.CATEGORY_CALL).setUsesChronometer(true).setWhen(System.currentTimeMillis())
            .setFullScreenIntent(pending("full"), true).setStyle(Notification.CallStyle.forOngoingCall(person, pending("bye"))).build()
        post("com.example.call", 3, talk)
        waitFor("call becomes compact") { scene.presentation == Presentation.COMPACT && scene.primary?.kind == Kind.ACTIVE_CALL }
        assertTrue((scene.primary!!.content as Content.Call).startedAt != null)
        app.notifications.clear()
        waitFor("gone") { scene.presentation == Presentation.IDLE }
    }

    private fun battery(level: Int, plugged: Int, current: Int = 0) {
        val i = Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_LEVEL, level).putExtra(BatteryManager.EXTRA_SCALE, 100)
            .putExtra(BatteryManager.EXTRA_PLUGGED, plugged).putExtra("max_charging_current", current).putExtra("max_charging_voltage", 9_000_000)
        app.sendBroadcast(i)
        idle()
    }

    @Test fun chargingOverATimerReturnsToTheTimer() {
        app.timers.start()
        app.battery.start()
        idle()
        app.timers.startTimer(600_000)
        battery(55, 0)
        idle()
        assertEquals("the first reading is not an event", Presentation.COMPACT, scene.presentation)
        battery(55, BatteryManager.BATTERY_PLUGGED_AC)
        assertEquals(ChargeEvent.CONNECTED, (scene.primary!!.content as Content.Charging).event)
        battery(55, BatteryManager.BATTERY_PLUGGED_AC, 2_770_000)
        assertEquals("speed arrives late", ChargeSpeed.SUPER_FAST, (scene.primary!!.content as Content.Charging).speed)
        battery(56, BatteryManager.BATTERY_PLUGGED_AC, 2_770_000)
        idle(4000)
        assertEquals(Kind.CLOCK, scene.primary!!.kind)
        battery(56, 0)
        assertEquals(ChargeEvent.DISCONNECTED, (scene.primary!!.content as Content.Charging).event)
        idle(4000)
        battery(20, 0)
        assertEquals(ChargeEvent.LOW, (scene.primary!!.content as Content.Charging).event)
        app.battery.stop()
        idle(4000)
        app.timers.state.value.timers.forEach { app.timers.cancelTimer(it.id) }
        app.timers.stop()
    }

    @Test fun timerFinishesExpandsAndCanBeDismissed() {
        app.timers.start()
        app.timers.startTimer(5_000)
        idle()
        assertEquals(Presentation.COMPACT, scene.presentation)
        idle(5_100)
        assertEquals(Kind.TIMER_DONE, scene.primary!!.kind)
        assertEquals(Presentation.EXPANDED, scene.presentation)
        app.timers.dismissFinished()
        idle()
        assertEquals(Presentation.IDLE, scene.presentation)
        app.timers.stop()
    }

    @Test fun ringerModeBubble() {
        app.system.start()
        idle()
        app.sendBroadcast(Intent(AudioManager.RINGER_MODE_CHANGED_ACTION).putExtra(AudioManager.EXTRA_RINGER_MODE, AudioManager.RINGER_MODE_SILENT))
        idle()
        assertEquals(SystemEvent.SILENT, (scene.primary?.content as? Content.System)?.event)
        idle(3000)
        assertNull(scene.primary)
        app.system.stop()
    }

    @Test fun clockKeepsRunningWhileAsleep() {
        app.timers.startTimer(60_000)
        val t = app.timers.state.value.timers.last()
        val before = SystemClock.elapsedRealtime()
        idle(30_000)
        assertEquals(60_000 - (SystemClock.elapsedRealtime() - before), t.remaining(app.timers.now()))
        app.timers.cancelTimer(t.id)
    }
}
