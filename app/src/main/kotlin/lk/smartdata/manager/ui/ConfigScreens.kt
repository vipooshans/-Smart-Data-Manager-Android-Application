package lk.smartdata.manager.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.serialization.json.Json
import lk.smartdata.core.AlertType
import lk.smartdata.core.AppConfig
import lk.smartdata.core.ConnectionConfig
import lk.smartdata.core.ConnectionId
import lk.smartdata.core.DataLimits
import lk.smartdata.core.RouterProfile
import lk.smartdata.core.ScheduleRule
import lk.smartdata.core.WifiBand
import lk.smartdata.core.WifiSecurity
import lk.smartdata.manager.R
import lk.smartdata.manager.data.SecretBox
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.TextStyle
import java.util.Locale
import java.util.UUID

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConnectionEditor(config: AppConfig, id: ConnectionId, model: ConfigViewModel, close: () -> Unit) {
    val original = config.connection(id)
    val router = original.router
    val dashboard: DashboardViewModel = viewModel(factory = viewModels)
    val state by dashboard.state.collectAsStateWithLifecycle()
    val search by model.snmp.collectAsStateWithLifecycle()
    DisposableEffect(Unit) { onDispose { model.clearSnmpSearch() } }

    var name by rememberSaveable { mutableStateOf(original.name) }
    var enabled by rememberSaveable { mutableStateOf(original.enabled) }
    var speed by rememberSaveable { mutableStateOf(original.minDownMbps.toString().removeSuffix(".0")) }
    var daytime by rememberSaveable { mutableStateOf(original.limits.daytimeMb?.toString().orEmpty()) }
    var daily by rememberSaveable { mutableStateOf(original.limits.dailyMb?.toString().orEmpty()) }
    var monthly by rememberSaveable { mutableStateOf(original.limits.monthlyMb?.toString().orEmpty()) }
    var ssid5 by rememberSaveable { mutableStateOf(router?.ssid5.orEmpty()) }
    var ssid24 by rememberSaveable { mutableStateOf(router?.ssid24.orEmpty()) }
    var security by rememberSaveable { mutableStateOf(router?.security ?: WifiSecurity.WPA2) }
    var password by remember { mutableStateOf("") }
    var gateway by rememberSaveable { mutableStateOf(router?.gatewayIp.orEmpty()) }
    var snmp by rememberSaveable { mutableStateOf(router?.snmpEnabled ?: false) }
    var community by remember { mutableStateOf("") }
    var ifIndex by rememberSaveable { mutableStateOf(router?.snmpInterfaceIndex?.toString().orEmpty()) }

    val named = ssid5.isNotBlank() || ssid24.isNotBlank()
    val speedError = if (speed.toDoubleOrNull() == null) "Enter a number, or 0 for no minimum" else null
    val passwordError = when {
        router == null || security == WifiSecurity.OPEN || !named -> null
        password.isEmpty() -> if (router.encryptedPassphrase.isEmpty()) "Required" else null
        password.length !in 8..63 || password.any { it !in ' '..'~' } -> "8 to 63 plain characters"
        else -> null
    }
    val gatewayError = if (gateway.isNotBlank() && !gateway.matches(Regex("""(\d{1,3}\.){3}\d{1,3}"""))) "Example: 192.168.1.1" else null
    val snmpError = if (snmp && ifIndex.toIntOrNull() == null) "Choose the interface that carries internet traffic" else null
    val valid = listOf(speedError, passwordError, gatewayError, snmpError).all { it == null } && name.isNotBlank()

    fun save() {
        model.saveConnection(
            original.copy(
                name = name.trim(), enabled = enabled, minDownMbps = speed.toDouble(),
                limits = DataLimits(daytime.toLongOrNull(), daily.toLongOrNull(), monthly.toLongOrNull()),
                router = router?.copy(
                    ssid5 = ssid5.trim(), ssid24 = ssid24.trim(), security = security,
                    encryptedPassphrase = if (password.isEmpty()) router.encryptedPassphrase else SecretBox.encrypt(password),
                    gatewayIp = gateway.trim(), snmpEnabled = snmp,
                    encryptedSnmpCommunity = if (community.isEmpty()) router.encryptedSnmpCommunity else SecretBox.encrypt(community),
                    snmpInterfaceIndex = ifIndex.toIntOrNull(),
                ),
            ),
        )
        close()
    }

    ScreenList {
        item {
            Panel("General") {
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
                SwitchRow("Use this connection", checked = enabled, onChange = { enabled = it })
                NumberField("Minimum download speed (Mbps)", speed, { speed = it }, speedError, decimal = true)
            }
        }
        item {
            Panel("Data limits in MB") {
                Secondary("Leave a field empty for no limit. 1,000 MB is 1 GB.")
                NumberField("Daytime", daytime, { daytime = it }, hint = "Applies during schedules marked as daytime")
                NumberField("Daily", daily, { daily = it }, hint = "Midnight to midnight")
                NumberField("Monthly", monthly, { monthly = it }, hint = "Calendar month")
            }
        }
        if (router != null) {
            item {
                Panel("Wi-Fi") {
                    if (state.unrecognisedWifi && state.ssid != null) OutlinedButton(onClick = {
                        if (state.band == WifiBand.GHZ_2_4) ssid24 = state.ssid.orEmpty() else ssid5 = state.ssid.orEmpty()
                        state.gateway?.let { gateway = it }
                    }) { Text("Fill in from ${state.ssid}") }
                    OutlinedTextField(ssid5, { ssid5 = it }, Modifier.fillMaxWidth(), label = { Text("5 GHz network name") }, singleLine = true)
                    OutlinedTextField(
                        ssid24, { ssid24 = it }, Modifier.fillMaxWidth(), label = { Text("2.4 GHz network name") }, singleLine = true,
                        supportingText = { Text("If both bands share one name, fill in just one field. Android then picks the band.") },
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WifiSecurity.entries.forEach { option ->
                            FilterChip(security == option, { security = option }, { Text(if (option == WifiSecurity.OPEN) "No password" else option.name) })
                        }
                    }
                    if (security != WifiSecurity.OPEN) SecretField("Wi-Fi password", password, { password = it }, passwordError, router.encryptedPassphrase.isNotEmpty())
                    OutlinedTextField(
                        gateway, { gateway = it }, Modifier.fillMaxWidth(), label = { Text("Router address (optional)") }, singleLine = true,
                        isError = gatewayError != null,
                        supportingText = { Text(gatewayError ?: "Recognises the router when Android hides the Wi-Fi name. Must differ between routers.") },
                    )
                }
            }
            item { SnmpPanel(router, snmp, { snmp = it }, community, { community = it }, ifIndex, { ifIndex = it }, snmpError, search, model) }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = ::save, enabled = valid) { Text("Save") }
                TextButton(onClick = close) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun SnmpPanel(
    router: RouterProfile, enabled: Boolean, onEnabled: (Boolean) -> Unit, community: String, onCommunity: (String) -> Unit,
    index: String, onIndex: (String) -> Unit, error: String?, search: ConfigViewModel.SnmpSearch, model: ConfigViewModel,
) = Panel("Whole-router usage") {
    Secondary("Without this, only this phone's traffic is counted. If the router offers SNMP, its counters cover every device.")
    SwitchRow("Read router counters (SNMP)", checked = enabled, onChange = onEnabled)
    if (!enabled) return@Panel
    SecretField("SNMP community", community, onCommunity, null, router.encryptedSnmpCommunity.isNotEmpty())
    OutlinedButton(
        onClick = { model.findRouterInterfaces(community.ifEmpty { SecretBox.decrypt(router.encryptedSnmpCommunity).orEmpty() }) },
        enabled = search != ConfigViewModel.SnmpSearch.Running && (community.isNotEmpty() || router.encryptedSnmpCommunity.isNotEmpty()),
    ) { Text(if (search == ConfigViewModel.SnmpSearch.Running) "Asking the router…" else "Find interfaces") }
    when (search) {
        is ConfigViewModel.SnmpSearch.Failed -> StatusLine(search.reason, R.drawable.ic_warning, LocalDataColors.current.warning)
        is ConfigViewModel.SnmpSearch.Found -> search.interfaces.forEach {
            FilterChip(index == it.index.toString(), { onIndex(it.index.toString()) }, { Text("${it.index}: ${it.name}") })
        }
        else -> Unit
    }
    NumberField("Internet (WAN) interface number", index, onIndex, error)
}

@Composable
private fun SecretField(label: String, value: String, onChange: (String) -> Unit, error: String?, stored: Boolean) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true, isError = error != null,
    visualTransformation = PasswordVisualTransformation(),
    supportingText = { Text(error ?: if (stored) "Saved. Leave empty to keep it." else "Encrypted on this phone") },
)

@Composable
fun RulesScreen(config: AppConfig, model: ConfigViewModel, open: (String) -> Unit) = ScreenList {
    item {
        Panel("Switching") {
            SwitchRow("Automatic switching", "When off, the app only recommends.", config.autoSwitch) { on -> model.update { it.copy(autoSwitch = on) } }
            SwitchRow(
                "Use SIM when both routers are slow",
                "When off, a slow router is kept and SIM data is saved for real outages.",
                config.useMobileWhenRoutersSlow,
            ) { on -> model.update { it.copy(useMobileWhenRoutersSlow = on) } }
        }
    }
    item {
        Panel("Stability") {
            NumberSetting("Recovery delay (minutes)", config.recoveryDelayMin, 1..240, "How long a better connection must be stable before returning to it") { v ->
                model.update { it.copy(recoveryDelayMin = v) }
            }
            NumberSetting("Minimum time between switches (minutes)", config.minSwitchIntervalMin, 0..240, "Ignored when the current connection fails") { v ->
                model.update { it.copy(minSwitchIntervalMin = v) }
            }
            NumberSetting("Weakest acceptable 5 GHz signal (−dBm)", -config.min5GhzRssi, 50..90, "Below this, 2.4 GHz is preferred") { v ->
                model.update { it.copy(min5GhzRssi = -v) }
            }
        }
    }
    item {
        Panel("Checks") {
            NumberSetting("Internet check interval (seconds)", config.checkIntervalSec, 60..86_400, "About 5 KB per check") { v ->
                model.update { it.copy(checkIntervalSec = v) }
            }
            SwitchRow("Automatic speed tests", "Needed for the minimum speed rules.", config.speedTestEnabled) { on ->
                model.update { it.copy(speedTestEnabled = on) }
            }
            if (config.speedTestEnabled) {
                NumberSetting("Speed test interval (minutes)", config.speedTestIntervalMin, 15..1440, null) { v ->
                    model.update { it.copy(speedTestIntervalMin = v) }
                }
                NumberSetting("Speed test download (MB)", config.speedTestDownloadMb, 1..25, "Bigger is more accurate on fast lines") { v ->
                    model.update { it.copy(speedTestDownloadMb = v) }
                }
                val perDay = 1440.0 / config.speedTestIntervalMin * (config.speedTestDownloadMb + 0.5)
                Secondary("Up to about ${perDay.toInt()} MB a day at these settings, more if results are slow.")
                SwitchRow("Also test on mobile data", "Uses your SIM allowance.", config.speedTestOnMobile) { on ->
                    model.update { it.copy(speedTestOnMobile = on) }
                }
            }
        }
    }
    item {
        Panel("Limits and minimum speeds", onClick = { open(Routes.CONNECTIONS) }) { Secondary("Set these for each connection under Connections.") }
    }
    item {
        Panel("Priority and times", onClick = { open(Routes.SCHEDULES) }) { Secondary("Each schedule has its own connection order.") }
    }
}

/** A number that is saved only once it is valid, so half-typed values never reach the engine. */
@Composable
private fun NumberSetting(label: String, value: Int, range: IntRange, hint: String?, save: (Int) -> Unit) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    val parsed = text.toIntOrNull()?.takeIf { it in range }
    NumberField(label, text, { text = it }, if (parsed == null) "Between ${range.first} and ${range.last}" else null, hint)
    if (parsed != null && parsed != value) TextButton(onClick = { save(parsed) }) { Text("Save") }
}

@Composable
fun SchedulesScreen(config: AppConfig, model: ConfigViewModel, open: (String) -> Unit) = ScreenList {
    item { Secondary("The first matching schedule wins. Times are for ${config.zoneId}.") }
    itemsIndexed(config.schedules, key = { _, it -> it.id }) { index, rule ->
        Panel(onClick = { open(Routes.schedule(rule.id)) }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(rule.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                IconButton(onClick = { model.update { it.copy(schedules = it.schedules.moved(index, -1)) } }, enabled = index > 0) {
                    Icon(painterResource(R.drawable.ic_up), "Move ${rule.name} up")
                }
                IconButton(onClick = { model.update { it.copy(schedules = it.schedules.moved(index, 1)) } }, enabled = index < config.schedules.lastIndex) {
                    Icon(painterResource(R.drawable.ic_down), "Move ${rule.name} down")
                }
            }
            Text("${formatMinute(rule.startMinute)} – ${formatMinute(rule.endMinute)}")
            Secondary(describe(rule, config))
        }
    }
    item { Button(onClick = { open(Routes.schedule(NEW)) }) { Text("Add schedule") } }
}

const val NEW = "new"

private fun describe(rule: ScheduleRule, config: AppConfig) = listOfNotNull(
    if (!rule.enabled) "Off" else null,
    if (rule.days.size == 7) "Every day" else rule.days.sorted().joinToString { it.getDisplayName(TextStyle.SHORT, Locale.US) },
    rule.startDate?.let { "from $it" },
    rule.endDate?.let { "until $it" },
    rule.priority.joinToString(" → ") { config.connection(it).name },
    if (rule.daytime) "daytime limits apply" else "no daytime limits",
    if (rule.autoSwitch) null else "recommend only",
).joinToString(" · ")

private fun <T> List<T>.moved(index: Int, by: Int): List<T> {
    if (index !in indices || index + by !in indices) return this
    return toMutableList().apply { add(index + by, removeAt(index)) }
}

private val ruleSaver = Saver<ScheduleRule, String>(
    save = { Json.encodeToString(ScheduleRule.serializer(), it) },
    restore = { Json.decodeFromString(ScheduleRule.serializer(), it) },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ScheduleEditor(config: AppConfig, id: String, model: ConfigViewModel, close: () -> Unit) {
    val existing = config.schedules.firstOrNull { it.id == id }
    var rule by rememberSaveable(stateSaver = ruleSaver) {
        mutableStateOf(existing ?: ScheduleRule(UUID.randomUUID().toString(), "", startMinute = 18 * 60, endMinute = 22 * 60))
    }
    val datesValid = rule.startLocalDate.let { from -> rule.endLocalDate.let { to -> from == null || to == null || from <= to } }
    ScreenList {
        item {
            Panel {
                OutlinedTextField(rule.name, { rule = rule.copy(name = it) }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
                SwitchRow("Enabled", checked = rule.enabled, onChange = { rule = rule.copy(enabled = it) })
            }
        }
        item {
            Panel("Time") {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TimeButton("From", rule.startMinute) { rule = rule.copy(startMinute = it) }
                    // Midnight as an end means the end of the day, not its beginning.
                    TimeButton("To", rule.endMinute) { rule = rule.copy(endMinute = if (it == 0) 1440 else it) }
                }
                if (rule.endMinute <= rule.startMinute) Secondary("Runs past midnight into the next day.")
            }
        }
        item {
            Panel("Days") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DayOfWeek.entries.forEach { day ->
                        FilterChip(
                            day in rule.days, { rule = rule.copy(days = if (day in rule.days) rule.days - day else rule.days + day) },
                            { Text(day.getDisplayName(TextStyle.SHORT, Locale.US)) },
                        )
                    }
                }
                if (rule.days.isEmpty()) Secondary("Choose at least one day.")
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DateButton("Start date", rule.startDate) { rule = rule.copy(startDate = it) }
                    DateButton("End date", rule.endDate) { rule = rule.copy(endDate = it) }
                }
                if (!datesValid) Text("The end date is before the start date.", color = MaterialTheme.colorScheme.error)
            }
        }
        item {
            Panel("Connection order") {
                rule.priority.forEachIndexed { index, connection ->
                    val label = config.connection(connection).name
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${index + 1}. $label", Modifier.weight(1f))
                        IconButton({ rule = rule.copy(priority = rule.priority.moved(index, -1)) }, enabled = index > 0) { Icon(painterResource(R.drawable.ic_up), "Move $label up") }
                        IconButton({ rule = rule.copy(priority = rule.priority.moved(index, 1)) }, enabled = index < rule.priority.lastIndex) { Icon(painterResource(R.drawable.ic_down), "Move $label down") }
                        TextButton({ rule = rule.copy(priority = rule.priority - connection) }, enabled = rule.priority.size > 1) { Text("Block") }
                    }
                }
                (ConnectionId.entries - rule.priority.toSet()).forEach { connection ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Secondary("${config.connection(connection).name} is not used", Modifier.weight(1f))
                        TextButton({ rule = rule.copy(priority = rule.priority + connection) }) { Text("Allow") }
                    }
                }
            }
        }
        item {
            Panel("Behaviour") {
                SwitchRow("Daytime limits apply", "Traffic in this window counts as daytime usage.", rule.daytime) { rule = rule.copy(daytime = it) }
                SwitchRow("Switch automatically", "When off, the app only recommends.", rule.autoSwitch) { rule = rule.copy(autoSwitch = it) }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    { model.saveSchedule(rule.copy(name = rule.name.trim())); close() },
                    enabled = rule.name.isNotBlank() && rule.days.isNotEmpty() && datesValid && rule.startMinute != rule.endMinute,
                ) { Text("Save") }
                TextButton(onClick = close) { Text("Cancel") }
                if (existing != null) TextButton({ model.deleteSchedule(rule.id); close() }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeButton(label: String, minute: Int, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }) { Text("$label ${formatMinute(minute)}") }
    if (open) {
        val picker = rememberTimePickerState(minute % 1440 / 60, minute % 60, is24Hour = false)
        AlertDialog(
            onDismissRequest = { open = false },
            confirmButton = { TextButton({ onPick(picker.hour * 60 + picker.minute); open = false }) { Text("OK") } },
            dismissButton = { TextButton({ open = false }) { Text("Cancel") } },
            text = { TimePicker(picker) },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateButton(label: String, value: String?, onPick: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }) { Text(value ?: label) }
    if (open) {
        // The picker works in UTC midnights, whatever the phone's zone.
        val picker = rememberDatePickerState(value?.let { LocalDate.parse(it).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() })
        DatePickerDialog(
            onDismissRequest = { open = false },
            confirmButton = {
                TextButton({
                    onPick(picker.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString() })
                    open = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton({ onPick(null); open = false }) { Text("Clear") } },
        ) { DatePicker(picker) }
    }
}

private val alertLabels = listOf(
    AlertType.ROUTER_1_DISCONNECTED to "Router 1 disconnects",
    AlertType.ROUTER_2_DISCONNECTED to "Router 2 disconnects",
    AlertType.MOBILE_ACTIVATED to "Mobile data is activated",
    AlertType.SWITCHED to "Connection switches",
    AlertType.SCHEDULED_SWITCH to "Scheduled switching occurs",
    AlertType.DATA_WARNING to "Data reaches a warning level",
    AlertType.DATA_EXHAUSTED to "Data reaches 100%",
    AlertType.SLOW_SPEED to "Speed falls below the minimum",
    AlertType.ACTION_NEEDED to "Android needs your help to switch",
)

@Composable
fun NotificationsScreen(config: AppConfig, model: ConfigViewModel, access: Access) {
    val history: HistoryViewModel = viewModel(factory = viewModels)
    val events by history.events.collectAsStateWithLifecycle()
    val zone = ZoneId.of(config.zoneId)
    ScreenList {
        if (!access.notifications) item {
            WarningPanel("Notifications are blocked", "Android will not show any alert from this app.") {
                TextButton(onClick = access.requestNotifications) { Text("Allow") }
            }
        }
        item {
            Panel("Notify me when") {
                alertLabels.forEach { (type, label) ->
                    SwitchRow(label, checked = type !in config.mutedAlerts) { on ->
                        model.update { it.copy(mutedAlerts = if (on) it.mutedAlerts - type else it.mutedAlerts + type) }
                    }
                }
            }
        }
        item {
            Panel("Data warning level") {
                val warning = config.warningPercents.firstOrNull { it < 100 } ?: 80
                NumberSetting("Warn at (% of the allowance)", warning, 1..99, "A second alert always comes at 100%") { v ->
                    model.update { it.copy(warningPercents = listOf(v, 100)) }
                }
            }
        }
        val sent = events.filter { it.notified }
        item { Text("Recent notifications", style = MaterialTheme.typography.titleMedium) }
        if (sent.isEmpty()) item { Secondary("None yet.") }
        items(sent, key = { it.id }) { LogRow(config, it.connection, it.message, formatTime(it.at, zone)) }
    }
}

@Composable
fun SettingsScreen(config: AppConfig, model: ConfigViewModel, access: Access) {
    val dashboard: DashboardViewModel = viewModel(factory = viewModels)
    val monitoring by dashboard.monitoring.collectAsStateWithLifecycle()
    val demo by model.demo.collectAsStateWithLifecycle()
    var confirmRelease by remember { mutableStateOf(false) }
    ScreenList {
        item {
            Panel("Monitoring") {
                SwitchRow("Monitor connections", "Runs in the background with a permanent notification.", monitoring) { dashboard.setMonitoring(it) }
                KeyValue("Rule time zone", config.zoneId)
            }
        }
        item {
            Panel("Permissions") {
                PermissionRow("Wi-Fi names (precise location)", access.location, access.requestLocation)
                PermissionRow("Wi-Fi names after a restart (location: all the time)", access.backgroundLocation, access.requestBackgroundLocation)
                PermissionRow("Exact SIM usage (usage access)", access.usage, access.openUsageAccess)
                PermissionRow("Notifications", access.notifications, access.requestNotifications)
                PermissionRow("No battery restrictions", access.batteryUnrestricted, access.openBattery)
                Secondary("Without the last one, Android delays checks while the phone is asleep.")
            }
        }
        item {
            Panel("Wi-Fi control") {
                Secondary("Withdraws both routers from Android and turns automatic switching off. The phone may leave its current Wi-Fi.")
                OutlinedButton({ confirmRelease = true }) { Text("Stop controlling Wi-Fi") }
            }
        }
        item {
            Panel("Demonstration") {
                SwitchRow("Demo mode", "Shows made-up numbers in place of your own. Monitoring continues, and nothing made-up is stored.", demo) { model.setDemo(it) }
            }
        }
        item {
            Panel("Privacy and data") {
                Secondary("Everything is stored on this phone. The app contacts connectivitycheck.gstatic.com to check internet, speed.cloudflare.com for speed tests, and your own router if you enable SNMP.")
            }
        }
    }
    if (confirmRelease) AlertDialog(
        onDismissRequest = { confirmRelease = false },
        title = { Text("Stop controlling Wi-Fi?") },
        text = { Text("If this app supplied your current Wi-Fi, the phone will disconnect from it.") },
        confirmButton = { TextButton({ model.releaseWifiControl(); confirmRelease = false }) { Text("Stop") } },
        dismissButton = { TextButton({ confirmRelease = false }) { Text("Cancel") } },
    )
}

@Composable
private fun PermissionRow(label: String, granted: Boolean, request: () -> Unit) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Text(label, Modifier.weight(1f))
    if (granted) StatusLine("Allowed", R.drawable.ic_check, LocalDataColors.current.good) else TextButton(onClick = request) { Text("Allow") }
}
