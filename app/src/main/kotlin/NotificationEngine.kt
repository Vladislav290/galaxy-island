package app.galaxyisland

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Build
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import app.galaxyisland.core.ActionLabel
import app.galaxyisland.core.AdapterRegistry
import app.galaxyisland.core.CallAdapter
import app.galaxyisland.core.ClockAdapter
import app.galaxyisland.core.Content
import app.galaxyisland.core.IslandAction
import app.galaxyisland.core.IslandActivity
import app.galaxyisland.core.Kind
import app.galaxyisland.core.NotificationSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

class IslandNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        val app = island
        app.diagnostics.listenerConnected = true
        val current = runCatching { activeNotifications?.toList() }.getOrNull().orEmpty()
        for (n in current) app.notifications.posted(n, highImportance = false, initial = true)
        if (app.diagnostics.overlayAttached) app.media.start()
    }

    override fun onListenerDisconnected() {
        island.diagnostics.listenerConnected = false
        island.notifications.clear()
        island.media.stop()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, map: RankingMap) {
        val r = Ranking()
        val high = map.getRanking(sbn.key, r) && r.importance >= NotificationManager.IMPORTANCE_HIGH && r.matchesInterruptionFilter()
        island.notifications.posted(sbn, high, initial = false)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) = island.notifications.removed(sbn.key)
}

/**
 * Turns notifications into activities. Calls, navigation, other clock apps, downloads and Live Updates
 * all arrive this way; see the adapters in the core module. Content stays in memory and is never
 * logged or stored.
 */
class NotificationEngine(
    private val context: Context,
    private val core: IslandCore,
    private val scope: CoroutineScope,
) {
    private sealed interface Job {
        class Posted(val sbn: StatusBarNotification, val high: Boolean, val initial: Boolean) : Job
        class Removed(val key: String) : Job
    }

    private val registry = AdapterRegistry()
    private val live = ConcurrentHashMap<String, StatusBarNotification>()
    private val mediaIcons = ConcurrentHashMap<String, Pair<Int, Icon>>()
    private val appIcons = ConcurrentHashMap<String, Bitmap>()
    private val appNames = ConcurrentHashMap<String, String>()
    private val jobs = Channel<Job>(Channel.UNLIMITED)

    init {
        // One consumer: "posted" and "removed" for the same key can never overtake each other.
        scope.launch(Dispatchers.Default) {
            for (j in jobs) {
                try {
                    when (j) {
                        is Job.Posted -> process(j)
                        is Job.Removed -> {
                            live.remove(j.key)
                            core.remove("n:${j.key}")
                        }
                    }
                } catch (e: RuntimeException) {
                    // Other apps' notifications can hold anything. One bad parcel must not stop the rest.
                    Log.w(IslandService.TAG, "Skipped a notification: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    fun posted(sbn: StatusBarNotification, highImportance: Boolean, initial: Boolean) {
        if (sbn.packageName != context.packageName) jobs.trySend(Job.Posted(sbn, highImportance, initial))
    }

    fun removed(key: String) { jobs.trySend(Job.Removed(key)) }

    fun clear() { for (k in live.keys) removed(k) }

    private suspend fun process(j: Job.Posted) {
        val known = live.put(j.sbn.key, j.sbn) != null
        val n = j.sbn.notification
        val media = n.extras.containsKey(Notification.EXTRA_MEDIA_SESSION)
        if (media) n.getLargeIcon()?.let { mediaIcons[j.sbn.packageName] = (mediaIcons[j.sbn.packageName]?.first ?: 0) + 1 to it }
        val snapshot = snapshot(j.sbn, j.high, media)
        val activity = registry.adapt(snapshot)
        if (activity == null || activity.kind == Kind.NOTIFICATION) core.remove(snapshot.id)
        when {
            activity == null -> Unit
            activity.kind != Kind.NOTIFICATION -> core.show(activity)
            // Messages flash once, when they arrive; silent edits and old ones stay quiet.
            j.initial || (known && n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0) -> Unit
            else -> core.flash(redacted(activity))
        }
    }

    /** On the lock screen shows which app it is, but not what it says. */
    private fun redacted(a: IslandActivity): IslandActivity {
        val c = a.content as? Content.Message ?: return a
        val locked = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (!locked || !context.island.settings.state.value.hideContentOnLock) return a
        return a.copy(content = c.copy(title = c.app, text = "", icon = a.sourcePackage?.let(::appIcon)))
    }

    private suspend fun snapshot(sbn: StatusBarNotification, high: Boolean, media: Boolean): NotificationSnapshot {
        val n = sbn.notification
        val x = n.extras
        fun text(key: String) = x.getCharSequence(key)?.toString()?.trim().orEmpty()
        val now = SystemClock.elapsedRealtime()
        val chrono = x.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) && n.`when` > 0
        var base = if (chrono) n.`when` - System.currentTimeMillis() + now else null
        var countDown = x.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)
        var extra = emptyList<String>()
        if (ClockAdapter.isClock(sbn.packageName) && base == null) {
            readLayout(n)?.let { l ->
                extra = l.texts
                l.base?.let { base = it; countDown = l.countDown }
            }
        }
        val callType = if (Build.VERSION.SDK_INT >= 31) x.getInt(Notification.EXTRA_CALL_TYPE, 0) else 0
        val person = if (Build.VERSION.SDK_INT >= 31) {
            @Suppress("DEPRECATION")
            (x.getParcelable<android.app.Person>(Notification.EXTRA_CALL_PERSON))?.name?.toString().orEmpty()
        } else ""
        return NotificationSnapshot(
            key = sbn.key,
            pkg = sbn.packageName,
            appName = appName(sbn.packageName),
            category = n.category,
            title = text(Notification.EXTRA_TITLE),
            text = text(Notification.EXTRA_TEXT),
            subText = text(Notification.EXTRA_SUB_TEXT),
            layoutTexts = extra,
            ongoing = sbn.isOngoing,
            groupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
            mediaStyle = media,
            messagingStyle = x.containsKey(Notification.EXTRA_MESSAGES),
            highImportance = high,
            promoted = Build.VERSION.SDK_INT >= 36 && n.flags and Notification.FLAG_PROMOTED_ONGOING != 0,
            shortText = if (Build.VERSION.SDK_INT >= 36) n.shortCriticalText.orEmpty() else "",
            progress = x.getInt(Notification.EXTRA_PROGRESS),
            progressMax = x.getInt(Notification.EXTRA_PROGRESS_MAX),
            indeterminate = x.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE),
            chronoBase = base,
            countDown = countDown,
            actions = n.actions.orEmpty().mapIndexedNotNull { i, a ->
                // Actions that need typed text cannot be completed inside the island.
                if (a.title.isNullOrBlank() || !a.remoteInputs.isNullOrEmpty()) null else ActionLabel(i, a.title.toString())
            },
            callType = callType,
            hasAnswerIntent = pending(n, EXTRA_ANSWER) != null,
            hasHangUpIntent = pending(n, EXTRA_DECLINE) != null || pending(n, EXTRA_HANG_UP) != null,
            person = person,
            largeIcon = n.getLargeIcon()?.let(::bitmap),
            smallIcon = appIcon(sbn.packageName),
            nowElapsed = now,
        )
    }

    private class LayoutText(val texts: List<String>, val base: Long?, val countDown: Boolean)

    /**
     * Some clock apps put the time only in a custom layout. Inflating it the way the shade does and
     * reading its text views is the supported way to see it.
     */
    private suspend fun readLayout(n: Notification): LayoutText? = withContext(Dispatchers.Main) {
        @Suppress("DEPRECATION")
        val rv = n.bigContentView ?: n.contentView ?: return@withContext null
        runCatching {
            val root = rv.apply(context, FrameLayout(context))
            val texts = ArrayList<String>()
            var base: Long? = null
            var down = false
            fun walk(v: View) {
                if (v.visibility != View.VISIBLE) return
                if (v is Chronometer) { base = v.base; down = v.isCountDown }
                else if (v is TextView && !v.text.isNullOrBlank()) texts += v.text.toString()
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            walk(root)
            LayoutText(texts, base, down)
        }.getOrNull()
    }

    private fun bitmap(i: Icon): Bitmap? = runCatching { i.loadDrawable(context)?.toBitmap(144, 144) }.getOrNull()

    private fun appIcon(pkg: String): Bitmap? = appIcons[pkg] ?: runCatching {
        context.packageManager.getApplicationIcon(pkg).toBitmap(144, 144)
    }.getOrNull()?.also { appIcons[pkg] = it }

    fun appName(pkg: String): String = appNames.getOrPut(pkg) {
        runCatching { context.packageManager.run { getApplicationLabel(getApplicationInfo(pkg, 0)).toString() } }.getOrDefault("")
    }

    fun mediaIcon(pkg: String): Bitmap? = mediaIcons[pkg]?.second?.let(::bitmap)
    fun mediaIconVersion(pkg: String): Int = mediaIcons[pkg]?.first ?: 0

    fun contentIntent(key: String): PendingIntent? = live[key]?.notification?.contentIntent

    private fun pending(n: Notification, key: String): PendingIntent? =
        @Suppress("DEPRECATION") n.extras.getParcelable(key)

    fun perform(a: IslandActivity, action: IslandAction) {
        val n = a.notificationKey?.let { live[it] }?.notification ?: return
        val labels = n.actions.orEmpty().mapIndexed { i, x -> ActionLabel(i, x.title?.toString().orEmpty()) }
        val intent = when (action) {
            is IslandAction.Notification -> n.actions?.getOrNull(action.index)?.actionIntent
            IslandAction.Answer -> pending(n, EXTRA_ANSWER) ?: CallAdapter.answerIndex(labels)?.let { n.actions[it].actionIntent }
            IslandAction.HangUp -> pending(n, EXTRA_DECLINE) ?: pending(n, EXTRA_HANG_UP)
                ?: CallAdapter.hangUpIndex(labels)?.let { n.actions[it].actionIntent }
            else -> null
        }
        if (intent != null && IslandService.send(intent)) return
        if (action == IslandAction.Answer || action == IslandAction.HangUp) viaTelecom(action == IslandAction.Answer)
    }

    /** Fallback for phone calls whose notification has no usable button. */
    @Suppress("DEPRECATION")
    private fun viaTelecom(answer: Boolean) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return
        val t = context.getSystemService(TelecomManager::class.java) ?: return
        if (answer) t.acceptRingingCall() else t.endCall()
    }

    private companion object {
        // Notification.EXTRA_ANSWER_INTENT and friends, which exist as constants only from API 31.
        const val EXTRA_ANSWER = "android.answerIntent"
        const val EXTRA_DECLINE = "android.declineIntent"
        const val EXTRA_HANG_UP = "android.hangUpIntent"
    }
}
