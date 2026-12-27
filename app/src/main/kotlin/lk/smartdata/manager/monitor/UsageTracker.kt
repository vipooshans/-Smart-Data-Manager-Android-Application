package lk.smartdata.manager.monitor

import android.app.AppOpsManager
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.os.Build
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import lk.smartdata.core.AppConfig
import lk.smartdata.core.ConnectionId
import lk.smartdata.core.ScheduleEngine
import lk.smartdata.core.UsageAllocator
import lk.smartdata.core.UsageSource
import lk.smartdata.manager.data.Counter
import lk.smartdata.manager.data.MonitorDao
import lk.smartdata.manager.data.RuntimeState
import lk.smartdata.manager.data.SecretBox
import lk.smartdata.manager.data.UsageRow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

object PhoneCounters {
    fun mobile(now: Long) = Counter(TrafficStats.getMobileRxBytes().coerceAtLeast(0), TrafficStats.getMobileTxBytes().coerceAtLeast(0), now)

    /**
     * Counts at the Wi-Fi interface, below the band: 2.4 and 5 GHz share one counter, so nothing
     * can be counted twice. It also excludes the second copy a VPN tunnel would add.
     */
    fun wifi(interfaceName: String?, now: Long): Counter {
        if (Build.VERSION.SDK_INT >= 31 && interfaceName != null) {
            val rx = TrafficStats.getRxBytes(interfaceName)
            val tx = TrafficStats.getTxBytes(interfaceName)
            if (rx >= 0 && tx >= 0) return Counter(rx, tx, now)
        }
        val mobile = mobile(now)
        return Counter(
            (TrafficStats.getTotalRxBytes() - mobile.rx).coerceAtLeast(0),
            (TrafficStats.getTotalTxBytes() - mobile.tx).coerceAtLeast(0),
            now,
        )
    }
}

class UsageTracker(private val context: Context, private val dao: MonitorDao) {
    private val stats = context.getSystemService(NetworkStatsManager::class.java)

    /** Attributes phone traffic since the last sample to whichever network carried it. */
    suspend fun samplePhone(
        state: RuntimeState, snapshot: NetworkSnapshot, owner: ConnectionId?, config: AppConfig, now: Long,
    ): RuntimeState {
        val rows = mutableListOf<UsageRow>()
        val mobile = PhoneCounters.mobile(now)
        state.mobileCounter?.let { rows += rows(config, ConnectionId.MOBILE, UsageSource.PHONE, it, mobile) }

        val oldInterface = state.wifiInterface
        if (state.wifiCounter != null && state.wifiOwner != null) {
            rows += rows(config, state.wifiOwner, UsageSource.PHONE, state.wifiCounter, PhoneCounters.wifi(oldInterface, now))
        }
        if (rows.isNotEmpty()) dao.addUsage(rows)
        val newInterface = snapshot.wifi?.interfaceName ?: oldInterface
        return state.copy(
            mobileCounter = mobile,
            wifiInterface = newInterface,
            wifiCounter = PhoneCounters.wifi(newInterface, now),
            wifiOwner = owner,
        )
    }

    /** `null` when the router gave no usable answer. */
    suspend fun sampleRouter(state: RuntimeState, link: WifiLink, id: ConnectionId, config: AppConfig, now: Long): RuntimeState? {
        val profile = config.connection(id).router ?: return null
        val host = link.gateway ?: return null
        val index = profile.snmpInterfaceIndex ?: return null
        val community = SecretBox.decrypt(profile.encryptedSnmpCommunity) ?: return null
        val (rx, tx) = SnmpClient.counters(link.network, host, community, index) ?: return null
        val counter = Counter(rx, tx, now)
        state.routerCounters[id]?.let { previous ->
            val delta = Counter(
                UsageAllocator.counterDelta(previous.rx, rx), UsageAllocator.counterDelta(previous.tx, tx), now,
            )
            dao.addUsage(split(config, id, UsageSource.ROUTER, previous.at, delta))
        }
        return state.copy(routerCounters = state.routerCounters + (id to counter))
    }

    private fun rows(config: AppConfig, id: ConnectionId, source: UsageSource, old: Counter, new: Counter): List<UsageRow> {
        // Phone counters restart at boot, even if they have since grown past the old reading.
        val rebooted = old.at < System.currentTimeMillis() - SystemClock.elapsedRealtime()
        val delta = if (rebooted) new else Counter(
            UsageAllocator.counterDelta(old.rx, new.rx), UsageAllocator.counterDelta(old.tx, new.tx), new.at,
        )
        return split(config, id, source, old.at, delta)
    }

    private fun split(config: AppConfig, id: ConnectionId, source: UsageSource, from: Long, delta: Counter): List<UsageRow> {
        val zone = ZoneId.of(config.zoneId)
        return UsageAllocator.split(
            config.schedules, Instant.ofEpochMilli(from).atZone(zone), Instant.ofEpochMilli(delta.at).atZone(zone), delta.rx, delta.tx,
        ).map { UsageRow(it.date.toString(), id, source, it.daytime, it.rxBytes, it.txBytes) }
    }

    fun hasUsageAccess(): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        @Suppress("DEPRECATION")
        return ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
    }

    /** Refreshes today's exact SIM totals and fills in any of the last 31 days not yet stored. */
    suspend fun refreshSystemUsage(config: AppConfig, now: ZonedDateTime): Boolean = withContext(Dispatchers.IO) {
        if (!hasUsageAccess()) return@withContext false
        val today = now.toLocalDate()
        val known = dao.usageSince(today.minusDays(31).toString())
            .filter { it.source == UsageSource.SYSTEM && it.connection == ConnectionId.MOBILE }.map { it.date }.toSet()
        // Yesterday is re-read because its last hours may not have been final when it was stored.
        val days = (31L downTo 2L).map(today::minusDays).filter { it.toString() !in known } + today.minusDays(1) + today
        try {
            dao.setUsage(days.flatMap { systemRows(config, it, now) })
            true
        } catch (e: SecurityException) {
            Log.w("UsageTracker", "Usage access was refused", e)
            false
        } catch (e: RemoteException) {
            Log.w("UsageTracker", "Android's usage service is unavailable", e)
            false
        }
    }

    private fun systemRows(config: AppConfig, date: LocalDate, now: ZonedDateTime): List<UsageRow> {
        val start = date.atStartOfDay(now.zone)
        val end = minOf(date.plusDays(1).atStartOfDay(now.zone), now)
        val edges = listOf(start) + ScheduleEngine.boundaries(config.schedules, start, 1).takeWhile { it < end } + end
        val slices = edges.zipWithNext().map { (a, b) ->
            val bucket = stats.querySummaryForDevice(
                @Suppress("DEPRECATION") ConnectivityManager.TYPE_MOBILE, null,
                a.toInstant().toEpochMilli(), b.toInstant().toEpochMilli(),
            )
            Triple(ScheduleEngine.isDaytime(config.schedules, a), bucket?.rxBytes ?: 0L, bucket?.txBytes ?: 0L)
        }
        // Both halves are always written so an edited schedule cannot leave a stale row behind.
        return listOf(true, false).map { daytime ->
            val part = slices.filter { it.first == daytime }
            UsageRow(date.toString(), ConnectionId.MOBILE, UsageSource.SYSTEM, daytime, part.sumOf { it.second }, part.sumOf { it.third })
        }
    }
}
