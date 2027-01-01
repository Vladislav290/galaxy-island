package app.galaxyisland

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.MediaRouter2
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.graphics.scale
import androidx.core.net.toUri
import app.galaxyisland.core.Accent
import app.galaxyisland.core.Content
import app.galaxyisland.core.IslandAction
import app.galaxyisland.core.IslandActivity
import app.galaxyisland.core.Kind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Follows every app that publishes a MediaSession, with no list of supported players. It survives
 * track changes, screen lock and Bluetooth switches because it follows the session, not the player's
 * window, and re-reads the session list whenever the system reports a change.
 */
class MediaEngine(
    private val context: Context,
    private val core: IslandCore,
    private val scope: CoroutineScope,
    private val notifications: NotificationEngine,
) : Engine {
    private val manager = context.getSystemService(MediaSessionManager::class.java)
    private val component = ComponentName(context, IslandNotificationListener::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val tracked = LinkedHashMap<android.media.session.MediaSession.Token, Tracked>()
    private var current: MediaController? = null
    private var started = false

    private class Cover(val key: String, val bitmap: Bitmap?, val accent: Int)
    private var cover = Cover("", null, Accent.DEFAULT)
    private var coverJob: Job? = null
    private var coverWanted = ""

    private inner class Tracked(val controller: MediaController) : MediaController.Callback() {
        var playingSince = 0L
        var pausedAt = 0L

        override fun onPlaybackStateChanged(state: PlaybackState?) { note(); publish() }
        override fun onMetadataChanged(metadata: MediaMetadata?) = publish()
        override fun onSessionDestroyed() {
            tracked.remove(controller.sessionToken)
            publish()
        }

        fun note() {
            val now = SystemClock.elapsedRealtime()
            if (isPlaying(controller)) {
                if (playingSince == 0L) playingSince = now
                pausedAt = 0
            } else {
                if (pausedAt == 0L && playingSince != 0L) pausedAt = now
                playingSince = 0
            }
        }
    }

    private val sessions = MediaSessionManager.OnActiveSessionsChangedListener { update(it.orEmpty()) }
    private val expire = Runnable { publish() }

    override fun start() {
        if (started) return
        try {
            manager.addOnActiveSessionsChangedListener(sessions, component, handler)
            started = true
            update(manager.getActiveSessions(component))
        } catch (_: SecurityException) {
            // Notification access is off. The listener service calls start() again once it is granted.
        }
    }

    override fun stop() {
        if (!started) return
        started = false
        manager.removeOnActiveSessionsChangedListener(sessions)
        update(emptyList())
    }

    private fun update(list: List<MediaController>) {
        val tokens = list.map { it.sessionToken }.toSet()
        tracked.entries.removeAll { (token, t) ->
            (token !in tokens).also { gone -> if (gone) t.controller.unregisterCallback(t) }
        }
        for (c in list) if (c.sessionToken !in tracked) {
            val t = Tracked(c)
            tracked[c.sessionToken] = t
            c.registerCallback(t, handler)
            t.note()
        }
        publish()
    }

    private fun isPlaying(c: MediaController) = when (c.playbackState?.state) {
        PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_FAST_FORWARDING,
        PlaybackState.STATE_REWINDING, PlaybackState.STATE_SKIPPING_TO_NEXT, PlaybackState.STATE_SKIPPING_TO_PREVIOUS -> true
        else -> false
    }

    private fun pick(): Tracked? {
        val now = SystemClock.elapsedRealtime()
        val usable = tracked.values.filter { it.controller.metadata != null }
        usable.filter { it.playingSince != 0L }
            .maxWithOrNull(compareBy<Tracked> { it.controller.packageName == SOUNDCLOUD }.thenBy { it.playingSince })
            ?.let { return it }
        return usable.filter { it.pausedAt != 0L && now - it.pausedAt < KEEP_PAUSED_MS }.maxByOrNull { it.pausedAt }
    }

    private fun publish() {
        handler.removeCallbacks(expire)
        val t = pick()
        current = t?.controller
        val c = t?.controller
        val meta = c?.metadata
        if (c == null || meta == null) {
            core.remove(ID)
            return
        }
        if (t.pausedAt != 0L) handler.postDelayed(expire, KEEP_PAUSED_MS + 100)

        val title = meta.text(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: meta.text(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = meta.text(MediaMetadata.METADATA_KEY_ARTIST) ?: meta.text(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: meta.text(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE).orEmpty()
        val app = notifications.appName(c.packageName)
        if (title.isEmpty() && artist.isEmpty()) {
            core.remove(ID)
            return
        }
        loadCover(c, meta, "$title|$artist")
        val s = c.playbackState
        val actions = s?.actions ?: 0
        core.show(
            IslandActivity(
                id = ID,
                kind = Kind.MEDIA,
                content = Content.Media(
                    title = title.ifEmpty { app },
                    artist = artist,
                    playing = isPlaying(c),
                    positionMs = s?.position ?: -1,
                    positionAt = s?.lastPositionUpdateTime?.takeIf { it > 0 } ?: SystemClock.elapsedRealtime(),
                    speed = s?.playbackSpeed?.takeIf { it > 0 } ?: 1f,
                    durationMs = meta.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0),
                    canSeek = actions and PlaybackState.ACTION_SEEK_TO != 0L,
                    canNext = actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
                    canPrevious = actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L,
                    art = cover.bitmap,
                    accent = cover.accent,
                    appName = app,
                ),
                sourcePackage = c.packageName,
                startedAt = SystemClock.elapsedRealtime(),
            ),
        )
    }

    private fun MediaMetadata.text(key: String) = getText(key)?.toString()?.takeIf { it.isNotBlank() }

    /** Decodes off the main thread. The previous cover stays until the new one is ready: no flicker. */
    private fun loadCover(c: MediaController, meta: MediaMetadata, track: String) {
        val source = meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: meta.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val uri = meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI) ?: meta.getString(MediaMetadata.METADATA_KEY_ART_URI)
            ?: meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)
        // Players deliver covers late, so the key includes which image we have, not only the track.
        val key = "${c.packageName}|$track|${source?.generationId}|$uri|${notifications.mediaIconVersion(c.packageName)}"
        if (key == cover.key || key == coverWanted) return
        coverWanted = key
        coverJob?.cancel()
        coverJob = scope.launch {
            val fresh = withContext(Dispatchers.Default) {
                val b = source?.let(::shrink) ?: uri?.let(::fromUri) ?: notifications.mediaIcon(c.packageName)?.let(::shrink)
                Cover(key, b, b?.let(::accentOf) ?: Accent.DEFAULT)
            }
            cover = fresh
            publish()
        }
    }

    private fun shrink(b: Bitmap): Bitmap? = runCatching {
        val soft = if (b.config == Bitmap.Config.HARDWARE || b.config == null) b.copy(Bitmap.Config.ARGB_8888, false) else b
        val k = ART_PX.toFloat() / minOf(soft.width, soft.height)
        if (k >= 1f) soft.copy(Bitmap.Config.ARGB_8888, false)
        else soft.scale((soft.width * k).toInt().coerceAtLeast(1), (soft.height * k).toInt().coerceAtLeast(1))
    }.getOrNull()

    /** Local covers only. Web addresses are skipped: this app has no network permission by design. */
    private fun fromUri(s: String): Bitmap? {
        val uri = s.toUri()
        if (uri.scheme != "content" && uri.scheme != "android.resource") return null
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }?.let(::shrink)
        }.getOrNull()
    }

    private fun accentOf(b: Bitmap): Int {
        val small = b.scale(24, 24)
        val px = IntArray(24 * 24)
        small.getPixels(px, 0, 24, 0, 0, 24, 24)
        return Accent.from(px)
    }

    fun sessionActivity(): PendingIntent? = current?.sessionActivity

    fun perform(a: IslandAction) {
        if (a == IslandAction.AudioOutput) return chooseOutput()
        val c = current ?: return
        val t = c.transportControls
        when (a) {
            IslandAction.PlayPause -> if (isPlaying(c)) t.pause() else t.play()
            IslandAction.Next -> t.skipToNext()
            IslandAction.Previous -> t.skipToPrevious()
            is IslandAction.Seek -> {
                val d = c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0
                if (d > 0) t.seekTo((d * a.fraction).toLong())
            }
            else -> Unit
        }
    }

    private fun chooseOutput() {
        if (Build.VERSION.SDK_INT >= 34 && MediaRouter2.getInstance(context).showSystemOutputSwitcher()) return
        // No switcher (older Android, or no remote outputs): the volume panel links to the outputs.
        runCatching { context.startActivity(Intent(Settings.Panel.ACTION_VOLUME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    companion object {
        const val ID = "media"
        private const val SOUNDCLOUD = "com.soundcloud.android"
        private const val KEEP_PAUSED_MS = 3 * 60_000L
        private const val ART_PX = 256
    }
}
