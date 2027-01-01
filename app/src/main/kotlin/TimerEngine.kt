package app.galaxyisland

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import app.galaxyisland.core.ClockState
import app.galaxyisland.core.Content
import app.galaxyisland.core.IslandAction
import app.galaxyisland.core.IslandActivity
import app.galaxyisland.core.Kind
import app.galaxyisland.core.Now
import app.galaxyisland.core.StopwatchRecord
import app.galaxyisland.core.TimerRecord
import app.galaxyisland.core.TimeText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The app's own timers and stopwatch. They store deadlines, not ticks, and an exact alarm wakes the
 * phone at the end, so sleep, process death and reboot do not affect accuracy.
 */
class TimerEngine(private val context: Context, private val core: IslandCore) : Engine {
    private val prefs = context.getSharedPreferences("clock", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val mutable = MutableStateFlow(ClockState.decode(prefs.getString(KEY, "") ?: ""))
    val state: StateFlow<ClockState> = mutable.asStateFlow()
    private val shown = HashSet<String>()
    private val due = Runnable { refresh() }
    private val silence = Runnable { stopRinging() }
    private var ringtone: Ringtone? = null
    private var ringing = false
    private var started = false

    init { refresh() }

    fun now() = Now(
        SystemClock.elapsedRealtime(), System.currentTimeMillis(),
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0),
    )

    override fun start() {
        started = true
        shown.clear()
        publish()
    }

    override fun stop() {
        started = false
        shown.forEach(core::remove)
        shown.clear()
    }

    /** Re-evaluates deadlines after an alarm, a reboot or a process start. */
    fun refresh() = change { it }

    private fun change(f: (ClockState) -> ClockState) {
        val now = now()
        val before = mutable.value
        val rebased = f(before.rebase(now))
        val after = rebased.expire(now)
        val finished = after.timers.any { t -> t.finished && rebased.timers.none { it.id == t.id && it.finished } }
        mutable.value = after
        prefs.edit { putString(KEY, after.encode()) }
        schedule(after)
        if (finished) ring() else if (after.timers.none { it.finished }) stopRinging()
        publish()
    }

    private fun schedule(s: ClockState) {
        handler.removeCallbacks(due)
        val pi = PendingIntent.getBroadcast(
            context, 0, Intent(context, TimerReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val at = s.nextDeadline()
        if (at == null) {
            alarms.cancel(pi)
            return
        }
        // The handler is precise while the phone is awake; the alarm covers sleep and process death.
        handler.postDelayed(due, (at - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        }
    }

    fun startTimer(ms: Long) {
        if (ms > 0) change { it.copy(timers = it.timers + TimerRecord.start(System.nanoTime().toString(36), ms, now())) }
    }

    fun toggleTimer(id: String) = edit(id) { if (it.running) it.pause(now()) else it.resume(now()) }
    fun cancelTimer(id: String) = change { s -> s.copy(timers = s.timers.filter { it.id != id }) }
    fun toggleStopwatch() = change { it.copy(stopwatch = it.stopwatch.toggle(now())) }
    fun lapStopwatch() = change { it.copy(stopwatch = it.stopwatch.lap(now())) }
    fun resetStopwatch() = change { it.copy(stopwatch = StopwatchRecord()) }

    private fun edit(id: String, f: (TimerRecord) -> TimerRecord) =
        change { s -> s.copy(timers = s.timers.map { if (it.id == id) f(it) else it }) }

    fun perform(c: Content.Clock, a: IslandAction) {
        val id = c.ownId
        when (a) {
            IslandAction.ClockToggle -> if (id != null) toggleTimer(id) else toggleStopwatch()
            IslandAction.ClockCancel -> if (id != null) cancelTimer(id) else resetStopwatch()
            IslandAction.ClockLap -> lapStopwatch()
            else -> Unit
        }
    }

    private fun publish() {
        if (!started) return
        val s = mutable.value
        val now = now()
        val visible = HashSet<String>()
        for (t in s.timers) {
            val id = "timer:${t.id}"
            visible += id
            core.show(
                IslandActivity(
                    id, if (t.finished) Kind.TIMER_DONE else Kind.CLOCK,
                    Content.Clock(
                        stopwatch = false, label = "", running = t.running, anchor = t.endElapsed, frozenMs = t.remaining(now),
                        totalMs = t.totalMs, finished = t.finished, ownId = t.id,
                    ),
                    startedAt = t.createdAt, autoExpand = t.finished,
                ),
            )
        }
        if (s.stopwatch.active) {
            visible += STOPWATCH
            core.show(
                IslandActivity(
                    STOPWATCH, Kind.CLOCK,
                    Content.Clock(
                        stopwatch = true, label = "", running = s.stopwatch.running, anchor = s.stopwatch.startElapsed,
                        frozenMs = s.stopwatch.elapsed(now), laps = s.stopwatch.laps,
                    ),
                    startedAt = s.stopwatch.startElapsed,
                ),
            )
        }
        (shown - visible).forEach(core::remove)
        shown.clear()
        shown += visible
    }

    private fun ring() {
        stopRinging()
        ringing = true
        val uri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        ringtone = RingtoneManager.getRingtone(context, uri)?.apply {
            audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            isLooping = true
            play()
        }
        @Suppress("DEPRECATION")
        context.getSystemService(Vibrator::class.java).vibrate(
            VibrationEffect.createWaveform(longArrayOf(0, 400, 600), 0),
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build(),
        )
        handler.postDelayed(silence, 60_000)
        if (!started) notifyFinished()
    }

    private fun stopRinging() {
        handler.removeCallbacks(silence)
        if (!ringing) return
        ringing = false
        ringtone?.stop()
        ringtone = null
        context.getSystemService(Vibrator::class.java).cancel()
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
    }

    /** With the island switched off the end of a timer must still be visible and stoppable. */
    private fun notifyFinished() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.timer), NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) },
        )
        val stop = PendingIntent.getBroadcast(
            context, 1, Intent(context, TimerReceiver::class.java).setAction(TimerReceiver.DISMISS), PendingIntent.FLAG_IMMUTABLE,
        )
        val total = mutable.value.timers.lastOrNull { it.finished }?.totalMs ?: 0
        nm.notify(
            NOTIFICATION,
            Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.timer_done)).setContentText(TimeText.format(total))
                .setCategory(Notification.CATEGORY_ALARM).setDeleteIntent(stop)
                .addAction(Notification.Action.Builder(null, context.getString(R.string.stop), stop).build()).build(),
        )
    }

    fun dismissFinished() = change { s -> s.copy(timers = s.timers.filter { !it.finished }) }

    private companion object {
        const val KEY = "state"
        const val STOPWATCH = "stopwatch"
        const val CHANNEL = "timers"
        const val NOTIFICATION = 1
    }
}

/** Woken by the exact alarm, by a reboot and by the "Stop" button of the fallback notification. */
class TimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == DISMISS) context.island.timers.dismissFinished() else context.island.timers.refresh()
    }

    companion object { const val DISMISS = "app.galaxyisland.DISMISS" }
}
