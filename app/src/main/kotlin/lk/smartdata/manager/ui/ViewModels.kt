package lk.smartdata.manager.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import lk.smartdata.core.AppConfig
import lk.smartdata.core.ConnectionConfig
import lk.smartdata.core.ScheduleRule
import lk.smartdata.core.Throughput
import lk.smartdata.manager.Repository
import lk.smartdata.manager.SmartDataApp
import lk.smartdata.manager.monitor.Coordinator
import lk.smartdata.manager.monitor.MonitorState
import lk.smartdata.manager.monitor.NetworkWatcher
import lk.smartdata.manager.monitor.PhoneCounters
import lk.smartdata.manager.monitor.RouterInterface
import lk.smartdata.manager.monitor.SnmpClient
import lk.smartdata.manager.monitor.Trigger

private fun <T> Flow<T>.ui(vm: ViewModel, initial: T): StateFlow<T> =
    stateIn(vm.viewModelScope, SharingStarted.WhileSubscribed(5_000), initial)

data class LiveTraffic(val downMbps: Double, val upMbps: Double)

@OptIn(ExperimentalCoroutinesApi::class)
class DashboardViewModel(private val repository: Repository, private val coordinator: Coordinator) : ViewModel() {
    val state = repository.state.ui(this, MonitorState())
    val monitoring = repository.monitoringEnabled.ui(this, true)

    /** What this phone is transferring right now. Read from local counters, so it costs no data. */
    val live: StateFlow<LiveTraffic?> = repository.demo.flatMapLatest { demo ->
        if (demo) flowOf(LiveTraffic(3.4, 0.6)) else liveTraffic()
    }.ui(this, null)

    private fun liveTraffic() = flow {
        fun read() = System.nanoTime() to listOf(PhoneCounters.wifi(null, 0), PhoneCounters.mobile(0))
        var last = read()
        while (true) {
            delay(2_000)
            val next = read()
            val nanos = next.first - last.first
            val down = next.second.sumOf { it.rx } - last.second.sumOf { it.rx }
            val up = next.second.sumOf { it.tx } - last.second.sumOf { it.tx }
            emit(LiveTraffic(Throughput.mbps(down, nanos) ?: 0.0, Throughput.mbps(up, nanos) ?: 0.0))
            last = next
        }
    }.flowOn(Dispatchers.Default)

    fun run(trigger: Trigger) {
        if (repository.demo.value) return
        viewModelScope.launch(Dispatchers.Default) { coordinator.cycle(trigger) }
    }

    fun setMonitoring(on: Boolean) = viewModelScope.launch { repository.setMonitoring(on) }
}

class UsageViewModel(repository: Repository) : ViewModel() {
    val usage = repository.usage.ui(this, null)
}

class HistoryViewModel(repository: Repository) : ViewModel() {
    val events = repository.events.ui(this, emptyList())
    val speeds = repository.speeds.ui(this, emptyList())
}

/** Everything that reads or edits the user's settings. */
class ConfigViewModel(
    private val repository: Repository,
    private val watcher: NetworkWatcher,
) : ViewModel() {
    /** `null` until loaded, so an editor can never save defaults over real settings. */
    val config: StateFlow<AppConfig?> = repository.config.ui(this, null)
    val demo = repository.demo.asStateFlow()

    private val _snmp = MutableStateFlow<SnmpSearch>(SnmpSearch.Idle)
    val snmp = _snmp.asStateFlow()

    sealed interface SnmpSearch {
        data object Idle : SnmpSearch
        data object Running : SnmpSearch
        data class Found(val interfaces: List<RouterInterface>) : SnmpSearch
        data class Failed(val reason: String) : SnmpSearch
    }

    fun update(change: (AppConfig) -> AppConfig) = viewModelScope.launch(Dispatchers.Default) { repository.updateConfig(change) }
    fun saveConnection(updated: ConnectionConfig) = viewModelScope.launch(Dispatchers.Default) { repository.saveConnection(updated) }

    fun saveSchedule(rule: ScheduleRule) = update { config ->
        val exists = config.schedules.any { it.id == rule.id }
        // New rules go first: they are exceptions to the general day and night rules.
        config.copy(schedules = if (exists) config.schedules.map { if (it.id == rule.id) rule else it } else listOf(rule) + config.schedules)
    }

    fun deleteSchedule(id: String) = update { it.copy(schedules = it.schedules.filterNot { rule -> rule.id == id }) }
    fun setDemo(on: Boolean) { repository.demo.value = on }
    fun releaseWifiControl() = viewModelScope.launch(Dispatchers.Default) {
        // Switching must be off first, or the next cycle would publish the routers again.
        repository.updateConfig { it.copy(autoSwitch = false) }
        repository.releaseWifiControl()
    }

    fun findRouterInterfaces(community: String) = viewModelScope.launch {
        _snmp.value = SnmpSearch.Running
        val link = watcher.snapshot.first().wifi
        val gateway = link?.gateway
        _snmp.value = if (link == null || gateway == null) {
            SnmpSearch.Failed("Connect to this router's Wi-Fi first.")
        } else {
            val found = withContext(Dispatchers.IO) { SnmpClient.interfaces(link.network, gateway, community) }
            if (found.isEmpty()) SnmpSearch.Failed("$gateway did not answer. SNMP is probably off or blocked by the provider, so router-wide usage is unavailable.")
            else SnmpSearch.Found(found)
        }
    }

    fun clearSnmpSearch() { _snmp.value = SnmpSearch.Idle }
}

private val CreationExtras.container get() = (this[APPLICATION_KEY] as SmartDataApp).container

val viewModels = viewModelFactory {
    initializer { DashboardViewModel(container.repository, container.coordinator) }
    initializer { UsageViewModel(container.repository) }
    initializer { HistoryViewModel(container.repository) }
    initializer { ConfigViewModel(container.repository, container.watcher) }
}
