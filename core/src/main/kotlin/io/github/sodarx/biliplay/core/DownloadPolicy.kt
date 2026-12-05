package io.github.sodarx.biliplay.core

import kotlin.random.Random

/** The kind of network a download would run on. Ethernet and unknown unmetered links count as WiFi. */
enum class NetKind {
    Wifi,
    Cellular,
}

/** What one download attempt tells the scheduler. */
enum class AttemptKind {
    /** Finished. */
    Ok,
    /** Bilibili refused us (rate limiting / risk control): stop everything on this network for a while. */
    Throttled,
    /** The video or audio no longer exists: skip it for good. */
    Gone,
    /** Anything else (timeouts, broken connections): try again later, a few times. */
    Transient,
}

/** One queued song, as the scheduler needs to see it. */
data class QueuedItem(val id: String, val durationSeconds: Long, val bytesPerSecond: Long)

/** A breaker per network: trips counts consecutive throttles, openUntil is when we may probe again. */
data class Breaker(val trips: Int = 0, val openUntil: Long = 0) {
    fun open(now: Long) = openUntil > now
}

data class CellularLimits(
    val dailyBytes: Long = DownloadPolicy.DEFAULT_DAILY_CELL_BYTES,
    val monthlyBytes: Long = DownloadPolicy.DEFAULT_MONTHLY_CELL_BYTES,
)

data class SchedulerState(
    val wifi: Breaker = Breaker(),
    val cellular: Breaker = Breaker(),
    /** When the previous attempt (of any outcome) ended. */
    val lastFinishedAt: Long = 0,
    /** The random gap chosen after that attempt. */
    val nextGapMs: Long = 0,
    val day: String = "",
    val dayBytes: Long = 0,
    val month: String = "",
    val monthBytes: Long = 0,
    /** Moving average of how long one download takes, for the time estimate. */
    val averageDownloadMs: Long = 0,
    /** Id of the entry being downloaded right now, empty when idle. */
    val current: String = "",
    /** Why the queue is not moving, empty when it is only waiting for the normal gap. */
    val pause: String = "",
    /** When the scheduler will look again (0 = unknown, e.g. waiting for WiFi). */
    val wakeAt: Long = 0,
) {
    fun breaker(kind: NetKind) = if (kind == NetKind.Wifi) wifi else cellular

    fun withBreaker(kind: NetKind, value: Breaker) =
        if (kind == NetKind.Wifi) copy(wifi = value) else copy(cellular = value)

    /** Cellular usage, reset when the day or month changes. */
    fun rolled(day: String, month: String): SchedulerState =
        copy(
            day = day,
            dayBytes = if (this.day == day) dayBytes else 0,
            month = month,
            monthBytes = if (this.month == month) monthBytes else 0,
        )
}

sealed class Decision {
    /** Nothing queued. */
    object Idle : Decision()

    data class Run(val id: String) : Decision()

    /**
     * Try again after [delayMs]; [wifiOnly] means only WiFi can help, so the next look should wait for
     * an unmetered network rather than a timer. [reason] is shown to the user (empty = normal gap).
     */
    data class Wait(val reason: String, val delayMs: Long, val wifiOnly: Boolean = false) : Decision()
}

object DownloadPolicy {
    const val GAP_MIN_MS = 30_000L
    const val GAP_MAX_MS = 90_000L
    const val LONG_MIX_SECONDS = 20 * 60L
    const val COOLDOWN_BASE_MS = 30 * 60_000L
    const val COOLDOWN_MAX_MS = 8 * 60 * 60_000L
    /** While a breaker is open, look again at least this often in case the network changed. */
    const val RECHECK_MS = 15 * 60_000L
    const val ROAMING_RECHECK_MS = 30 * 60_000L
    const val MAX_ATTEMPTS = 3
    const val DEFAULT_DAILY_CELL_BYTES = 100L * 1024 * 1024
    const val DEFAULT_MONTHLY_CELL_BYTES = 1536L * 1024 * 1024
    /** Standard audio is ~132–192 kbps; this errs on the high side so the budget is never overrun. */
    const val STANDARD_BYTES_PER_SECOND = 24_000L
    const val HI_RES_BYTES_PER_SECOND = 130_000L
    private const val DEFAULT_DOWNLOAD_MS = 20_000L

    /**
     * 567 is deliberately not here: it turned out to be a CDN mirror refusing requests without a
     * Range header (now always sent), not rate limiting, so it must not trigger a long cool-down.
     */
    private val throttleHttp = setOf(403, 412, 429)
    private val goneHttp = setOf(404, 410)
    /** Bilibili API codes for risk control (-412 request blocked, -352 risk check, -509 too frequent, -799 too fast). */
    private val throttleApi = setOf(-412, -352, -509, -799)
    /** -404 nothing found, 62002 invisible, 62004 under review, 62012 visible to the uploader only. */
    private val goneApi = setOf(-404, 62002, 62004, 62012)

    /**
     * [httpCode] is a media-server status; [apiCode] is an ApiFailure code, which carries either a
     * Bilibili business code (negative / 62xxx) or an HTTP status of the API itself.
     */
    fun classify(httpCode: Int?, apiCode: Int?): AttemptKind =
        when {
            httpCode in throttleHttp || apiCode in throttleApi || apiCode in throttleHttp ->
                AttemptKind.Throttled
            httpCode in goneHttp || apiCode in goneApi || apiCode in goneHttp -> AttemptKind.Gone
            else -> AttemptKind.Transient
        }

    fun gap(random: Random): Long = random.nextLong(GAP_MIN_MS, GAP_MAX_MS + 1)

    /** 30 min, 1 h, 2 h, 4 h, then capped at 8 h. */
    fun cooldown(trips: Int): Long {
        val shift = (trips - 1).coerceIn(0, 10)
        return (COOLDOWN_BASE_MS shl shift).coerceAtMost(COOLDOWN_MAX_MS)
    }

    fun estimatedBytes(item: QueuedItem): Long =
        item.durationSeconds.coerceAtLeast(60) * item.bytesPerSecond

    fun decide(
        queue: List<QueuedItem>,
        network: NetKind,
        roaming: Boolean,
        state: SchedulerState,
        now: Long,
        limits: CellularLimits = CellularLimits(),
    ): Decision {
        if (queue.isEmpty()) return Decision.Idle
        if (roaming) return Decision.Wait("手机正在漫游，暂停下载", ROAMING_RECHECK_MS)
        val breaker = state.breaker(network)
        if (breaker.open(now)) {
            val name = if (network == NetKind.Wifi) "WiFi" else "4G"
            return Decision.Wait(
                "B站限流冷却中（$name）",
                (breaker.openUntil - now).coerceIn(1_000L, RECHECK_MS),
            )
        }
        val since = now - state.lastFinishedAt
        if (state.lastFinishedAt > 0 && since in 0 until state.nextGapMs)
            return Decision.Wait("", state.nextGapMs - since)
        if (network == NetKind.Wifi) return Decision.Run(queue.first().id)
        val dayLeft = limits.dailyBytes - state.dayBytes
        val monthLeft = limits.monthlyBytes - state.monthBytes
        val short = queue.filter { it.durationSeconds <= LONG_MIX_SECONDS }
        val fits = short.firstOrNull { estimatedBytes(it) <= minOf(dayLeft, monthLeft) }
        if (fits != null) return Decision.Run(fits.id)
        val reason =
            when {
                short.isEmpty() -> "剩下的是长合集，只在 WiFi 下载"
                monthLeft < estimatedBytes(short.first()) -> "本月 4G 下载额度已用完，等待 WiFi"
                else -> "今日 4G 下载额度已用完，等待 WiFi"
            }
        return Decision.Wait(reason, 0, wifiOnly = true)
    }

    /** New state after an attempt on [network] that ended at [now]. */
    fun afterAttempt(
        state: SchedulerState,
        network: NetKind,
        kind: AttemptKind,
        now: Long,
        bytes: Long,
        tookMs: Long,
        random: Random,
    ): SchedulerState {
        var next = state.copy(lastFinishedAt = now, nextGapMs = gap(random), current = "")
        if (network == NetKind.Cellular && bytes > 0)
            next = next.copy(dayBytes = next.dayBytes + bytes, monthBytes = next.monthBytes + bytes)
        when (kind) {
            AttemptKind.Throttled -> {
                val trips = state.breaker(network).trips + 1
                next = next.withBreaker(network, Breaker(trips, now + cooldown(trips)))
            }
            AttemptKind.Ok -> {
                next = next.withBreaker(network, Breaker())
                val average =
                    if (state.averageDownloadMs <= 0) tookMs
                    else (state.averageDownloadMs * 3 + tookMs) / 4
                next = next.copy(averageDownloadMs = average.coerceAtLeast(0))
            }
            // A missing video or a broken connection says nothing about rate limiting.
            AttemptKind.Gone,
            AttemptKind.Transient -> Unit
        }
        return next
    }

    /** Rough time until [remaining] songs are done, including the gaps between them. */
    fun estimateMs(remaining: Int, state: SchedulerState, now: Long): Long {
        if (remaining <= 0) return 0
        val download = state.averageDownloadMs.takeIf { it > 0 } ?: DEFAULT_DOWNLOAD_MS
        val averageGap = (GAP_MIN_MS + GAP_MAX_MS) / 2
        val waitNow = (state.wakeAt - now).coerceAtLeast(0)
        return waitNow + remaining * download + (remaining - 1) * averageGap
    }

    fun encode(s: SchedulerState): String =
        listOf(
                "wt" to s.wifi.trips,
                "wu" to s.wifi.openUntil,
                "ct" to s.cellular.trips,
                "cu" to s.cellular.openUntil,
                "lf" to s.lastFinishedAt,
                "ng" to s.nextGapMs,
                "d" to s.day,
                "db" to s.dayBytes,
                "m" to s.month,
                "mb" to s.monthBytes,
                "av" to s.averageDownloadMs,
                "cur" to s.current,
                "p" to s.pause,
                "wa" to s.wakeAt,
            )
            .joinToString("\n") { (k, v) -> "$k=" + v.toString().replace("\n", " ") }

    fun decode(text: String): SchedulerState {
        val map =
            text.lineSequence()
                .mapNotNull { line ->
                    val i = line.indexOf('=')
                    if (i <= 0) null else line.substring(0, i) to line.substring(i + 1)
                }
                .toMap()
        fun long(k: String) = map[k]?.toLongOrNull() ?: 0L
        fun int(k: String) = map[k]?.toIntOrNull() ?: 0
        return SchedulerState(
            wifi = Breaker(int("wt"), long("wu")),
            cellular = Breaker(int("ct"), long("cu")),
            lastFinishedAt = long("lf"),
            nextGapMs = long("ng"),
            day = map["d"].orEmpty(),
            dayBytes = long("db"),
            month = map["m"].orEmpty(),
            monthBytes = long("mb"),
            averageDownloadMs = long("av"),
            current = map["cur"].orEmpty(),
            pause = map["p"].orEmpty(),
            wakeAt = long("wa"),
        )
    }
}
