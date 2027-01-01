package app.galaxyisland

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import app.galaxyisland.core.IslandActivity
import app.galaxyisland.core.IslandEvent
import app.galaxyisland.core.IslandReducer
import app.galaxyisland.core.IslandSettings
import app.galaxyisland.core.IslandState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.InputStream
import java.io.OutputStream

/** Process-wide object graph. Plain constructors: the graph is small and has no variants. */
class IslandApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var settings: SettingsEngine private set
    lateinit var diagnostics: Diagnostics private set
    lateinit var core: IslandCore private set
    lateinit var timers: TimerEngine private set
    lateinit var notifications: NotificationEngine private set
    lateinit var media: MediaEngine private set
    lateinit var torch: TorchEngine private set
    lateinit var battery: BatteryEngine private set
    lateinit var bluetooth: BluetoothEngine private set
    lateinit var system: SystemEventEngine private set

    override fun onCreate() {
        super.onCreate()
        settings = SettingsEngine(this, scope)
        diagnostics = Diagnostics()
        core = IslandCore(settings.state, diagnostics)
        timers = TimerEngine(this, core)
        notifications = NotificationEngine(this, core, scope)
        media = MediaEngine(this, core, scope, notifications)
        torch = TorchEngine(this, core, scope)
        battery = BatteryEngine(this, core)
        bluetooth = BluetoothEngine(this, core)
        system = SystemEventEngine(this, core)
        scope.launch { settings.state.collect(core::onSettings) }
    }
}

val Context.island: IslandApp get() = applicationContext as IslandApp

/** A source of activities. [start] and [stop] are idempotent and run on the main thread. */
interface Engine {
    fun start()
    fun stop()
}

/**
 * Single owner of the island's state. Any thread may [send]; events are applied one by one on the
 * main thread, so there is exactly one order of events and one current state.
 */
class IslandCore(private val settings: StateFlow<IslandSettings>, private val diagnostics: Diagnostics) {
    private val handler = Handler(Looper.getMainLooper())
    private val mutable = MutableStateFlow(IslandState())
    val state: StateFlow<IslandState> = mutable.asStateFlow()
    private val tick = Runnable { send(IslandEvent.Tick) }

    fun send(event: IslandEvent) {
        if (Looper.myLooper() == handler.looper) apply(event) else handler.post { apply(event) }
    }

    fun show(a: IslandActivity) = send(IslandEvent.Upsert(a))
    fun flash(a: IslandActivity) = send(IslandEvent.ShowTransient(a))
    fun remove(id: String) = send(IslandEvent.Remove(id))

    private fun allowed(a: IslandActivity): Boolean {
        val s = settings.value
        return s.allows(a.kind) && (a.sourcePackage == null || a.sourcePackage !in s.blockedApps)
    }

    private fun apply(event: IslandEvent) {
        val e = when {
            event is IslandEvent.Upsert && !allowed(event.activity) -> IslandEvent.Remove(event.activity.id)
            event is IslandEvent.ShowTransient && !allowed(event.activity) -> return
            else -> event
        }
        val before = mutable.value
        val after = IslandReducer.reduce(before, e, SystemClock.uptimeMillis())
        if (after === before) return
        diagnostics.record(e, after)
        mutable.value = after
        handler.removeCallbacks(tick)
        after.nextTick?.let { handler.postAtTime(tick, it) }
    }

    fun onSettings(s: IslandSettings) {
        send(IslandEvent.SetPriorities(s.priorities))
        for (a in state.value.activities.values) if (!allowed(a)) remove(a.id)
    }
}

class SettingsEngine(context: Context, private val scope: CoroutineScope) {
    private object Json : Serializer<IslandSettings> {
        override val defaultValue = IslandSettings()
        override suspend fun readFrom(input: InputStream): IslandSettings =
            IslandSettings.decode(input.readBytes().decodeToString()) ?: throw CorruptionException("settings")
        override suspend fun writeTo(t: IslandSettings, output: OutputStream) = output.write(t.encode().encodeToByteArray())
    }

    private val store: DataStore<IslandSettings> = DataStoreFactory.create(
        serializer = Json,
        corruptionHandler = ReplaceFileCorruptionHandler { IslandSettings() },
        produceFile = { context.dataStoreFile("settings.json") },
    )

    val state: StateFlow<IslandSettings> = store.data.stateIn(scope, SharingStarted.Eagerly, IslandSettings())

    fun update(change: (IslandSettings) -> IslandSettings) {
        scope.launch { store.updateData { change(it).sanitized() } }
    }
}

/** In-memory log for the Diagnostics screen. Event types only: never titles, names or message text. */
class Diagnostics {
    private val lines = ArrayDeque<String>()
    var overlayAttached = false
    var listenerConnected = false
    var geometry = ""
    var frames: app.galaxyisland.core.FrameStats? = null
    var refreshRate = 60f

    fun record(e: IslandEvent, s: IslandState) {
        val name = when (e) {
            is IslandEvent.Upsert -> "update ${e.activity.kind}"
            is IslandEvent.ShowTransient -> "flash ${e.activity.kind}"
            is IslandEvent.Remove -> "remove"
            is IslandEvent.SetHidden -> "hidden ${e.reasons}"
            else -> e::class.java.simpleName.lowercase()
        }
        // Collapse runs of the same update, e.g. a download reporting every percent.
        val line = "$name → ${s.scene.presentation}"
        if (lines.lastOrNull()?.endsWith(line) == true) return
        lines.addLast("${SystemClock.uptimeMillis() / 1000}s  $line")
        if (lines.size > 60) lines.removeFirst()
    }

    fun log(): List<String> = lines.toList().asReversed()
}
