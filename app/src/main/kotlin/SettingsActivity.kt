package app.galaxyisland

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.galaxyisland.core.AppRule
import app.galaxyisland.core.ChargeEvent
import app.galaxyisland.core.ChargeSpeed
import app.galaxyisland.core.Content
import app.galaxyisland.core.DeviceType
import app.galaxyisland.core.GeometryEngine
import app.galaxyisland.core.IdleStyle
import app.galaxyisland.core.IslandActivity
import app.galaxyisland.core.IslandSettings
import app.galaxyisland.core.Kind
import app.galaxyisland.core.Presentation
import app.galaxyisland.core.Scene
import app.galaxyisland.core.TimeText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

enum class Section(@param:StringRes val title: Int) {
    APPEARANCE(R.string.s_appearance), CALIBRATION(R.string.s_calibration), ANIMATION(R.string.s_animation),
    ACTIVITIES(R.string.s_activities), MUSIC(R.string.s_music), TORCH(R.string.torch), TIMERS(R.string.s_timers),
    NOTIFICATIONS(R.string.s_notifications), APPS(R.string.s_apps), POWER(R.string.s_power),
    PERMISSIONS(R.string.s_permissions), DIAGNOSTICS(R.string.s_diagnostics), ABOUT(R.string.s_about),
}

class SettingsActivity : ComponentActivity() {
    private var requested by mutableStateOf<Section?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) requested = section(intent)
        setContent {
            IslandTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Root(requested) { requested = null }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        requested = section(intent)
    }

    private fun section(i: Intent) = i.getStringExtra(SECTION)?.let { name -> Section.entries.firstOrNull { it.name == name } }

    companion object { const val SECTION = "section" }
}

@Composable
private fun IslandTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) {
        darkColorScheme(
            primary = Color(0xFF5B9BFF), onPrimary = Color.Black, background = Color.Black, onBackground = Color(0xFFF5F5F7),
            surface = Color(0xFF17171A), onSurface = Color(0xFFF5F5F7), onSurfaceVariant = Color(0xFF9D9DA6),
            outlineVariant = Color(0xFF2A2A2E), surfaceVariant = Color(0xFF26262A),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF0B62E0), onPrimary = Color.White, background = Color(0xFFF6F6F8), onBackground = Color(0xFF111114),
            surface = Color.White, onSurface = Color(0xFF111114), onSurfaceVariant = Color(0xFF65656E),
            outlineVariant = Color(0xFFE8E8EC), surfaceVariant = Color(0xFFECECF0),
        )
    }
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
private fun Root(requested: Section?, consumed: () -> Unit) {
    var section by rememberSaveable { mutableStateOf<Section?>(null) }
    LaunchedEffect(requested) { if (requested != null) { section = requested; consumed() } }
    BackHandler(section != null) { section = null }
    val app = LocalContext.current.island
    val s by app.settings.state.collectAsStateWithLifecycle()
    val set: ((IslandSettings) -> IslandSettings) -> Unit = app.settings::update

    AnimatedContent(
        section,
        transitionSpec = {
            val dir = if (targetState != null) 1 else -1
            (fadeIn() + slideInHorizontally { it / 10 * dir }) togetherWith fadeOut()
        },
        label = "section",
    ) { current ->
        when (current) {
            null -> Home(s, set) { section = it }
            Section.APPEARANCE -> Page(current) { Appearance(s, set) }
            Section.CALIBRATION -> Page(current) { Calibration(s, set) }
            Section.ANIMATION -> Page(current) { Animation(s, set) }
            Section.ACTIVITIES -> Page(current) { Activities(s, set) }
            Section.MUSIC -> Page(current) { Music(s, set) }
            Section.TORCH -> Page(current) { Torch(s, set) }
            Section.TIMERS -> Page(current) { Timers(s, set) }
            Section.NOTIFICATIONS -> Page(current) { Notifications(s, set) }
            Section.APPS -> Apps(s, set)
            Section.POWER -> Page(current) { Power(s, set) }
            Section.PERMISSIONS -> Page(current) { Permissions() }
            Section.DIAGNOSTICS -> Page(current) { DiagnosticsPage() }
            Section.ABOUT -> Page(current) { About(set) }
        }
    }
}

// region building blocks

@Composable
private fun Title(text: String) = Text(
    text,
    Modifier.padding(start = 24.dp, end = 24.dp, top = 56.dp, bottom = 20.dp).semantics { heading() },
    fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.SemiBold,
)

@Composable
private fun Page(section: Section, content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize(), Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 640.dp).fillMaxSize().verticalScroll(rememberScrollState()).statusBarsPadding().navigationBarsPadding()
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Title(stringResource(section.title))
            content()
        }
    }
}

@Composable
private fun Group(content: @Composable ColumnScope.() -> Unit) = Surface(
    Modifier.fillMaxWidth().padding(horizontal = 12.dp), shape = RoundedCornerShape(26.dp), color = MaterialTheme.colorScheme.surface,
) { Column(content = content) }

@Composable
private fun Line() = HorizontalDivider(Modifier.padding(horizontal = 22.dp), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
private fun Note(text: String) = Text(
    text, Modifier.padding(horizontal = 28.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, lineHeight = 20.sp,
)

@Composable
private fun Labels(title: String, detail: String?, modifier: Modifier = Modifier) = Column(modifier) {
    Text(title, fontSize = 17.sp, lineHeight = 22.sp)
    if (!detail.isNullOrEmpty()) {
        Text(detail, Modifier.padding(top = 2.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, lineHeight = 19.sp)
    }
}

@Composable
private fun Toggle(title: String, value: Boolean, detail: String? = null, change: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(value, role = Role.Switch, onValueChange = change).heightIn(min = 64.dp).padding(horizontal = 22.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Labels(title, detail, Modifier.weight(1f).padding(end = 16.dp))
    Switch(value, onCheckedChange = null)
}

@Composable
private fun Item(title: String, detail: String? = null, trailing: String? = null, click: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClick = click).heightIn(min = 60.dp).padding(horizontal = 22.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Labels(title, detail, Modifier.weight(1f))
    if (trailing != null) Text(trailing, Modifier.padding(start = 12.dp), color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
}

@Composable
private fun Value(
    title: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int, format: (Float) -> String, change: (Float) -> Unit,
) = Column(Modifier.padding(horizontal = 22.dp, vertical = 12.dp)) {
    Row {
        Text(title, Modifier.weight(1f), fontSize = 17.sp)
        Text(format(value), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp)
    }
    // Follow the finger directly; the stored value arrives a little later through DataStore.
    var dragged by remember { mutableStateOf<Float?>(null) }
    Slider(dragged ?: value, { dragged = it; change(it) }, valueRange = range, steps = steps, onValueChangeFinished = { dragged = null })
}

@Composable
private fun Choice(title: String, selected: Boolean, detail: String? = null, click: () -> Unit) = Row(
    Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = click).heightIn(min = 60.dp).padding(horizontal = 22.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Labels(title, detail, Modifier.weight(1f))
    Box(
        Modifier.size(22.dp).clip(RoundedCornerShape(11.dp))
            .background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant),
        Alignment.Center,
    ) { if (selected) Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(MaterialTheme.colorScheme.onPrimary)) }
}

private fun percent(v: Float) = "${Math.round(v * 100)}%"
private fun dp(v: Float) = String.format(Locale.getDefault(), "%+.1f dp", v)

// endregion
// region preview

private enum class Demo(@param:StringRes val title: Int) {
    IDLE(R.string.demo_idle), MUSIC(R.string.s_music), SPLIT(R.string.demo_split), PLAYER(R.string.demo_player),
    TIMER(R.string.timer), CHARGE(R.string.demo_charge), TORCH(R.string.torch), BUDS(R.string.demo_buds), ROUTE(R.string.demo_route);

    fun scene(c: Context, now: Long): Scene {
        val media = IslandActivity(
            "media", Kind.MEDIA,
            Content.Media(c.getString(R.string.demo_song), c.getString(R.string.demo_artist), true, 42_000, now, 1f, 201_000, true, true, true, null, 0xFFFF7A45.toInt(), ""),
        )
        val timer = IslandActivity("timer", Kind.CLOCK, Content.Clock(false, "", true, now + 299_000, 0, 300_000, ownId = "demo"))
        return when (this) {
            IDLE -> Scene(Presentation.IDLE)
            MUSIC -> Scene(Presentation.COMPACT, media)
            SPLIT -> Scene(Presentation.SPLIT, timer, media)
            PLAYER -> Scene(Presentation.EXPANDED, media)
            TIMER -> Scene(Presentation.EXPANDED, timer)
            CHARGE -> Scene(Presentation.TRANSIENT, IslandActivity("charge", Kind.CHARGING, Content.Charging(ChargeEvent.CONNECTED, 64, speed = ChargeSpeed.SUPER_FAST)))
            TORCH -> Scene(Presentation.EXPANDED, IslandActivity("torch", Kind.TORCH, Content.Torch(true, 3, 5)))
            BUDS -> Scene(Presentation.TRANSIENT, IslandActivity("bt", Kind.BLUETOOTH, Content.Bluetooth("Galaxy Buds", true, DeviceType.EARBUDS, 82)))
            ROUTE -> Scene(Presentation.EXPANDED, IslandActivity("nav", Kind.NAVIGATION, Content.Navigation(c.getString(R.string.demo_distance), c.getString(R.string.demo_street), c.getString(R.string.demo_eta), null)))
        }
    }
}

/** The real renderer with sample content, so size, position and speed are seen exactly as they will be. */
@Composable
private fun Preview(s: IslandSettings) {
    val context = LocalContext.current
    var demo by rememberSaveable { mutableStateOf(Demo.MUSIC) }
    val height by animateDpAsState(if (demo == Demo.TORCH) 340.dp else 212.dp, label = "preview")
    Column {
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(height).clip(RoundedCornerShape(26.dp))
                .background(if (isSystemInDarkTheme()) Color(0xFF3B4453) else Color(0xFFC9D3E2)),
        ) {
            androidx.compose.foundation.layout.BoxWithConstraints {
                val width = with(LocalDensity.current) { maxWidth.toPx() }
                AndroidView(
                    factory = { IslandView(it) },
                    modifier = Modifier.fillMaxSize(),
                    update = { v ->
                        val real = ScreenProbe.read(context)
                        // Same screen, moved into the card: horizontal positions shrink with its width.
                        val m = GeometryEngine.metrics(real, s.adjustments)
                        val k = width / real.widthPx
                        v.configure(
                            m.copy(
                                screenWidth = width, pt = m.pt * k, anchorX = m.anchorX * k, top = m.top * k + 4 * m.pt, baseHeight = m.baseHeight * k,
                                idleWidth = m.idleWidth * k, edgeMargin = m.edgeMargin * k, gap = m.gap * k,
                            ),
                            s.idle, s.animationSpeed, s.coloredWave, false,
                        )
                        val scene = demo.scene(context, android.os.SystemClock.elapsedRealtime())
                        if (v.tag != demo) { v.tag = demo; v.setScene(scene) }
                    },
                )
            }
        }
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (d in Demo.entries) {
                val on = d == demo
                Text(
                    stringResource(d.title),
                    Modifier.clip(RoundedCornerShape(20.dp))
                        .background(if (on) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.surfaceVariant)
                        .selectable(on, role = Role.Tab) { demo = d }.padding(horizontal = 16.dp, vertical = 12.dp),
                    color = if (on) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurface, fontSize = 14.sp,
                )
            }
        }
    }
}

// endregion
// region pages

@Composable
private fun Home(s: IslandSettings, set: ((IslandSettings) -> IslandSettings) -> Unit, open: (Section) -> Unit) {
    val context = LocalContext.current
    var ready by remember { mutableStateOf(true) }
    LifecycleResumeEffect(Unit) {
        ready = Access.accessibility(context) && Access.notifications(context)
        onPauseOrDispose {}
    }
    Box(Modifier.fillMaxSize(), Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 640.dp).fillMaxSize().verticalScroll(rememberScrollState()).statusBarsPadding().navigationBarsPadding().padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Title(stringResource(R.string.app_name))
            if (!ready) Group {
                Column(Modifier.padding(22.dp)) {
                    Labels(stringResource(R.string.setup_title), stringResource(R.string.setup_detail))
                    Spacer(Modifier.height(14.dp))
                    Button({ open(Section.PERMISSIONS) }) { Text(stringResource(R.string.setup_button)) }
                }
            }
            Group { Toggle(stringResource(R.string.enabled), s.enabled) { v -> set { it.copy(enabled = v) } } }
            Preview(s)
            for (group in listOf(
                listOf(Section.APPEARANCE, Section.CALIBRATION, Section.ANIMATION),
                listOf(Section.ACTIVITIES, Section.MUSIC, Section.TORCH, Section.TIMERS, Section.NOTIFICATIONS),
                listOf(Section.APPS, Section.POWER),
                listOf(Section.PERMISSIONS, Section.DIAGNOSTICS, Section.ABOUT),
            )) Group {
                group.forEachIndexed { i, x ->
                    if (i > 0) Line()
                    Item(stringResource(x.title)) { open(x) }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.Appearance(s: IslandSettings, set: ((IslandSettings) -> IslandSettings) -> Unit) {
    Preview(s)
    Group {
        Value(stringResource(R.string.width), s.widthScale, 0.6f..1.5f, 0, ::percent) { v -> set { it.copy(widthScale = v) } }
        Line()
        Value(stringResource(R.string.height), s.heightScale, 0.8f..1.4f, 0, ::percent) { v -> set { it.copy(heightScale = v) } }
    }
    Note(stringResource(R.string.idle_title))
    Group {
        Choice(stringResource(R.string.idle_capsule), s.idle == IdleStyle.CAPSULE) { set { it.copy(idle = IdleStyle.CAPSULE) } }
        Line()
        Choice(stringResource(R.string.idle_camera), s.idle == IdleStyle.CAMERA_ONLY) { set { it.copy(idle = IdleStyle.CAMERA_ONLY) } }
        Line()
        Choice(stringResource(R.string.idle_hidden), s.idle == IdleStyle.HIDDEN) { set { it.copy(idle = IdleStyle.HIDDEN) } }
    }
}

@Composable
private fun ColumnScope.Calibration(s: IslandSettings, set: ((IslandSettings) -> IslandSettings) -> Unit) {
    val context = LocalContext.current
    val hole = remember { ScreenProbe.read(context).hole }
    Group {
        Column(Modifier.padding(horizontal = 22.dp, vertical = 16.dp)) {
            Labels(
                stringResource(if (hole != null) R.string.camera_found else R.string.camera_missing),
                stringResource(if (hole != null) R.string.camera_found_detail else R.string.camera_missing_detail),
            )
        }
    }
    Group {
        Value(stringResource(R.string.offset_x), s.offsetX, -60f..60f, 0, ::dp) { v -> set { it.copy(offsetX = v) } }
        Line()
        Value(stringResource(R.string.offset_y), s.offsetY, -12f..40f, 0, ::dp) { v -> set { it.copy(offsetY = v) } }
        Line()
        Value(stringResource(R.string.top_margin), s.topMargin, 0f..16f, 0, ::dp) { v -> set { it.copy(topMargin = v) } }
        Line()
        Value(stringResource(R.string.width), s.widthScale, 0.6f..1.5f, 0, ::percent) { v -> set { it.copy(widthScale = v) } }
        Line()
        Value(stringResource(R.string.height), s.heightScale, 0.8f..1.4f, 0, ::percent) { v -> set { it.copy(heightScale = v) } }
        Line()
        Item(stringResource(R.string.auto_calibrate)) {
            set { it.copy(offsetX = 0f, offsetY = 0f, topMargin = 4f, widthScale = 1f, heightScale = 1f) }
        }
    }
    Note(stringResource(R.string.calibration_note))
}

@Composable
private fun ColumnScope.Animation(s: IslandSettings, set: ((IslandSettings) -> IslandSettings) -> Unit) {
    Preview(s)
    Group { Value(stringResource(R.string.speed), s.animationSpeed, 0.5f..2f, 0, { String.format(Locale.getDefault(), "%.1f×", it) }) { v -> set { it.copy(animationSpeed = v) } } }
    Note(stringResource(R.string.haptics))
    Group {
        listOf(R.string.haptics_off, R.string.haptics_light, R.string.haptics_medium, R.string.haptics_strong).forEachIndexed { i, t ->
            if (i > 0) Line()
            Choice(stringResource(t), s.haptics == i) { set { it.copy(haptics = i) } }
        }
    }
}

@StringRes
private fun kindName(k: Kind) = when (k) {
    Kind.INCOMING_CALL -> R.string.k_incoming
    Kind.TIMER_DONE -> R.string.k_timer_done
    Kind.NAVIGATION -> R.string.k_navigation
    Kind.ACTIVE_CALL -> R.string.k_active_call
    Kind.CLOCK -> R.string.k_clock
    Kind.TORCH -> R.string.torch
    Kind.MEDIA -> R.string.s_music
    Kind.CHARGING -> R.string.k_charging
    Kind.BLUETOOTH -> R.string.k_bluetooth
    Kind.LIVE -> R.string.k_live
    Kind.SYSTEM -> R.string.k_system
    Kind.NOTIFICATION -> R.string.s_notifications
}

@Composable
private fun ColumnScope.Activities(s: IslandSettings, set: ((IslandSettings) -> IslandSettings) -> Unit) {
    Group {
        Toggle(stringResource(R.string.a_calls), s.calls) { v -> set { it.copy(calls = v) } }; Line()
        Toggle(stringResource(R.string.k_navigation), s.navigation, stringResource(R.string.a_navigation_detail)) { v -> set { it.copy(navigation = v) } }; Line()
        Toggle(stringResource(R.string.k_live), s.live, stringResource(R.string.a_live_detail)) { v -> set { it.copy(live = v) } }; Line()
        Toggle(stringResource(R.string.k_charging), s.charging) { v -> set { it.copy(charging = v) } }; Line()
        Toggle(stringResource(R.string.k_bluetooth), s.bluetooth) { v -> set { it.copy(bluetooth = v) } }; Line()
        Toggle(stringResource(R.string.k_system), s.system, stringResource(R.string.a_system_detail)) { v -> set { it.copy(system = v) } }
    }
    Note(stringResource(R.string.priority_note))
    Group {
        s.priorities.forEachIndexed { i, k ->
            if (i > 0) Line()
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 22.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${i + 1}", Modifier.width(32.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(kindName(k)), Modifier.weight(1f), fontSize = 17.sp)
                fun move(by: Int) = set { old ->
                    val at = old.priorities.indexOf(k)
                    if (at + by !in old.priorities.indices) old
                    else old.copy(priorities = old.priorities.toMutableList().apply { add(at + by, removeAt(at)) })
                }
                val up = stringResource(R.string.move_up)
                val down = stringResource(R.string.move_down)
                TextButton({ move(-1) }, Modifier.semantics { this[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription] = listOf(up) }, enabled = i > 0) { Text("↑", fontSize = 18.sp) }
                TextButton({ move(1) }, Modifier.semantics { this[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription] = listOf(down) }, enabled = i < s.priorities.lastIndex) { Text("↓", fontSize = 18.sp) }
            }
        }
    }
}

@Composable
private fun ColumnScope.Music(s: IslandSettings, set: ((IslandSettings) -> IslandSettings) -> Unit) {
    Group {
        Toggle(stringResource(R.string.show_in_island), s.media) { v -> set { it.copy(media = v) } }; Line()
        Toggle(stringResource(R.string.colored_wave), s.coloredWave, stringResource(R.string.colored_wave_detail)) { v -> set { it.copy(coloredWave = v) } }
    }
    Note(stringResource(R.string.music_note))
}

@Composable
private fun ColumnScope.Torch(s: IslandSettings, set: ((IslandSettings) -> IslandSettings) -> Unit) {
    val app = LocalContext.current.island
    Group {
        Toggle(stringResource(R.string.show_in_island), s.torch) { v -> set { it.copy(torch = v) } }; Line()
        Item(stringResource(R.string.torch_toggle)) { app.torch.toggle() }
    }
    Note(stringResource(R.string.torch_note))
}

@Composable
private fun ColumnScope.Timers(s: IslandSettings, set: ((IslandSettings) -> IslandSettings) -> Unit) {
    val engine = LocalContext.current.island.timers
    val clock by engine.state.collectAsStateWithLifecycle()
    val now by produceState(engine.now(), clock) {
        while (true) { value = engine.now(); delay(100) }
    }
    Group { Toggle(stringResource(R.string.show_in_island), s.clock) { v -> set { it.copy(clock = v) } } }
    Note(stringResource(R.string.new_timer))
    Group {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 10.dp)) {
            for (m in listOf(1, 3, 5, 10, 15, 30, 60)) TextButton({ engine.startTimer(m * 60_000L) }) { Text(stringResource(R.string.minutes, m)) }
        }
        Line()
        var custom by rememberSaveable { mutableStateOf("") }
        Row(Modifier.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                custom, { v -> custom = v.filter { it.isDigit() || it == ':' }.take(8) }, Modifier.weight(1f).padding(end = 12.dp),
                singleLine = true, label = { Text(stringResource(R.string.custom_time)) },
            )
            val ms = app.galaxyisland.core.ClockAdapter.parseTime(custom) ?: custom.toLongOrNull()?.takeIf { it <= 1440 }?.times(60_000)
            Button({ engine.startTimer(ms!!); custom = "" }, enabled = ms != null && ms > 0) { Text(stringResource(R.string.start)) }
        }
    }
    if (clock.timers.isNotEmpty()) Group {
        clock.timers.forEachIndexed { i, t ->
            if (i > 0) Line()
            Row(Modifier.padding(start = 22.dp, end = 10.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(TimeText.format(t.remaining(now), roundUp = true), Modifier.weight(1f), fontSize = 28.sp, fontWeight = FontWeight.Light)
                if (!t.finished) TextButton({ engine.toggleTimer(t.id) }) { Text(stringResource(if (t.running) R.string.pause else R.string.resume)) }
                TextButton({ engine.cancelTimer(t.id) }) { Text(stringResource(if (t.finished) R.string.stop else R.string.cancel)) }
            }
        }
    }
    Note(stringResource(R.string.stopwatch))
    Group {
        val w = clock.stopwatch
        Row(Modifier.padding(start = 22.dp, end = 10.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(TimeText.format(w.elapsed(now)), Modifier.weight(1f), fontSize = 28.sp, fontWeight = FontWeight.Light)
            TextButton(engine::toggleStopwatch) { Text(stringResource(if (w.running) R.string.pause else if (w.active) R.string.resume else R.string.start)) }
            if (w.running) TextButton(engine::lapStopwatch) { Text(stringResource(R.string.lap)) }
            else if (w.active) TextButton(engine::resetStopwatch) { Text(stringResource(R.string.reset)) }
        }
        w.laps.withIndex().reversed().take(30).forEach { (i, at) ->
            Line()
            Row(Modifier.padding(horizontal = 22.dp, vertical = 12.dp)) {
                Text(stringResource(R.string.lap_n, i + 1), Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(TimeText.format(at - (w.laps.getOrNull(i - 1) ?: 0)))
            }
        }
    }
    Note(stringResource(R.string.timers_note))
}

@Composable
private fun ColumnScope.Notifications(s: IslandSettings, set: ((IslandSettings) -> IslandSettings) -> Unit) {
    Group {
        Toggle(stringResource(R.string.show_messages), s.messages, stringResource(R.string.show_messages_detail)) { v -> set { it.copy(messages = v) } }; Line()
        Toggle(stringResource(R.string.hide_content), s.hideContentOnLock, stringResource(R.string.hide_content_detail)) { v -> set { it.copy(hideContentOnLock = v) } }
    }
    Note(stringResource(R.string.privacy_note))
}

private class AppInfo(val pkg: String, val name: String)

@Composable
private fun Apps(s: IslandSettings, set: ((IslandSettings) -> IslandSettings) -> Unit) {
    val context = LocalContext.current
    val apps by produceState(emptyList<AppInfo>()) {
        value = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { AppInfo(it.activityInfo.packageName, it.loadLabel(pm).toString()) }.distinctBy { it.pkg }.sortedBy { it.name.lowercase() }
        }
    }
    var query by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<AppInfo?>(null) }
    val shown = apps.filter { query.isBlank() || it.name.contains(query, true) }
    Box(Modifier.fillMaxSize(), Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = 640.dp).fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            item { Title(stringResource(R.string.s_apps)) }
            item {
                Group {
                    Toggle(stringResource(R.string.hide_games), s.hideInGames) { v -> set { it.copy(hideInGames = v) } }; Line()
                    Toggle(stringResource(R.string.hide_fullscreen), s.hideInFullscreen) { v -> set { it.copy(hideInFullscreen = v) } }; Line()
                    Toggle(stringResource(R.string.hide_landscape), s.hideInLandscape) { v -> set { it.copy(hideInLandscape = v) } }; Line()
                    Toggle(stringResource(R.string.hide_lock), s.hideOnLock) { v -> set { it.copy(hideOnLock = v) } }
                }
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), singleLine = true, label = { Text(stringResource(R.string.search_apps)) })
            }
            items(shown, key = { it.pkg }) { a ->
                val rule = s.appRules[a.pkg] ?: AppRule.AUTO
                val blocked = a.pkg in s.blockedApps
                val detail = listOfNotNull(
                    if (rule != AppRule.AUTO) stringResource(ruleName(rule)) else null,
                    if (blocked) stringResource(R.string.source_blocked) else null,
                ).joinToString(" · ")
                Item(a.name, detail) { editing = a }
            }
        }
    }
    editing?.let { a ->
        val rule = s.appRules[a.pkg] ?: AppRule.AUTO
        AlertDialog(
            onDismissRequest = { editing = null },
            confirmButton = { TextButton({ editing = null }) { Text(stringResource(R.string.done)) } },
            title = { Text(a.name) },
            text = {
                Column {
                    for (r in AppRule.entries) Choice(stringResource(ruleName(r)), r == rule) {
                        set { it.copy(appRules = if (r == AppRule.AUTO) it.appRules - a.pkg else it.appRules + (a.pkg to r)) }
                    }
                    Toggle(stringResource(R.string.allow_source), a.pkg !in s.blockedApps, stringResource(R.string.allow_source_detail)) { v ->
                        set { it.copy(blockedApps = if (v) it.blockedApps - a.pkg else it.blockedApps + a.pkg) }
                    }
                }
            },
        )
    }
}

@StringRes
private fun ruleName(r: AppRule) = when (r) {
    AppRule.AUTO -> R.string.rule_auto
    AppRule.ALWAYS_SHOW -> R.string.rule_show
    AppRule.ALWAYS_HIDE -> R.string.rule_hide
}

@Composable
private fun ColumnScope.Power(s: IslandSettings, set: ((IslandSettings) -> IslandSettings) -> Unit) {
    val context = LocalContext.current
    Group {
        Toggle(stringResource(R.string.saver_motion), s.saverReducesMotion, stringResource(R.string.saver_motion_detail)) { v -> set { it.copy(saverReducesMotion = v) } }; Line()
        Item(stringResource(R.string.battery_settings), stringResource(R.string.battery_settings_detail)) { context.open(Access.details(context)) }
    }
    Note(stringResource(R.string.power_note))
}

@Composable
private fun ColumnScope.Permissions() {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { version++; onPauseOrDispose {} }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { version++ }

    @Composable
    fun Row(@StringRes title: Int, @StringRes detail: Int, granted: Boolean, click: () -> Unit) =
        Item(stringResource(title), stringResource(detail), stringResource(if (granted) R.string.granted else R.string.allow), click)

    androidx.compose.runtime.key(version) {
        Note(stringResource(R.string.required))
        Group {
            Row(R.string.p_accessibility, R.string.p_accessibility_detail, Access.accessibility(context)) { context.open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            Line()
            Row(R.string.p_notifications, R.string.p_notifications_detail, Access.notifications(context)) { context.open(Access.listenerIntent(context)) }
        }
        if (Build.VERSION.SDK_INT >= 33) Group {
            Item(stringResource(R.string.p_restricted), stringResource(R.string.p_restricted_detail)) { context.open(Access.details(context)) }
        }
        Note(stringResource(R.string.optional))
        Group {
            if (Build.VERSION.SDK_INT >= 31) {
                Row(R.string.k_bluetooth, R.string.p_bluetooth_detail, Access.has(context, Manifest.permission.BLUETOOTH_CONNECT)) { ask.launch(Manifest.permission.BLUETOOTH_CONNECT) }
                Line()
            }
            Row(R.string.p_calls, R.string.p_calls_detail, Access.has(context, Manifest.permission.ANSWER_PHONE_CALLS)) { ask.launch(Manifest.permission.ANSWER_PHONE_CALLS) }
            if (Build.VERSION.SDK_INT >= 33) {
                Line()
                Row(R.string.p_post, R.string.p_post_detail, Access.has(context, Manifest.permission.POST_NOTIFICATIONS)) { ask.launch(Manifest.permission.POST_NOTIFICATIONS) }
            }
        }
        Note(stringResource(R.string.no_internet))
    }
}

@Composable
private fun ColumnScope.DiagnosticsPage() {
    val context = LocalContext.current
    val d = context.island.diagnostics
    val tick by produceState(0) { while (true) { delay(1000); value++ } }
    androidx.compose.runtime.key(tick) {
        val frames = d.frames
        val yes = stringResource(R.string.yes)
        val no = stringResource(R.string.no)
        Group {
            Fact(stringResource(R.string.d_overlay), if (d.overlayAttached) yes else no); Line()
            Fact(stringResource(R.string.d_listener), if (d.listenerConnected) yes else no); Line()
            Fact(stringResource(R.string.d_device), "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}"); Line()
            Fact(stringResource(R.string.d_saver), if (context.getSystemService(PowerManager::class.java).isPowerSaveMode) yes else no); Line()
            Fact(stringResource(R.string.d_geometry), d.geometry.ifEmpty { "–" })
        }
        Group {
            Fact(
                stringResource(R.string.d_frames),
                if (frames == null || frames.count == 0) stringResource(R.string.d_no_frames)
                else String.format(
                    androidx.compose.ui.platform.LocalConfiguration.current.locales[0], "%.0f Hz · %d · p50 %.1f ms · p95 %.1f ms · p99 %.1f ms · %.1f%%",
                    d.refreshRate, frames.count, frames.percentile(.5f), frames.percentile(.95f), frames.percentile(.99f), frames.jank(1000f / d.refreshRate) * 100,
                ),
            )
            Line()
            Item(stringResource(R.string.d_reset)) { frames?.reset() }
        }
        Note(stringResource(R.string.d_log))
        Group {
            Column(Modifier.padding(horizontal = 22.dp, vertical = 14.dp)) {
                val log = d.log()
                if (log.isEmpty()) Text(stringResource(R.string.d_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                for (l in log) Text(l, fontSize = 13.sp, lineHeight = 19.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
private fun Fact(title: String, value: String) = Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 12.dp)) { Labels(title, value) }

@Composable
private fun ColumnScope.About(set: ((IslandSettings) -> IslandSettings) -> Unit) {
    val context = LocalContext.current
    val app = context.island
    var confirm by remember { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) context.toast(if (context.write(uri, app.settings.state.value.encode())) R.string.exported else R.string.failed)
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val s = context.read(uri)?.let(IslandSettings::decode)
            if (s != null) set { s }
            context.toast(if (s != null) R.string.imported else R.string.failed)
        }
    }
    Group {
        Fact(stringResource(R.string.version), BuildConfig.VERSION_NAME); Line()
        Item(stringResource(R.string.export)) { export.launch("galaxy-island.json") }; Line()
        Item(stringResource(R.string.import_)) { import.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }; Line()
        Item(stringResource(R.string.reset_all)) { confirm = true }
    }
    Note(stringResource(R.string.about_note))
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.reset_all)) },
        text = { Text(stringResource(R.string.reset_confirm)) },
        confirmButton = { TextButton({ set { IslandSettings() }; confirm = false }) { Text(stringResource(R.string.reset)) } },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

// endregion

private fun Context.toast(@StringRes t: Int) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
private fun Context.read(uri: Uri): String? = runCatching { contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() } }.getOrNull()
private fun Context.write(uri: Uri, s: String): Boolean =
    runCatching { contentResolver.openOutputStream(uri, "wt")!!.use { it.write(s.encodeToByteArray()) } }.isSuccess

private fun Context.open(i: Intent) {
    runCatching { startActivity(i) }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) } }
}

object Access {
    fun has(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    fun accessibility(c: Context): Boolean {
        val me = ComponentName(c, IslandService::class.java)
        return Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            .split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    fun notifications(c: Context): Boolean =
        c.getSystemService(android.app.NotificationManager::class.java).isNotificationListenerAccessGranted(ComponentName(c, IslandNotificationListener::class.java))

    fun listenerIntent(c: Context): Intent =
        if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(c, IslandNotificationListener::class.java).flattenToString())
        else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)

    fun details(c: Context): Intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${c.packageName}".toUri())
}
