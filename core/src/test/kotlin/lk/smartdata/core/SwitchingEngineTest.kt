package lk.smartdata.core

import lk.smartdata.core.ConnectionId.MOBILE
import lk.smartdata.core.ConnectionId.ROUTER_1
import lk.smartdata.core.ConnectionId.ROUTER_2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

class SwitchingEngineTest {
    private val zone = ZoneId.of("Asia/Colombo")
    private val noon: ZonedDateTime = LocalDateTime.of(2026, 3, 10, 12, 0).atZone(zone)
    private val night: ZonedDateTime = LocalDateTime.of(2026, 3, 10, 2, 0).atZone(zone)

    private val config = AppConfig().let { base ->
        base.withConnection(base.connection(ROUTER_1).copy(router = RouterProfile(ssid5 = "Fiber")))
            .let { it.withConnection(it.connection(ROUTER_2).copy(router = RouterProfile(ssid24 = "Dialog"))) }
    }

    private fun mb(value: Long) = value * BYTES_PER_MB
    private fun used(daytime: Long = 0, day: Long = daytime, month: Long = day) =
        UsageTotals(mb(daytime), mb(day), mb(month))

    private fun decide(
        vararg statuses: ConnectionStatus,
        now: ZonedDateTime = noon,
        active: ConnectionId? = null,
        lastSwitchMinutesAgo: Long? = null,
        cfg: AppConfig = config,
    ) = SwitchingEngine.decide(
        EngineInput(now, cfg, statuses.associateBy { it.id }, active, lastSwitchMinutesAgo?.let { now.minusMinutes(it).toInstant() }),
    )

    private fun online(id: ConnectionId, mbps: Double? = null, usage: UsageTotals = UsageTotals(), now: ZonedDateTime = noon) =
        ConnectionStatus(id, InternetState.ONLINE, true, downMbps = mbps, speedMeasuredAt = now.toInstant(), usage = usage)

    private fun offline(id: ConnectionId) = ConnectionStatus(id, InternetState.OFFLINE, true)

    @Test fun `prefers router 1 when nothing is connected`() {
        val d = decide()
        assertEquals(Action.SWITCH, d.action)
        assertEquals(ROUTER_1, d.target)
    }

    @Test fun `stays on a healthy router 1`() {
        assertEquals(Action.STAY, decide(online(ROUTER_1, 50.0), active = ROUTER_1).action)
    }

    @Test fun `router 1 without internet falls back to router 2 at once`() {
        val d = decide(offline(ROUTER_1), active = ROUTER_1, lastSwitchMinutesAgo = 0)
        assertEquals(Action.SWITCH to ROUTER_2, d.action to d.target)
    }

    @Test fun `night failover goes router 2 then mobile`() {
        val r1Failed = ConnectionStatus(ROUTER_1, reachable = false)
        assertEquals(ROUTER_2, decide(r1Failed, now = night).target)
        assertEquals(MOBILE, decide(r1Failed, offline(ROUTER_2), now = night, active = ROUTER_2).target)
    }

    @Test fun `night ignores daytime allowance but mobile obeys its daily limit`() {
        assertEquals(ROUTER_1, decide(online(ROUTER_1, 50.0, used(2500), night), now = night, active = ROUTER_1).target)
        val d = decide(
            ConnectionStatus(ROUTER_1, reachable = false),
            ConnectionStatus(ROUTER_2, reachable = false),
            ConnectionStatus(MOBILE, usage = used(0, 2000)),
            now = night,
        )
        assertEquals(Action.NONE_AVAILABLE, d.action)
    }

    @Test fun `exhausted daytime allowance moves traffic to the next connection`() {
        val d = decide(online(ROUTER_1, 50.0, used(2000)), active = ROUTER_1)
        assertEquals(ROUTER_2, d.target)
        assertTrue(d.reason.contains("allowance"))
    }

    @Test fun `one byte below the limit is still allowed`() {
        val usage = UsageTotals(mb(2000) - 1, mb(2000) - 1, mb(2000) - 1)
        assertEquals(Action.STAY, decide(online(ROUTER_1, 50.0, usage), active = ROUTER_1).action)
    }

    @Test fun `never selects any exhausted connection`() {
        val d = decide(
            online(ROUTER_1, 50.0, used(2000)), online(ROUTER_2, 20.0, used(2100)), online(MOBILE, 20.0, used(1000)),
            active = ROUTER_1,
        )
        assertEquals(Action.NONE_AVAILABLE, d.action)
        assertEquals(null, d.target)
    }

    @Test fun `mobile daytime limit is 1000 MB even though the daily limit is 2000`() {
        val down = arrayOf(ConnectionStatus(ROUTER_1, reachable = false), ConnectionStatus(ROUTER_2, reachable = false))
        assertEquals(MOBILE, decide(*down, ConnectionStatus(MOBILE, usage = used(999))).target)
        assertEquals(null, decide(*down, ConnectionStatus(MOBILE, usage = used(1000))).target)
    }

    @Test fun `monthly limit applies at any hour`() {
        val capped = config.withConnection(config.connection(ROUTER_1).copy(limits = DataLimits(monthlyMb = 100)))
        assertEquals(ROUTER_2, decide(ConnectionStatus(ROUTER_1, usage = used(0, 0, 100)), now = night, cfg = capped).target)
    }

    @Test fun `slow router 1 yields to router 2 that meets its own minimum`() {
        assertEquals(ROUTER_2, decide(online(ROUTER_1, 9.9), online(ROUTER_2, 5.0), active = ROUTER_1).target)
        assertEquals(ROUTER_1, decide(online(ROUTER_1, 10.0), online(ROUTER_2, 30.0), active = ROUTER_1).target)
    }

    @Test fun `when both routers are slow the faster one wins and SIM data is spared`() {
        val both = arrayOf(online(ROUTER_1, 3.0), online(ROUTER_2, 4.0))
        assertEquals(ROUTER_2, decide(*both, active = ROUTER_1).target)
        assertEquals(MOBILE, decide(*both, active = ROUTER_1, cfg = config.copy(useMobileWhenRoutersSlow = true)).target)
    }

    @Test fun `an old speed result no longer counts against a router`() {
        val stale = online(ROUTER_1, 1.0).copy(speedMeasuredAt = noon.minusMinutes(241).toInstant())
        assertEquals(ROUTER_1, decide(stale).target)
    }

    @Test fun `returns to router 1 only after the recovery delay`() {
        fun backFor(minutes: Long) = ConnectionStatus(ROUTER_1, reachable = true, reachableSince = noon.minusMinutes(minutes).toInstant())
        val r2 = online(ROUTER_2, 20.0)
        assertEquals(Action.STAY, decide(backFor(9), r2, active = ROUTER_2, lastSwitchMinutesAgo = 60).action)
        val d = decide(backFor(10), r2, active = ROUTER_2, lastSwitchMinutesAgo = 60)
        assertEquals(Action.SWITCH to ROUTER_1, d.action to d.target)
    }

    @Test fun `minimum interval blocks optional switches but not failover`() {
        assertEquals(Action.STAY, decide(online(ROUTER_2, 20.0), active = ROUTER_2, lastSwitchMinutesAgo = 4).action)
        assertEquals(Action.SWITCH, decide(offline(ROUTER_2), active = ROUTER_2, lastSwitchMinutesAgo = 4).action)
    }

    @Test fun `repeated failures back off and are capped`() {
        fun wait(failures: Int) = SwitchingEngine.backoffMinutes(config, ConnectionStatus(ROUTER_1, consecutiveFailures = failures))
        assertEquals(listOf(10L, 20L, 40L, 80L, 120L, 120L), (1..6).map(::wait))
        val failed = ConnectionStatus(ROUTER_1, reachable = true, lastFailureAt = noon.minusMinutes(15).toInstant(), consecutiveFailures = 2)
        assertEquals(ROUTER_2, decide(failed).target)
        assertEquals(ROUTER_1, decide(failed.copy(consecutiveFailures = 1)).target)
    }

    @Test fun `automatic switching off only recommends`() {
        assertEquals(Action.RECOMMEND, decide(cfg = config.copy(autoSwitch = false)).action)
        val manualDay = config.copy(schedules = config.schedules.map { it.copy(autoSwitch = false) })
        assertEquals(Action.RECOMMEND, decide(cfg = manualDay).action)
    }

    @Test fun `disabled and unconfigured connections are skipped`() {
        assertEquals(ROUTER_2, decide(cfg = config.withConnection(config.connection(ROUTER_1).copy(enabled = false))).target)
        assertEquals(MOBILE, decide(cfg = AppConfig()).target)
    }

    @Test fun `custom rule can change priority and forbid a connection`() {
        val rule = ScheduleRule("x", "LTE only", startMinute = 600, endMinute = 840, priority = listOf(ROUTER_2))
        val custom = config.copy(schedules = listOf(rule) + config.schedules)
        val d = decide(online(ROUTER_1, 50.0), active = ROUTER_1, cfg = custom)
        assertEquals(Action.SWITCH to ROUTER_2, d.action to d.target)
        assertEquals(ROUTER_1, decide(online(ROUTER_1, 50.0), active = ROUTER_1, cfg = custom, now = noon.plusHours(2)).target)
    }

    @Test fun `midnight makes router 1 eligible again`() {
        val before = LocalDateTime.of(2026, 3, 10, 23, 59).atZone(zone)
        val r2 = online(ROUTER_2, 20.0, now = before)
        assertEquals(ROUTER_2, decide(ConnectionStatus(ROUTER_1, usage = used(2000)), r2, active = ROUTER_2, now = before).target)
        assertEquals(ROUTER_1, decide(ConnectionStatus(ROUTER_1, usage = used(0, 0, 2000)), r2, active = ROUTER_2, now = before.plusMinutes(1)).target)
    }
}
