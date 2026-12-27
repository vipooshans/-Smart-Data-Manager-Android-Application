package lk.smartdata.manager.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import lk.smartdata.core.Action
import lk.smartdata.core.AppConfig
import lk.smartdata.core.BYTES_PER_MB
import lk.smartdata.core.Blocker
import lk.smartdata.core.ConnectionConfig
import lk.smartdata.core.ConnectionId
import lk.smartdata.core.InternetState
import lk.smartdata.core.UsageRecord
import lk.smartdata.manager.R
import lk.smartdata.manager.monitor.ConnectionView
import lk.smartdata.manager.monitor.MonitorState
import lk.smartdata.manager.monitor.SuggestionStatus
import lk.smartdata.manager.monitor.Trigger
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
fun DashboardScreen(config: AppConfig, configModel: ConfigViewModel, access: Access, open: (String) -> Unit) {
    val model: DashboardViewModel = viewModel(factory = viewModels)
    val state by model.state.collectAsStateWithLifecycle()
    val live by model.live.collectAsStateWithLifecycle()
    val monitoring by model.monitoring.collectAsStateWithLifecycle()
    val demo by configModel.demo.collectAsStateWithLifecycle()
    val zone = ZoneId.of(config.zoneId)

    ScreenList {
        if (!demo) setupItems(config, state, access, monitoring, { model.setMonitoring(true) }, open)
        item { ActiveCard(config, state, zone, monitoring || demo) { on -> configModel.update { it.copy(autoSwitch = on) } } }
        item {
            Panel("Speed") {
                Row(Modifier.fillMaxWidth()) {
                    SpeedColumn("Live traffic", live?.downMbps, live?.upMbps, "This phone, now", Modifier.weight(1f))
                    val health = state.active?.let { state.connections[it]?.health }
                    SpeedColumn(
                        "Last speed test", health?.downMbps, health?.upMbps,
                        health?.speedAt?.let { formatTime(it, zone) } ?: "Not tested yet", Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val ready = state.busy == null && state.active != null && !demo
                    OutlinedButton(onClick = { model.run(Trigger.CHECK_NOW) }, enabled = ready) {
                        Text(if (state.busy == Trigger.CHECK_NOW) "Checking…" else "Check now")
                    }
                    OutlinedButton(onClick = { model.run(Trigger.SPEED_TEST) }, enabled = ready) {
                        Text(if (state.busy == Trigger.SPEED_TEST) "Testing…" else "Test speed")
                    }
                }
                val tested = state.active?.let { state.connections[it]?.health }
                val attempt = tested?.speedAttemptAt
                if (attempt != null && attempt > (tested.speedAt ?: 0) && state.busy == null) {
                    StatusLine("The test at ${formatTime(attempt, zone)} could not be completed.", R.drawable.ic_warning, LocalDataColors.current.warning)
                }
                Secondary("A speed test uses about ${config.speedTestDownloadMb + 1} MB, or twice that if the result is slow.")
            }
        }
        items(config.connections, key = { it.id }) { UsageCard(it, state.connections[it.id], state.decision?.rule?.daytime ?: true) }
        item {
            Panel("Next scheduled change", onClick = { open(Routes.SCHEDULES) }) {
                val next = state.nextChange
                Text(
                    next?.let { "${it.rule?.name ?: "No schedule"} at ${formatTime(it.at.toInstant().toEpochMilli(), zone)}" } ?: "None planned",
                    style = MaterialTheme.typography.titleLarge,
                )
                Secondary("Now: ${state.decision?.rule?.name ?: "no schedule applies"}. Times are for ${config.zoneId}.")
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.setupItems(
    config: AppConfig, state: MonitorState, access: Access, monitoring: Boolean, start: () -> Unit, open: (String) -> Unit,
) {
    if (!monitoring) item {
        WarningPanel("Monitoring is off", "Usage is not counted and nothing is switched until you start it.") {
            Button(onClick = start) { Text("Start monitoring") }
        }
    }
    if (!access.location) item {
        WarningPanel("Wi-Fi names are hidden", "Android needs the precise location permission to show which router is connected. Your position is never read.") {
            TextButton(onClick = access.requestLocation) { Text("Allow") }
        }
    }
    if (!access.notifications) item {
        WarningPanel("Notifications are off", "You will not hear about switches or data limits.") {
            TextButton(onClick = access.requestNotifications) { Text("Allow") }
        }
    }
    if (!access.usage) item {
        WarningPanel("SIM usage is estimated", "Grant usage access to read Android's exact mobile data totals.") {
            TextButton(onClick = access.openUsageAccess) { Text("Open settings") }
        }
    }
    if (config.connections.any { it.id.isWifi && it.enabled && it.router?.ssids.isNullOrEmpty() }) item {
        WarningPanel("Set up your routers", "Enter each router's Wi-Fi name and password so the app can recognise it and ask Android to join it.") {
            TextButton(onClick = { open(Routes.CONNECTIONS) }) { Text("Set up") }
        }
    }
    if (state.suggestions == SuggestionStatus.DISALLOWED) item {
        WarningPanel("Android is blocking Wi-Fi control", "Allow \"Wi-Fi control\" for this app in system settings, or automatic switching cannot work.")
    }
}

@Composable
private fun ActiveCard(config: AppConfig, state: MonitorState, zone: ZoneId, running: Boolean, onAuto: (Boolean) -> Unit) = Panel {
    val colors = LocalDataColors.current
    val active = state.active
    Secondary("Active connection")
    Text(
        when {
            active != null -> config.connection(active).name
            state.unrecognisedWifi -> state.ssid ?: "Unrecognised Wi-Fi"
            state.updatedAt == null -> if (running) "Checking…" else "Not monitored"
            else -> "No connection"
        },
        style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
    )
    val health = active?.let { state.connections[it]?.health }
    when {
        state.unrecognisedWifi -> StatusLine("Not one of your routers. Switching is paused and its data is not counted.", R.drawable.ic_warning, colors.warning)
        health?.internet == InternetState.ONLINE -> StatusLine("Internet works, checked ${health.checkedAt?.let { formatTime(it, zone) }}", R.drawable.ic_check, colors.good)
        health?.internet == InternetState.OFFLINE -> StatusLine("Connected, but no internet", R.drawable.ic_warning, colors.critical)
        active != null -> Secondary("Internet not checked yet")
    }
    if (active?.isWifi == true || state.unrecognisedWifi) {
        // Signal is shown apart from internet status: a strong signal says nothing about the line behind it.
        Secondary(listOfNotNull(state.ssid, state.band.label(), state.rssi?.let { "signal $it dBm" }).joinToString(" · "))
    }
    HorizontalDivider()
    SwitchRow("Automatic switching", autoSwitchText(config, state, running), config.autoSwitch, onChange = onAuto)
}

private fun autoSwitchText(config: AppConfig, state: MonitorState, running: Boolean): String {
    if (!running) return "Waiting for monitoring to start"
    state.pendingTarget?.let { return "Asking Android to use ${config.connection(it).name}…" }
    val decision = state.decision ?: return "No decision yet"
    if (state.unrecognisedWifi) return "Paused on this Wi-Fi"
    return if (decision.action == Action.RECOMMEND) "Off. Suggested: ${decision.target?.let { config.connection(it).name }}" else decision.reason
}

@Composable
private fun SpeedColumn(title: String, down: Double?, up: Double?, note: String, modifier: Modifier) =
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Secondary(title)
        Text("↓ ${formatMbps(down)}", style = MaterialTheme.typography.headlineSmall)
        Text("↑ ${formatMbps(up)}", style = MaterialTheme.typography.titleMedium)
        Text("Mbps · $note", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

@Composable
private fun UsageCard(config: ConnectionConfig, view: ConnectionView?, daytime: Boolean) = Panel {
    val usage = view?.usage
    val limits = config.limits
    // Show whichever limit is closest to running out, because that is the one that will trigger a switch.
    val binding = listOfNotNull(
        limits.daytimeMb.takeIf { daytime }?.let { Triple("daytime", usage?.daytimeBytes ?: 0, it) },
        limits.dailyMb?.let { Triple("daily", usage?.dayBytes ?: 0, it) },
        limits.monthlyMb?.let { Triple("monthly", usage?.monthBytes ?: 0, it) },
    ).minByOrNull { it.third * BYTES_PER_MB - it.second }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Dot(LocalDataColors.current.of(config.id))
        Text(config.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            if (binding == null) "No limit now" else "${formatBytes(view?.remainingBytes ?: (binding.third * BYTES_PER_MB))} left",
            style = MaterialTheme.typography.titleMedium,
        )
    }
    if (binding != null) {
        val fraction = if (binding.third == 0L) 1f else (binding.second.toDouble() / (binding.third * BYTES_PER_MB)).toFloat()
        val text = "${formatBytes(binding.second)} of ${formatBytes(binding.third * BYTES_PER_MB)} ${binding.first} (${(fraction * 100).toInt()}%)"
        Meter(fraction, LocalDataColors.current.of(config.id), text)
        Secondary(text)
    }
    Secondary("Today ${formatBytes(usage?.dayBytes ?: 0)} · This month ${formatBytes(usage?.monthBytes ?: 0)}")
    Text(view?.source.label(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
fun ConnectionsScreen(config: AppConfig, open: (String) -> Unit) {
    val model: DashboardViewModel = viewModel(factory = viewModels)
    val state by model.state.collectAsStateWithLifecycle()
    val zone = ZoneId.of(config.zoneId)
    ScreenList {
        items(config.connections, key = { it.id }) { connection ->
            val view = state.connections[connection.id]
            Panel(onClick = { open(Routes.connection(connection.id)) }) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Dot(LocalDataColors.current.of(connection.id))
                    Text(connection.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (state.active == connection.id) Text("Active", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
                val evaluation = state.decision?.evaluations?.firstOrNull { it.id == connection.id }
                Text(
                    when {
                        state.decision == null -> "Not evaluated yet"
                        evaluation == null -> "Not allowed by the current schedule"
                        evaluation.good -> "Ready to use"
                        else -> evaluation.blockers.joinToString(transform = Blocker::label)
                    },
                )
                val health = view?.health
                KeyValue(
                    "Internet",
                    when (health?.internet) {
                        InternetState.ONLINE -> "Working"
                        InternetState.OFFLINE -> "Not working"
                        else -> "Unknown while not in use"
                    },
                )
                KeyValue(
                    if (connection.id.isWifi) "In range" else "SIM ready and mobile data on",
                    when (health?.reachable) { true -> "Yes"; false -> "No"; null -> "Unknown" },
                )
                KeyValue(
                    "Last speed test",
                    health?.speedAt?.let { "${formatMbps(health.downMbps)} Mbps, ${formatTime(it, zone)}" } ?: "None",
                )
                if (connection.id.isWifi) {
                    val names = connection.router?.ssids.orEmpty()
                    KeyValue("Wi-Fi name", names.joinToString().ifEmpty { "Not set" })
                    val signals = state.signals?.filter { it.ssid in names }?.groupBy { it.band }
                    signals?.toSortedMap()?.forEach { (band, seen) -> KeyValue("${band.label()} signal", "${seen.maxOf { it.rssi }} dBm") }
                    if (connection.id == ConnectionId.ROUTER_1 && !signals.isNullOrEmpty()) {
                        KeyValue("Preferred band", state.preferredBand?.label() ?: "—")
                    }
                    if (connection.router?.snmpEnabled == true) KeyValue(
                        "Router counters",
                        when (state.routerCounters[connection.id]) { true -> "Reading"; false -> "No answer"; null -> "Read when connected" },
                    )
                }
                Text("Edit", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            }
        }
        item {
            Panel("How switching works") {
                Secondary("The app suggests a router to Android, and withdraws the others. Android makes the final choice and may take a minute.")
                Secondary("If you saved a router's Wi-Fi in system settings, Android can stay on it regardless. For reliable switching, forget both routers there and let this app supply them.")
                Secondary("Apps cannot turn mobile data on. Keep it on, and Android will use it when no router is offered.")
                Secondary("A router can only be tested while connected to it, so its internet status is unknown until then.")
            }
        }
    }
}

private enum class Range(val label: String) { WEEK("7 days"), MONTH("30 days"), YEAR("12 months") }

@Composable
fun UsageScreen(config: AppConfig) {
    val model: UsageViewModel = viewModel(factory = viewModels)
    val usage by model.usage.collectAsStateWithLifecycle()
    var range by rememberSaveable { mutableStateOf(Range.WEEK) }
    val records = usage ?: return
    val today = LocalDate.now(ZoneId.of(config.zoneId))
    val bars = remember(records, range, today) { bars(records, range, today) }
    val names = config.connections.associate { it.id to it.name }

    ScreenList {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Range.entries.forEach { FilterChip(range == it, { range = it }, { Text(it.label) }) }
            }
        }
        item {
            Panel("Data used") {
                if (records.isEmpty()) Secondary("Nothing recorded yet. Counting starts when monitoring starts.") else UsageChart(bars, names)
            }
        }
        item {
            Panel("What is counted") {
                val latest = records.groupBy { it.connection }.mapValues { (_, rows) -> rows.maxBy { it.date }.source }
                config.connections.forEach { KeyValue(it.name, latest[it.id]?.label() ?: "No data yet") }
                Secondary("Figures marked \"this phone\" do not include other devices on the router. Both Wi-Fi bands share one counter.")
            }
        }
        items(bars.reversed().filter { it.total > 0 }, key = { it.longLabel }) { bar ->
            Panel {
                Row {
                    Text(bar.longLabel, Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                    Text(formatBytes(bar.total), fontWeight = FontWeight.SemiBold)
                }
                ConnectionId.entries.forEach { KeyValue(names.getValue(it), formatBytes(bar.bytes[it] ?: 0)) }
            }
        }
    }
}

private fun bars(records: List<UsageRecord>, range: Range, today: LocalDate): List<ChartBar> {
    fun sum(rows: List<UsageRecord>?) = rows.orEmpty().groupBy { it.connection }.mapValues { (_, r) -> r.sumOf { it.total } }
    if (range == Range.YEAR) {
        val byMonth = records.groupBy { YearMonth.from(it.date) }
        return (11L downTo 0L).map { YearMonth.from(today).minusMonths(it) }.map {
            ChartBar(it.format(pattern("MMM")), it.format(pattern("MMMM yyyy")), sum(byMonth[it]))
        }
    }
    val byDay = records.groupBy { it.date }
    return ((if (range == Range.WEEK) 6L else 29L) downTo 0L).map(today::minusDays).map {
        ChartBar(it.format(pattern(if (range == Range.WEEK) "EEE" else "d MMM")), it.format(pattern("EEE d MMM")), sum(byDay[it]))
    }
}

private fun pattern(text: String) = DateTimeFormatter.ofPattern(text, Locale.US)

@Composable
fun HistoryScreen(config: AppConfig) {
    val model: HistoryViewModel = viewModel(factory = viewModels)
    val events by model.events.collectAsStateWithLifecycle()
    val speeds by model.speeds.collectAsStateWithLifecycle()
    var showSpeeds by rememberSaveable { mutableStateOf(false) }
    val zone = ZoneId.of(config.zoneId)
    ScreenList {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!showSpeeds, { showSpeeds = false }, { Text("Events") })
                FilterChip(showSpeeds, { showSpeeds = true }, { Text("Speed tests") })
            }
        }
        if (showSpeeds) {
            if (speeds.isEmpty()) item { Secondary("No speed tests yet.") }
            items(speeds, key = { "s${it.id}" }) {
                LogRow(config, it.connection, "↓ ${formatMbps(it.downMbps)}  ↑ ${formatMbps(it.upMbps)} Mbps", "${config.connection(it.connection).name} · ${formatTime(it.at, zone)}")
            }
        } else {
            if (events.isEmpty()) item { Secondary("Nothing has happened yet.") }
            items(events, key = { "e${it.id}" }) { LogRow(config, it.connection, it.message, formatTime(it.at, zone)) }
        }
    }
}

@Composable
fun LogRow(config: AppConfig, id: ConnectionId?, text: String, note: String) = Row(
    Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top,
) {
    Column(Modifier.padding(top = 6.dp)) { Dot(id?.let { LocalDataColors.current.of(it) } ?: LocalDataColors.current.axis) }
    Column { Text(text, style = MaterialTheme.typography.bodyLarge); Secondary(note) }
}
