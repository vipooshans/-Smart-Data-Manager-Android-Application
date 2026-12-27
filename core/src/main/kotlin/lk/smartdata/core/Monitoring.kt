package lk.smartdata.core

import java.time.LocalDate

enum class WifiBand { GHZ_2_4, GHZ_5, GHZ_6, UNKNOWN;
    companion object {
        fun ofFrequency(mhz: Int): WifiBand = when (mhz) {
            in 2400..2500 -> GHZ_2_4
            in 4900..5895 -> GHZ_5
            in 5925..7125 -> GHZ_6
            else -> UNKNOWN
        }
    }
}

object BandSelector {
    private const val HYSTERESIS_DB = 5

    /**
     * Prefers 5 GHz while its signal is acceptable. When currently on 2.4 GHz, 5 GHz must beat the
     * threshold by a margin so the choice does not flip on every scan. `null` RSSI = not visible.
     */
    fun preferred(rssi5: Int?, rssi24: Int?, current: WifiBand?, min5Rssi: Int): WifiBand {
        if (rssi5 == null) return if (rssi24 == null) WifiBand.GHZ_5 else WifiBand.GHZ_2_4
        if (rssi24 == null) return WifiBand.GHZ_5
        val needed = if (current == WifiBand.GHZ_2_4) min5Rssi + HYSTERESIS_DB else min5Rssi
        return if (rssi5 >= needed) WifiBand.GHZ_5 else WifiBand.GHZ_2_4
    }
}

object Throughput {
    fun mbps(bytes: Long, nanos: Long): Double? =
        if (bytes <= 0 || nanos <= 0) null else bytes * 8_000.0 / nanos
}

enum class LimitPeriod { DAYTIME, DAILY, MONTHLY }

data class LimitAlert(
    val connection: ConnectionId,
    val period: LimitPeriod,
    val percent: Int,
    /** Stable per connection, period, date and threshold, so each alert fires once. */
    val key: String,
)

object LimitAlerts {
    /** The highest crossed threshold per limit; lower ones are superseded rather than sent together. */
    fun crossed(
        config: ConnectionConfig,
        usage: UsageTotals,
        percents: List<Int>,
        date: LocalDate,
        daytime: Boolean,
    ): List<LimitAlert> {
        val month = date.toString().take(7)
        return listOfNotNull(
            config.limits.daytimeMb.takeIf { daytime }
                ?.let { Triple(LimitPeriod.DAYTIME, it, usage.daytimeBytes) },
            config.limits.dailyMb?.let { Triple(LimitPeriod.DAILY, it, usage.dayBytes) },
            config.limits.monthlyMb?.let { Triple(LimitPeriod.MONTHLY, it, usage.monthBytes) },
        ).mapNotNull { (period, limitMb, used) ->
            val top = percents.filter { it > 0 && used * 100 >= limitMb * BYTES_PER_MB * it }.maxOrNull()
                ?: return@mapNotNull null
            val stamp = if (period == LimitPeriod.MONTHLY) month else date.toString()
            LimitAlert(config.id, period, top, "${config.id}|$period|$stamp|$top")
        }
    }

    /** The tightest limit that applies now, in bytes; `null` when the connection is unlimited. */
    fun remainingBytes(limits: DataLimits, usage: UsageTotals, daytime: Boolean): Long? = listOfNotNull(
        limits.daytimeMb.takeIf { daytime }?.let { it * BYTES_PER_MB - usage.daytimeBytes },
        limits.dailyMb?.let { it * BYTES_PER_MB - usage.dayBytes },
        limits.monthlyMb?.let { it * BYTES_PER_MB - usage.monthBytes },
    ).minOrNull()?.coerceAtLeast(0)
}
