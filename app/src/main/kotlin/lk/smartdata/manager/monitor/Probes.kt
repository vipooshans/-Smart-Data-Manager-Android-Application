package lk.smartdata.manager.monitor

import android.annotation.SuppressLint
import android.content.Context
import android.net.Network
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import lk.smartdata.core.BYTES_PER_MB
import lk.smartdata.core.Snmp
import lk.smartdata.core.Throughput
import lk.smartdata.core.WifiBand
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import kotlin.random.Random

private const val TAG = "Probes"

/** One empty HTTPS response (a few KB with TLS). Any other answer, such as a login page, is "offline". */
object ConnectivityProbe {
    private const val URL_204 = "https://connectivitycheck.gstatic.com/generate_204"

    suspend fun isOnline(network: Network): Boolean {
        if (once(network)) return true
        delay(3_000) // One retry, so a single lost packet does not trigger a switch.
        return once(network)
    }

    private suspend fun once(network: Network): Boolean = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            connection = network.openConnection(URL(URL_204)) as HttpURLConnection
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.responseCode == HttpURLConnection.HTTP_NO_CONTENT
        } catch (e: IOException) {
            Log.i(TAG, "Connectivity check failed: ${e.message}")
            false
        } finally {
            connection?.disconnect()
        }
    }
}

data class SpeedResult(val downMbps: Double, val upMbps: Double?)

/** A bounded transfer against Cloudflare's public speed endpoints. */
object SpeedTester {
    private const val HOST = "https://speed.cloudflare.com"
    private const val UPLOAD_BYTES = 500_000
    private const val WARM_UP_BYTES = 250_000L
    private const val MAX_NANOS = 15_000_000_000L

    fun costBytes(downloadMb: Int): Long = downloadMb * BYTES_PER_MB + UPLOAD_BYTES

    /** `null` when the test could not be completed; a failed test is never reported as a speed. */
    suspend fun run(network: Network, downloadMb: Int): SpeedResult? = withContext(Dispatchers.IO) {
        val down = attempt { download(network, downloadMb * BYTES_PER_MB) } ?: return@withContext null
        SpeedResult(down, attempt { upload(network) })
    }

    private inline fun attempt(block: () -> Double?): Double? = try {
        block()
    } catch (e: IOException) {
        Log.i(TAG, "Speed test failed: ${e.message}")
        null
    }

    private fun open(network: Network, path: String) =
        (network.openConnection(URL(HOST + path)) as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            useCaches = false
            setRequestProperty("Accept-Encoding", "identity")
        }

    private fun download(network: Network, bytes: Long): Double? {
        val connection = open(network, "/__down?bytes=$bytes")
        try {
            if (connection.responseCode != 200) return null
            val buffer = ByteArray(32 * 1024)
            val start = System.nanoTime()
            var total = 0L
            // TCP ramps up slowly; timing begins after the warm-up so fast links are not under-read.
            var timedFrom = start
            var skipped = 0L
            connection.inputStream.use { stream ->
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                    if (skipped == 0L && total >= WARM_UP_BYTES) {
                        skipped = total
                        timedFrom = System.nanoTime()
                    }
                    // Slow links stop at the time limit; the bytes received so far are still a valid sample.
                    if (System.nanoTime() - start > MAX_NANOS) break
                }
            }
            return Throughput.mbps(total - skipped, System.nanoTime() - timedFrom)
        } finally {
            connection.disconnect()
        }
    }

    private fun upload(network: Network): Double? {
        val connection = open(network, "/__up")
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setFixedLengthStreamingMode(UPLOAD_BYTES)
            val payload = Random.nextBytes(UPLOAD_BYTES)
            connection.connect()
            val start = System.nanoTime()
            connection.outputStream.use { it.write(payload) }
            // The response arrives only after the server has everything, which excludes local buffering.
            if (connection.responseCode !in 200..299) return null
            return Throughput.mbps(UPLOAD_BYTES.toLong(), System.nanoTime() - start)
        } finally {
            connection.disconnect()
        }
    }
}

data class RouterInterface(val index: Int, val name: String)

/** Reads the standard IF-MIB counters. Works only if the router has SNMP enabled on its LAN side. */
object SnmpClient {
    private const val MAX_INTERFACES = 64

    /** Received and sent octets of one interface, or `null` if the router does not answer. */
    suspend fun counters(network: Network, host: String, community: String, index: Int): Pair<Long, Long>? {
        val oids = listOf("${Snmp.IF_HC_IN_OCTETS}.$index", "${Snmp.IF_HC_OUT_OCTETS}.$index")
        val values = exchange(network, host, community, Snmp.Request.GET, oids)?.values ?: return null
        val numbers = oids.map { oid -> (values.firstOrNull { it.first == oid }?.second as? Snmp.Value.Number)?.value }
        return (numbers[0] ?: return null) to (numbers[1] ?: return null)
    }

    suspend fun interfaces(network: Network, host: String, community: String): List<RouterInterface> {
        val found = mutableListOf<RouterInterface>()
        var oid = Snmp.IF_DESCR
        while (found.size < MAX_INTERFACES) {
            val (next, value) = exchange(network, host, community, Snmp.Request.GET_NEXT, listOf(oid))
                ?.values?.singleOrNull() ?: break
            if (next == oid || !next.startsWith(Snmp.IF_DESCR + ".") || value !is Snmp.Value.Text) break
            val index = next.substringAfterLast('.').toIntOrNull() ?: break
            found += RouterInterface(index, value.value)
            oid = next
        }
        return found
    }

    private suspend fun exchange(
        network: Network, host: String, community: String, type: Snmp.Request, oids: List<String>,
    ): Snmp.Response? = withContext(Dispatchers.IO) {
        val id = Random.nextInt(1, Int.MAX_VALUE)
        try {
            DatagramSocket().use { socket ->
                network.bindSocket(socket)
                socket.soTimeout = 2_000
                socket.connect(InetAddress.getByName(host), Snmp.PORT)
                val request = Snmp.encode(type, community, id, oids)
                socket.send(DatagramPacket(request, request.size))
                val reply = DatagramPacket(ByteArray(8192), 8192)
                socket.receive(reply)
                Snmp.decode(reply.data, reply.length).takeIf { it.requestId == id && it.errorStatus == 0 }
            }
        } catch (e: IOException) {
            Log.i(TAG, "No SNMP answer: ${e.message}")
            null
        } catch (e: Snmp.MalformedPacket) {
            Log.w(TAG, "Unusable SNMP answer: ${e.message}")
            null
        }
    }
}

data class VisibleWifi(val ssid: String, val band: WifiBand, val rssi: Int)

class WifiScanner(context: Context, private val watcher: NetworkWatcher) {
    private val wifiManager = context.getSystemService(WifiManager::class.java)

    /** Android throttles this; a refused request simply leaves the previous results in place. */
    @Suppress("DEPRECATION")
    fun requestScan() {
        wifiManager.startScan()
    }

    /** `null` when Android will not reveal scan results, which is different from "nothing in range". */
    @SuppressLint("MissingPermission")
    fun visible(): List<VisibleWifi>? {
        if (!wifiManager.isWifiEnabled) return emptyList() // Certain: no router can be reached.
        if (!watcher.hasLocationPermission()) return null
        val results = try {
            wifiManager.scanResults
        } catch (_: SecurityException) {
            return null
        }
        // Empty is also what Android returns when location is off, so it proves nothing.
        if (results.isNullOrEmpty()) return null
        @Suppress("DEPRECATION")
        return results.filter { !it.SSID.isNullOrEmpty() }
            .map { VisibleWifi(it.SSID, WifiBand.ofFrequency(it.frequency), it.level) }
    }
}
