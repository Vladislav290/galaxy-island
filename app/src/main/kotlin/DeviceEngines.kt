package app.galaxyisland

import android.Manifest
import android.app.NotificationManager
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.nfc.NfcAdapter
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import androidx.core.content.ContextCompat
import app.galaxyisland.core.ChargeEvent
import app.galaxyisland.core.ChargeMath
import app.galaxyisland.core.ChargeSpeed
import app.galaxyisland.core.Content
import app.galaxyisland.core.DeviceType
import app.galaxyisland.core.IslandActivity
import app.galaxyisland.core.Kind
import app.galaxyisland.core.SystemEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.ceil

/** Follows the torch wherever it was switched on, including the quick panel. Needs no camera permission. */
class TorchEngine(private val context: Context, private val core: IslandCore, private val scope: CoroutineScope) : Engine {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var camera: String? = null
    private var maxLevel = 1
    private var level = 1
    private var on = false
    private var watcher: Job? = null

    private val callback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(id: String, enabled: Boolean) {
            if (id != camera) return
            on = enabled
            if (enabled && Build.VERSION.SDK_INT >= 33 && maxLevel > 1) {
                level = runCatching { manager.getTorchStrengthLevel(id) }.getOrDefault(level)
            }
            publish()
        }

        override fun onTorchStrengthLevelChanged(id: String, newLevel: Int) {
            if (id != camera) return
            level = newLevel
            publish()
        }
    }

    override fun start() {
        if (watcher != null) return
        try {
            camera = manager.cameraIdList.firstOrNull { id ->
                val c = manager.getCameraCharacteristics(id)
                c[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true &&
                    c[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK
            }
            camera?.let { id ->
                if (Build.VERSION.SDK_INT >= 33) {
                    val c = manager.getCameraCharacteristics(id)
                    maxLevel = c[CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL] ?: 1
                    level = c[CameraCharacteristics.FLASH_INFO_STRENGTH_DEFAULT_LEVEL] ?: 1
                }
            }
        } catch (_: CameraAccessException) {
            camera = null
        }
        manager.registerTorchCallback(callback, handler)
        // Switched off from its own panel, the torch stays there until the panel closes, so it can be
        // switched back on.
        watcher = scope.launch { core.state.collect { if (!on && it.expandedId != ID && ID in it.activities) core.remove(ID) } }
    }

    override fun stop() {
        watcher?.cancel() ?: return
        watcher = null
        manager.unregisterTorchCallback(callback)
        core.remove(ID)
    }

    private fun publish() {
        if (!on && core.state.value.expandedId != ID) return core.remove(ID)
        core.show(
            IslandActivity(ID, Kind.TORCH, Content.Torch(on, level.coerceIn(1, maxLevel), maxLevel), startedAt = SystemClock.elapsedRealtime()),
        )
    }

    fun toggle() = guarded { id ->
        if (on) manager.setTorchMode(id, false)
        else if (Build.VERSION.SDK_INT >= 33 && maxLevel > 1) manager.turnOnTorchWithStrengthLevel(id, level.coerceIn(1, maxLevel))
        else manager.setTorchMode(id, true)
    }

    fun setLevel(fraction: Float) {
        if (Build.VERSION.SDK_INT < 33 || maxLevel <= 1) return
        val wanted = ceil(fraction * maxLevel).toInt().coerceIn(1, maxLevel)
        if (on && wanted == level) return
        level = wanted
        guarded { manager.turnOnTorchWithStrengthLevel(it, wanted) }
    }

    /** The torch is unavailable while another app uses the camera or the phone is too hot. */
    private inline fun guarded(block: (String) -> Unit) {
        try {
            camera?.let(block)
        } catch (_: CameraAccessException) {
        } catch (_: IllegalArgumentException) {
        }
    }

    private companion object { const val ID = "torch" }
}

class BatteryEngine(private val context: Context, private val core: IslandCore) : Engine {
    private var started = false
    private var plugged = -1
    private var percent = -1
    private var full = false
    private var speed = ChargeSpeed.UNKNOWN
    private var connectedAt = 0L

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_BATTERY_CHANGED -> battery(i)
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    val saver = context.getSystemService(PowerManager::class.java).isPowerSaveMode
                    flash(if (saver) ChargeEvent.POWER_SAVE_ON else ChargeEvent.POWER_SAVE_OFF)
                }
            }
        }
    }

    override fun start() {
        if (started) return
        started = true
        plugged = -1
        ContextCompat.registerReceiver(
            context, receiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply { addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun stop() {
        if (!started) return
        started = false
        context.unregisterReceiver(receiver)
    }

    private fun battery(i: Intent) {
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val now = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale
        val source = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val isFull = source != 0 && (now >= 100 || i.getIntExtra(BatteryManager.EXTRA_STATUS, 0) == BatteryManager.BATTERY_STATUS_FULL)
        // Undocumented but stable extras that Android's own Settings uses for "charging rapidly".
        val s = ChargeMath.speed(ChargeMath.watts(i.getIntExtra("max_charging_current", 0), i.getIntExtra("max_charging_voltage", 0)))
        val before = percent
        val wasPlugged = plugged
        val wasFull = full
        percent = now
        plugged = source
        full = isFull
        if (wasPlugged == -1) { speed = s; return } // the first broadcast only tells the current state
        val at = SystemClock.elapsedRealtime()
        when {
            source != 0 && wasPlugged == 0 -> {
                connectedAt = at
                speed = s
                flash(if (isFull) ChargeEvent.FULL else ChargeEvent.CONNECTED)
            }
            source == 0 && wasPlugged != 0 -> flash(ChargeEvent.DISCONNECTED)
            isFull && !wasFull -> flash(ChargeEvent.FULL)
            // The charger negotiates power for a second or two. Correct the label in place.
            source != 0 && s != speed && at - connectedAt < 4000 -> { speed = s; flash(ChargeEvent.CONNECTED) }
            source == 0 && ChargeMath.crossedLow(before, now) -> flash(ChargeEvent.LOW)
        }
    }

    private fun flash(e: ChargeEvent) = core.flash(
        IslandActivity(
            "charge", Kind.CHARGING,
            Content.Charging(e, percent.coerceAtLeast(0), plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS, speed),
            expandable = false, transientMs = 3200,
        ),
    )
}

class BluetoothEngine(private val context: Context, private val core: IslandCore) : Engine {
    private var started = false
    private val levels = HashMap<String, Int>()
    private val connectedAt = HashMap<String, Long>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (!permitted()) return
            @Suppress("DEPRECATION")
            val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val now = SystemClock.elapsedRealtime()
            when (i.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    levels.remove(d.address)
                    connectedAt[d.address] = now
                    show(d, true)
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> show(d, false)
                ACTION_BATTERY -> {
                    val v = i.getIntExtra(EXTRA_BATTERY, -1)
                    if (v !in 0..100 || levels.put(d.address, v) == v) return
                    // The level arrives a few seconds after the connection: add it to that bubble.
                    if (now - (connectedAt[d.address] ?: 0) < 12_000) show(d, true)
                }
            }
        }
    }

    private fun permitted() = Build.VERSION.SDK_INT < 31 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    override fun start() {
        if (started) return
        started = true
        // Exported: these broadcasts come from the Bluetooth process, not from the system user.
        ContextCompat.registerReceiver(
            context, receiver,
            IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(ACTION_BATTERY)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    override fun stop() {
        if (!started) return
        started = false
        context.unregisterReceiver(receiver)
    }

    @Suppress("MissingPermission") // checked in permitted()
    private fun show(d: BluetoothDevice, connected: Boolean) {
        val cls = d.bluetoothClass
        val name = (if (Build.VERSION.SDK_INT >= 30) d.alias else null) ?: d.name ?: return
        val type = when (cls?.majorDeviceClass) {
            BluetoothClass.Device.Major.AUDIO_VIDEO -> when (cls.deviceClass) {
                BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER, BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO,
                BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO -> DeviceType.SPEAKER
                BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO -> DeviceType.CAR
                else -> if (name.contains("buds", true) || name.contains("pods", true)) DeviceType.EARBUDS else DeviceType.HEADPHONES
            }
            BluetoothClass.Device.Major.WEARABLE -> DeviceType.WATCH
            else -> return // keyboards, beacons and phones are not worth an animation
        }
        core.flash(
            IslandActivity(
                "bt:${d.address}", Kind.BLUETOOTH, Content.Bluetooth(name, connected, type, levels[d.address].takeIf { connected }),
                expandable = false, transientMs = 3400,
            ),
        )
    }

    private companion object {
        // Hidden in the SDK, but sent to apps that hold BLUETOOTH_CONNECT.
        const val ACTION_BATTERY = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        const val EXTRA_BATTERY = "android.bluetooth.device.extra.BATTERY_LEVEL"
    }
}

/** Ringer, Do not disturb, wired audio, USB, displays, NFC and hotspot. */
class SystemEventEngine(private val context: Context, private val core: IslandCore) : Engine {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var ringer = -1
    private var quiet = false
    private var wired = false
    private var externalDisplays = 0
    private var hotspot = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                AudioManager.RINGER_MODE_CHANGED_ACTION -> {
                    val mode = i.getIntExtra(AudioManager.EXTRA_RINGER_MODE, -1)
                    if (mode == ringer) return
                    ringer = mode
                    if (isInitialStickyBroadcast) return
                    flash(
                        when (mode) {
                            AudioManager.RINGER_MODE_SILENT -> SystemEvent.SILENT
                            AudioManager.RINGER_MODE_VIBRATE -> SystemEvent.VIBRATE
                            else -> SystemEvent.RING
                        },
                    )
                }
                NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> {
                    val now = isQuiet()
                    if (now == quiet) return
                    quiet = now
                    flash(if (now) SystemEvent.DND_ON else SystemEvent.DND_OFF)
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> flash(SystemEvent.USB_DEVICE)
                NfcAdapter.ACTION_ADAPTER_STATE_CHANGED -> when (i.getIntExtra(NfcAdapter.EXTRA_ADAPTER_STATE, 0)) {
                    NfcAdapter.STATE_ON -> flash(SystemEvent.NFC_ON)
                    NfcAdapter.STATE_OFF -> flash(SystemEvent.NFC_OFF)
                }
                ACTION_HOTSPOT -> {
                    val state = i.getIntExtra("wifi_state", 0)
                    val now = state == HOTSPOT_ENABLED
                    if (state != HOTSPOT_ENABLED && state != HOTSPOT_DISABLED || now == hotspot) return
                    hotspot = now
                    if (!isInitialStickyBroadcast) flash(if (now) SystemEvent.HOTSPOT_ON else SystemEvent.HOTSPOT_OFF)
                }
            }
        }
    }

    private val outputs = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = check()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = check()
        private fun check() {
            val now = hasWired()
            if (now == wired) return
            wired = now
            flash(if (now) SystemEvent.WIRED_AUDIO_ON else SystemEvent.WIRED_AUDIO_OFF)
        }
    }

    private val screens = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = check()
        override fun onDisplayRemoved(id: Int) = check()
        override fun onDisplayChanged(id: Int) = Unit
        private fun check() {
            val now = countExternal()
            if (now == externalDisplays) return
            val more = now > externalDisplays
            externalDisplays = now
            flash(if (more) SystemEvent.DISPLAY_ON else SystemEvent.DISPLAY_OFF)
        }
    }

    private fun isQuiet() = notifications.currentInterruptionFilter.let {
        it != NotificationManager.INTERRUPTION_FILTER_ALL && it != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }

    private fun hasWired() = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
    }

    /** Presentation displays only; a Fold's second panel is not an external screen. */
    private fun countExternal() = displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).count { it.displayId != Display.DEFAULT_DISPLAY }

    override fun start() {
        if (started) return
        started = true
        quiet = isQuiet()
        wired = hasWired()
        externalDisplays = countExternal()
        ringer = audio.ringerMode
        ContextCompat.registerReceiver(
            context, receiver,
            IntentFilter().apply {
                addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
                addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED)
                addAction(ACTION_HOTSPOT)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        audio.registerAudioDeviceCallback(outputs, handler)
        displays.registerDisplayListener(screens, handler)
    }

    override fun stop() {
        if (!started) return
        started = false
        context.unregisterReceiver(receiver)
        audio.unregisterAudioDeviceCallback(outputs)
        displays.unregisterDisplayListener(screens)
    }

    private fun flash(e: SystemEvent) =
        core.flash(IslandActivity("sys:${e.name.substringBefore('_')}", Kind.SYSTEM, Content.System(e), expandable = false, transientMs = 2200))

    private companion object {
        const val ACTION_HOTSPOT = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        const val HOTSPOT_DISABLED = 11
        const val HOTSPOT_ENABLED = 13
    }
}
