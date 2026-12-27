package lk.smartdata.manager.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import lk.smartdata.core.ConnectionId
import lk.smartdata.manager.R

/** Which permissions are held, and how to ask for the rest. */
data class Access(
    val location: Boolean, val backgroundLocation: Boolean, val notifications: Boolean, val usage: Boolean, val batteryUnrestricted: Boolean,
    val requestLocation: () -> Unit, val requestBackgroundLocation: () -> Unit, val requestNotifications: () -> Unit,
    val openUsageAccess: () -> Unit, val openBattery: () -> Unit,
)

object Routes {
    const val DASHBOARD = "dashboard"
    const val CONNECTIONS = "connections"
    const val USAGE = "usage"
    const val RULES = "rules"
    const val MORE = "more"
    const val SCHEDULES = "schedules"
    const val NOTIFICATIONS = "notifications"
    const val SETTINGS = "settings"
    const val HISTORY = "history"
    const val CONNECTION = "connection/{id}"
    const val SCHEDULE = "schedule/{id}"
    fun connection(id: ConnectionId) = "connection/${id.name}"
    fun schedule(id: String) = "schedule/$id"
}

private enum class Tab(val route: String, val label: String, @DrawableRes val icon: Int) {
    DASHBOARD(Routes.DASHBOARD, "Dashboard", R.drawable.ic_dashboard),
    CONNECTIONS(Routes.CONNECTIONS, "Networks", R.drawable.ic_wifi),
    USAGE(Routes.USAGE, "Usage", R.drawable.ic_usage),
    RULES(Routes.RULES, "Rules", R.drawable.ic_rules),
    MORE(Routes.MORE, "More", R.drawable.ic_more),
}

private val titles = mapOf(
    Routes.DASHBOARD to "Smart Data Manager", Routes.CONNECTIONS to "Connections", Routes.USAGE to "Data usage",
    Routes.RULES to "Switching rules", Routes.MORE to "More", Routes.SCHEDULES to "Date and time schedules",
    Routes.NOTIFICATIONS to "Notifications", Routes.SETTINGS to "Settings", Routes.HISTORY to "Connection history",
    Routes.CONNECTION to "Edit connection", Routes.SCHEDULE to "Edit schedule",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartDataNavigation(access: Access) {
    val navigation = rememberNavController()
    val route = navigation.currentBackStackEntryAsState().value?.destination?.route ?: Routes.DASHBOARD
    val model: ConfigViewModel = viewModel(factory = viewModels)
    val loaded by model.config.collectAsStateWithLifecycle()
    val demo by model.demo.collectAsStateWithLifecycle()
    val config = loaded ?: return
    val isTab = Tab.entries.any { it.route == route }
    val open: (String) -> Unit = { navigation.navigate(it) { launchSingleTop = true } }
    val close: () -> Unit = { navigation.popBackStack() }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = { Text(titles[route].orEmpty(), fontWeight = FontWeight.SemiBold) },
                    navigationIcon = { if (!isTab) IconButton(close) { Icon(painterResource(R.drawable.ic_back), "Back") } },
                )
                if (demo) Box(Modifier.fillMaxWidth().background(LocalDataColors.current.warning).padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text("DEMO DATA: these numbers are not real", color = Color(0xFF0B0B0B), style = MaterialTheme.typography.labelLarge)
                }
            }
        },
        bottomBar = {
            if (isTab) NavigationBar {
                Tab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = route == tab.route,
                        onClick = {
                            navigation.navigate(tab.route) {
                                popUpTo(navigation.graph.findStartDestination().id) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(painterResource(tab.icon), null) },
                        label = { Text(tab.label, maxLines = 1) },
                    )
                }
            }
        },
    ) { padding ->
        NavHost(navigation, Routes.DASHBOARD, Modifier.padding(padding).consumeWindowInsets(padding)) {
            composable(Routes.DASHBOARD) { DashboardScreen(config, model, access, open) }
            composable(Routes.CONNECTIONS) { ConnectionsScreen(config, open) }
            composable(Routes.USAGE) { UsageScreen(config) }
            composable(Routes.RULES) { RulesScreen(config, model, open) }
            composable(Routes.MORE) { MoreScreen(open) }
            composable(Routes.SCHEDULES) { SchedulesScreen(config, model, open) }
            composable(Routes.NOTIFICATIONS) { NotificationsScreen(config, model, access) }
            composable(Routes.SETTINGS) { SettingsScreen(config, model, access) }
            composable(Routes.HISTORY) { HistoryScreen(config) }
            composable(Routes.CONNECTION) { entry ->
                ConnectionEditor(config, ConnectionId.valueOf(requireNotNull(entry.arguments?.getString("id"))), model, close)
            }
            composable(Routes.SCHEDULE) { entry ->
                ScheduleEditor(config, requireNotNull(entry.arguments?.getString("id")), model, close)
            }
        }
    }
}

@Composable
private fun MoreScreen(open: (String) -> Unit) = ScreenList {
    listOf(
        Triple(Routes.SCHEDULES, "Date and time schedules", "Night, day and your own time windows"),
        Triple(Routes.NOTIFICATIONS, "Notifications", "Choose alerts and see recent ones"),
        Triple(Routes.HISTORY, "Connection history", "Switches, outages and speed tests"),
        Triple(Routes.SETTINGS, "Settings", "Monitoring, permissions and demo mode"),
    ).forEach { (route, title, text) -> item { Panel(title, onClick = { open(route) }) { Secondary(text) } } }
}
