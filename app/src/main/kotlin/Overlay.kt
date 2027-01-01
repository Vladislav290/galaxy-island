package app.galaxyisland

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RectF
import android.os.Build
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.DisplayCutout
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.galaxyisland.core.CameraHole
import app.galaxyisland.core.Content
import app.galaxyisland.core.GeometryEngine
import app.galaxyisland.core.IslandAction
import app.galaxyisland.core.IslandActivity
import app.galaxyisland.core.IslandEvent
import app.galaxyisland.core.IslandMetrics
import app.galaxyisland.core.IslandSettings
import app.galaxyisland.core.IslandTarget
import app.galaxyisland.core.Presentation
import app.galaxyisland.core.Scene
import app.galaxyisland.core.ScreenInfo
import kotlin.math.abs

/** Reads the real screen: size, density, status bar and camera cutout. */
object ScreenProbe {
    fun read(context: Context): ScreenInfo {
        val wm = context.getSystemService(WindowManager::class.java)
        val density = context.resources.displayMetrics.density
        val width: Int
        val height: Int
        val status: Int
        val cutout: DisplayCutout?
        if (Build.VERSION.SDK_INT >= 30) {
            val m = wm.maximumWindowMetrics
            width = m.bounds.width()
            height = m.bounds.height()
            status = m.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
            cutout = m.windowInsets.displayCutout
        } else {
            val p = Point()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealSize(p)
            width = p.x
            height = p.y
            @SuppressLint("InternalInsetResource", "DiscouragedApi")
            val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            status = if (id != 0) context.resources.getDimensionPixelSize(id) else 0
            cutout = @Suppress("DEPRECATION") wm.defaultDisplay.cutout
        }
        return ScreenInfo(width, height, density, status, cutout?.let(::hole))
    }

    private fun hole(c: DisplayCutout): CameraHole? {
        val box = RectF(c.boundingRectTop)
        if (box.isEmpty) return null
        if (Build.VERSION.SDK_INT >= 31) {
            // The path follows the lens itself; the rectangle normally starts at the screen edge.
            val exact = RectF()
            c.cutoutPath?.computeBounds(exact, true)
            if (!exact.isEmpty && box.contains(exact.centerX(), exact.centerY())) {
                return GeometryEngine.holeFromBounds(exact.left, exact.top, exact.right, exact.bottom)
            }
        }
        return GeometryEngine.holeFromBounds(box.left, box.top, box.right, box.bottom)
    }
}

/**
 * Two windows, both created once:
 *  - a fixed, never touchable one the island is drawn in. It is never resized, so nothing jumps;
 *  - an invisible one exactly over the island that receives touches. Everything outside passes
 *    straight through to the app below.
 */
class OverlayController(
    private val service: AccessibilityService,
    private val core: IslandCore,
    private val perform: (IslandActivity, IslandAction) -> Unit,
    private val onFullscreen: (Boolean) -> Unit,
) {
    private val context: Context =
        if (Build.VERSION.SDK_INT >= 30) service.createWindowContext(LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null) else service
    private val wm = context.getSystemService(WindowManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    val view = IslandView(context)
    private val touch = View(context)
    private val drawParams = params(LayoutParams.FLAG_NOT_TOUCHABLE)
    private val touchParams = params(LayoutParams.FLAG_NOT_TOUCHABLE or LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH).apply { width = 1; height = 1 }
    private val haptics = Haptics(context)
    private var settings = IslandSettings()
    private var screen: ScreenInfo? = null
    private var metrics: IslandMetrics? = null
    private var attached = false
    private val hide = Runnable { if (view.scene.presentation == Presentation.HIDDEN) view.visibility = View.GONE }

    private fun params(flags: Int) = LayoutParams(
        LayoutParams.MATCH_PARENT, 1, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        flags or LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        layoutInDisplayCutoutMode =
            if (Build.VERSION.SDK_INT >= 30) LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
    }

    fun attach(s: IslandSettings) {
        if (attached) return
        attached = true
        settings = s
        view.onTarget = ::placeTouch
        @SuppressLint("ClickableViewAccessibility")
        touch.setOnTouchListener { _, e -> gestures.onTouch(e) }
        // The touch window is always present, so it also reports when an app hides the status bar.
        ViewCompat.setOnApplyWindowInsetsListener(touch) { _, insets ->
            onFullscreen(!insets.isVisible(WindowInsetsCompat.Type.statusBars()))
            insets
        }
        drawParams.title = "Galaxy Island"
        touchParams.title = "Galaxy Island touch"
        measureScreen()
        wm.addView(view, drawParams)
        wm.addView(touch, touchParams)
        view.configure(metrics!!, s.idle, s.animationSpeed, s.coloredWave, reducedMotion())
    }

    fun detach() {
        if (!attached) return
        attached = false
        view.removeCallbacks(hide)
        wm.removeViewImmediate(view)
        wm.removeViewImmediate(touch)
    }

    fun onSettings(s: IslandSettings) {
        settings = s
        haptics.level = s.haptics
        if (!attached) return
        measureScreen()
        view.configure(metrics!!, s.idle, s.animationSpeed, s.coloredWave, reducedMotion())
    }

    /** Rotation, fold or unfold, resolution or font size change. */
    fun onConfigurationChanged() {
        if (!attached) return
        val old = screen
        measureScreen()
        if (old != screen) view.reconfigureScreen(metrics!!)
    }

    fun onPowerSave() = onSettings(settings)

    private fun reducedMotion() = settings.saverReducesMotion && power.isPowerSaveMode

    val landscape: Boolean
        get() = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val largeScreen: Boolean
        get() = context.resources.configuration.smallestScreenWidthDp >= 600

    private fun measureScreen() {
        val info = ScreenProbe.read(context)
        screen = info
        val m = GeometryEngine.metrics(info, settings.adjustments)
        metrics = m
        service.island.diagnostics.apply {
            refreshRate = @Suppress("DEPRECATION") wm.defaultDisplay.refreshRate
            geometry = "${info.widthPx}×${info.heightPx} @${info.density}, status ${info.statusBarPx}, hole " +
                (info.hole?.let { "${it.cx.toInt()},${it.cy.toInt()} ⌀${it.diameter.toInt()}" } ?: "–") +
                ", island ${m.idleWidth.toInt()}×${m.baseHeight.toInt()} top ${m.top.toInt()}"
            frames = view.stats
        }
        val h = (m.top + (GeometryEngine.MAX_PANEL_PT + 20) * m.pt).toInt()
        if (drawParams.height != h || drawParams.width != info.widthPx) {
            drawParams.height = h
            drawParams.width = info.widthPx
            if (view.isAttachedToWindow) wm.updateViewLayout(view, drawParams)
        }
    }

    fun setScene(scene: Scene) {
        if (!attached) return
        val before = view.scene
        view.removeCallbacks(hide)
        if (scene.presentation == Presentation.HIDDEN) {
            // Once faded out the window leaves composition completely, so games are not affected.
            view.postDelayed(hide, 500)
        } else {
            view.visibility = View.VISIBLE
        }
        view.setScene(scene)
        if (scene.presentation == Presentation.EXPANDED && before.presentation != Presentation.EXPANDED) haptics.medium()
        touch.contentDescription = describe(scene)
    }

    private fun describe(s: Scene): String = s.primary?.content?.let {
        when (it) {
            is Content.Media -> "${it.title}, ${it.artist}"
            is Content.Clock -> context.getString(if (it.stopwatch) R.string.stopwatch else R.string.timer)
            is Content.Torch -> context.getString(R.string.torch)
            is Content.Call -> it.name
            is Content.Navigation -> "${it.distance} ${it.instruction}"
            is Content.Live -> "${it.title} ${it.text}"
            is Content.Bluetooth -> it.name
            is Content.Message -> it.title
            is Content.Charging -> "${it.percent}%"
            is Content.System -> it.detail
        }
    } ?: context.getString(R.string.app_name)

    /** Moves the touch window over the target shape. Happens once per transition, not per frame. */
    private fun placeTouch(t: IslandTarget, scene: Scene) {
        val m = metrics ?: return
        // An empty island lets touches through, unless a swiped-away activity can be brought back.
        val interactive = when (scene.presentation) {
            Presentation.HIDDEN -> false
            Presentation.IDLE -> t.visible && core.state.value.dismissed.isNotEmpty()
            else -> true
        }
        val p = touchParams
        val flags = if (interactive) p.flags and LayoutParams.FLAG_NOT_TOUCHABLE.inv() else p.flags or LayoutParams.FLAG_NOT_TOUCHABLE
        val x: Int
        val y: Int
        val w: Int
        val h: Int
        if (interactive) {
            val left = GeometryEngine.centerX(m, t.width) - t.width / 2
            val extra = if (t.secondary) m.gap + m.baseHeight else 0f
            x = left.toInt()
            y = 0
            w = (t.width + extra).toInt() + 1
            h = (m.top + t.height).toInt() + 1
        } else {
            x = 0; y = 0; w = 1; h = 1
        }
        if (p.x == x && p.y == y && p.width == w && p.height == h && p.flags == flags) return
        p.x = x; p.y = y; p.width = w; p.height = h; p.flags = flags
        if (touch.isAttachedToWindow) wm.updateViewLayout(touch, p)
    }

    private val gestures = object {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var hit: ContentPainter.Hit? = null
        private val sliderRect = RectF()
        private var sliderAction: IslandAction? = null
        private var startLevel = 0f
        private var moved = false
        private var longPressed = false
        private val longPress = Runnable {
            longPressed = true
            view.press(false)
            onLongPress()
        }

        fun onTouch(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_OUTSIDE -> {
                    if (view.scene.presentation == Presentation.EXPANDED) core.send(IslandEvent.Collapse)
                    return false
                }
                MotionEvent.ACTION_DOWN -> down(e)
                MotionEvent.ACTION_MOVE -> move(e)
                MotionEvent.ACTION_UP -> up(e)
                MotionEvent.ACTION_CANCEL -> reset()
            }
            return true
        }

        private fun down(e: MotionEvent) {
            downX = e.rawX
            downY = e.rawY
            moved = false
            longPressed = false
            hit = view.hitAt(e.rawX, e.rawY)
            sliderAction = null
            view.sliderAt(e.rawX, e.rawY)?.let {
                sliderRect.set(it.rect)
                sliderAction = it.action
            }
            (view.scene.primary?.content as? Content.Torch)?.let { startLevel = it.level.toFloat() / it.maxLevel }
            view.press(true)
            if (view.scene.presentation != Presentation.EXPANDED) view.postDelayed(longPress, 320)
        }

        private fun move(e: MotionEvent) {
            val dx = e.rawX - downX
            val dy = e.rawY - downY
            if (!moved && abs(dx) < slop && abs(dy) < slop) return
            if (!moved) {
                moved = true
                view.removeCallbacks(longPress)
                // A vertical start on the seek bar is a swipe to close, not a drag.
                if (sliderAction is IslandAction.Seek && abs(dy) > abs(dx) * 1.5f) sliderAction = null
            }
            sliderAction?.let { a ->
                val f = fraction(a, e)
                view.dragFraction = f
                // Brightness follows the finger; seeking waits for release so players are not flooded.
                if (a is IslandAction.TorchLevel) act(IslandAction.TorchLevel(f))
            }
        }

        private fun up(e: MotionEvent) {
            view.removeCallbacks(longPress)
            view.press(false)
            val scene = view.scene
            val slider = sliderAction
            if (slider != null && (moved || slider is IslandAction.Seek)) {
                val f = fraction(slider, e)
                act(if (slider is IslandAction.Seek) IslandAction.Seek(f) else IslandAction.TorchLevel(f))
                view.dragFraction = -1f
                haptics.light()
            } else if (moved) {
                swipe(e.rawX - downX, e.rawY - downY, scene)
            } else if (!longPressed) {
                tap(e, scene)
            }
            hit = null
            sliderAction = null
        }

        /** Seeking is absolute and horizontal; brightness is relative and vertical, as on an iPhone. */
        private fun fraction(a: IslandAction, e: MotionEvent): Float =
            if (a is IslandAction.Seek) view.fractionIn(sliderRect, e.rawX)
            else (startLevel + (downY - e.rawY) / (150f * (metrics?.pt ?: 1f))).coerceIn(0f, 1f)

        private fun reset() {
            view.removeCallbacks(longPress)
            view.press(false)
            view.dragFraction = -1f
            hit = null
            sliderAction = null
        }

        private fun target(x: Float, scene: Scene) = if (view.isSecondary(x)) scene.secondary else scene.primary

        private fun onLongPress() {
            val scene = view.scene
            if (scene.presentation == Presentation.IDLE) {
                core.send(IslandEvent.RestoreDismissed)
                haptics.medium()
                return
            }
            val a = target(downX, scene) ?: return
            core.send(IslandEvent.Expand(a.id))
        }

        private fun tap(e: MotionEvent, scene: Scene) {
            when (scene.presentation) {
                Presentation.HIDDEN, Presentation.IDLE -> return
                Presentation.EXPANDED -> {
                    val action = hit?.action
                    haptics.light()
                    // A tap beside the torch, on its brightness area, does nothing.
                    if (action is IslandAction.TorchLevel) return
                    act(action ?: IslandAction.Open)
                    if (action == null) core.send(IslandEvent.Collapse)
                }
                else -> {
                    val a = target(e.rawX, scene) ?: return
                    // The torch has no app to open; a tap shows its controls.
                    if (a.content is Content.Torch) core.send(IslandEvent.Expand(a.id)) else perform(a, IslandAction.Open)
                }
            }
        }

        private fun swipe(dx: Float, dy: Float, scene: Scene) {
            val far = slop * 2f
            if (abs(dy) >= abs(dx)) {
                when {
                    dy < -far && scene.presentation == Presentation.EXPANDED -> core.send(IslandEvent.Collapse)
                    dy < -far -> scene.primary?.let { core.send(IslandEvent.Dismiss(it.id)) }
                    // Pulling down on the status bar means the notification shade, here as anywhere.
                    dy > far && scene.presentation != Presentation.EXPANDED ->
                        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                    else -> return
                }
            } else {
                if (abs(dx) < far || scene.presentation == Presentation.EXPANDED) return
                when {
                    scene.presentation == Presentation.IDLE -> core.send(IslandEvent.RestoreDismissed)
                    scene.secondary != null -> core.send(IslandEvent.Swap)
                    else -> scene.primary?.let { core.send(IslandEvent.Dismiss(it.id)) }
                }
            }
            haptics.light()
        }

        private fun act(a: IslandAction) {
            view.scene.primary?.let { perform(it, a) }
        }
    }
}

class Haptics(context: Context) {
    private val vibrator = context.getSystemService(Vibrator::class.java)
    /** 0 = off .. 3 = strong. */
    var level = 2

    private val light = intArrayOf(0, VibrationEffect.EFFECT_TICK, VibrationEffect.EFFECT_TICK, VibrationEffect.EFFECT_CLICK)
    private val medium = intArrayOf(0, VibrationEffect.EFFECT_TICK, VibrationEffect.EFFECT_CLICK, VibrationEffect.EFFECT_HEAVY_CLICK)

    fun light() = play(light)
    fun medium() = play(medium)

    private fun play(effects: IntArray) {
        if (level == 0 || !vibrator.hasVibrator()) return
        val e = VibrationEffect.createPredefined(effects[level.coerceIn(1, 3)])
        if (Build.VERSION.SDK_INT >= 33) vibrator.vibrate(e, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
        else vibrator.vibrate(e)
    }
}
