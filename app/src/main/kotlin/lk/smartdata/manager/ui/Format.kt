package lk.smartdata.manager.ui

import lk.smartdata.core.BYTES_PER_MB
import lk.smartdata.core.Blocker
import lk.smartdata.core.UsageSource
import lk.smartdata.core.WifiBand
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

fun formatBytes(bytes: Long): String {
    val mb = bytes.toDouble() / BYTES_PER_MB
    return when {
        mb >= 10_000 -> String.format(Locale.US, "%,.1f GB", mb / 1000)
        mb >= 10 || bytes == 0L -> String.format(Locale.US, "%,.0f MB", mb)
        else -> String.format(Locale.US, "%.1f MB", mb)
    }
}

fun formatMbps(mbps: Double?): String = when {
    mbps == null -> "—"
    mbps >= 100 -> String.format(Locale.US, "%.0f", mbps)
    else -> String.format(Locale.US, "%.1f", mbps)
}

private val time = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
private val dateTime = DateTimeFormatter.ofPattern("d MMM, h:mm a", Locale.US)

/** All times are shown in the zone the rules run in, not the phone's zone. */
fun formatTime(epochMillis: Long, zone: ZoneId): String {
    val at = Instant.ofEpochMilli(epochMillis).atZone(zone)
    val today = Instant.now().atZone(zone).toLocalDate()
    return at.format(if (at.toLocalDate() == today) time else dateTime)
}

fun formatMinute(minute: Int): String = java.time.LocalTime.ofSecondOfDay(minute % 1440 * 60L).format(time)

fun WifiBand.label() = when (this) {
    WifiBand.GHZ_2_4 -> "2.4 GHz"
    WifiBand.GHZ_5 -> "5 GHz"
    WifiBand.GHZ_6 -> "6 GHz"
    WifiBand.UNKNOWN -> "band unknown"
}

fun UsageSource?.label() = when (this) {
    UsageSource.ROUTER -> "Whole router, read over SNMP"
    UsageSource.SYSTEM -> "This phone, measured by Android"
    UsageSource.PHONE -> "This phone only, estimated"
    null -> "Nothing measured today"
}

fun Blocker.label() = when (this) {
    Blocker.DISABLED -> "Turned off"
    Blocker.NOT_CONFIGURED -> "Wi-Fi name not set"
    Blocker.DAYTIME_LIMIT -> "Daytime allowance used"
    Blocker.DAILY_LIMIT -> "Daily limit used"
    Blocker.MONTHLY_LIMIT -> "Monthly limit used"
    Blocker.OUT_OF_REACH -> "Not reachable"
    Blocker.NO_INTERNET -> "No internet"
    Blocker.RECOVERING -> "Waiting to retry after a failure"
    Blocker.TOO_SLOW -> "Below minimum speed"
}
