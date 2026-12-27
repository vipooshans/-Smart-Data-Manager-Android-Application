package lk.smartdata.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class ScheduleAndUsageTest {
    private val zone = ZoneId.of("Asia/Colombo")
    private val rules = Defaults.schedules
    private fun at(day: Int, hour: Int, minute: Int = 0) = LocalDateTime.of(2026, 3, day, hour, minute).atZone(zone)

    @Test fun `default schedule edges`() {
        assertEquals("night", ScheduleEngine.activeRule(rules, at(10, 0))?.id)
        assertEquals("night", ScheduleEngine.activeRule(rules, at(10, 7, 59))?.id)
        assertEquals("day", ScheduleEngine.activeRule(rules, at(10, 8))?.id)
        assertEquals("day", ScheduleEngine.activeRule(rules, at(10, 23, 59))?.id)
    }

    @Test fun `next change is 8 AM then midnight`() {
        assertEquals(at(10, 8), ScheduleEngine.nextChange(rules, at(10, 3))?.at)
        assertEquals(at(11, 0), ScheduleEngine.nextChange(rules, at(10, 8))?.at)
        assertNull(ScheduleEngine.nextChange(emptyList(), at(10, 8)))
    }

    @Test fun `window crossing midnight belongs to its start day`() {
        val rule = ScheduleRule("w", "Fri night", startMinute = 22 * 60, endMinute = 360, days = setOf(DayOfWeek.FRIDAY))
        // 13 March 2026 is a Friday.
        assertEquals("w", ScheduleEngine.activeRule(listOf(rule), at(13, 23))?.id)
        assertEquals("w", ScheduleEngine.activeRule(listOf(rule), at(14, 5))?.id)
        assertNull(ScheduleEngine.activeRule(listOf(rule), at(13, 5)))
        assertNull(ScheduleEngine.activeRule(listOf(rule), at(14, 23)))
    }

    @Test fun `date range is inclusive`() {
        val rule = ScheduleRule("d", "Trip", startMinute = 0, endMinute = 1440, startDate = "2026-03-10", endDate = "2026-03-11")
        assertEquals(listOf(false, true, true, false), (9..12).map { ScheduleEngine.activeRule(listOf(rule), at(it, 12)) != null })
    }

    @Test fun `usage across midnight is split without losing bytes`() {
        val slices = UsageAllocator.split(rules, at(10, 23), at(11, 1), 1001, 7)
        assertEquals(listOf(LocalDate.of(2026, 3, 10), LocalDate.of(2026, 3, 11)), slices.map { it.date })
        assertEquals(listOf(true, false), slices.map { it.daytime })
        assertEquals(1001L, slices.sumOf { it.rxBytes })
        assertEquals(7L, slices.sumOf { it.txBytes })
        assertEquals(500L, slices.first().rxBytes)
    }

    @Test fun `long gap splits at 8 AM too`() {
        assertEquals(3, UsageAllocator.split(rules, at(10, 23), at(11, 9), 1000, 0).size)
    }

    @Test fun `counter restart is not negative usage`() {
        assertEquals(50L, UsageAllocator.counterDelta(100, 150))
        assertEquals(30L, UsageAllocator.counterDelta(100, 30))
    }

    @Test fun `alerts fire at 80 and 100 percent with one key each`() {
        val r1 = Defaults.connections[0]
        fun alerts(mb: Long, daytime: Boolean = true) =
            LimitAlerts.crossed(r1, UsageTotals(mb * BYTES_PER_MB, 0, 0), listOf(80, 100), LocalDate.of(2026, 3, 10), daytime)
        assertEquals(emptyList<Int>(), alerts(1599).map { it.percent })
        assertEquals(listOf(80), alerts(1600).map { it.percent })
        assertEquals(listOf(100), alerts(2000).map { it.percent })
        assertEquals(emptyList<Int>(), alerts(2000, daytime = false).map { it.percent })
    }

    @Test fun `remaining is the tightest limit`() {
        val limits = DataLimits(1000, 2000, null)
        val usage = UsageTotals(100 * BYTES_PER_MB, 1500 * BYTES_PER_MB, 0)
        assertEquals(500 * BYTES_PER_MB, LimitAlerts.remainingBytes(limits, usage, true))
        assertNull(LimitAlerts.remainingBytes(DataLimits(), usage, true))
    }

    @Test fun `band selection prefers 5 GHz with hysteresis`() {
        fun pick(r5: Int?, r24: Int?, cur: WifiBand?) = BandSelector.preferred(r5, r24, cur, -72)
        assertEquals(WifiBand.GHZ_5, pick(-70, -40, null))
        assertEquals(WifiBand.GHZ_2_4, pick(-73, -40, WifiBand.GHZ_5))
        assertEquals(WifiBand.GHZ_2_4, pick(-70, -40, WifiBand.GHZ_2_4))
        assertEquals(WifiBand.GHZ_5, pick(-67, -40, WifiBand.GHZ_2_4))
        assertEquals(WifiBand.GHZ_2_4, pick(null, -80, null))
        assertEquals(WifiBand.GHZ_5, pick(-85, null, null))
    }

    @Test fun `throughput in megabits`() {
        assertEquals(8.0, Throughput.mbps(1_000_000, 1_000_000_000)!!, 1e-9)
        assertNull(Throughput.mbps(0, 5))
    }
}
