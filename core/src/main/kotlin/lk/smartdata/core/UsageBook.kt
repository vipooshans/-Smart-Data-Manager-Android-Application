package lk.smartdata.core

import java.time.LocalDate

/** Where a usage figure came from. The UI always shows this next to the number. */
enum class UsageSource {
    /** Interface counters read from the router: every device on it is included. */
    ROUTER,
    /** Android's NetworkStatsManager: exact for this phone, needs usage access. */
    SYSTEM,
    /** Counter deltas sampled while the app runs: this phone only, gaps are estimated. */
    PHONE,
}

data class UsageRecord(
    val date: LocalDate,
    val connection: ConnectionId,
    val source: UsageSource,
    val daytime: Boolean,
    val rxBytes: Long,
    val txBytes: Long,
) {
    val total: Long get() = rxBytes + txBytes
}

object UsageBook {
    /**
     * Sources overlap (router counters include this phone), so they are never added together.
     * For each day and connection the source that saw the most traffic is the complete one.
     */
    fun best(records: List<UsageRecord>): List<UsageRecord> =
        records.groupBy { it.date to it.connection }.values.flatMap { sameDay ->
            sameDay.groupBy { it.source }.entries
                .sortedBy { it.key }
                .maxBy { (_, rows) -> rows.sumOf { it.total } }.value
        }

    /** Expects the output of [best]. */
    fun totals(best: List<UsageRecord>, connection: ConnectionId, today: LocalDate): UsageTotals {
        val month = best.filter {
            it.connection == connection && it.date.year == today.year && it.date.month == today.month
        }
        val day = month.filter { it.date == today }
        return UsageTotals(
            daytimeBytes = day.filter { it.daytime }.sumOf { it.total },
            dayBytes = day.sumOf { it.total },
            monthBytes = month.sumOf { it.total },
        )
    }

    fun sourceFor(best: List<UsageRecord>, connection: ConnectionId, date: LocalDate): UsageSource? =
        best.firstOrNull { it.connection == connection && it.date == date }?.source
}
