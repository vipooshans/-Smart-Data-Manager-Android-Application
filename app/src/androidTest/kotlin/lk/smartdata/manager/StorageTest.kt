package lk.smartdata.manager

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import lk.smartdata.core.ConnectionId
import lk.smartdata.core.UsageSource
import lk.smartdata.manager.data.AppDatabase
import lk.smartdata.manager.data.SecretBox
import lk.smartdata.manager.data.SentAlertRow
import lk.smartdata.manager.data.UsageRow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StorageTest {
    private val database = Room.inMemoryDatabaseBuilder(
        InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java,
    ).build()
    private val dao = database.dao()

    @After fun close() = database.close()

    private fun row(rx: Long, source: UsageSource = UsageSource.PHONE) =
        UsageRow("2026-03-10", ConnectionId.ROUTER_1, source, true, rx, 1)

    @Test fun sampledUsageAccumulatesAndMeasuredUsageReplaces() = runBlocking {
        dao.addUsage(listOf(row(10), row(5)))
        dao.setUsage(listOf(row(100, UsageSource.SYSTEM)))
        dao.setUsage(listOf(row(120, UsageSource.SYSTEM)))
        val rows = dao.usageSince("2026-03-01").associateBy { it.source }
        assertEquals(15L, rows.getValue(UsageSource.PHONE).rxBytes)
        assertEquals(2L, rows.getValue(UsageSource.PHONE).txBytes)
        assertEquals(120L, rows.getValue(UsageSource.SYSTEM).rxBytes)
    }

    @Test fun limitAlertIsMarkedOnlyOnce() = runBlocking {
        assertNotEquals(-1L, dao.markAlertSent(SentAlertRow("k", 1)))
        assertEquals(-1L, dao.markAlertSent(SentAlertRow("k", 2)))
    }

    @Test fun secretsRoundTripAndCorruptionIsReported() {
        val stored = SecretBox.encrypt("correct horse")
        assertNotEquals("correct horse", stored)
        assertEquals("correct horse", SecretBox.decrypt(stored))
        assertNull(SecretBox.decrypt("AAAA" + stored.drop(4)))
        assertNull(SecretBox.decrypt("AAAA"))
    }
}
