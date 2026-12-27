package lk.smartdata.manager.monitor

import androidx.datastore.core.DataStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import lk.smartdata.core.Action
import lk.smartdata.core.AlertType
import lk.smartdata.core.AppConfig
import lk.smartdata.core.BandSelector
import lk.smartdata.core.ConnectionId
import lk.smartdata.core.ConnectionStatus
import lk.smartdata.core.Decision
import lk.smartdata.core.EngineInput
import lk.smartdata.core.InternetState
import lk.smartdata.core.LimitAlerts
import lk.smartdata.core.LimitPeriod
import lk.smartdata.core.ScheduleChange
import lk.smartdata.core.ScheduleEngine
import lk.smartdata.core.SwitchingEngine
import lk.smartdata.core.UsageBook
import lk.smartdata.core.UsageSource
import lk.smartdata.core.UsageTotals
import lk.smartdata.core.WifiBand
import lk.smartdata.manager.data.EventKind
import lk.smartdata.manager.data.EventRow
import lk.smartdata.manager.data.Health
import lk.smartdata.manager.data.MonitorDao
import lk.smartdata.manager.data.PendingSwitch
import lk.smartdata.manager.data.RuntimeState
import lk.smartdata.manager.data.SentAlertRow
import lk.smartdata.manager.data.SpeedRow
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

enum class Trigger { TICK, CHECK_NOW, SPEED_TEST }

data class ConnectionView(
    val health: Health = Health(),
    val usage: UsageTotals = UsageTotals(),
    /** `null` when nothing has been measured today. */
    val source: UsageSource? = null,
    val remainingBytes: Long? = null,
)

data class MonitorState(
    val updatedAt: Long? = null,
    val active: ConnectionId? = null,
    /** Set when connected to Wi-Fi that is not one of the configured routers. */
    val unrecognisedWifi: Boolean = false,
    val ssid: String? = null,
    val gateway: String? = null,
    val band: WifiBand = WifiBand.UNKNOWN,
    val rssi: Int? = null,
    val signals: List<VisibleWifi>? = null,
    val preferredBand: WifiBand? = null,
    val connections: Map<ConnectionId, ConnectionView> = emptyMap(),
    val decision: Decision? = null,
    val nextChange: ScheduleChange? = null,
    val pendingTarget: ConnectionId? = null,
    val suggestions: SuggestionStatus = SuggestionStatus.NOT_USED,
    /** Routers whose last SNMP read failed or succeeded; absent when never tried. */
    val routerCounters: Map<ConnectionId, Boolean> = emptyMap(),
    val usageAccess: Boolean = false,
    val busy: Trigger? = null,
)

/** Runs one monitoring cycle at a time: measure, decide, act, record. */
class Coordinator(
    private val watcher: NetworkWatcher,
    private val scanner: WifiScanner,
    private val tracker: UsageTracker,
    private val controller: SwitchController,
    private val notifier: Notifier,
    private val dao: MonitorDao,
    private val configStore: DataStore<AppConfig>,
    private val runtimeStore: DataStore<RuntimeState>,
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(MonitorState())
    val state: StateFlow<MonitorState> = _state.asStateFlow()

    // Only affects how often we ask, so losing these with the process is harmless.
    private var lastScanAt = 0L
    private var lastRouterPollAt = 0L
    private var recommended: ConnectionId? = null

    suspend fun cycle(trigger: Trigger = Trigger.TICK) = mutex.withLock {
        val snapshot = watcher.snapshot.value
        if (!snapshot.ready) return@withLock
        if (trigger != Trigger.TICK) _state.value = _state.value.copy(busy = trigger)
        try {
            val config = configStore.data.first()
            val finished = Cycle(config, snapshot, trigger, runtimeStore.data.first()).run()
            // The user may have toggled monitoring while the cycle ran.
            runtimeStore.updateData { finished.copy(monitoring = it.monitoring) }
        } finally {
            _state.value = _state.value.copy(busy = null)
        }
    }

    /** Counter history belongs to one interface; a different one must start from a fresh baseline. */
    suspend fun forgetRouterCounter(id: ConnectionId) = mutex.withLock {
        runtimeStore.updateData { it.copy(routerCounters = it.routerCounters - id) }
        lastRouterPollAt = 0
    }

    /** Clears old failures, e.g. after the user corrected a password. */
    suspend fun forgetFailures(id: ConnectionId) = mutex.withLock {
        runtimeStore.updateData { state ->
            val health = state.health[id] ?: Health()
            state.copy(health = state.health + (id to health.copy(failures = 0, lastFailureAt = null)), pending = null)
        }
    }

    private inner class Cycle(
        private val config: AppConfig,
        private val snapshot: NetworkSnapshot,
        private val trigger: Trigger,
        private var runtime: RuntimeState,
    ) {
        private val zone = ZoneId.of(config.zoneId)
        private val now = System.currentTimeMillis()
        private val owner = snapshot.wifi?.let(config::identify)
        private val active = when {
            snapshot.defaultIsWifi -> owner
            snapshot.defaultIsCell -> ConnectionId.MOBILE
            else -> null
        }
        private val unrecognised = snapshot.defaultIsWifi && owner == null

        private fun name(id: ConnectionId) = config.connection(id).name
        private fun health(id: ConnectionId) = runtime.health[id] ?: Health()
        private fun edit(id: ConnectionId, change: (Health) -> Health) {
            runtime = runtime.copy(health = runtime.health + (id to change(health(id))))
        }

        suspend fun run(): RuntimeState {
            runtime = tracker.samplePhone(runtime, snapshot, owner, config, now)
            val changed = recordTransition()
            updateReachability()
            pollRouter()
            refreshSystemUsage()
            checkInternet(changed)
            testSpeed()

            // Tests above take time, so decisions use a fresh clock.
            val decidedAt = Instant.now().atZone(zone)
            val best = UsageBook.best(dao.usageSince(decidedAt.toLocalDate().withDayOfMonth(1).toString()).map { it.toRecord() })
            val usage = ConnectionId.entries.associateWith { UsageBook.totals(best, it, decidedAt.toLocalDate()) }
            sendLimitAlerts(usage, decidedAt)

            val visible = scanner.visible()
            val band = preferredBand(visible)
            val decision = SwitchingEngine.decide(engineInput(decidedAt, usage))
            val status = act(decision, band)
            recordSchedule(decision)
            prune()

            val daytime = decision.rule?.daytime ?: true
            _state.value = _state.value.copy(
                updatedAt = decidedAt.toInstant().toEpochMilli(),
                active = active,
                unrecognisedWifi = unrecognised,
                ssid = snapshot.wifi?.ssid,
                gateway = snapshot.wifi?.gateway,
                band = snapshot.wifi?.band ?: WifiBand.UNKNOWN,
                rssi = snapshot.wifi?.rssi,
                signals = visible,
                preferredBand = band,
                connections = ConnectionId.entries.associateWith { id ->
                    ConnectionView(
                        health(id), usage.getValue(id), UsageBook.sourceFor(best, id, decidedAt.toLocalDate()),
                        LimitAlerts.remainingBytes(config.connection(id).limits, usage.getValue(id), daytime),
                    )
                },
                decision = decision,
                nextChange = ScheduleEngine.nextChange(config.schedules, decidedAt),
                pendingTarget = runtime.pending?.target,
                suggestions = status ?: _state.value.suggestions,
                usageAccess = tracker.hasUsageAccess(),
            )
            return runtime
        }

        private suspend fun recordTransition(): Boolean {
            val previous = runtime.active
            if (previous == active) return false
            val pending = runtime.pending
            if (previous != null && previous.isWifi && pending == null) {
                edit(previous) { failed(it) }
                if (owner == previous) {
                    log(EventKind.NO_INTERNET, previous, "${name(previous)} is connected but Android found no internet on it", disconnectAlert(previous))
                } else {
                    log(EventKind.DISCONNECTED, previous, "${name(previous)} disconnected", disconnectAlert(previous))
                }
            }
            if (previous != null) edit(previous) { it.copy(internet = InternetState.UNKNOWN) }
            if (active != null) {
                val planned = pending?.takeIf { it.target == active }
                val message = if (planned != null) "Switched to ${name(active)}: ${planned.reason}" else "Now using ${name(active)}"
                val alert = when {
                    // Android often touches the SIM for a moment while changing routers.
                    pending != null && planned == null -> null
                    planned?.scheduled == true -> AlertType.SCHEDULED_SWITCH
                    active == ConnectionId.MOBILE -> AlertType.MOBILE_ACTIVATED
                    runtime.lastRuleId == null -> null // First run: nothing was switched.
                    else -> AlertType.SWITCHED
                }
                log(if (planned != null) EventKind.SWITCHED else EventKind.CONNECTED, active, message, alert)
                if (planned != null) runtime = runtime.copy(lastSwitchAt = now, pending = null)
            }
            runtime = runtime.copy(active = active)
            return true
        }

        private fun disconnectAlert(id: ConnectionId) =
            if (id == ConnectionId.ROUTER_1) AlertType.ROUTER_1_DISCONNECTED else AlertType.ROUTER_2_DISCONNECTED

        private fun failed(health: Health) = health.copy(lastFailureAt = now, failures = health.failures + 1)

        private fun updateReachability() {
            val preferred = ScheduleEngine.activeRule(config.schedules, Instant.now().atZone(zone))?.priority?.firstOrNull()
            if (active != preferred && now - lastScanAt > SCAN_INTERVAL_MS) {
                lastScanAt = now
                scanner.requestScan()
            }
            val visible = scanner.visible()?.map { it.ssid }?.toSet()
            ConnectionId.entries.forEach { id ->
                val reachable = when {
                    id == ConnectionId.MOBILE -> watcher.mobileReachable()
                    id == owner -> true
                    else -> visible?.let { seen -> config.connection(id).router?.ssids.orEmpty().any(seen::contains) }
                }
                edit(id) {
                    it.copy(
                        reachable = reachable,
                        reachableSince = if (reachable != true) null else it.reachableSince ?: now,
                    )
                }
            }
        }

        private suspend fun pollRouter() {
            val link = snapshot.wifi ?: return
            val id = owner ?: return
            val profile = config.connection(id).router ?: return
            if (!profile.snmpEnabled || profile.snmpInterfaceIndex == null) {
                _state.value = _state.value.copy(routerCounters = _state.value.routerCounters - id)
                return
            }
            if (trigger == Trigger.TICK && now - lastRouterPollAt < ROUTER_POLL_MS) return
            lastRouterPollAt = now
            val updated = tracker.sampleRouter(runtime, link, id, config, now)
            if (updated != null) runtime = updated
            _state.value = _state.value.copy(routerCounters = _state.value.routerCounters + (id to (updated != null)))
        }

        private suspend fun refreshSystemUsage() {
            val age = now - (runtime.systemUsageAt ?: 0)
            // The SIM limit is the strictest one, so it is watched every cycle while in use.
            if (active != ConnectionId.MOBILE && trigger == Trigger.TICK && age < SYSTEM_USAGE_MS) return
            if (tracker.refreshSystemUsage(config, Instant.now().atZone(zone))) runtime = runtime.copy(systemUsageAt = now)
        }

        private fun activeNetwork() = when {
            active == null -> null
            active.isWifi -> snapshot.wifi?.network
            else -> snapshot.cell?.network
        }

        private suspend fun checkInternet(changed: Boolean) {
            val id = active ?: return
            val network = activeNetwork() ?: return
            val before = health(id)
            val age = before.checkedAt?.let { now - it } ?: Long.MAX_VALUE
            val validated = if (id.isWifi) snapshot.wifi?.validated == true else snapshot.cell?.validated == true
            // Android validates networks for free; a disagreement is worth an early check.
            val disagrees = validated != (before.internet == InternetState.ONLINE)
            val due = trigger != Trigger.TICK || changed || age >= config.checkIntervalSec * 1000L ||
                (disagrees && age >= RECHECK_MS)
            if (!due) return

            val online = ConnectivityProbe.isOnline(network)
            if (online) {
                edit(id) {
                    val recovered = it.lastFailureAt == null || now - it.lastFailureAt > config.recoveryDelayMin * 60_000L
                    it.copy(internet = InternetState.ONLINE, checkedAt = now, failures = if (recovered) 0 else it.failures)
                }
            } else {
                val isNew = before.internet != InternetState.OFFLINE
                edit(id) { (if (isNew) failed(it) else it).copy(internet = InternetState.OFFLINE, checkedAt = now) }
                if (isNew) log(EventKind.NO_INTERNET, id, "${name(id)} has no internet", disconnectAlert(id).takeIf { _ -> id.isWifi })
            }
        }

        private suspend fun testSpeed() {
            val id = active ?: return
            val network = activeNetwork() ?: return
            val before = health(id)
            if (before.internet != InternetState.ONLINE) return
            if (trigger != Trigger.SPEED_TEST) {
                if (!config.speedTestEnabled || (!id.isWifi && !config.speedTestOnMobile)) return
                val age = before.speedAttemptAt?.let { now - it } ?: Long.MAX_VALUE
                if (age < config.speedTestIntervalMin * 60_000L) return
            }
            edit(id) { it.copy(speedAttemptAt = now) }
            val minimum = config.connection(id).minDownMbps
            var result = SpeedTester.run(network, config.speedTestDownloadMb) ?: return
            if (result.downMbps < minimum) {
                // One slow sample may be a busy moment; only two in a row count.
                SpeedTester.run(network, config.speedTestDownloadMb)?.let { if (it.downMbps > result.downMbps) result = it }
            }
            val at = System.currentTimeMillis()
            edit(id) { it.copy(downMbps = result.downMbps, upMbps = result.upMbps, speedAt = at) }
            dao.addSpeed(SpeedRow(at, id, result.downMbps, result.upMbps))
            val wasSlow = before.downMbps?.let { it < minimum } ?: false
            if (result.downMbps < minimum && !wasSlow) {
                log(
                    EventKind.SLOW, id,
                    "${name(id)} measured %.1f Mbps, below the %.1f Mbps minimum".format(result.downMbps, minimum),
                    AlertType.SLOW_SPEED,
                )
            }
        }

        private suspend fun sendLimitAlerts(usage: Map<ConnectionId, UsageTotals>, at: ZonedDateTime) {
            val daytime = ScheduleEngine.isDaytime(config.schedules, at)
            config.connections.forEach { connection ->
                LimitAlerts.crossed(connection, usage.getValue(connection.id), config.warningPercents, at.toLocalDate(), daytime)
                    .filter { dao.markAlertSent(SentAlertRow(it.key, now)) != -1L }
                    .forEach {
                        val period = when (it.period) {
                            LimitPeriod.DAYTIME -> "daytime"
                            LimitPeriod.DAILY -> "daily"
                            LimitPeriod.MONTHLY -> "monthly"
                        }
                        val type = if (it.percent >= 100) AlertType.DATA_EXHAUSTED else AlertType.DATA_WARNING
                        log(EventKind.LIMIT, connection.id, "${connection.name} has used ${it.percent}% of its $period allowance", type)
                    }
            }
        }

        private fun engineInput(at: ZonedDateTime, usage: Map<ConnectionId, UsageTotals>) = EngineInput(
            now = at,
            config = config,
            statuses = ConnectionId.entries.associateWith { id ->
                val h = health(id)
                ConnectionStatus(
                    id = id,
                    internet = h.internet,
                    reachable = h.reachable,
                    reachableSince = h.reachableSince?.let(Instant::ofEpochMilli),
                    lastFailureAt = h.lastFailureAt?.let(Instant::ofEpochMilli),
                    consecutiveFailures = h.failures,
                    downMbps = h.downMbps,
                    speedMeasuredAt = h.speedAt?.let(Instant::ofEpochMilli),
                    usage = usage.getValue(id),
                )
            },
            active = active,
            lastSwitchAt = runtime.lastSwitchAt?.let(Instant::ofEpochMilli),
        )

        private fun preferredBand(visible: List<VisibleWifi>?): WifiBand {
            val names = config.connection(ConnectionId.ROUTER_1).router?.ssids.orEmpty()
            fun strongest(band: WifiBand) = visible?.filter { it.ssid in names && it.band == band }?.maxOfOrNull { it.rssi }
            val current = snapshot.wifi?.band.takeIf { owner == ConnectionId.ROUTER_1 }
            return BandSelector.preferred(strongest(WifiBand.GHZ_5), strongest(WifiBand.GHZ_2_4), current, config.min5GhzRssi)
        }

        /** Returns the suggestion status if suggestions were touched. */
        private suspend fun act(decision: Decision, band: WifiBand): SuggestionStatus? {
            if (decision.action != Action.NONE_AVAILABLE) runtime = runtime.copy(noConnectionReported = false)
            if (decision.action != Action.RECOMMEND) recommended = null
            // On someone else's Wi-Fi the user is in charge.
            if (unrecognised) {
                runtime = runtime.copy(pending = null)
                return null
            }
            if (switchInProgress(decision)) {
                if (runtime.pending?.target?.isWifi == true) scanner.requestScan()
                return null
            }
            return when (decision.action) {
                Action.STAY -> {
                    runtime = runtime.copy(pending = null)
                    stay(decision, band)
                }
                Action.SWITCH -> switchTo(requireNotNull(decision.target), decision, band)
                Action.RECOMMEND -> {
                    runtime = runtime.copy(pending = null)
                    val target = requireNotNull(decision.target)
                    if (recommended != target) {
                        recommended = target
                        log(EventKind.SCHEDULE, target, "${name(target)} is recommended: ${decision.reason}. Automatic switching is off.", AlertType.ACTION_NEEDED)
                    }
                    null
                }
                Action.NONE_AVAILABLE -> {
                    runtime = runtime.copy(pending = null)
                    if (!runtime.noConnectionReported) {
                        runtime = runtime.copy(noConnectionReported = true)
                        val still = active?.let { " The phone is still on ${name(it)}." }.orEmpty()
                        log(EventKind.NO_CONNECTION, active, "${decision.reason}.$still", AlertType.ACTION_NEEDED)
                    }
                    null
                }
            }
        }

        /** Joining a router takes seconds; do not change our mind while the target is still valid. */
        private fun switchInProgress(decision: Decision): Boolean {
            val pending = runtime.pending ?: return false
            return now - pending.requestedAt < SWITCH_TIMEOUT_MS &&
                decision.evaluations.any { it.id == pending.target && it.usable }
        }

        private fun stay(decision: Decision, band: WifiBand): SuggestionStatus? {
            if (!config.autoSwitch || decision.rule?.autoSwitch == false) return null
            val current = decision.target ?: return null
            // Publishing a router while on the SIM would make Android join it before it proved stable.
            if (!current.isWifi) return controller.publish(config, emptyList(), band)
            // Healthy routers stay listed as backups so Android can fail over even while we sleep.
            val backups = decision.evaluations.filter { it.good && it.id.isWifi && it.id != current }.map { it.id }
            val listed = (listOf(current) + backups).filter { config.connection(it).router?.ssids?.isNotEmpty() == true }
            return controller.publish(config, listed, band)
        }

        private suspend fun switchTo(target: ConnectionId, decision: Decision, band: WifiBand): SuggestionStatus? {
            val pending = runtime.pending
            if (pending?.target == target) {
                if (now - pending.requestedAt < SWITCH_TIMEOUT_MS) return null
                fail(
                    target,
                    if (target == ConnectionId.MOBILE) "Android did not move to mobile data. Check that it is on, and disconnect Wi-Fi if it stays connected."
                    else "Android did not join ${name(target)}. Tap to choose it by hand. If another Wi-Fi is saved in system settings, Android may prefer it.",
                )
                return null
            }
            val status = controller.publish(config, listOf(target).filter { it.isWifi }, band)
            // Android considers a new suggestion only after a scan, which it may otherwise delay for minutes.
            if (target.isWifi && status == SuggestionStatus.ACCEPTED) scanner.requestScan()
            when (status) {
                SuggestionStatus.ACCEPTED -> runtime = runtime.copy(
                    pending = PendingSwitch(
                        target, now, decision.reason,
                        scheduled = runtime.lastRuleId != null && runtime.lastRuleId != decision.rule?.id,
                    ),
                )
                SuggestionStatus.DISALLOWED -> fail(target, "Android is blocking this app's Wi-Fi suggestions. Allow \"Wi-Fi control\" for Smart Data Manager in system settings.")
                SuggestionStatus.SECRET_UNREADABLE -> fail(target, "The password for ${name(target)} is missing or invalid. Enter it again under Connections.")
                else -> fail(target, "Android rejected the request to use ${name(target)}.")
            }
            return status
        }

        private suspend fun fail(target: ConnectionId, message: String) {
            edit(target) { failed(it) }
            runtime = runtime.copy(pending = null)
            log(EventKind.SWITCH_FAILED, target, message, AlertType.ACTION_NEEDED)
        }

        private suspend fun recordSchedule(decision: Decision) {
            val id = decision.rule?.id
            if (id == runtime.lastRuleId) return
            if (runtime.lastRuleId != null) {
                log(EventKind.SCHEDULE, null, decision.rule?.let { "${it.name} schedule started" } ?: "No schedule applies now", null)
            }
            runtime = runtime.copy(lastRuleId = id)
        }

        private suspend fun prune() {
            if (now - runtime.prunedAt < DAY_MS) return
            dao.prune(now - 400 * DAY_MS)
            runtime = runtime.copy(prunedAt = now)
        }

        private suspend fun log(kind: EventKind, id: ConnectionId?, message: String, alert: AlertType?) {
            val posted = alert != null && alert !in config.mutedAlerts && notifier.alert(alert, title(alert), message)
            dao.addEvent(EventRow(System.currentTimeMillis(), kind, id, message, posted))
        }

        private fun title(alert: AlertType) = when (alert) {
            AlertType.ROUTER_1_DISCONNECTED -> "${name(ConnectionId.ROUTER_1)} is down"
            AlertType.ROUTER_2_DISCONNECTED -> "${name(ConnectionId.ROUTER_2)} is down"
            AlertType.MOBILE_ACTIVATED -> "Using mobile data"
            AlertType.SWITCHED -> "Connection changed"
            AlertType.DATA_WARNING -> "Data allowance running low"
            AlertType.DATA_EXHAUSTED -> "Data allowance used up"
            AlertType.SLOW_SPEED -> "Internet is slow"
            AlertType.SCHEDULED_SWITCH -> "Scheduled switch"
            AlertType.ACTION_NEEDED -> "Action needed"
        }
    }

    private companion object {
        const val SCAN_INTERVAL_MS = 5 * 60_000L
        const val ROUTER_POLL_MS = 5 * 60_000L
        const val SYSTEM_USAGE_MS = 5 * 60_000L
        const val RECHECK_MS = 5 * 60_000L
        /** Android spaces its own scans up to 160 seconds apart, and may refuse ours in the background. */
        const val SWITCH_TIMEOUT_MS = 200_000L
        const val DAY_MS = 86_400_000L
    }
}
