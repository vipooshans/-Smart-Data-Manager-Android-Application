package lk.smartdata.manager

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.room.Room
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import lk.smartdata.core.AppConfig
import lk.smartdata.core.ConnectionConfig
import lk.smartdata.core.UsageBook
import lk.smartdata.core.UsageRecord
import lk.smartdata.manager.data.AppDatabase
import lk.smartdata.manager.data.EventRow
import lk.smartdata.manager.data.MonitorDao
import lk.smartdata.manager.data.RuntimeState
import lk.smartdata.manager.data.SpeedRow
import lk.smartdata.manager.data.configStore
import lk.smartdata.manager.data.runtimeStore
import lk.smartdata.manager.monitor.BoundaryAlarm
import lk.smartdata.manager.monitor.CheckWorker
import lk.smartdata.manager.monitor.Coordinator
import lk.smartdata.manager.monitor.MonitorService
import lk.smartdata.manager.monitor.MonitorState
import lk.smartdata.manager.monitor.NetworkWatcher
import lk.smartdata.manager.monitor.Notifier
import lk.smartdata.manager.monitor.SwitchController
import lk.smartdata.manager.monitor.UsageTracker
import lk.smartdata.manager.monitor.WifiScanner
import java.time.LocalDate
import java.time.ZoneId

class SmartDataApp : Application() {
    lateinit var container: Container
        private set

    /** True while an activity is on screen; Android only grants location to a service started then. */
    @Volatile var isVisible = false

    override fun onCreate() {
        super.onCreate()
        container = Container(this)
    }
}

val Context.container: Container get() = (applicationContext as SmartDataApp).container

/** Manual dependency wiring; the graph is small enough not to need a framework. */
class Container(context: Context) {
    private val database = Room.databaseBuilder(context, AppDatabase::class.java, "smart-data.db").build()
    private val dao = database.dao()
    val watcher = NetworkWatcher(context)
    val notifier = Notifier(context)
    private val controller = SwitchController(context)
    val usageTracker = UsageTracker(context, dao)
    val coordinator = Coordinator(
        watcher, WifiScanner(context, watcher), usageTracker, controller, notifier, dao,
        context.configStore, context.runtimeStore,
    )
    val repository = Repository(context, dao, context.configStore, context.runtimeStore, coordinator, controller)
}

/** The UI's only door to data. In demo mode it serves labelled sample data and touches nothing real. */
@OptIn(ExperimentalCoroutinesApi::class)
class Repository(
    private val context: Context,
    private val dao: MonitorDao,
    private val configStore: DataStore<AppConfig>,
    private val runtimeStore: DataStore<RuntimeState>,
    private val coordinator: Coordinator,
    private val controller: SwitchController,
) {
    /** In memory only, so a restart always returns to real data. */
    val demo = MutableStateFlow(false)

    val config: Flow<AppConfig> = configStore.data
    val monitoringEnabled: Flow<Boolean> = runtimeStore.data.map { it.monitoring }.distinctUntilChanged()

    val state: Flow<MonitorState> = demo.flatMapLatest { if (it) flowOf(DemoData.state()) else coordinator.state }
    val events: Flow<List<EventRow>> = demo.flatMapLatest { if (it) flowOf(DemoData.events()) else dao.observeEvents(300) }
    val speeds: Flow<List<SpeedRow>> = demo.flatMapLatest { if (it) flowOf(DemoData.speeds()) else dao.observeSpeeds(100) }

    /** One row set per day and connection, from the most complete source, for the last 12 months. */
    val usage: Flow<List<UsageRecord>> = demo.flatMapLatest { isDemo ->
        if (isDemo) return@flatMapLatest flowOf(DemoData.usage())
        config.map { it.zoneId }.distinctUntilChanged().flatMapLatest { zone ->
            val from = LocalDate.now(ZoneId.of(zone)).withDayOfMonth(1).minusMonths(11)
            dao.observeUsage(from.toString()).map { rows -> UsageBook.best(rows.map { it.toRecord() }) }
        }
    }

    suspend fun updateConfig(change: (AppConfig) -> AppConfig) {
        val before = config.first()
        val after = configStore.updateData { change(it) }
        if (before.checkIntervalSec != after.checkIntervalSec && monitoringEnabled.first()) {
            CheckWorker.schedule(context, after.checkIntervalSec)
        }
        coordinator.cycle()
    }

    suspend fun saveConnection(updated: ConnectionConfig) {
        val before = config.first().connection(updated.id).router
        if (before != updated.router) {
            coordinator.forgetFailures(updated.id)
            if (before?.snmpInterfaceIndex != updated.router?.snmpInterfaceIndex || before?.snmpEnabled != updated.router?.snmpEnabled) {
                coordinator.forgetRouterCounter(updated.id)
            }
        }
        updateConfig { it.withConnection(updated) }
    }

    suspend fun setMonitoring(enabled: Boolean) {
        runtimeStore.updateData { it.copy(monitoring = enabled) }
        if (enabled) {
            MonitorService.start(context)
            CheckWorker.schedule(context, config.first().checkIntervalSec)
        } else {
            MonitorService.stop(context)
            CheckWorker.cancel(context)
            BoundaryAlarm.schedule(context, null)
        }
    }

    fun releaseWifiControl() = controller.withdrawAll()
}
