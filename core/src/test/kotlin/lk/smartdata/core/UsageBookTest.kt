package lk.smartdata.core

import lk.smartdata.core.ConnectionId.ROUTER_1
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class UsageBookTest {
    private val today = LocalDate.of(2026, 3, 10)
    private fun row(source: UsageSource, bytes: Long, daytime: Boolean = true, date: LocalDate = today) =
        UsageRecord(date, ROUTER_1, source, daytime, bytes, 0)

    @Test fun `overlapping sources are never summed`() {
        val best = UsageBook.best(listOf(row(UsageSource.PHONE, 300), row(UsageSource.ROUTER, 900), row(UsageSource.ROUTER, 50, false)))
        assertEquals(UsageTotals(900, 950, 950), UsageBook.totals(best, ROUTER_1, today))
        assertEquals(UsageSource.ROUTER, UsageBook.sourceFor(best, ROUTER_1, today))
    }

    @Test fun `each day picks its own source and other months are excluded`() {
        val best = UsageBook.best(
            listOf(
                row(UsageSource.PHONE, 10), row(UsageSource.ROUTER, 5),
                row(UsageSource.PHONE, 7, date = today.minusDays(1)),
                row(UsageSource.PHONE, 1000, date = today.minusMonths(1)),
            ),
        )
        assertEquals(UsageTotals(10, 10, 17), UsageBook.totals(best, ROUTER_1, today))
    }
}
