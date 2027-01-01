package app.galaxyisland.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class AppRule { AUTO, ALWAYS_SHOW, ALWAYS_HIDE }

/** All user preferences. Stored, exported and imported as the same JSON. */
@Serializable
data class IslandSettings(
    val enabled: Boolean = true,
    val idle: IdleStyle = IdleStyle.CAPSULE,
    val widthScale: Float = 1f,
    val heightScale: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val topMargin: Float = 4f,
    val animationSpeed: Float = 1f,
    /** 0 = off, 1 = light, 2 = medium, 3 = strong. */
    val haptics: Int = 2,
    val media: Boolean = true,
    val coloredWave: Boolean = true,
    val clock: Boolean = true,
    val torch: Boolean = true,
    val charging: Boolean = true,
    val bluetooth: Boolean = true,
    val calls: Boolean = true,
    val navigation: Boolean = true,
    val live: Boolean = true,
    val system: Boolean = true,
    /** Off by default: One UI already shows pop-up notifications. */
    val messages: Boolean = false,
    val hideContentOnLock: Boolean = true,
    val blockedApps: Set<String> = emptySet(),
    val appRules: Map<String, AppRule> = emptyMap(),
    val hideInGames: Boolean = true,
    val hideInFullscreen: Boolean = true,
    val hideInLandscape: Boolean = true,
    val hideOnLock: Boolean = false,
    /** Lower frame rate for the sound wave while power saving is on. */
    val saverReducesMotion: Boolean = true,
    val priorities: List<Kind> = Kind.entries,
) {
    val adjustments get() = Adjustments(widthScale, heightScale, offsetX, offsetY, topMargin)

    fun allows(kind: Kind): Boolean = when (kind) {
        Kind.INCOMING_CALL, Kind.ACTIVE_CALL -> calls
        Kind.TIMER_DONE, Kind.CLOCK -> clock
        Kind.NAVIGATION -> navigation
        Kind.TORCH -> torch
        Kind.MEDIA -> media
        Kind.CHARGING -> charging
        Kind.BLUETOOTH -> bluetooth
        Kind.LIVE -> live
        Kind.SYSTEM -> system
        Kind.NOTIFICATION -> messages
    }

    /** Brings imported or hand-edited values back into the supported range. */
    fun sanitized(): IslandSettings = copy(
        widthScale = widthScale.orDefault(1f).coerceIn(0.6f, 1.5f),
        heightScale = heightScale.orDefault(1f).coerceIn(0.8f, 1.4f),
        offsetX = offsetX.orDefault(0f).coerceIn(-60f, 60f),
        offsetY = offsetY.orDefault(0f).coerceIn(-12f, 40f),
        topMargin = topMargin.orDefault(4f).coerceIn(0f, 16f),
        animationSpeed = animationSpeed.orDefault(1f).coerceIn(0.5f, 2f),
        haptics = haptics.coerceIn(0, 3),
        priorities = (priorities + Kind.entries).distinct(),
    )

    private fun Float.orDefault(d: Float) = if (isFinite()) this else d

    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true; coerceInputValues = true }

        /** Returns null when [text] is not a settings file. */
        fun decode(text: String): IslandSettings? =
            runCatching { json.decodeFromString(serializer(), text).sanitized() }.getOrNull()
    }
}

/** Current surroundings, as far as they decide whether the island may be visible. */
data class Surroundings(
    val screenOn: Boolean = true,
    val locked: Boolean = false,
    val foregroundPackage: String? = null,
    val foregroundIsGame: Boolean = false,
    val fullscreen: Boolean = false,
    val landscape: Boolean = false,
    /** Unfolded Fold or tablet: wide enough to keep the island in landscape. */
    val largeScreen: Boolean = false,
    val desktopMode: Boolean = false,
)

object VisibilityPolicy {
    fun hideReasons(w: Surroundings, s: IslandSettings): Set<HideReason> = buildSet {
        if (!s.enabled) add(HideReason.APP_RULE)
        if (!w.screenOn) add(HideReason.SCREEN_OFF)
        if (w.desktopMode) add(HideReason.DESKTOP)
        if (w.locked) {
            // On the lock screen the app underneath is irrelevant.
            if (s.hideOnLock) add(HideReason.LOCKED)
            return@buildSet
        }
        when (w.foregroundPackage?.let { s.appRules[it] } ?: AppRule.AUTO) {
            AppRule.ALWAYS_HIDE -> add(HideReason.APP_RULE)
            AppRule.ALWAYS_SHOW -> Unit
            AppRule.AUTO -> {
                if (w.foregroundIsGame && s.hideInGames) add(HideReason.GAME)
                if (w.fullscreen && s.hideInFullscreen) add(HideReason.FULLSCREEN)
                if (w.landscape && !w.largeScreen && s.hideInLandscape) add(HideReason.LANDSCAPE)
            }
        }
    }
}
