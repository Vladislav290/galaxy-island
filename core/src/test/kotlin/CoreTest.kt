package app.galaxyisland.core

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.*

private fun media(title: String = "Song") = IslandActivity(
    "media", Kind.MEDIA,
    Content.Media(title, "Artist", true, 0, 0, 1f, 200_000, true, true, true, null, -1, "SoundCloud"),
)
private fun timer(id: String = "t1") =
    IslandActivity(id, Kind.CLOCK, Content.Clock(false, "", true, 60_000, 0, 60_000, ownId = id))
private fun charge(event: ChargeEvent = ChargeEvent.CONNECTED) =
    IslandActivity("charge", Kind.CHARGING, Content.Charging(event, 55))
private fun buds() =
    IslandActivity("bt", Kind.BLUETOOTH, Content.Bluetooth("Buds", true, DeviceType.EARBUDS, 80))
private fun call(incoming: Boolean) = IslandActivity(
    "call", if (incoming) Kind.INCOMING_CALL else Kind.ACTIVE_CALL,
    Content.Call("Ann", "", incoming, null, incoming, true, null), autoExpand = incoming,
)
private fun torch() = IslandActivity("torch", Kind.TORCH, Content.Torch(true, 1, 5))
private fun nav() = IslandActivity("nav", Kind.NAVIGATION, Content.Navigation("200 m", "Main St", "", null))

private fun IslandState.on(e: IslandEvent, now: Long = 0) = IslandReducer.reduce(this, e, now)
private fun IslandState.add(a: IslandActivity) = on(IslandEvent.Upsert(a))

class StateMachineTest {
    @Test fun musicPlusTimerSplitsByPriority() {
        val s = IslandState().add(media()).add(timer())
        assertEquals(Presentation.SPLIT, s.scene.presentation)
        assertEquals("t1", s.scene.primary?.id)
        assertEquals("media", s.scene.secondary?.id)
    }

    @Test fun chargingReturnsToMusic() {
        var s = IslandState().add(media()).on(IslandEvent.ShowTransient(charge()), 100)
        assertEquals(Presentation.TRANSIENT, s.scene.presentation)
        s = s.on(IslandEvent.Tick, 101)
        assertEquals("charge", s.scene.primary?.id, "an early tick must not cut it short")
        s = s.on(IslandEvent.Tick, s.transientUntil)
        assertEquals(Presentation.COMPACT, s.scene.presentation)
        assertEquals("media", s.scene.primary?.id)
    }

    @Test fun replugUpdatesInPlaceWithoutQueueing() {
        val s = IslandState().on(IslandEvent.ShowTransient(charge()))
            .on(IslandEvent.ShowTransient(charge(ChargeEvent.DISCONNECTED)), 50)
        assertTrue(s.queue.isEmpty())
        assertEquals(ChargeEvent.DISCONNECTED, (s.scene.primary!!.content as Content.Charging).event)
    }

    @Test fun transientsQueueInPriorityOrder() {
        val msg = IslandActivity("msg:a", Kind.NOTIFICATION, Content.Message("A", "t", "x", null))
        var s = IslandState().on(IslandEvent.ShowTransient(charge())).on(IslandEvent.ShowTransient(msg))
            .on(IslandEvent.ShowTransient(buds()))
        assertEquals(listOf("bt", "msg:a"), s.queue.map { it.id })
        s = s.on(IslandEvent.Tick, 10_000)
        assertEquals("bt", s.scene.primary?.id)
    }

    @Test fun incomingCallInterruptsAndNothingIsLost() {
        var s = IslandState().add(nav()).add(media()).on(IslandEvent.ShowTransient(charge())).add(call(true))
        assertEquals(Presentation.EXPANDED, s.scene.presentation)
        assertEquals("call", s.scene.primary?.id)
        s = s.add(call(false))
        assertEquals("charge", s.scene.primary?.id, "the interrupted transient resumes")
        s = s.on(IslandEvent.Tick, 10_000)
        assertEquals(Presentation.SPLIT, s.scene.presentation)
        assertEquals(listOf("nav", "call", "media"), s.ranked.map { it.id })
        s = s.on(IslandEvent.Remove("call"))
        assertEquals(listOf("nav", "media"), s.ranked.map { it.id })
    }

    @Test fun swapPutsSecondaryInFrontButNeverOverACall() {
        val s = IslandState().add(media()).add(timer()).on(IslandEvent.Swap)
        assertEquals("media", s.scene.primary?.id)
        assertEquals("call", s.add(call(true)).ranked.first().id)
    }

    @Test fun dismissedActivityComesBack() {
        val s = IslandState().add(media()).on(IslandEvent.Dismiss("media"))
        assertEquals(Presentation.IDLE, s.scene.presentation)
        assertEquals(Presentation.IDLE, s.add(media("Next")).scene.presentation, "updates must not resurrect it")
        assertEquals(Presentation.COMPACT, s.on(IslandEvent.RestoreDismissed).scene.presentation)
    }

    @Test fun hiddenDropsTransientsButKeepsActivities() {
        var s = IslandState().add(media()).on(IslandEvent.SetHidden(setOf(HideReason.GAME)))
        assertEquals(Presentation.HIDDEN, s.scene.presentation)
        s = s.on(IslandEvent.ShowTransient(charge())).on(IslandEvent.SetHidden(emptySet()))
        assertEquals("media", s.scene.primary?.id)
        assertEquals(Presentation.COMPACT, s.scene.presentation)
    }

    @Test fun removingExpandedActivityClosesPanel() {
        val s = IslandState().add(media()).on(IslandEvent.Expand()).on(IslandEvent.Remove("media"))
        assertEquals(Presentation.IDLE, s.scene.presentation)
        assertNull(s.expandedId)
    }

    @Test fun limitedWidthIsMinimal() =
        assertEquals(Presentation.MINIMAL, IslandState(limitedWidth = true).add(media()).scene.presentation)

    @Test fun torchOverMusicAndClockPair() {
        assertEquals("torch", IslandState().add(media()).add(torch()).scene.primary?.id)
        val sw = IslandActivity("sw", Kind.CLOCK, Content.Clock(true, "", true, 0, 0), startedAt = 5)
        assertEquals(Presentation.SPLIT, IslandState().add(timer()).add(sw).scene.presentation)
    }

    /** 20 000 random events: every intermediate state has to be consistent. */
    @Test fun randomEventsKeepInvariants() {
        val rnd = Random(7)
        val all = listOf(media(), timer(), timer("t2"), call(true), call(false), torch(), nav())
        var s = IslandState()
        var now = 0L
        val seen = mutableSetOf<Presentation>()
        repeat(20_000) {
            now += rnd.nextLong(900)
            s = s.on(
                when (rnd.nextInt(13)) {
                    0, 1, 2 -> IslandEvent.Upsert(all.random(rnd))
                    3, 4 -> IslandEvent.Remove(all.random(rnd).id)
                    5 -> IslandEvent.ShowTransient(if (rnd.nextBoolean()) charge() else buds())
                    6 -> IslandEvent.Expand()
                    7 -> IslandEvent.Collapse
                    8 -> IslandEvent.Dismiss(all.random(rnd).id)
                    9 -> IslandEvent.RestoreDismissed
                    10 -> IslandEvent.SetHidden(if (rnd.nextInt(4) == 0) setOf(HideReason.GAME) else emptySet())
                    11 -> IslandEvent.Swap
                    else -> IslandEvent.Tick
                },
                now,
            )
            val scene = s.scene
            seen += scene.presentation
            assertTrue(s.queue.size <= 6)
            assertEquals(s.queue.size, s.queue.distinctBy { it.id }.size)
            assertTrue(s.expandedId == null || s.expandedId in s.activities, "expanded activity must exist")
            assertTrue(s.dismissed.all { it in s.activities })
            if (scene.presentation !in setOf(Presentation.IDLE, Presentation.HIDDEN)) assertNotNull(scene.primary)
            assertEquals(scene.presentation == Presentation.SPLIT, scene.secondary != null)
            if (scene.secondary != null) assertNotEquals(scene.primary!!.id, scene.secondary!!.id)
        }
        assertEquals(Presentation.entries.toSet() - Presentation.MINIMAL, seen)
    }
}

class GeometryTest {
    private data class Phone(val name: String, val screen: ScreenInfo)

    /** Synthetic screens covering the layouts in the Galaxy range; camera positions are approximate. */
    private val phones = listOf(
        Phone("S flat", ScreenInfo(1080, 2340, 3f, 100, CameraHole(540f, 48f, 36f))),
        Phone("S Ultra", ScreenInfo(1440, 3120, 3.75f, 130, CameraHole(720f, 62f, 46f))),
        Phone("S large font", ScreenInfo(1080, 2340, 3.5f, 110, CameraHole(540f, 48f, 36f))),
        Phone("A Infinity-U", ScreenInfo(1080, 2340, 2.625f, 84, CameraHole(540f, 36f, 60f))),
        Phone("M 720p", ScreenInfo(720, 1600, 1.75f, 56, CameraHole(360f, 32f, 34f))),
        Phone("S10 corner", ScreenInfo(1080, 2280, 3f, 110, CameraHole(960f, 60f, 60f))),
        Phone("Flip", ScreenInfo(1080, 2640, 2.75f, 96, CameraHole(540f, 50f, 34f))),
        Phone("Fold inner", ScreenInfo(1856, 2160, 2.6f, 80, CameraHole(1390f, 45f, 34f))),
        Phone("Fold cover", ScreenInfo(904, 2316, 2.6f, 80, CameraHole(452f, 46f, 34f))),
        Phone("No cutout", ScreenInfo(1080, 2340, 3f, 72, null)),
    )
    private val scenes = buildList {
        add(Scene(Presentation.IDLE))
        val sw = IslandActivity("sw", Kind.CLOCK, Content.Clock(true, "", true, 0, 0, laps = listOf(1)))
        for (a in listOf(media(), timer(), torch(), nav(), call(true), sw)) {
            add(Scene(Presentation.COMPACT, a))
            add(Scene(Presentation.SPLIT, a, media()))
            add(Scene(Presentation.EXPANDED, a))
        }
        for (a in listOf(charge(), buds())) add(Scene(Presentation.TRANSIENT, a))
    }

    @Test fun alwaysCoversCameraAndStaysOnScreen() {
        for ((name, screen) in phones) {
            val m = GeometryEngine.metrics(screen)
            for (scene in scenes) {
                val t = GeometryEngine.target(scene, m)
                val cx = GeometryEngine.centerX(m, t.width)
                val left = cx - t.width / 2
                val right = cx + t.width / 2
                val where = "$name ${scene.presentation} ${scene.primary?.id}"
                assertTrue(left >= 0 && right <= screen.widthPx, "$where off screen: $left..$right")
                assertTrue(t.height > 0 && t.radius <= t.height / 2 + 0.01f, where)
                if (t.secondary) assertTrue(
                    right + m.gap + m.baseHeight <= screen.widthPx || name in setOf("S10 corner"), "$where circle off screen",
                )
                screen.hole?.let { h ->
                    val r = h.diameter / 2
                    assertTrue(m.top <= h.cy - r && m.top + t.height >= h.cy + r, "$where misses the camera vertically")
                    assertTrue(left <= h.cx - r && right >= h.cx + r, "$where misses the camera horizontally")
                }
            }
        }
    }

    @Test fun centreDoesNotMoveWhileResizingOnCentredCameras() {
        for ((name, screen) in phones.filter { it.screen.hole == null || it.screen.hole!!.cx * 2 == it.screen.widthPx.toFloat() }) {
            val m = GeometryEngine.metrics(screen)
            val widths = scenes.map { GeometryEngine.target(it, m).width }
            for (w in widths) assertEquals(screen.widthPx / 2f, GeometryEngine.centerX(m, w), 0.01f, name)
        }
    }

    @Test fun centreIsContinuousForCornerCameras() {
        val m = GeometryEngine.metrics(phones.first { it.name == "S10 corner" }.screen)
        var prev = GeometryEngine.centerX(m, 100f)
        for (w in 101..1000) {
            val c = GeometryEngine.centerX(m, w.toFloat())
            assertTrue(abs(c - prev) <= 0.51f)
            prev = c
        }
    }

    @Test fun holeFromBoundingBoxSitsAtTheBottom() {
        val h = GeometryEngine.holeFromBounds(500f, 0f, 580f, 110f)
        assertEquals(540f, h.cx); assertEquals(70f, h.cy); assertEquals(80f, h.diameter)
    }

    @Test fun bridgeIsFiniteAndSymmetric() {
        val out = FloatArray(16)
        var drawn = 0
        for (d in 0..400) {
            if (!GeometryEngine.bridge(100f, 50f, 100f + d / 2f, 45f, 30f, 150f, out)) continue
            drawn++
            assertTrue(out.all { it.isFinite() })
            assertEquals(30f - out[1], out[15] - 30f, 0.01f)
            assertTrue(out[1] <= 30.01f, "top edge must stay above the axis")
        }
        assertTrue(drawn > 100)
    }

    @Test fun manualCalibrationApplies() {
        val s = phones.first().screen
        val a = GeometryEngine.metrics(s)
        val b = GeometryEngine.metrics(s, Adjustments(widthScale = 1.2f, offsetY = 5f))
        assertTrue(b.idleWidth > a.idleWidth)
        assertEquals(a.top + 15f, b.top, 0.01f)
    }
}

class PhysicsTest {
    private fun run(hz: Int, seconds: Float): Float {
        val s = Spring(0f, 0.44f, 0.76f)
        s.animateTo(300f)
        repeat((hz * seconds).toInt()) { s.step(1f / hz) }
        return s.value
    }

    @Test fun sameCurveAtEveryRefreshRate() {
        val reference = run(144, 0.25f)
        for (hz in listOf(60, 120, 1000)) assertEquals(reference, run(hz, 0.25f), 0.5f, "$hz Hz")
    }

    @Test fun retargetKeepsPositionAndVelocity() {
        val s = Spring(0f)
        s.animateTo(300f)
        repeat(8) { s.step(1f / 120) }
        val x = s.value
        val v = s.velocity
        s.animateTo(50f)
        assertEquals(x, s.value); assertEquals(v, s.velocity)
        s.step(0.0001f)
        assertEquals(x, s.value, 0.5f)
    }

    @Test fun convergesForAllDampings() {
        for (z in listOf(0.3f, 0.76f, 1f, 1.4f)) {
            val s = Spring(0f, 0.4f, z); s.animateTo(100f)
            var n = 0
            while (s.step(1f / 120) && n < 2000) n++
            assertEquals(100f, s.value); assertTrue(n < 1000, "damping $z took $n frames")
        }
    }

    @Test fun surviesALongStall() {
        val s = Spring(0f); s.animateTo(100f); s.step(5f)
        assertEquals(100f, s.value, 0.5f)
    }

    /** 300 chained transitions, most interrupted midway: no jump bigger than the velocity explains. */
    @Test fun chainedTransitionsNeverJump() {
        val m = GeometryEngine.metrics(ScreenInfo(1080, 2340, 3f, 100, CameraHole(540f, 48f, 36f)))
        val rnd = Random(3)
        val acts = listOf(media(), timer(), torch(), nav(), call(true))
        val motion = IslandMotion()
        motion.apply(GeometryEngine.target(Scene(Presentation.IDLE), m))
        val dt = 1f / 120
        repeat(300) {
            val a = acts.random(rnd)
            val scene = when (rnd.nextInt(5)) {
                0 -> Scene(Presentation.IDLE)
                1 -> Scene(Presentation.COMPACT, a)
                2 -> Scene(Presentation.SPLIT, a, media())
                3 -> Scene(Presentation.EXPANDED, a)
                else -> Scene(Presentation.TRANSIENT, charge())
            }
            motion.apply(GeometryEngine.target(scene, m))
            repeat(rnd.nextInt(1, 60)) {
                val w = motion.width.value
                val h = motion.height.value
                motion.step(dt)
                assertTrue(abs(motion.width.value - w) < 90f, "width jumped")
                assertTrue(abs(motion.height.value - h) < 70f, "height jumped")
                assertTrue(motion.width.value > 0 && motion.height.value > 0)
            }
        }
        var n = 0
        while (motion.step(dt) && n < 1000) n++
        assertTrue(n < 1000, "must come to rest")
        assertEquals(motion.width.target, motion.width.value)
    }
}

class AdapterTest {
    private val registry = AdapterRegistry()
    private fun n(pkg: String, f: NotificationSnapshot.() -> NotificationSnapshot) = NotificationSnapshot("k", pkg, "App").f()

    @Test fun parsesTimes() {
        assertEquals(299_000, ClockAdapter.parseTime("4:59"))
        assertEquals(3_723_000, ClockAdapter.parseTime("Timer 1:02:03 left"))
        assertEquals(12_000, ClockAdapter.parseTime("00:12.45"))
        assertNull(ClockAdapter.parseTime("no time"))
        assertNull(ClockAdapter.parseTime("1:75"))
    }

    @Test fun samsungTimerWithChronometerCounts() {
        val a = registry.adapt(n("com.sec.android.app.clockpackage") {
            copy(title = "Таймер", chronoBase = 90_000, countDown = true, actions = listOf(ActionLabel(0, "Пауза")), ongoing = true)
        })!!
        val c = a.content as Content.Clock
        assertTrue(c.running && !c.stopwatch)
        assertEquals(60_000, c.millis(30_000))
    }

    @Test fun clockTextWithoutChronometerIsNotExtrapolated() {
        val c = registry.adapt(n("com.google.android.deskclock") {
            copy(title = "Timer", text = "04:10", actions = listOf(ActionLabel(0, "Resume")), ongoing = true)
        })!!.content as Content.Clock
        assertFalse(c.running)
        assertEquals("04:10", c.rawText)
        assertEquals(c.millis(0), c.millis(99_999))
    }

    @Test fun alarmIsNotATimer() =
        assertNull(ClockAdapter.adapt(n("com.google.android.deskclock") { copy(title = "Upcoming alarm", text = "07:30") }))

    @Test fun navigationFields() {
        val c = registry.adapt(n("com.google.android.apps.maps") {
            copy(category = "navigation", title = "200 m · Turn left", text = "Main Street", subText = "12 min · 3.4 km · 14:20", ongoing = true)
        })!!.content as Content.Navigation
        assertEquals("200 m", c.distance)
        assertEquals("Main Street", c.instruction)
        assertEquals("12 min · 3.4 km · 14:20", c.eta)
        val ru = registry.adapt(n("ru.yandex.yandexnavi") { copy(title = "350 м", text = "ул. Ленина", ongoing = true) })!!
            .content as Content.Navigation
        assertEquals("350 м", ru.distance); assertEquals("ул. Ленина", ru.instruction)
    }

    @Test fun idleMapsNotificationIsIgnored() =
        assertNull(NavigationAdapter.adapt(n("com.google.android.apps.maps") { copy(title = "Maps is running", ongoing = true) }))

    @Test fun callStates() {
        val incoming = registry.adapt(n("org.telegram.messenger") { copy(category = "call", callType = 1, person = "Ann", hasAnswerIntent = true) })!!
        assertEquals(Kind.INCOMING_CALL, incoming.kind); assertTrue(incoming.autoExpand)
        val samsung = registry.adapt(n("com.samsung.android.incallui") {
            copy(category = "call", title = "Ann", actions = listOf(ActionLabel(0, "Отклонить"), ActionLabel(1, "Ответить")))
        })!!
        assertEquals(Kind.INCOMING_CALL, samsung.kind); assertTrue((samsung.content as Content.Call).canAnswer)
        val active = registry.adapt(n("com.samsung.android.incallui") {
            copy(category = "call", title = "Ann", chronoBase = 5, actions = listOf(ActionLabel(0, "Завершить")))
        })!!
        assertEquals(Kind.ACTIVE_CALL, active.kind); assertEquals(5L, (active.content as Content.Call).startedAt)
    }

    @Test fun progressAndLiveUpdates() {
        val dl = registry.adapt(n("com.android.providers.downloads") { copy(title = "file.zip", progress = 30, progressMax = 120, ongoing = true) })!!
            .content as Content.Live
        assertEquals(0.25f, dl.progress); assertEquals(LiveType.DOWNLOAD, dl.type)
        val eats = registry.adapt(n("com.ubercab.eats") { copy(title = "On the way", promoted = true, shortText = "5 min", ongoing = true) })!!
            .content as Content.Live
        assertEquals(LiveType.DELIVERY, eats.type); assertNull(eats.progress); assertEquals("5 min", eats.shortText)
        assertNull(registry.adapt(n("x.vpn") { copy(title = "VPN is on", ongoing = true) }), "static service notifications are noise")
    }

    @Test fun messagesNeedImportanceAndMediaIsSkipped() {
        assertNull(registry.adapt(n("a.b") { copy(title = "hi") }))
        assertEquals(Kind.NOTIFICATION, registry.adapt(n("a.b") { copy(title = "hi", highImportance = true) })!!.kind)
        assertNull(registry.adapt(n("com.soundcloud.android") { copy(title = "Song", mediaStyle = true, ongoing = true) }))
    }

    @Test fun customAdapterWins() {
        val mine = NotificationAdapter { if (it.pkg == "a.b") media() else null }
        assertEquals("media", AdapterRegistry(listOf(mine)).adapt(n("a.b") { copy(title = "x", highImportance = true) })!!.id)
    }
}

class ClockAndSettingsTest {
    private fun now(e: Long, w: Long = 1_000_000 + e, boot: Int = 1) = Now(e, w, boot)

    @Test fun timerDoesNotDriftThroughSleepAndPause() {
        val t = TimerRecord.start("a", 60_000, now(1000))
        assertEquals(20_000, t.remaining(now(41_000)))
        val p = t.pause(now(11_000))
        assertEquals(50_000, p.remaining(now(900_000)))
        assertEquals(40_000, p.resume(now(900_000)).remaining(now(910_000)))
    }

    @Test fun timerSurvivesRebootAndProcessDeath() {
        val saved = ClockState(listOf(TimerRecord.start("a", 60_000, now(500_000)))).encode()
        val restored = ClockState.decode(saved)
        assertEquals(50_000, restored.rebase(now(510_000)).timers[0].remaining(now(510_000)))
        // Reboot: elapsed restarts, 30 s of wall time have passed.
        val after = Now(5_000, 1_530_000, 2)
        assertEquals(30_000, restored.rebase(after).timers[0].remaining(after))
        val late = Now(5_000, 9_999_999, 2)
        assertTrue(restored.rebase(late).expire(late).timers[0].finished)
    }

    @Test fun multipleTimersExpireIndependently() {
        val s = ClockState(listOf(TimerRecord.start("a", 10_000, now(0)), TimerRecord.start("b", 20_000, now(0))))
        assertEquals(10_000, s.nextDeadline())
        val e = s.expire(now(10_000))
        assertEquals(listOf(true, false), e.timers.map { it.finished })
        assertEquals(20_000, e.nextDeadline())
    }

    @Test fun stopwatch() {
        var s = StopwatchRecord()
        assertFalse(s.active)
        s = s.toggle(now(100)).lap(now(1100)).toggle(now(2100))
        assertEquals(2000, s.elapsed(now(99_999))); assertEquals(listOf(1000L), s.laps)
        assertEquals(2500, s.toggle(now(10_000)).elapsed(now(10_500)))
    }

    @Test fun corruptStateFallsBack() {
        assertEquals(ClockState(), ClockState.decode("garbage"))
        assertNull(IslandSettings.decode("garbage"))
    }

    @Test fun formats() {
        assertEquals("5:00", TimeText.format(299_200, roundUp = true))
        assertEquals("0:00", TimeText.format(0, roundUp = true))
        assertEquals("1:02:03", TimeText.format(3_723_999))
    }

    @Test fun settingsRoundTripAndSanitize() {
        val s = IslandSettings(widthScale = 1.1f, appRules = mapOf("a" to AppRule.ALWAYS_HIDE), blockedApps = setOf("b"))
        assertEquals(s, IslandSettings.decode(s.encode()))
        val bad = IslandSettings.decode("""{"widthScale": 99, "haptics": -4, "unknown": 1, "priorities": ["MEDIA"]}""")!!
        assertEquals(1.5f, bad.widthScale); assertEquals(0, bad.haptics)
        assertEquals(Kind.MEDIA, bad.priorities.first()); assertEquals(Kind.entries.size, bad.priorities.size)
    }

    @Test fun visibility() {
        val s = IslandSettings()
        fun r(w: Surroundings, x: IslandSettings = s) = VisibilityPolicy.hideReasons(w, x)
        assertTrue(r(Surroundings()).isEmpty())
        assertEquals(setOf(HideReason.GAME), r(Surroundings(foregroundPackage = "g", foregroundIsGame = true)))
        assertTrue(r(Surroundings(foregroundPackage = "g", foregroundIsGame = true, fullscreen = true), s.copy(appRules = mapOf("g" to AppRule.ALWAYS_SHOW))).isEmpty())
        assertEquals(setOf(HideReason.APP_RULE), r(Surroundings(foregroundPackage = "g"), s.copy(appRules = mapOf("g" to AppRule.ALWAYS_HIDE))))
        assertTrue(r(Surroundings(landscape = true, largeScreen = true)).isEmpty())
        assertTrue(r(Surroundings(locked = true, fullscreen = true)).isEmpty())
        assertEquals(setOf(HideReason.LOCKED), r(Surroundings(locked = true), s.copy(hideOnLock = true)))
    }

    @Test fun accentIsReadableOnBlack() {
        assertEquals(Accent.DEFAULT, Accent.from(IntArray(100) { 0xFF808080.toInt() }))
        val c = Accent.from(IntArray(100) { 0xFF0000A0.toInt() })
        assertTrue(Accent.luminance((c shr 16 and 255) / 255f, (c shr 8 and 255) / 255f, (c and 255) / 255f) > 0.45f)
        assertTrue((c and 255) > (c shr 16 and 255), "stays blue")
    }

    @Test fun charging() {
        assertEquals(ChargeSpeed.SUPER_FAST, ChargeMath.speed(ChargeMath.watts(2_770_000, 9_000_000)))
        assertEquals(ChargeSpeed.FAST, ChargeMath.speed(ChargeMath.watts(1_670_000, 9_000_000)))
        assertEquals(ChargeSpeed.UNKNOWN, ChargeMath.speed(ChargeMath.watts(0, 0)))
        assertTrue(ChargeMath.crossedLow(21, 20)); assertFalse(ChargeMath.crossedLow(20, 19)); assertTrue(ChargeMath.crossedLow(11, 10))
    }

    @Test fun frameStats() {
        val f = FrameStats(100)
        repeat(90) { f.add(8.3f) }; repeat(10) { f.add(25f) }
        assertEquals(8.3f, f.percentile(0.5f)); assertEquals(0.1f, f.jank(8.33f), 0.001f)
    }
}
