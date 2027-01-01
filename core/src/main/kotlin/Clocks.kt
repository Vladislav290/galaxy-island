package app.galaxyisland.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** One instant on both clocks. elapsedRealtime counts through sleep but restarts at boot. */
data class Now(val elapsed: Long, val wall: Long, val bootCount: Int)

/**
 * A countdown. While running it stores when it ends, not how much is left, so nothing has to tick in
 * the background and it cannot drift. Wall time is only used to carry it across a reboot.
 */
@Serializable
data class TimerRecord(
    val id: String,
    val totalMs: Long,
    val endElapsed: Long,
    val endWall: Long,
    val bootCount: Int,
    /** Non-null while paused. */
    val pausedRemaining: Long? = null,
    val finished: Boolean = false,
    val createdAt: Long = 0,
) {
    val running get() = pausedRemaining == null && !finished

    fun remaining(now: Now): Long = when {
        finished -> 0
        pausedRemaining != null -> pausedRemaining
        else -> max(0, endElapsed - now.elapsed)
    }

    fun pause(now: Now) = if (running) copy(pausedRemaining = remaining(now)) else this

    fun resume(now: Now): TimerRecord {
        val left = pausedRemaining ?: return this
        return copy(
            pausedRemaining = null, endElapsed = now.elapsed + left, endWall = now.wall + left, bootCount = now.bootCount,
        )
    }

    /** Rebuilds the monotonic deadline after a reboot. */
    fun rebase(now: Now): TimerRecord =
        if (!running || bootCount == now.bootCount) this
        else copy(endElapsed = now.elapsed + max(0, endWall - now.wall), bootCount = now.bootCount)

    companion object {
        fun start(id: String, totalMs: Long, now: Now) =
            TimerRecord(id, totalMs, now.elapsed + totalMs, now.wall + totalMs, now.bootCount, createdAt = now.elapsed)
    }
}

@Serializable
data class StopwatchRecord(
    val startElapsed: Long = 0,
    val startWall: Long = 0,
    val bootCount: Int = 0,
    /** Non-null while paused; also the "never started" state at 0. */
    val pausedAt: Long? = 0,
    /** Cumulative time at each lap. */
    val laps: List<Long> = emptyList(),
) {
    val running get() = pausedAt == null
    val active get() = running || (pausedAt ?: 0) > 0

    fun elapsed(now: Now): Long = pausedAt ?: max(0, now.elapsed - startElapsed)

    fun toggle(now: Now): StopwatchRecord = pausedAt?.let {
        copy(startElapsed = now.elapsed - it, startWall = now.wall - it, bootCount = now.bootCount, pausedAt = null)
    } ?: copy(pausedAt = elapsed(now))

    fun lap(now: Now) = if (running) copy(laps = laps + elapsed(now)) else this

    fun rebase(now: Now): StopwatchRecord =
        if (!running || bootCount == now.bootCount) this
        else copy(startElapsed = now.elapsed - max(0, now.wall - startWall), bootCount = now.bootCount)
}

@Serializable
data class ClockState(
    val timers: List<TimerRecord> = emptyList(),
    val stopwatch: StopwatchRecord = StopwatchRecord(),
) {
    fun rebase(now: Now) = copy(timers = timers.map { it.rebase(now) }, stopwatch = stopwatch.rebase(now))

    /** Marks every due timer as finished. */
    fun expire(now: Now): ClockState {
        if (timers.none { it.running && it.remaining(now) == 0L }) return this
        return copy(timers = timers.map { if (it.running && it.remaining(now) == 0L) it.copy(finished = true) else it })
    }

    fun nextDeadline(): Long? = timers.filter { it.running }.minOfOrNull { it.endElapsed }

    fun encode(): String = Json.encodeToString(serializer(), this)

    companion object {
        fun decode(s: String): ClockState = runCatching { Json.decodeFromString(serializer(), s) }.getOrDefault(ClockState())
    }
}

object TimeText {
    /** 4:59, 1:02:03. Countdowns round up, so 5:00 is shown for the whole first second. */
    fun format(ms: Long, roundUp: Boolean = false): String {
        val s = (if (roundUp) ms + 999 else ms) / 1000
        val h = s / 3600
        val m = s / 60 % 60
        val sec = s % 60
        return buildString(8) {
            if (h > 0) {
                append(h).append(':')
                if (m < 10) append('0')
            }
            append(m).append(':')
            if (sec < 10) append('0')
            append(sec)
        }
    }
}

object Accent {
    const val DEFAULT = 0xFFFFFFFF.toInt()

    /**
     * Picks a vivid colour from cover art: the heaviest hue bucket weighted by saturation, then lifted
     * until it is readable on black. Near-grey covers give white.
     */
    fun from(pixels: IntArray): Int {
        val weight = FloatArray(24)
        val r = FloatArray(24)
        val g = FloatArray(24)
        val b = FloatArray(24)
        for (p in pixels) {
            val pr = (p shr 16 and 255) / 255f
            val pg = (p shr 8 and 255) / 255f
            val pb = (p and 255) / 255f
            val hi = max(pr, max(pg, pb))
            val lo = min(pr, min(pg, pb))
            val c = hi - lo
            if (c < 0.12f || hi < 0.2f) continue
            val h = when (hi) {
                pr -> ((pg - pb) / c + 6f) % 6f
                pg -> (pb - pr) / c + 2f
                else -> (pr - pg) / c + 4f
            }
            val i = (h * 4f).toInt().coerceIn(0, 23)
            val w = c * hi
            weight[i] += w
            r[i] += pr * w
            g[i] += pg * w
            b[i] += pb * w
        }
        val best = weight.indices.maxByOrNull { weight[it] } ?: return DEFAULT
        if (weight[best] < pixels.size * 0.01f) return DEFAULT
        var cr = r[best] / weight[best]
        var cg = g[best] / weight[best]
        var cb = b[best] / weight[best]
        val gain = 1f / max(cr, max(cg, cb))
        cr *= gain; cg *= gain; cb *= gain
        val lum = luminance(cr, cg, cb)
        if (lum < 0.5f) {
            val t = (0.5f - lum) / (1f - lum)
            cr += (1 - cr) * t; cg += (1 - cg) * t; cb += (1 - cb) * t
        }
        return (255 shl 24) or ((cr * 255).toInt() shl 16) or ((cg * 255).toInt() shl 8) or (cb * 255).toInt()
    }

    fun luminance(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b
}

object ChargeMath {
    /** Watts from the battery broadcast; microamps and microvolts. 0 when the phone does not report them. */
    fun watts(maxCurrentUa: Int, maxVoltageUv: Int): Float =
        if (maxCurrentUa <= 0 || maxVoltageUv <= 0) 0f
        else ((maxCurrentUa / 1000.0) * (maxVoltageUv / 1000.0) / 1_000_000.0).toFloat()

    /** One UI names 15 W chargers "fast" and 25 W and above "super fast". */
    fun speed(watts: Float): ChargeSpeed = when {
        watts <= 0f -> ChargeSpeed.UNKNOWN
        watts >= 20f -> ChargeSpeed.SUPER_FAST
        watts >= 12f -> ChargeSpeed.FAST
        else -> ChargeSpeed.NORMAL
    }

    /** Alert once when crossing 20 % and once when crossing 10 %, never on every percent. */
    fun crossedLow(previous: Int, current: Int): Boolean =
        previous >= 0 && ((previous > 20 && current <= 20) || (previous > 10 && current <= 10))
}

/** Frame statistics over a fixed ring buffer. No allocation while recording. */
class FrameStats(capacity: Int = 1200) {
    private val intervals = FloatArray(capacity)
    private var next = 0
    var count = 0
        private set

    fun add(ms: Float) {
        intervals[next] = ms
        next = (next + 1) % intervals.size
        if (count < intervals.size) count++
    }

    fun reset() { next = 0; count = 0 }

    fun percentile(p: Float): Float {
        if (count == 0) return 0f
        val sorted = intervals.copyOf(count).also { it.sort() }
        return sorted[((count - 1) * p).toInt()]
    }

    /** Share of frames that took over 1.5 refresh periods, i.e. visibly dropped one. */
    fun jank(periodMs: Float): Float {
        if (count == 0) return 0f
        var bad = 0
        for (i in 0 until count) if (abs(intervals[i]) > periodMs * 1.5f) bad++
        return bad.toFloat() / count
    }
}
