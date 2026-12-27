package lk.smartdata.manager.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStore
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import lk.smartdata.core.AppConfig
import lk.smartdata.core.ConnectionId
import lk.smartdata.core.InternetState
import java.io.InputStream
import java.io.OutputStream

/** What was last measured on one connection. Times are epoch milliseconds. */
@Serializable
data class Health(
    val internet: InternetState = InternetState.UNKNOWN,
    val checkedAt: Long? = null,
    val reachable: Boolean? = null,
    val reachableSince: Long? = null,
    val lastFailureAt: Long? = null,
    val failures: Int = 0,
    val downMbps: Double? = null,
    val upMbps: Double? = null,
    val speedAt: Long? = null,
    val speedAttemptAt: Long? = null,
)

@Serializable
data class Counter(val rx: Long, val tx: Long, val at: Long)

@Serializable
data class PendingSwitch(val target: ConnectionId, val requestedAt: Long, val reason: String, val scheduled: Boolean)

/** State that must survive process death: counter baselines, backoff and the switch in progress. */
@Serializable
data class RuntimeState(
    /** The user's on/off choice for monitoring. */
    val monitoring: Boolean = false,
    val health: Map<ConnectionId, Health> = emptyMap(),
    val active: ConnectionId? = null,
    /** Last switch this app made. Moves made by Android do not count, or they would delay failover. */
    val lastSwitchAt: Long? = null,
    val lastRuleId: String? = null,
    val pending: PendingSwitch? = null,
    val wifiOwner: ConnectionId? = null,
    val wifiInterface: String? = null,
    val wifiCounter: Counter? = null,
    val mobileCounter: Counter? = null,
    val routerCounters: Map<ConnectionId, Counter> = emptyMap(),
    val systemUsageAt: Long? = null,
    val noConnectionReported: Boolean = false,
    val prunedAt: Long = 0,
)

private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

private class JsonSerializer<T>(private val serializer: KSerializer<T>, override val defaultValue: T) : Serializer<T> {
    override suspend fun readFrom(input: InputStream): T = try {
        json.decodeFromString(serializer, input.readBytes().decodeToString())
    } catch (e: SerializationException) {
        throw CorruptionException("Unreadable settings", e)
    } catch (e: IllegalArgumentException) {
        throw CorruptionException("Invalid settings", e)
    }

    override suspend fun writeTo(t: T, output: OutputStream) =
        output.write(json.encodeToString(serializer, t).encodeToByteArray())
}

private fun <T> resetTo(default: T) = ReplaceFileCorruptionHandler {
    Log.e("Stores", "Stored state was unreadable; using defaults", it)
    default
}

val Context.configStore: DataStore<AppConfig> by dataStore(
    "config.json", JsonSerializer(AppConfig.serializer(), AppConfig()), resetTo(AppConfig()),
)

val Context.runtimeStore: DataStore<RuntimeState> by dataStore(
    "runtime.json", JsonSerializer(RuntimeState.serializer(), RuntimeState()), resetTo(RuntimeState()),
)
