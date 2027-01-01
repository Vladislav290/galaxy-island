package app.galaxyisland.core

/** Android-free copy of the notification fields the adapters look at. */
data class NotificationSnapshot(
    val key: String,
    val pkg: String,
    val appName: String = "",
    val category: String? = null,
    val title: String = "",
    val text: String = "",
    val subText: String = "",
    /** Extra strings found in a custom layout, for clock apps that do not fill the standard fields. */
    val layoutTexts: List<String> = emptyList(),
    val ongoing: Boolean = false,
    val groupSummary: Boolean = false,
    val mediaStyle: Boolean = false,
    val messagingStyle: Boolean = false,
    val highImportance: Boolean = false,
    /** Promoted by the system as an Android 16+ Live Update. */
    val promoted: Boolean = false,
    val shortText: String = "",
    val progress: Int = 0,
    val progressMax: Int = 0,
    val indeterminate: Boolean = false,
    /** elapsedRealtime base of a visible chronometer. */
    val chronoBase: Long? = null,
    val countDown: Boolean = false,
    val actions: List<ActionLabel> = emptyList(),
    /** Notification.CallStyle type: 1 incoming, 2 ongoing, 3 screening, 0 none. */
    val callType: Int = 0,
    val hasAnswerIntent: Boolean = false,
    val hasHangUpIntent: Boolean = false,
    val person: String = "",
    val largeIcon: Any? = null,
    val smallIcon: Any? = null,
    val nowElapsed: Long = 0,
) {
    val id: String get() = "n:$key"
    val allTexts: List<String> get() = (listOf(title, text, subText, shortText) + layoutTexts).filter { it.isNotBlank() }
}

/**
 * Extension point: turns one app's (or one kind of) notification into an activity. Adapters are asked
 * in order and the first non-null answer wins. To support a new app, implement this and add it to
 * [AdapterRegistry] in front of the generic ones.
 */
fun interface NotificationAdapter {
    fun adapt(n: NotificationSnapshot): IslandActivity?
}

class AdapterRegistry(custom: List<NotificationAdapter> = emptyList()) {
    private val adapters = custom + listOf(CallAdapter, ClockAdapter, NavigationAdapter, LiveAdapter, MessageAdapter)

    fun adapt(n: NotificationSnapshot): IslandActivity? {
        // Media comes from MediaSession, which is richer and does not depend on notification layout.
        if (n.groupSummary || n.mediaStyle) return null
        return adapters.firstNotNullOfOrNull { it.adapt(n) }
    }
}

object CallAdapter : NotificationAdapter {
    private val answer = Regex("answer|accept|ответить|принять", RegexOption.IGNORE_CASE)
    private val hangUp = Regex("decline|hang ?up|end call|end|reject|отклонить|завершить|сбросить", RegexOption.IGNORE_CASE)

    override fun adapt(n: NotificationSnapshot): IslandActivity? {
        if (n.callType == 0 && n.category != "call") return null
        val answerAction = n.actions.firstOrNull { answer.containsMatchIn(it.title) }
        val hangUpAction = n.actions.firstOrNull { hangUp.containsMatchIn(it.title) }
        val incoming = n.callType == 1 || n.callType == 3 ||
            (n.callType == 0 && (n.hasAnswerIntent || answerAction != null))
        return IslandActivity(
            id = n.id,
            kind = if (incoming) Kind.INCOMING_CALL else Kind.ACTIVE_CALL,
            content = Content.Call(
                name = n.person.ifBlank { n.title }.ifBlank { n.text },
                detail = if (n.person.isNotBlank() && n.title != n.person) n.title else n.appName,
                incoming = incoming,
                startedAt = n.chronoBase.takeIf { !incoming },
                canAnswer = incoming && (n.hasAnswerIntent || answerAction != null),
                canHangUp = n.hasHangUpIntent || hangUpAction != null,
                avatar = n.largeIcon,
            ),
            sourcePackage = n.pkg,
            notificationKey = n.key,
            startedAt = n.nowElapsed,
            autoExpand = incoming,
        )
    }

    fun answerIndex(actions: List<ActionLabel>): Int? = actions.firstOrNull { answer.containsMatchIn(it.title) }?.index
    fun hangUpIndex(actions: List<ActionLabel>): Int? = actions.firstOrNull { hangUp.containsMatchIn(it.title) }?.index
}

object ClockAdapter : NotificationAdapter {
    private val packages = setOf(
        "com.sec.android.app.clockpackage", "com.google.android.deskclock", "com.android.deskclock",
        "com.coloros.alarmclock", "com.oneplus.deskclock",
    )
    private val time = Regex("""(?<![\d:])(?:(\d{1,2}):)?(\d{1,2}):(\d{2})(?:[.,]\d{1,2})?(?![\d:])""")
    private val stopwatchWords = Regex("stopwatch|секундомер|lap|круг", RegexOption.IGNORE_CASE)
    private val timerWords = Regex("timer|таймер", RegexOption.IGNORE_CASE)
    private val resume = Regex("resume|start|продолжить|возобновить|старт|начать", RegexOption.IGNORE_CASE)
    private val pausedWords = Regex("paused|пауза|приостановлен|на паузе", RegexOption.IGNORE_CASE)
    private val alarmWords = Regex("alarm|будильник|upcoming|предстоящ|snooze|отложен", RegexOption.IGNORE_CASE)

    fun isClock(pkg: String) = pkg in packages

    fun parseTime(s: String): Long? {
        val m = time.find(s) ?: return null
        val (h, min, sec) = m.destructured
        if (sec.toInt() > 59) return null
        return ((h.ifEmpty { "0" }.toLong() * 60 + min.toLong()) * 60 + sec.toLong()) * 1000
    }

    override fun adapt(n: NotificationSnapshot): IslandActivity? {
        if (!isClock(n.pkg)) return null
        val texts = n.allTexts
        val words = texts + n.actions.map { it.title }
        val stopwatch = n.category == "stopwatch" || words.any { stopwatchWords.containsMatchIn(it) }
        val timer = words.any { timerWords.containsMatchIn(it) } || (n.chronoBase != null && n.countDown)
        // Alarm notifications also carry a time, but it is a time of day. Leave them to LiveAdapter.
        if (!stopwatch && !timer) return null
        if (!timer && words.any { alarmWords.containsMatchIn(it) }) return null

        // Only the text counts: a running timer has a button called "Пауза".
        val paused = texts.any { pausedWords.containsMatchIn(it) } ||n.actions.any { resume.containsMatchIn(it.title) }
        val shown = texts.firstNotNullOfOrNull { t -> parseTime(t)?.let { t to it } }
        val running = n.chronoBase != null && !paused
        if (!running && shown == null) return null
        val isStopwatch = stopwatch && !n.countDown
        return IslandActivity(
            id = n.id,
            kind = Kind.CLOCK,
            content = Content.Clock(
                stopwatch = isStopwatch,
                label = n.title.takeIf { parseTime(it) == null }.orEmpty(),
                running = running,
                anchor = if (running) n.chronoBase else 0,
                frozenMs = shown?.second ?: 0,
                // Text without a chronometer is shown as the clock app wrote it. Counting it down
                // ourselves would be a guess.
                rawText = if (running) null else time.find(shown!!.first)?.value,
                actions = n.actions.take(2),
            ),
            sourcePackage = n.pkg,
            notificationKey = n.key,
            startedAt = n.nowElapsed,
        )
    }
}

object NavigationAdapter : NotificationAdapter {
    private val packages = setOf(
        "com.google.android.apps.maps", "ru.yandex.yandexmaps", "ru.yandex.yandexnavi", "com.waze",
        "ru.dublgis.dgismobile", "com.here.app.maps", "app.organicmaps", "com.sygic.aura",
    )
    private val distance = Regex("""\d+(?:[.,]\d+)?\s?(?:км|м|km|mi|ft|yd|m)(?![\p{L}])""", RegexOption.IGNORE_CASE)
    private val eta = Regex(
        """\d{1,2}:\d{2}|\d+\s?(?:min|мин|hr|h|ч)(?![\p{L}])|ETA|прибыт""", RegexOption.IGNORE_CASE,
    )

    override fun adapt(n: NotificationSnapshot): IslandActivity? {
        if (n.category != "navigation" && !(n.pkg in packages && n.ongoing)) return null
        val texts = n.allTexts.distinct()
        if (texts.isEmpty()) return null
        val withDistance = texts.firstOrNull { distance.containsMatchIn(it) && !eta.containsMatchIn(it) }
            ?: texts.firstOrNull { distance.containsMatchIn(it) }
        val dist = withDistance?.let { distance.find(it)?.value }.orEmpty()
        val etaText = texts.firstOrNull { it != withDistance && eta.containsMatchIn(it) }.orEmpty()
        val instruction = texts.firstOrNull { it != withDistance && it != etaText }
            ?: withDistance?.replace(dist, "")?.trim(' ', '-', '–', '—', '·', ',').orEmpty()
        // "Maps is running" has neither a distance nor an arrival time. That is not guidance.
        if (dist.isEmpty() && etaText.isEmpty()) return null
        return IslandActivity(
            id = n.id,
            kind = Kind.NAVIGATION,
            content = Content.Navigation(dist, instruction, etaText, n.largeIcon),
            sourcePackage = n.pkg,
            notificationKey = n.key,
            startedAt = n.nowElapsed,
        )
    }
}

/** Anything long-running that publishes structured state: progress, a chronometer or a Live Update. */
object LiveAdapter : NotificationAdapter {
    private val byCategory = mapOf(
        "workout" to LiveType.WORKOUT, "alarm" to LiveType.ALARM, "event" to LiveType.EVENT,
        "reminder" to LiveType.EVENT,
    )
    private val byPackage = listOf(
        Regex("providers\\.downloads|downloads\\.ui|download") to LiveType.DOWNLOAD,
        Regex("^com\\.android\\.vending$|samsungapps|packageinstaller|rustore") to LiveType.INSTALL,
        Regex("voicenote|recorder|soundrecorder|voicerecorder") to LiveType.RECORDING,
        Regex("smartcapture|screenrecord") to LiveType.SCREEN_RECORD,
        Regex("smartmirroring|chromecast|\\.cast") to LiveType.CAST,
        Regex("aware\\.service|sharelive|quickshare|nearby") to LiveType.SHARE,
        Regex("shealth|strava|fitness|runtastic|nike\\.plusgps|komoot") to LiveType.WORKOUT,
        Regex("ubercab\\.eats|eda|delivery|doordash|glovo|wolt|samokat|lavka|foodpanda|deliveroo") to LiveType.DELIVERY,
        Regex("ubercab|yandex\\.taxi|bolt|lyft|taxi|indriver|citymobil") to LiveType.TAXI,
        Regex("calendar") to LiveType.EVENT,
        Regex("weather") to LiveType.WEATHER,
        Regex("livescore|sofascore|flashscore|onefootball|espn|sports") to LiveType.SPORT,
    )
    private val textHints = listOf(
        Regex("screen record|запись экрана", RegexOption.IGNORE_CASE) to LiveType.SCREEN_RECORD,
        Regex("casting|трансляция экрана", RegexOption.IGNORE_CASE) to LiveType.CAST,
        Regex("quick share", RegexOption.IGNORE_CASE) to LiveType.SHARE,
        Regex("hotspot|точка доступа", RegexOption.IGNORE_CASE) to LiveType.HOTSPOT,
        Regex("download|загрузка|скачивание", RegexOption.IGNORE_CASE) to LiveType.DOWNLOAD,
        Regex("installing|установка", RegexOption.IGNORE_CASE) to LiveType.INSTALL,
    )

    fun typeOf(n: NotificationSnapshot): LiveType =
        byCategory[n.category]
            ?: byPackage.firstOrNull { it.first.containsMatchIn(n.pkg) }?.second
            ?: textHints.firstOrNull { it.first.containsMatchIn("${n.title} ${n.text}") }?.second
            ?: LiveType.GENERIC

    override fun adapt(n: NotificationSnapshot): IslandActivity? {
        val hasProgress = n.progressMax > 0 || n.indeterminate
        val live = n.promoted || (n.ongoing && (hasProgress || n.chronoBase != null))
        if (!live) return null
        if (n.title.isBlank() && n.text.isBlank()) return null
        val progress =
            if (n.progressMax > 0 && !n.indeterminate) (n.progress.toFloat() / n.progressMax).coerceIn(0f, 1f) else null
        return IslandActivity(
            id = n.id,
            kind = Kind.LIVE,
            content = Content.Live(
                type = typeOf(n),
                title = n.title.ifBlank { n.appName },
                text = n.text,
                shortText = n.shortText,
                progress = progress,
                indeterminate = n.indeterminate,
                chronoBase = n.chronoBase,
                countDown = n.countDown,
                icon = n.largeIcon ?: n.smallIcon,
                actions = n.actions.take(3),
            ),
            sourcePackage = n.pkg,
            notificationKey = n.key,
            startedAt = n.nowElapsed,
        )
    }
}

/** Ordinary alerts, shown briefly. Silent and ongoing ones are ignored. */
object MessageAdapter : NotificationAdapter {
    override fun adapt(n: NotificationSnapshot): IslandActivity? {
        val missedCall = n.category == "missed_call"
        if (n.ongoing || !(n.highImportance || missedCall)) return null
        if (n.title.isBlank() && n.text.isBlank()) return null
        return IslandActivity(
            id = "msg:${n.pkg}",
            kind = Kind.NOTIFICATION,
            content = Content.Message(n.appName, n.title.ifBlank { n.appName }, n.text, n.largeIcon ?: n.smallIcon),
            sourcePackage = n.pkg,
            notificationKey = n.key,
            startedAt = n.nowElapsed,
            expandable = false,
            transientMs = 4200,
        )
    }
}
