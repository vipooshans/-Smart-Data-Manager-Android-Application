package lk.smartdata.core

import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate

/** 1 MB = 1,000,000 bytes, the unit ISPs and Android's own data settings use. */
const val BYTES_PER_MB = 1_000_000L

enum class ConnectionId(val isWifi: Boolean) {
    ROUTER_1(true),
    ROUTER_2(true),
    MOBILE(false),
}

/** Limits are in MB. `null` means "no limit". */
@Serializable
data class DataLimits(
    val daytimeMb: Long? = null,
    val dailyMb: Long? = null,
    val monthlyMb: Long? = null,
)

@Serializable
enum class WifiSecurity { WPA2, WPA3, OPEN }

/**
 * How to recognise and join a router. Secrets are held here only in encrypted form
 * (the app module encrypts them with an Android Keystore key).
 */
@Serializable
data class RouterProfile(
    val ssid5: String = "",
    val ssid24: String = "",
    val security: WifiSecurity = WifiSecurity.WPA2,
    val encryptedPassphrase: String = "",
    /** Used to recognise the router when Android withholds the SSID (no location permission). */
    val gatewayIp: String = "",
    val snmpEnabled: Boolean = false,
    val encryptedSnmpCommunity: String = "",
    /** ifIndex of the WAN interface in the router's IF-MIB. */
    val snmpInterfaceIndex: Int? = null,
) {
    val ssids: List<String> get() = listOf(ssid5, ssid24).filter { it.isNotBlank() }.distinct()
}

@Serializable
data class ConnectionConfig(
    val id: ConnectionId,
    val name: String,
    val enabled: Boolean = true,
    /** 0 disables the speed rule for this connection. */
    val minDownMbps: Double = 0.0,
    val limits: DataLimits = DataLimits(),
    val router: RouterProfile? = null,
)

/**
 * A time window. [endMinute] is exclusive; 1440 means midnight at the end of the day.
 * If [endMinute] <= [startMinute] the window runs past midnight and belongs to the day it started on.
 */
@Serializable
data class ScheduleRule(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val startMinute: Int,
    val endMinute: Int,
    val days: Set<DayOfWeek> = DayOfWeek.entries.toSet(),
    /** ISO dates, inclusive. `null` means open-ended. */
    val startDate: String? = null,
    val endDate: String? = null,
    val priority: List<ConnectionId> = ConnectionId.entries,
    /** Whether usage in this window counts against, and is limited by, the daytime allowance. */
    val daytime: Boolean = true,
    val autoSwitch: Boolean = true,
) {
    val startLocalDate: LocalDate? get() = startDate?.let(LocalDate::parse)
    val endLocalDate: LocalDate? get() = endDate?.let(LocalDate::parse)
}

@Serializable
enum class AlertType {
    ROUTER_1_DISCONNECTED,
    ROUTER_2_DISCONNECTED,
    MOBILE_ACTIVATED,
    SWITCHED,
    DATA_WARNING,
    DATA_EXHAUSTED,
    SLOW_SPEED,
    SCHEDULED_SWITCH,
    ACTION_NEEDED,
}

@Serializable
data class AppConfig(
    val zoneId: String = "Asia/Colombo",
    val autoSwitch: Boolean = true,
    val connections: List<ConnectionConfig> = Defaults.connections,
    /** First matching rule wins, so more specific rules belong at the top. */
    val schedules: List<ScheduleRule> = Defaults.schedules,
    val checkIntervalSec: Int = 1800,
    val speedTestEnabled: Boolean = true,
    val speedTestIntervalMin: Int = 120,
    val speedTestDownloadMb: Int = 2,
    /** Automatic speed tests on the SIM burn the scarcest allowance, so they are opt-in. */
    val speedTestOnMobile: Boolean = false,
    val recoveryDelayMin: Int = 10,
    val minSwitchIntervalMin: Int = 5,
    /** When false, a slow router is still preferred over spending SIM data. */
    val useMobileWhenRoutersSlow: Boolean = false,
    val warningPercents: List<Int> = listOf(80, 100),
    val mutedAlerts: Set<AlertType> = emptySet(),
    val min5GhzRssi: Int = -72,
) {
    fun connection(id: ConnectionId): ConnectionConfig = connections.first { it.id == id }

    fun withConnection(updated: ConnectionConfig): AppConfig =
        copy(connections = connections.map { if (it.id == updated.id) updated else it })
}

object Defaults {
    val connections = listOf(
        ConnectionConfig(
            id = ConnectionId.ROUTER_1,
            name = "C-DATA Fiber",
            minDownMbps = 10.0,
            limits = DataLimits(daytimeMb = 2000),
            router = RouterProfile(),
        ),
        ConnectionConfig(
            id = ConnectionId.ROUTER_2,
            name = "Dialog LTE",
            minDownMbps = 5.0,
            limits = DataLimits(daytimeMb = 2000),
            router = RouterProfile(),
        ),
        ConnectionConfig(
            id = ConnectionId.MOBILE,
            name = "Mobile SIM",
            limits = DataLimits(daytimeMb = 1000, dailyMb = 2000),
        ),
    )

    val schedules = listOf(
        ScheduleRule(id = "night", name = "Night", startMinute = 0, endMinute = 480, daytime = false),
        ScheduleRule(id = "day", name = "Day", startMinute = 480, endMinute = 1440, daytime = true),
    )
}

data class UsageTotals(val daytimeBytes: Long = 0, val dayBytes: Long = 0, val monthBytes: Long = 0)

enum class InternetState { ONLINE, OFFLINE, UNKNOWN }

/** Everything the engine knows about one connection. `null`/UNKNOWN means "not measured", never "fine". */
data class ConnectionStatus(
    val id: ConnectionId,
    val internet: InternetState = InternetState.UNKNOWN,
    /** Wi-Fi in scan range, or SIM ready with mobile data on. `null` when Android will not tell us. */
    val reachable: Boolean? = null,
    val reachableSince: Instant? = null,
    val lastFailureAt: Instant? = null,
    val consecutiveFailures: Int = 0,
    val downMbps: Double? = null,
    val speedMeasuredAt: Instant? = null,
    val usage: UsageTotals = UsageTotals(),
)
