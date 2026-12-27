package lk.smartdata.manager

import lk.smartdata.core.Action
import lk.smartdata.core.BYTES_PER_MB
import lk.smartdata.core.ConnectionId
import lk.smartdata.core.Decision
import lk.smartdata.core.Defaults
import lk.smartdata.core.Evaluation
import lk.smartdata.core.InternetState
import lk.smartdata.core.LimitAlerts
import lk.smartdata.core.ScheduleEngine
import lk.smartdata.core.UsageBook
import lk.smartdata.core.UsageRecord
import lk.smartdata.core.UsageSource
import lk.smartdata.core.WifiBand
import lk.smartdata.manager.data.EventKind
import lk.smartdata.manager.data.EventRow
import lk.smartdata.manager.data.Health
import lk.smartdata.manager.data.SpeedRow
import lk.smartdata.manager.monitor.ConnectionView
import lk.smartdata.manager.monitor.MonitorState
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.random.Random

/** Sample data for demonstration mode only. Never written to storage; every screen shows a demo banner. */
object DemoData {
    private const val HOUR_MS = 3_600_000L
    private val sources = mapOf(
        ConnectionId.ROUTER_1 to UsageSource.PHONE, ConnectionId.ROUTER_2 to UsageSource.PHONE, ConnectionId.MOBILE to UsageSource.SYSTEM,
    )

    private fun now() = ZonedDateTime.now(ZoneId.of("Asia/Colombo"))

    fun usage(): List<UsageRecord> {
        val random = Random(7)
        val today = now().toLocalDate()
        return (0L..180L).flatMap { ago ->
            ConnectionId.entries.flatMap { id ->
                val peak = when (id) { ConnectionId.ROUTER_1 -> 1700; ConnectionId.ROUTER_2 -> 900; ConnectionId.MOBILE -> 350 }
                listOf(true, false).map { daytime ->
                    val mb = random.nextInt(peak / 4, peak).let { if (daytime) it else it / 4 }.toLong()
                    UsageRecord(today.minusDays(ago), id, sources.getValue(id), daytime, mb * BYTES_PER_MB * 9 / 10, mb * BYTES_PER_MB / 10)
                }
            }
        }
    }

    fun state(): MonitorState {
        val now = now()
        val at = now.toInstant().toEpochMilli()
        val rule = ScheduleEngine.activeRule(Defaults.schedules, now)
        val usage = usage()
        return MonitorState(
            updatedAt = at,
            active = ConnectionId.ROUTER_1,
            ssid = "Demo-Fiber-5G",
            band = WifiBand.GHZ_5,
            preferredBand = WifiBand.GHZ_5,
            rssi = -54,
            connections = Defaults.connections.associate { c ->
                val totals = UsageBook.totals(usage, c.id, now.toLocalDate())
                val active = c.id == ConnectionId.ROUTER_1
                c.id to ConnectionView(
                    Health(
                        internet = if (active) InternetState.ONLINE else InternetState.UNKNOWN, checkedAt = at, reachable = true,
                        downMbps = if (active) 46.2 else 17.8, upMbps = if (active) 21.5 else 6.4, speedAt = at - HOUR_MS,
                    ),
                    totals, sources[c.id], LimitAlerts.remainingBytes(c.limits, totals, rule?.daytime ?: true),
                )
            },
            decision = Decision(
                Action.STAY, ConnectionId.ROUTER_1, "C-DATA Fiber is the best permitted connection",
                ConnectionId.entries.map { Evaluation(it, emptySet()) }, rule,
            ),
            nextChange = ScheduleEngine.nextChange(Defaults.schedules, now),
        )
    }

    fun events(): List<EventRow> {
        val at = System.currentTimeMillis()
        return listOf(
            EventRow(at - HOUR_MS, EventKind.SWITCHED, ConnectionId.ROUTER_1, "Switched to C-DATA Fiber: C-DATA Fiber has higher priority and is available again", true, 1),
            EventRow(at - 2 * HOUR_MS, EventKind.SWITCHED, ConnectionId.ROUTER_2, "Switched to Dialog LTE: C-DATA Fiber has no internet", true, 2),
            EventRow(at - 2 * HOUR_MS - 60_000, EventKind.NO_INTERNET, ConnectionId.ROUTER_1, "C-DATA Fiber has no internet", true, 3),
            EventRow(at - 5 * HOUR_MS, EventKind.LIMIT, ConnectionId.MOBILE, "Mobile SIM has used 80% of its daytime allowance", true, 4),
        )
    }

    fun speeds(): List<SpeedRow> {
        val at = System.currentTimeMillis()
        return listOf(
            SpeedRow(at - HOUR_MS, ConnectionId.ROUTER_1, 46.2, 21.5, 1),
            SpeedRow(at - 3 * HOUR_MS, ConnectionId.ROUTER_2, 17.8, 6.4, 2),
        )
    }
}
