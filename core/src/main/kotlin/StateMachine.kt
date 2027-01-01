package app.galaxyisland.core

enum class Presentation { HIDDEN, IDLE, MINIMAL, COMPACT, SPLIT, TRANSIENT, EXPANDED }

enum class HideReason { SCREEN_OFF, GAME, FULLSCREEN, LANDSCAPE, LOCKED, APP_RULE, DESKTOP }

/** The one thing the renderer needs to know. Derived from [IslandState], never stored separately. */
data class Scene(
    val presentation: Presentation,
    val primary: IslandActivity? = null,
    val secondary: IslandActivity? = null,
)

data class IslandState(
    val activities: Map<String, IslandActivity> = emptyMap(),
    /** Activities the user swiped away. They keep running and can be brought back. */
    val dismissed: Set<String> = emptySet(),
    val transient: IslandActivity? = null,
    val transientUntil: Long = 0,
    val queue: List<IslandActivity> = emptyList(),
    val expandedId: String? = null,
    /** Activity the user swiped to the front, overriding priority. */
    val focusId: String? = null,
    val hidden: Set<HideReason> = emptySet(),
    /** Little room, e.g. landscape: a single circle instead of a capsule. */
    val limitedWidth: Boolean = false,
    val priorities: List<Kind> = Kind.entries,
) {
    /** Visible ongoing activities, most important first. */
    val ranked: List<IslandActivity> by lazy(LazyThreadSafetyMode.NONE) {
        ActivityScheduler.rank(activities.values.filter { it.id !in dismissed }, priorities, focusId)
    }

    val scene: Scene by lazy(LazyThreadSafetyMode.NONE) { ActivityScheduler.scene(this) }

    /** When the next [IslandEvent.Tick] is due, or null when nothing is timed. */
    val nextTick: Long? get() = if (transient != null) transientUntil else null
}

sealed interface IslandEvent {
    data class Upsert(val activity: IslandActivity) : IslandEvent
    data class Remove(val id: String) : IslandEvent
    data class ShowTransient(val activity: IslandActivity) : IslandEvent
    data class Expand(val id: String? = null) : IslandEvent
    data object Collapse : IslandEvent
    data class Dismiss(val id: String) : IslandEvent
    data object RestoreDismissed : IslandEvent
    data object Swap : IslandEvent
    data class SetHidden(val reasons: Set<HideReason>) : IslandEvent
    data class SetLimitedWidth(val limited: Boolean) : IslandEvent
    data class SetPriorities(val order: List<Kind>) : IslandEvent
    data object Tick : IslandEvent
}

object ActivityScheduler {
    /** Calls and finished timers cannot be pushed aside by a swipe. */
    private val urgent = setOf(Kind.INCOMING_CALL, Kind.TIMER_DONE)

    fun priority(kind: Kind, order: List<Kind>): Int =
        order.indexOf(kind).let { if (it < 0) order.size + kind.ordinal else it }

    fun rank(items: Collection<IslandActivity>, order: List<Kind>, focusId: String?): List<IslandActivity> =
        items.sortedWith(
            compareBy<IslandActivity> { if (it.kind in urgent) 0 else if (it.id == focusId) 1 else 2 }
                .thenBy { priority(it.kind, order) }
                .thenByDescending { it.startedAt }
                .thenBy { it.id },
        )

    fun scene(s: IslandState): Scene {
        if (s.hidden.isNotEmpty()) return Scene(Presentation.HIDDEN)
        val ranked = s.ranked
        s.expandedId?.let { id ->
            ranked.firstOrNull { it.id == id }?.let { return Scene(Presentation.EXPANDED, it) }
        }
        s.transient?.let { return Scene(Presentation.TRANSIENT, it) }
        val first = ranked.firstOrNull() ?: return Scene(Presentation.IDLE)
        if (s.limitedWidth) return Scene(Presentation.MINIMAL, first)
        val second = ranked.getOrNull(1) ?: return Scene(Presentation.COMPACT, first)
        return Scene(Presentation.SPLIT, first, second)
    }
}

/**
 * The state machine: a pure function of (state, event, time). Every producer goes through it on one
 * thread, so activities cannot race each other.
 */
object IslandReducer {
    private const val MAX_QUEUE = 6

    fun reduce(s: IslandState, e: IslandEvent, now: Long): IslandState = when (e) {
        is IslandEvent.Upsert -> upsert(s, e.activity, now)
        is IslandEvent.Remove -> remove(s, e.id, now)
        is IslandEvent.ShowTransient -> showTransient(s, e.activity, now)
        is IslandEvent.Expand -> {
            val target = e.id ?: s.ranked.firstOrNull()?.id
            if (s.ranked.any { it.id == target && it.expandable }) s.copy(expandedId = target) else s
        }
        IslandEvent.Collapse -> if (s.expandedId == null) s else resume(s.copy(expandedId = null), now)
        is IslandEvent.Dismiss -> when {
            s.transient?.id == e.id -> advance(s, now)
            e.id in s.activities -> resume(
                s.copy(
                    dismissed = s.dismissed + e.id,
                    expandedId = s.expandedId.takeIf { it != e.id },
                    focusId = s.focusId.takeIf { it != e.id },
                ),
                now,
            )
            else -> s
        }
        IslandEvent.RestoreDismissed -> if (s.dismissed.isEmpty()) s else s.copy(dismissed = emptySet())
        IslandEvent.Swap -> s.ranked.getOrNull(1)?.let { s.copy(focusId = it.id) } ?: s
        is IslandEvent.SetHidden -> if (s.hidden == e.reasons) s else s.copy(hidden = e.reasons)
        is IslandEvent.SetLimitedWidth -> if (s.limitedWidth == e.limited) s else s.copy(limitedWidth = e.limited)
        is IslandEvent.SetPriorities -> if (s.priorities == e.order) s else s.copy(priorities = e.order)
        IslandEvent.Tick -> if (s.transient != null && now >= s.transientUntil) advance(s, now) else s
    }

    private fun upsert(s: IslandState, a: IslandActivity, now: Long): IslandState {
        val old = s.activities[a.id]
        if (old == a) return s
        // Keep the original start time so updates never reorder equal-priority activities.
        val item = if (old != null && old.kind == a.kind) a.copy(startedAt = old.startedAt) else a
        val becameUrgent = item.autoExpand && old?.autoExpand != true
        val endedUrgent = old?.autoExpand == true && !item.autoExpand
        var n = s.copy(activities = s.activities + (a.id to item))
        if (becameUrgent) {
            n = n.copy(dismissed = n.dismissed - a.id, expandedId = a.id)
            // The interrupted transient goes back to the head of the queue instead of being lost.
            n.transient?.let { t ->
                n = n.copy(transient = null, queue = (listOf(t) + n.queue).distinctBy { it.id }.take(MAX_QUEUE))
            }
        } else if (endedUrgent && n.expandedId == a.id) {
            n = resume(n.copy(expandedId = null), now)
        }
        return n
    }

    private fun remove(s: IslandState, id: String, now: Long): IslandState {
        if (id !in s.activities && id !in s.dismissed && s.queue.none { it.id == id } && s.transient?.id != id) return s
        val n = s.copy(
            activities = s.activities - id,
            dismissed = s.dismissed - id,
            queue = s.queue.filter { it.id != id },
            focusId = s.focusId.takeIf { it != id },
            expandedId = s.expandedId.takeIf { it != id },
        )
        return if (n.transient?.id == id) advance(n, now) else resume(n, now)
    }

    private fun showTransient(s: IslandState, a: IslandActivity, now: Long): IslandState {
        // Nobody saw it: a stale "connected" bubble minutes later would be wrong, so drop it.
        if (s.hidden.isNotEmpty()) return s
        val current = s.transient
        return when {
            // Same source again (plugged, then unplugged): update in place, no second animation.
            current?.id == a.id -> s.copy(transient = a, transientUntil = now + a.transientMs)
            current == null && s.expandedId == null -> s.copy(transient = a, transientUntil = now + a.transientMs)
            else -> {
                val q = (s.queue.filter { it.id != a.id } + a)
                    .sortedBy { ActivityScheduler.priority(it.kind, s.priorities) }
                s.copy(queue = q.take(MAX_QUEUE))
            }
        }
    }

    private fun advance(s: IslandState, now: Long): IslandState = resume(s.copy(transient = null), now)

    /** Starts the next queued transient if nothing is in its way. */
    private fun resume(s: IslandState, now: Long): IslandState {
        if (s.transient != null || s.expandedId != null) return s
        val next = s.queue.firstOrNull() ?: return s
        return s.copy(transient = next, transientUntil = now + next.transientMs, queue = s.queue.drop(1))
    }
}
