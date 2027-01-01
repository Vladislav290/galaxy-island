package app.galaxyisland.core

/** Activity families. Declaration order is the default priority, highest first. */
enum class Kind {
    INCOMING_CALL, TIMER_DONE, NAVIGATION, ACTIVE_CALL, CLOCK, TORCH, MEDIA,
    CHARGING, BLUETOOTH, LIVE, SYSTEM, NOTIFICATION,
}

enum class LiveType {
    DOWNLOAD, INSTALL, DELIVERY, TAXI, RECORDING, SCREEN_RECORD, CAST, SHARE, HOTSPOT,
    WORKOUT, ALARM, EVENT, WEATHER, SPORT, GENERIC,
}

enum class ChargeSpeed { UNKNOWN, NORMAL, FAST, SUPER_FAST }
enum class ChargeEvent { CONNECTED, DISCONNECTED, FULL, LOW, POWER_SAVE_ON, POWER_SAVE_OFF }
enum class DeviceType { HEADPHONES, EARBUDS, SPEAKER, WATCH, CAR, OTHER }
enum class SystemEvent {
    SILENT, VIBRATE, RING, DND_ON, DND_OFF, WIRED_AUDIO_ON, WIRED_AUDIO_OFF, USB_DEVICE,
    DISPLAY_ON, DISPLAY_OFF, NFC_ON, NFC_OFF, HOTSPOT_ON, HOTSPOT_OFF,
}

data class ActionLabel(val index: Int, val title: String)

/**
 * What an activity shows. Images are opaque to this module (`Any?`), which keeps it free of Android
 * types and lets it run in plain JVM tests.
 */
sealed interface Content {
    data class Media(
        val title: String,
        val artist: String,
        val playing: Boolean,
        /** Position at [positionAt] (elapsedRealtime); -1 when the player does not report one. */
        val positionMs: Long,
        val positionAt: Long,
        val speed: Float,
        /** 0 when unknown, e.g. a live stream. */
        val durationMs: Long,
        val canSeek: Boolean,
        val canNext: Boolean,
        val canPrevious: Boolean,
        val art: Any?,
        val accent: Int,
        val appName: String,
    ) : Content {
        fun positionAt(nowElapsed: Long): Long {
            if (positionMs < 0) return -1
            val p = if (playing) positionMs + ((nowElapsed - positionAt) * speed).toLong() else positionMs
            return if (durationMs > 0) p.coerceIn(0, durationMs) else p.coerceAtLeast(0)
        }
    }

    data class Clock(
        val stopwatch: Boolean,
        val label: String,
        val running: Boolean,
        /** elapsedRealtime of the timer's end, or of the stopwatch's zero. Valid while running. */
        val anchor: Long,
        val frozenMs: Long,
        val totalMs: Long = 0,
        val laps: List<Long> = emptyList(),
        val finished: Boolean = false,
        /** Id of our own timer; null for a timer read from another clock app. */
        val ownId: String? = null,
        /** Set when the clock app only gives us text: shown verbatim, never extrapolated. */
        val rawText: String? = null,
        val actions: List<ActionLabel> = emptyList(),
    ) : Content {
        fun millis(nowElapsed: Long): Long = when {
            finished -> 0
            !running -> frozenMs
            stopwatch -> (nowElapsed - anchor).coerceAtLeast(0)
            else -> (anchor - nowElapsed).coerceAtLeast(0)
        }
    }

    /** [level] is 1..[maxLevel]; maxLevel is 1 when the hardware has no brightness control. */
    data class Torch(val on: Boolean, val level: Int, val maxLevel: Int) : Content

    data class Charging(
        val event: ChargeEvent,
        val percent: Int,
        val wireless: Boolean = false,
        val speed: ChargeSpeed = ChargeSpeed.UNKNOWN,
    ) : Content

    /** [battery] is null when the device does not report a level. */
    data class Bluetooth(
        val name: String,
        val connected: Boolean,
        val type: DeviceType,
        val battery: Int?,
    ) : Content

    data class Call(
        val name: String,
        val detail: String,
        val incoming: Boolean,
        /** elapsedRealtime of the call start, or null when the app does not publish it. */
        val startedAt: Long?,
        val canAnswer: Boolean,
        val canHangUp: Boolean,
        val avatar: Any?,
    ) : Content

    data class Navigation(
        val distance: String,
        val instruction: String,
        val eta: String,
        val icon: Any?,
    ) : Content

    data class Live(
        val type: LiveType,
        val title: String,
        val text: String,
        val shortText: String,
        /** 0..1, or null when there is no determinate progress. */
        val progress: Float?,
        val indeterminate: Boolean,
        /** elapsedRealtime base of a chronometer the app publishes. */
        val chronoBase: Long?,
        val countDown: Boolean,
        val icon: Any?,
        val actions: List<ActionLabel>,
    ) : Content

    data class Message(val app: String, val title: String, val text: String, val icon: Any?) : Content

    data class System(val event: SystemEvent, val detail: String = "") : Content
}

data class IslandActivity(
    val id: String,
    val kind: Kind,
    val content: Content,
    val sourcePackage: String? = null,
    /** Key of the notification behind it, for opening and for its action buttons. */
    val notificationKey: String? = null,
    val startedAt: Long = 0,
    /** Opens the large panel by itself: incoming calls and finished timers. */
    val autoExpand: Boolean = false,
    val expandable: Boolean = true,
    val transientMs: Long = 2600,
)

/** What the user asked for by touching a control inside the island. */
sealed interface IslandAction {
    data object PlayPause : IslandAction
    data object Next : IslandAction
    data object Previous : IslandAction
    data class Seek(val fraction: Float) : IslandAction
    data object AudioOutput : IslandAction
    data object TorchToggle : IslandAction
    data class TorchLevel(val fraction: Float) : IslandAction
    data object ClockToggle : IslandAction
    data object ClockCancel : IslandAction
    data object ClockLap : IslandAction
    data object Answer : IslandAction
    data object HangUp : IslandAction
    data class Notification(val index: Int) : IslandAction
    data object Open : IslandAction
}
