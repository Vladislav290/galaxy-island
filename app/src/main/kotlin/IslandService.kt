package app.galaxyisland

import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.PowerManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import app.galaxyisland.core.Content
import app.galaxyisland.core.IslandAction
import app.galaxyisland.core.IslandActivity
import app.galaxyisland.core.IslandEvent
import app.galaxyisland.core.Surroundings
import app.galaxyisland.core.VisibilityPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Hosts the island. An accessibility service is the one public way to draw over the status bar and the
 * lock screen. The system keeps it alive and restarts it after a reboot, so no permanent foreground
 * service, notification or wake lock is needed. It reads no window content: it only learns which
 * app is in front, to hide in games and full-screen apps.
 */
class IslandService : AccessibilityService() {
    private var scope: CoroutineScope? = null
    private var overlay: OverlayController? = null
    private var around = Surroundings()

    private val engines: List<Engine>
        get() = with(island) { listOf(timers, media, torch, battery, bluetooth, system) }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) overlay?.onPowerSave()
            updateSurroundings()
        }
    }

    override fun onServiceConnected() {
        stopAll()
        val app = island
        val o = OverlayController(this, app.core, ::perform) { full -> updateSurroundings { it.copy(fullscreen = full) } }
        overlay = o
        o.attach(app.settings.state.value)
        app.diagnostics.overlayAttached = true
        ContextCompat.registerReceiver(
            this, screen,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        s.launch {
            app.settings.state.collect {
                o.onSettings(it)
                updateSurroundings()
            }
        }
        s.launch { app.core.state.map { it.scene }.distinctUntilChanged().collect(o::setScene) }
        engines.forEach(Engine::start)
        updateSurroundings()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = e.packageName?.toString() ?: return
        val cls = e.className?.toString() ?: return
        if (pkg == around.foregroundPackage) return
        // Dialogs, keyboards and the shade also send this event. Only real activities count.
        val info = try {
            packageManager.getActivityInfo(ComponentName(pkg, cls), 0).applicationInfo
        } catch (_: PackageManager.NameNotFoundException) {
            return
        }
        @Suppress("DEPRECATION")
        val game = info.category == ApplicationInfo.CATEGORY_GAME || info.flags and ApplicationInfo.FLAG_IS_GAME != 0
        updateSurroundings { it.copy(foregroundPackage = pkg, foregroundIsGame = game) }
    }

    private fun updateSurroundings(change: (Surroundings) -> Surroundings = { it }) {
        val o = overlay ?: return
        around = change(around).copy(
            screenOn = getSystemService(PowerManager::class.java).isInteractive,
            locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked,
            landscape = o.landscape,
            largeScreen = o.largeScreen,
            desktopMode = getSystemService(UiModeManager::class.java).currentModeType == Configuration.UI_MODE_TYPE_DESK,
        )
        island.core.send(IslandEvent.SetLimitedWidth(o.landscape && !o.largeScreen))
        island.core.send(IslandEvent.SetHidden(VisibilityPolicy.hideReasons(around, island.settings.state.value)))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onConfigurationChanged()
        updateSurroundings()
    }

    private fun perform(a: IslandActivity, action: IslandAction) {
        val app = island
        when (action) {
            IslandAction.Open -> open(a)
            IslandAction.PlayPause, IslandAction.Next, IslandAction.Previous, is IslandAction.Seek, IslandAction.AudioOutput ->
                app.media.perform(action)
            IslandAction.TorchToggle -> app.torch.toggle()
            is IslandAction.TorchLevel -> app.torch.setLevel(action.fraction)
            IslandAction.ClockToggle, IslandAction.ClockCancel, IslandAction.ClockLap ->
                (a.content as? Content.Clock)?.let { app.timers.perform(it, action) }
            IslandAction.Answer, IslandAction.HangUp, is IslandAction.Notification -> app.notifications.perform(a, action)
        }
    }

    private fun open(a: IslandActivity) {
        val intent: PendingIntent? = when {
            a.content is Content.Media -> island.media.sessionActivity()
            a.notificationKey != null -> island.notifications.contentIntent(a.notificationKey!!)
            else -> null
        }
        if (intent != null && send(intent)) return
        val launch = if (a.content is Content.Clock && a.sourcePackage == null) {
            Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.SECTION, Section.TIMERS.name)
        } else {
            a.sourcePackage?.let(packageManager::getLaunchIntentForPackage)
        } ?: return
        try {
            startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: RuntimeException) {
            Log.w(TAG, "Cannot open the app", e)
        }
    }

    private fun stopAll() {
        scope?.cancel()
        scope = null
        overlay?.let {
            unregisterReceiver(screen)
            engines.forEach(Engine::stop)
            it.detach()
        }
        overlay = null
        island.diagnostics.overlayAttached = false
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        stopAll()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }

    companion object {
        const val TAG = "GalaxyIsland"

        /** Fires another app's intent, letting it bring its own screen to the front. */
        fun send(intent: PendingIntent): Boolean = try {
            if (Build.VERSION.SDK_INT >= 34) {
                val mode =
                    if (Build.VERSION.SDK_INT >= 36) ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                    else @Suppress("DEPRECATION") ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                intent.send(ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(mode).toBundle())
            } else {
                intent.send()
            }
            true
        } catch (_: PendingIntent.CanceledException) {
            false
        }
    }
}
