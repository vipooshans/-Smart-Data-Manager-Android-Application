package lk.smartdata.core

import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime

enum class Blocker {
    DISABLED,
    NOT_CONFIGURED,
    DAYTIME_LIMIT,
    DAILY_LIMIT,
    MONTHLY_LIMIT,
    OUT_OF_REACH,
    NO_INTERNET,
    RECOVERING,
    TOO_SLOW,
}

data class Evaluation(val id: ConnectionId, val blockers: Set<Blocker>) {
    /** Can carry traffic, although possibly below the minimum speed. */
    val usable: Boolean get() = blockers.all { it == Blocker.TOO_SLOW }
    val good: Boolean get() = blockers.isEmpty()
}

enum class Action {
    /** Already on the right connection, or deliberately waiting. */
    STAY,
    SWITCH,
    /** A better connection exists but automatic switching is off. */
    RECOMMEND,
    /** No connection satisfies the rules. */
    NONE_AVAILABLE,
}

data class Decision(
    val action: Action,
    val target: ConnectionId?,
    val reason: String,
    val evaluations: List<Evaluation>,
    val rule: ScheduleRule?,
)

data class EngineInput(
    val now: ZonedDateTime,
    val config: AppConfig,
    val statuses: Map<ConnectionId, ConnectionStatus>,
    val active: ConnectionId?,
    val lastSwitchAt: Instant?,
)

/** Pure decision logic: same input, same answer, no side effects. */
object SwitchingEngine {
    private const val MAX_BACKOFF_MINUTES = 120L

    fun decide(input: EngineInput): Decision {
        val config = input.config
        val rule = ScheduleEngine.activeRule(config.schedules, input.now)
        // Connections omitted from a rule's priority list are not permitted by that rule.
        val order = rule?.priority?.distinct() ?: config.connections.map { it.id }
        val evaluations = order.map { evaluate(it, input, rule) }
        val target = choose(evaluations, input)

        fun decision(action: Action, id: ConnectionId?, reason: String) =
            Decision(action, id, reason, evaluations, rule)

        if (target == null) {
            return decision(Action.NONE_AVAILABLE, null, "No connection satisfies the current rules")
        }
        val name = config.connection(target.id).name
        val active = evaluations.firstOrNull { it.id == input.active }
        if (target.id == input.active) return decision(Action.STAY, target.id, "$name is the best permitted connection")

        val activeIsFine = active != null && active.good
        if (activeIsFine) {
            val sinceSwitch = input.lastSwitchAt?.let { Duration.between(it, input.now.toInstant()) }
            if (sinceSwitch != null && sinceSwitch < Duration.ofMinutes(config.minSwitchIntervalMin.toLong())) {
                return decision(Action.STAY, input.active, "Waiting before switching again")
            }
            if (!stableLongEnough(target.id, input)) {
                return decision(Action.STAY, input.active, "Waiting for $name to stay stable")
            }
        }
        val reason = switchReason(input, active, name)
        val auto = config.autoSwitch && rule?.autoSwitch != false
        return decision(if (auto) Action.SWITCH else Action.RECOMMEND, target.id, reason)
    }

    private fun choose(evaluations: List<Evaluation>, input: EngineInput): Evaluation? {
        evaluations.firstOrNull { it.good && (it.id.isWifi || input.config.useMobileWhenRoutersSlow) }
            ?.let { return it }
        // No router meets its minimum speed: keep the fastest one that works, SIM last.
        // maxBy returns the first maximum, so ties fall back to priority order.
        val speedOf = { e: Evaluation -> input.statuses[e.id]?.downMbps ?: 0.0 }
        val usable = evaluations.filter { it.usable }
        return usable.filter { it.id.isWifi }.maxByOrNull(speedOf) ?: usable.firstOrNull()
    }

    private fun evaluate(id: ConnectionId, input: EngineInput, rule: ScheduleRule?): Evaluation {
        val config = input.config.connection(id)
        val status = input.statuses[id] ?: ConnectionStatus(id)
        val isActive = id == input.active
        val now = input.now.toInstant()
        val blockers = buildSet {
            if (!config.enabled) add(Blocker.DISABLED)
            if (id.isWifi && !isActive && config.router?.ssids.isNullOrEmpty()) add(Blocker.NOT_CONFIGURED)

            val limits = config.limits
            if (rule?.daytime != false && limits.daytimeMb.reachedBy(status.usage.daytimeBytes)) add(Blocker.DAYTIME_LIMIT)
            if (limits.dailyMb.reachedBy(status.usage.dayBytes)) add(Blocker.DAILY_LIMIT)
            if (limits.monthlyMb.reachedBy(status.usage.monthBytes)) add(Blocker.MONTHLY_LIMIT)

            if (!isActive && status.reachable == false) add(Blocker.OUT_OF_REACH)
            if (isActive && status.internet == InternetState.OFFLINE) add(Blocker.NO_INTERNET)
            // An idle Wi-Fi network cannot be probed, so after a failure it is retried with backoff.
            if (!isActive && status.lastFailureAt != null && status.internet != InternetState.ONLINE &&
                now < status.lastFailureAt.plusMinutes(backoffMinutes(input.config, status))
            ) add(Blocker.RECOVERING)

            val speed = status.downMbps
            if (speed != null && speed < config.minDownMbps && speedIsFresh(input, status, now)) add(Blocker.TOO_SLOW)
        }
        return Evaluation(id, blockers)
    }

    private fun Long?.reachedBy(bytes: Long): Boolean = this != null && bytes >= this * BYTES_PER_MB

    /** Doubles with every consecutive failure so a dead router is not retried every few minutes. */
    fun backoffMinutes(config: AppConfig, status: ConnectionStatus): Long {
        val doublings = (status.consecutiveFailures - 1).coerceIn(0, 6)
        val base = config.recoveryDelayMin.toLong()
        return (base shl doublings).coerceAtMost(maxOf(MAX_BACKOFF_MINUTES, base))
    }

    /** A measurement expires after two test intervals; the connection is then given another chance. */
    private fun speedIsFresh(input: EngineInput, status: ConnectionStatus, now: Instant): Boolean {
        val measured = status.speedMeasuredAt ?: return false
        return now < measured.plusMinutes(input.config.speedTestIntervalMin * 2L)
    }

    private fun stableLongEnough(id: ConnectionId, input: EngineInput): Boolean {
        val status = input.statuses[id] ?: return true
        val since = listOfNotNull(status.reachableSince, status.lastFailureAt).maxOrNull() ?: return true
        return input.now.toInstant() >= since.plusMinutes(input.config.recoveryDelayMin.toLong())
    }

    private fun switchReason(input: EngineInput, active: Evaluation?, targetName: String): String {
        val from = input.active ?: return "No active connection; $targetName is the best permitted option"
        val name = input.config.connection(from).name
        val blockers = active?.blockers ?: return "$name is not permitted by the current schedule"
        return when {
            blockers.any { it in setOf(Blocker.DAYTIME_LIMIT, Blocker.DAILY_LIMIT, Blocker.MONTHLY_LIMIT) } ->
                "$name has used its data allowance"
            Blocker.NO_INTERNET in blockers -> "$name has no internet"
            Blocker.TOO_SLOW in blockers -> "$name is below its minimum speed"
            Blocker.DISABLED in blockers -> "$name is disabled"
            else -> "$targetName has higher priority and is available again"
        }
    }
}
