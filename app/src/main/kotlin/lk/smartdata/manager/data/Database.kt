package lk.smartdata.manager.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import lk.smartdata.core.ConnectionId
import lk.smartdata.core.UsageRecord
import lk.smartdata.core.UsageSource
import java.time.LocalDate

@Entity(tableName = "usage", primaryKeys = ["date", "connection", "source", "daytime"])
data class UsageRow(
    /** ISO local date, so string comparison is date comparison. */
    val date: String,
    val connection: ConnectionId,
    val source: UsageSource,
    val daytime: Boolean,
    val rxBytes: Long,
    val txBytes: Long,
) {
    fun toRecord() = UsageRecord(LocalDate.parse(date), connection, source, daytime, rxBytes, txBytes)
}

enum class EventKind { CONNECTED, DISCONNECTED, SWITCHED, SWITCH_FAILED, NO_INTERNET, SLOW, LIMIT, SCHEDULE, NO_CONNECTION }

@Entity(tableName = "events", indices = [Index("at")])
data class EventRow(
    val at: Long,
    val kind: EventKind,
    val connection: ConnectionId?,
    val message: String,
    /** True when the event was also posted as a notification. */
    val notified: Boolean,
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
)

@Entity(tableName = "speed_tests", indices = [Index("at")])
data class SpeedRow(
    val at: Long,
    val connection: ConnectionId,
    val downMbps: Double,
    val upMbps: Double?,
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
)

/** Remembers which limit alerts were sent, so each fires once per period. */
@Entity(tableName = "sent_alerts")
data class SentAlertRow(@PrimaryKey val key: String, val at: Long)

@Dao
interface MonitorDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertUsageIfAbsent(row: UsageRow): Long

    @Query(
        "UPDATE usage SET rxBytes = rxBytes + :rx, txBytes = txBytes + :tx " +
            "WHERE date = :date AND connection = :connection AND source = :source AND daytime = :daytime",
    )
    suspend fun increaseUsage(date: String, connection: ConnectionId, source: UsageSource, daytime: Boolean, rx: Long, tx: Long)

    @Transaction
    suspend fun addUsage(rows: List<UsageRow>) = rows.forEach {
        if (insertUsageIfAbsent(it) == -1L) {
            increaseUsage(it.date, it.connection, it.source, it.daytime, it.rxBytes, it.txBytes)
        }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun setUsage(rows: List<UsageRow>)

    @Query("SELECT * FROM usage WHERE date >= :from ORDER BY date")
    fun observeUsage(from: String): Flow<List<UsageRow>>

    @Query("SELECT * FROM usage WHERE date >= :from ORDER BY date")
    suspend fun usageSince(from: String): List<UsageRow>

    @Insert
    suspend fun addEvent(row: EventRow)

    @Query("SELECT * FROM events ORDER BY at DESC, id DESC LIMIT :limit")
    fun observeEvents(limit: Int): Flow<List<EventRow>>

    @Insert
    suspend fun addSpeed(row: SpeedRow)

    @Query("SELECT * FROM speed_tests ORDER BY at DESC LIMIT :limit")
    fun observeSpeeds(limit: Int): Flow<List<SpeedRow>>

    /** Returns -1 when this alert was already sent. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun markAlertSent(row: SentAlertRow): Long

    @Query("DELETE FROM events WHERE at < :before")
    suspend fun deleteEventsBefore(before: Long)

    @Query("DELETE FROM speed_tests WHERE at < :before")
    suspend fun deleteSpeedsBefore(before: Long)

    @Query("DELETE FROM sent_alerts WHERE at < :before")
    suspend fun deleteAlertsBefore(before: Long)

    @Transaction
    suspend fun prune(before: Long) {
        deleteEventsBefore(before)
        deleteSpeedsBefore(before)
        deleteAlertsBefore(before)
    }
}

@Database(
    entities = [UsageRow::class, EventRow::class, SpeedRow::class, SentAlertRow::class],
    version = 1,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun dao(): MonitorDao
}
