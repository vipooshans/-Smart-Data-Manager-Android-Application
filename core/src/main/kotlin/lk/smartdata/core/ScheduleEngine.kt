package lk.smartdata.core

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

data class ScheduleChange(val at: ZonedDateTime, val rule: ScheduleRule?)

object ScheduleEngine {
    private const val LOOKAHEAD_DAYS = 32L

    fun activeRule(rules: List<ScheduleRule>, now: ZonedDateTime): ScheduleRule? =
        rules.firstOrNull { it.matches(now) }

    /** Time outside every schedule is treated as daytime, so limits are enforced by default. */
    fun isDaytime(rules: List<ScheduleRule>, now: ZonedDateTime): Boolean =
        activeRule(rules, now)?.daytime ?: true

    private fun ScheduleRule.matches(now: ZonedDateTime): Boolean {
        if (!enabled || days.isEmpty()) return false
        val minute = now.hour * 60 + now.minute
        val today = now.toLocalDate()
        if (endMinute > startMinute) return minute in startMinute until endMinute && runsOn(today)
        // Crosses midnight: either tonight's window, or the tail of yesterday's.
        return (minute >= startMinute && runsOn(today)) ||
            (minute < endMinute && runsOn(today.minusDays(1)))
    }

    private fun ScheduleRule.runsOn(date: LocalDate): Boolean =
        date.dayOfWeek in days &&
            startLocalDate?.let { date >= it } != false &&
            endLocalDate?.let { date <= it } != false

    /** The next moment at which a different rule takes over, or `null` if none within a month. */
    fun nextChange(rules: List<ScheduleRule>, now: ZonedDateTime): ScheduleChange? {
        val current = activeRule(rules, now)?.id
        return boundaries(rules, now, LOOKAHEAD_DAYS)
            .firstOrNull { activeRule(rules, it)?.id != current }
            ?.let { ScheduleChange(it, activeRule(rules, it)) }
    }

    /** Midnights and rule edges strictly after [from], in order. */
    fun boundaries(rules: List<ScheduleRule>, from: ZonedDateTime, days: Long): Sequence<ZonedDateTime> {
        val minutes = (rules.filter { it.enabled }.flatMap { listOf(it.startMinute, it.endMinute % 1440) } + 0)
            .distinct().sorted()
        return (0..days).asSequence().flatMap { offset ->
            val date = from.toLocalDate().plusDays(offset)
            minutes.asSequence().map { date.atTime(LocalTime.ofSecondOfDay(it * 60L)).atZone(from.zone) }
        }.filter { it.isAfter(from) }
    }
}

/** The bucket a slice of traffic is stored in. */
data class UsageSlice(val date: LocalDate, val daytime: Boolean, val rxBytes: Long, val txBytes: Long)

object UsageAllocator {
    /**
     * Splits traffic measured between [start] and [end] across midnight and day/night edges in
     * proportion to time. Samples are normally a minute apart, so only gaps are approximated.
     */
    fun split(
        rules: List<ScheduleRule>,
        start: ZonedDateTime,
        end: ZonedDateTime,
        rxBytes: Long,
        txBytes: Long,
    ): List<UsageSlice> {
        if (rxBytes <= 0 && txBytes <= 0) return emptyList()
        val total = end.toEpochSecond() - start.toEpochSecond()
        if (total <= 0) {
            return listOf(UsageSlice(end.toLocalDate(), ScheduleEngine.isDaytime(rules, end), rxBytes, txBytes))
        }
        val days = java.time.temporal.ChronoUnit.DAYS.between(start.toLocalDate(), end.toLocalDate())
        val edges = listOf(start) +
            ScheduleEngine.boundaries(rules, start, days).takeWhile { it.isBefore(end) } + end
        var rxLeft = rxBytes
        var txLeft = txBytes
        return edges.zipWithNext().mapIndexed { i, (a, b) ->
            val last = i == edges.size - 2
            val seconds = b.toEpochSecond() - a.toEpochSecond()
            // The last slice takes the remainder so no byte is lost or counted twice.
            val rx = if (last) rxLeft else (rxBytes.toDouble() * seconds / total).toLong()
            val tx = if (last) txLeft else (txBytes.toDouble() * seconds / total).toLong()
            rxLeft -= rx
            txLeft -= tx
            UsageSlice(a.toLocalDate(), ScheduleEngine.isDaytime(rules, a), rx, tx)
        }
    }

    /** Difference between two readings of a counter that restarts from zero on reboot. */
    fun counterDelta(previous: Long, current: Long): Long =
        if (current >= previous) current - previous else current
}

internal fun Instant.plusMinutes(minutes: Long): Instant = plusSeconds(minutes * 60)
