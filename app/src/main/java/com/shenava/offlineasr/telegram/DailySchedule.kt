package com.shenava.offlineasr.telegram

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/**
 * Pure local-wall-time daily scheduling rules. No Android or TDLib dependencies so all edge cases
 * (DST, timezone changes, stale/duplicate alarms) are unit-testable.
 */
object DailySchedule {
    /** An alarm delayed by more than this is stale and must not send late (e.g. old leftover alarm). */
    const val STALE_WINDOW_MS = 6L * 60L * 60L * 1000L
    /** Small clock/timer tolerance for an alarm firing slightly before its trigger time. */
    const val EARLY_TOLERANCE_MS = 60L * 1000L

    fun nextOccurrence(now: ZonedDateTime, hour: Int, minute: Int): ZonedDateTime {
        require(hour in 0..23 && minute in 0..59) { "Invalid time" }
        var date = now.toLocalDate()
        repeat(370) {
            val candidate = LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(now.zone)
            if (candidate.isAfter(now)) return candidate
            date = date.plusDays(1)
        }
        error("Unable to compute next occurrence")
    }

    /** Same as [nextOccurrence], but never returns an occurrence already claimed for the day. */
    fun nextUnclaimedOccurrence(
        now: ZonedDateTime,
        hour: Int,
        minute: Int,
        lastClaimedKey: String?,
    ): ZonedDateTime {
        var cursor = now
        repeat(370) {
            val candidate = nextOccurrence(cursor, hour, minute)
            if (lastClaimedKey == null || occurrenceKey(candidate) != lastClaimedKey) return candidate
            cursor = candidate
        }
        error("Unable to compute next unclaimed occurrence")
    }

    fun occurrenceKey(at: ZonedDateTime): String = occurrenceKey(at.toLocalDate(), at.hour, at.minute)

    fun occurrenceKey(date: LocalDate, hour: Int, minute: Int): String =
        String.format(Locale.US, "%04d-%02d-%02d %02d:%02d", date.year, date.monthValue, date.dayOfMonth, hour, minute)

    fun zonedAt(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): ZonedDateTime =
        ZonedDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zone)

    sealed class ClaimDecision {
        data object Disabled : ClaimDecision()
        data object Stale : ClaimDecision()
        data object Duplicate : ClaimDecision()
        data class Claim(val key: String) : ClaimDecision()
    }

    fun claim(
        config: DailyConfig,
        token: String?,
        dueAtMs: Long,
        key: String?,
        nowMs: Long,
    ): ClaimDecision {
        if (!config.enabled) return ClaimDecision.Disabled
        val reserved = config.scheduleToken
        if (reserved.isNullOrBlank() || token != reserved) return ClaimDecision.Stale
        val pendingMs = config.pendingOccurrenceMs ?: return ClaimDecision.Stale
        val pendingKey = config.pendingOccurrenceKey ?: return ClaimDecision.Stale
        if (pendingMs != dueAtMs) return ClaimDecision.Stale
        if (key != null && key != pendingKey) return ClaimDecision.Stale
        if (config.lastClaimedKey == pendingKey) return ClaimDecision.Duplicate
        if (dueAtMs - nowMs > EARLY_TOLERANCE_MS) return ClaimDecision.Stale
        if (nowMs - dueAtMs > STALE_WINDOW_MS) return ClaimDecision.Stale
        return ClaimDecision.Claim(pendingKey)
    }
}
