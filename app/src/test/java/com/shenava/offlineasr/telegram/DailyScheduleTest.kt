package com.shenava.offlineasr.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class DailyScheduleTest {
    private val tehran = ZoneId.of("Asia/Tehran")
    private val newYork = ZoneId.of("America/New_York")

    private fun at(zone: ZoneId, y: Int, m: Int, d: Int, h: Int, min: Int, s: Int = 0): ZonedDateTime =
        ZonedDateTime.of(y, m, d, h, min, s, 0, zone)

    @Test
    fun nextOccurrenceIsTodayIfTimeIsStillAhead() {
        val now = at(tehran, 2026, 5, 10, 8, 59, 59)
        val next = DailySchedule.nextOccurrence(now, 9, 0)
        assertEquals(at(tehran, 2026, 5, 10, 9, 0), next)
    }

    @Test
    fun nextOccurrenceRollsToTomorrowAtExactTimeAndAfter() {
        val exact = at(tehran, 2026, 5, 10, 9, 0)
        assertEquals(at(tehran, 2026, 5, 11, 9, 0), DailySchedule.nextOccurrence(exact, 9, 0))
        assertEquals(
            at(tehran, 2026, 5, 11, 9, 0),
            DailySchedule.nextOccurrence(at(tehran, 2026, 5, 10, 9, 1), 9, 0),
        )
    }

    @Test
    fun nextOccurrenceCrossesMonthAndYearBoundaries() {
        assertEquals(
            at(tehran, 2026, 1, 1, 7, 30),
            DailySchedule.nextOccurrence(at(tehran, 2025, 12, 31, 23, 59), 7, 30),
        )
        assertEquals(
            at(tehran, 2028, 3, 1, 7, 30),
            DailySchedule.nextOccurrence(at(tehran, 2028, 2, 29, 12, 0), 7, 30),
        )
    }

    @Test
    fun timezoneChangeAltersLocalWallClockOccurrenceForSameInstant() {
        val instant = at(tehran, 2026, 5, 10, 12, 0)
        val sameInstantInNewYork = instant.withZoneSameInstant(newYork)
        val nextTehran = DailySchedule.nextOccurrence(instant, 9, 0)
        val nextNewYork = DailySchedule.nextOccurrence(sameInstantInNewYork, 9, 0)
        assertEquals(LocalTime.of(9, 0), nextTehran.toLocalTime())
        assertEquals(LocalTime.of(9, 0), nextNewYork.toLocalTime())
        // It is already past 09:00 in Tehran (next day) but still before 09:00 in New York (same day).
        assertEquals(LocalDate.of(2026, 5, 11), nextTehran.toLocalDate())
        assertEquals(LocalDate.of(2026, 5, 10), nextNewYork.toLocalDate())
        assertTrue(nextNewYork.toInstant().isBefore(nextTehran.toInstant()))
    }

    @Test
    fun dstSpringForwardKeepsLocalWallTimeAndMovesToNextValidInstant() {
        // 2026-03-08 02:30 does not exist in New York; 09:00 is unaffected.
        val now = at(newYork, 2026, 3, 8, 0, 30)
        val next = DailySchedule.nextOccurrence(now, 9, 0)
        assertEquals(at(newYork, 2026, 3, 8, 9, 0), next)
        assertTrue(next.isAfter(now))
        // An occurrence beyond the gap still returns a single valid future instant.
        val gap = DailySchedule.nextOccurrence(at(newYork, 2026, 3, 8, 0, 30), 2, 30)
        assertTrue(gap.isAfter(now))
        assertEquals(LocalDate.of(2026, 3, 8), gap.toLocalDate())
    }

    @Test
    fun dstFallBackStillProducesNextDayAfterOccurrence() {
        val now = at(newYork, 2026, 11, 1, 1, 30)
        val next = DailySchedule.nextOccurrence(now, 1, 30)
        assertTrue(next.isAfter(now))
        assertEquals(LocalDate.of(2026, 11, 2), next.toLocalDate())
        assertEquals(LocalTime.of(1, 30), next.toLocalTime())
    }

    @Test
    fun occurrenceKeyIsStableLocalDateAndTime() {
        val key = DailySchedule.occurrenceKey(LocalDate.of(2026, 1, 5), 9, 5)
        assertEquals("2026-01-05 09:05", key)
        assertEquals(key, DailySchedule.occurrenceKey(at(tehran, 2026, 1, 5, 9, 5)))
    }

    @Test
    fun nextUnclaimedOccurrenceSkipsAlreadyClaimedKey() {
        val now = at(tehran, 2026, 5, 10, 8, 0)
        val todayKey = DailySchedule.occurrenceKey(at(tehran, 2026, 5, 10, 9, 0))
        val next = DailySchedule.nextUnclaimedOccurrence(now, 9, 0, todayKey)
        assertEquals(at(tehran, 2026, 5, 11, 9, 0), next)
        assertEquals(at(tehran, 2026, 5, 10, 9, 0), DailySchedule.nextUnclaimedOccurrence(now, 9, 0, null))
    }

    private val baseConfig = DailyConfig(
        enabled = true,
        hour = 9,
        minute = 0,
        scheduleToken = "token-1",
        senderUserId = 11L,
        recipientChatId = 22L,
        recipientUserId = 22L,
        filePath = "C:/private/file.pdf",
        fileName = "file.pdf",
        fileSize = 12L,
        fileSha256 = "abc",
        pendingOccurrenceMs = 1_000_000L,
        pendingOccurrenceKey = "2026-05-10 09:00",
    )

    @Test
    fun claimRejectsDisabledMissingTokenAndMismatches() {
        val due = 1_000_000L
        val key = "2026-05-10 09:00"
        assertEquals(
            DailySchedule.ClaimDecision.Disabled,
            DailySchedule.claim(baseConfig.copy(enabled = false), "token-1", due, key, due),
        )
        assertEquals(
            DailySchedule.ClaimDecision.Stale,
            DailySchedule.claim(baseConfig.copy(scheduleToken = null), null, due, key, due),
        )
        assertEquals(
            DailySchedule.ClaimDecision.Stale,
            DailySchedule.claim(baseConfig, "token-2", due, key, due),
        )
        assertEquals(
            DailySchedule.ClaimDecision.Stale,
            DailySchedule.claim(baseConfig, "token-1", due + 1, key, due + 1),
        )
        assertEquals(
            DailySchedule.ClaimDecision.Stale,
            DailySchedule.claim(baseConfig, "token-1", due, "2026-05-11 09:00", due),
        )
        assertEquals(
            DailySchedule.ClaimDecision.Stale,
            DailySchedule.claim(baseConfig.copy(pendingOccurrenceMs = null), "token-1", due, key, due),
        )
    }

    @Test
    fun claimRejectsDuplicateAndStaleOrEarlyFiring() {
        val due = 1_000_000L
        val key = "2026-05-10 09:00"
        assertEquals(
            DailySchedule.ClaimDecision.Duplicate,
            DailySchedule.claim(baseConfig.copy(lastClaimedKey = key), "token-1", due, key, due),
        )
        assertEquals(
            DailySchedule.ClaimDecision.Stale,
            DailySchedule.claim(
                baseConfig,
                "token-1",
                due,
                key,
                due - DailySchedule.EARLY_TOLERANCE_MS - 1,
            ),
        )
        assertEquals(
            DailySchedule.ClaimDecision.Stale,
            DailySchedule.claim(
                baseConfig,
                "token-1",
                due,
                key,
                due + DailySchedule.STALE_WINDOW_MS + 1,
            ),
        )
    }

    @Test
    fun claimAcceptsDueOccurrenceWithinToleranceAndWindow() {
        val due = 1_000_000L
        val key = "2026-05-10 09:00"
        assertEquals(
            DailySchedule.ClaimDecision.Claim(key),
            DailySchedule.claim(baseConfig, "token-1", due, key, due),
        )
        assertEquals(
            DailySchedule.ClaimDecision.Claim(key),
            DailySchedule.claim(
                baseConfig,
                "token-1",
                due,
                key,
                due - DailySchedule.EARLY_TOLERANCE_MS,
            ),
        )
        assertEquals(
            DailySchedule.ClaimDecision.Claim(key),
            DailySchedule.claim(
                baseConfig,
                "token-1",
                due,
                key,
                due + DailySchedule.STALE_WINDOW_MS,
            ),
        )
        // A null occurrence key from a legacy/alarm intent is tolerated if pending fields match.
        assertEquals(
            DailySchedule.ClaimDecision.Claim(key),
            DailySchedule.claim(baseConfig, "token-1", due, null, due),
        )
    }
}
