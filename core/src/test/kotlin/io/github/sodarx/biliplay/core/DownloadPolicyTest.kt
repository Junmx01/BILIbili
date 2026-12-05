package io.github.sodarx.biliplay.core

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadPolicyTest {
    private val now = 1_800_000_000_000L
    private val song = QueuedItem("a", 240, DownloadPolicy.STANDARD_BYTES_PER_SECOND)
    private val mix = QueuedItem("mix", 90 * 60, DownloadPolicy.STANDARD_BYTES_PER_SECOND)
    private val idle = SchedulerState(day = "2026-12-05", month = "2026-12")

    @Test
    fun riskControlCodesTripTheBreakerAndMissingVideosAreSkipped() {
        for (code in listOf(403, 412, 429))
            assertEquals(AttemptKind.Throttled, DownloadPolicy.classify(code, null))
        // A Range-less request refused by a CDN mirror is not rate limiting.
        assertEquals(AttemptKind.Transient, DownloadPolicy.classify(567, null))
        for (code in listOf(-412, -352, -509, -799, 412, 429))
            assertEquals(AttemptKind.Throttled, DownloadPolicy.classify(null, code))
        assertEquals(AttemptKind.Gone, DownloadPolicy.classify(404, null))
        assertEquals(AttemptKind.Gone, DownloadPolicy.classify(null, 62002))
        assertEquals(AttemptKind.Transient, DownloadPolicy.classify(500, null))
        assertEquals(AttemptKind.Transient, DownloadPolicy.classify(null, null))
    }

    @Test
    fun gapsStayBetween30And90Seconds() {
        val random = Random(7)
        val gaps = List(10_000) { DownloadPolicy.gap(random) }
        assertTrue(gaps.all { it in 30_000L..90_000L })
        // Spread over the whole range, not stuck at one value.
        assertTrue(gaps.minOrNull()!! < 32_000 && gaps.maxOrNull()!! > 88_000)
    }

    @Test
    fun cooldownDoublesFrom30MinutesAndCapsAt8Hours() {
        val minute = 60_000L
        assertEquals(
            listOf(30, 60, 120, 240, 480, 480, 480).map { it * minute },
            (1..7).map(DownloadPolicy::cooldown),
        )
    }

    @Test
    fun breakerIsPerNetwork() {
        val tripped =
            DownloadPolicy.afterAttempt(idle, NetKind.Wifi, AttemptKind.Throttled, now, 0, 0, Random(1))
        assertTrue(tripped.wifi.open(now + 1))
        assertEquals(now + 30 * 60_000L, tripped.wifi.openUntil)
        // WiFi is blocked ...
        val onWifi = DownloadPolicy.decide(listOf(song), NetKind.Wifi, false, tripped, now + 100_000)
        assertTrue(onWifi is Decision.Wait && onWifi.reason.contains("WiFi"))
        // ... but once the gap has passed, 4G may carry on at the same slow pace.
        val later = now + tripped.nextGapMs + 1
        assertEquals(
            Decision.Run("a"),
            DownloadPolicy.decide(listOf(song), NetKind.Cellular, false, tripped, later),
        )
    }

    @Test
    fun secondThrottleDoublesTheCooldownAndSuccessResetsIt() {
        val random = Random(2)
        val once = DownloadPolicy.afterAttempt(idle, NetKind.Wifi, AttemptKind.Throttled, now, 0, 0, random)
        val probeAt = once.wifi.openUntil
        val twice =
            DownloadPolicy.afterAttempt(once, NetKind.Wifi, AttemptKind.Throttled, probeAt, 0, 0, random)
        assertEquals(2, twice.wifi.trips)
        assertEquals(probeAt + 60 * 60_000L, twice.wifi.openUntil)
        val ok =
            DownloadPolicy.afterAttempt(twice, NetKind.Wifi, AttemptKind.Ok, twice.wifi.openUntil, 4_000_000, 5_000, random)
        assertEquals(Breaker(), ok.wifi)
    }

    @Test
    fun theNextSongWaitsForTheRandomGap() {
        val after = DownloadPolicy.afterAttempt(idle, NetKind.Wifi, AttemptKind.Ok, now, 4_000_000, 8_000, Random(3))
        val soon = DownloadPolicy.decide(listOf(song), NetKind.Wifi, false, after, now + 10_000)
        assertEquals(Decision.Wait("", after.nextGapMs - 10_000), soon)
        assertEquals(
            Decision.Run("a"),
            DownloadPolicy.decide(listOf(song), NetKind.Wifi, false, after, now + after.nextGapMs),
        )
    }

    @Test
    fun neverDownloadsWhileRoaming() {
        val d = DownloadPolicy.decide(listOf(song), NetKind.Cellular, true, idle, now)
        assertTrue(d is Decision.Wait && d.reason.contains("漫游"))
        val wifiRoaming = DownloadPolicy.decide(listOf(song), NetKind.Wifi, true, idle, now)
        assertTrue(wifiRoaming is Decision.Wait)
    }

    @Test
    fun longMixesOnlyOnWifiAndShortSongsGoFirstOnCellular() {
        assertEquals(Decision.Run("mix"), DownloadPolicy.decide(listOf(mix, song), NetKind.Wifi, false, idle, now))
        assertEquals(Decision.Run("a"), DownloadPolicy.decide(listOf(mix, song), NetKind.Cellular, false, idle, now))
        val onlyMix = DownloadPolicy.decide(listOf(mix), NetKind.Cellular, false, idle, now)
        assertEquals(Decision.Wait("剩下的是长合集，只在 WiFi 下载", 0, wifiOnly = true), onlyMix)
    }

    @Test
    fun cellularBudgetPerDayAndMonth() {
        val limits = CellularLimits(dailyBytes = 100L * 1024 * 1024, monthlyBytes = 1536L * 1024 * 1024)
        val dayFull = idle.copy(dayBytes = 100L * 1024 * 1024 - 1_000_000)
        val d = DownloadPolicy.decide(listOf(song), NetKind.Cellular, false, dayFull, now, limits)
        assertEquals(Decision.Wait("今日 4G 下载额度已用完，等待 WiFi", 0, wifiOnly = true), d)
        // WiFi ignores the 4G budget.
        assertEquals(Decision.Run("a"), DownloadPolicy.decide(listOf(song), NetKind.Wifi, false, dayFull, now, limits))
        val monthFull = idle.copy(monthBytes = 1536L * 1024 * 1024)
        val m = DownloadPolicy.decide(listOf(song), NetKind.Cellular, false, monthFull, now, limits)
        assertTrue(m is Decision.Wait && m.reason.startsWith("本月"))
    }

    @Test
    fun cellularBytesAreCountedAndRollOver() {
        val used =
            DownloadPolicy.afterAttempt(idle, NetKind.Cellular, AttemptKind.Ok, now, 5_000_000, 3_000, Random(4))
        assertEquals(5_000_000, used.dayBytes)
        assertEquals(5_000_000, used.monthBytes)
        val wifi = DownloadPolicy.afterAttempt(used, NetKind.Wifi, AttemptKind.Ok, now, 9_000_000, 3_000, Random(4))
        assertEquals(5_000_000, wifi.dayBytes)
        val tomorrow = wifi.rolled("2026-12-06", "2026-12")
        assertEquals(0, tomorrow.dayBytes)
        assertEquals(5_000_000, tomorrow.monthBytes)
        assertEquals(0, tomorrow.rolled("2027-01-01", "2027-01").monthBytes)
    }

    @Test
    fun estimateCountsDownloadsAndGaps() {
        val s = idle.copy(averageDownloadMs = 10_000)
        assertEquals(0, DownloadPolicy.estimateMs(0, s, now))
        // 3 downloads of 10 s and 2 average gaps of 60 s.
        assertEquals(30_000 + 120_000L, DownloadPolicy.estimateMs(3, s, now))
    }

    @Test
    fun stateSurvivesEncoding() {
        val s =
            SchedulerState(
                Breaker(2, now + 5), Breaker(1, now + 9), now, 61_000, "2026-12-05", 123,
                "2026-12", 456, 7_000, "id-1", "B站限流冷却中（WiFi）", now + 1000,
            )
        assertEquals(s, DownloadPolicy.decode(DownloadPolicy.encode(s)))
        assertEquals(SchedulerState(), DownloadPolicy.decode(""))
    }

    @Test
    fun emptyQueueIsIdle() {
        assertEquals(Decision.Idle, DownloadPolicy.decide(emptyList(), NetKind.Wifi, false, idle, now))
    }
}
