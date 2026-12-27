package lk.smartdata.manager.monitor

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.TelephonyManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import lk.smartdata.core.AppConfig
import lk.smartdata.core.ConnectionId
import lk.smartdata.core.WifiBand
import java.net.Inet4Address

data class WifiLink(
    val network: Network,
    /** `null` when Android withholds it (location permission or location switch off). */
    val ssid: String? = null,
    val frequencyMhz: Int? = null,
    val rssi: Int? = null,
    val interfaceName: String? = null,
    val gateway: String? = null,
    val validated: Boolean = false,
) {
    val band: WifiBand get() = frequencyMhz?.let(WifiBand::ofFrequency) ?: WifiBand.UNKNOWN
}

data class CellLink(val network: Network, val validated: Boolean = false)

data class NetworkSnapshot(
    val wifi: WifiLink? = null,
    val cell: CellLink? = null,
    /** The network apps use by default; the only honest meaning of "active". */
    val defaultIsWifi: Boolean = false,
    val defaultIsCell: Boolean = false,
    val ready: Boolean = false,
)

fun AppConfig.identify(link: WifiLink): ConnectionId? {
    val routers = connections.filter { it.id.isWifi }
    link.ssid?.let { ssid -> return routers.firstOrNull { ssid in it.router?.ssids.orEmpty() }?.id }
    // Without an SSID a gateway address is only trusted when it matches exactly one router.
    return routers.filter { !it.router?.gatewayIp.isNullOrBlank() && it.router?.gatewayIp == link.gateway }
        .singleOrNull()?.id
}

class NetworkWatcher(private val context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val wifiManager = context.getSystemService(WifiManager::class.java)
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private val _snapshot = MutableStateFlow(NetworkSnapshot())
    val snapshot: StateFlow<NetworkSnapshot> = _snapshot.asStateFlow()
    private var callbacks: List<ConnectivityManager.NetworkCallback> = emptyList()

    @Synchronized
    fun start() {
        if (callbacks.isNotEmpty()) return
        val wifi = wifiCallback()
        val cell = CellCallback()
        val default = DefaultCallback()
        connectivity.registerNetworkCallback(requestFor(NetworkCapabilities.TRANSPORT_WIFI), wifi)
        connectivity.registerNetworkCallback(requestFor(NetworkCapabilities.TRANSPORT_CELLULAR), cell)
        connectivity.registerDefaultNetworkCallback(default)
        callbacks = listOf(wifi, cell, default)
        // With no network at all, no callback ever arrives, so readiness is declared here.
        if (connectivity.activeNetwork == null) _snapshot.update { it.copy(ready = true) }
    }

    @Synchronized
    fun stop() {
        callbacks.forEach(connectivity::unregisterNetworkCallback)
        callbacks = emptyList()
        _snapshot.value = NetworkSnapshot()
    }

    /** Location access is fixed when a callback registers, so re-register after a permission change. */
    fun restart() {
        stop()
        start()
    }

    private fun requestFor(transport: Int) = NetworkRequest.Builder()
        .addTransportType(transport)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()

    /** SIM present and mobile data switched on. `null` if the phone has no telephony. */
    @SuppressLint("MissingPermission") // isDataEnabled accepts ACCESS_NETWORK_STATE, which is always held.
    fun mobileReachable(): Boolean? {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) return false
        return try {
            telephony.simState == TelephonyManager.SIM_STATE_READY && telephony.isDataEnabled
        } catch (_: SecurityException) {
            null
        }
    }

    fun hasLocationPermission() =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun wifiCallback() =
        if (Build.VERSION.SDK_INT >= 31) WifiCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO)
        else WifiCallback()

    private inner class WifiCallback : ConnectivityManager.NetworkCallback {
        constructor() : super()

        @androidx.annotation.RequiresApi(31)
        constructor(flags: Int) : super(flags)

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            @Suppress("DEPRECATION") // Before API 31 capabilities do not carry WifiInfo.
            val info = if (Build.VERSION.SDK_INT >= 31) caps.transportInfo as? WifiInfo else wifiManager.connectionInfo
            edit(network) {
                it.copy(
                    ssid = info?.ssid?.takeUnless { s -> s == WifiManager.UNKNOWN_SSID || s.isBlank() }?.removeSurrounding("\""),
                    frequencyMhz = info?.frequency?.takeIf { f -> f > 0 },
                    rssi = info?.rssi?.takeIf { r -> r in -126..0 },
                    validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                )
            }
        }

        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) = edit(network) {
            it.copy(
                interfaceName = props.interfaceName,
                gateway = props.routes.firstOrNull { r -> r.isDefaultRoute && r.gateway is Inet4Address }?.gateway?.hostAddress,
            )
        }

        override fun onLost(network: Network) =
            _snapshot.update { if (it.wifi?.network == network) it.copy(wifi = null) else it }

        private fun edit(network: Network, change: (WifiLink) -> WifiLink) = _snapshot.update {
            it.copy(wifi = change(it.wifi?.takeIf { w -> w.network == network } ?: WifiLink(network)), ready = true)
        }
    }

    private inner class CellCallback : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = _snapshot.update {
            it.copy(cell = CellLink(network, caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)))
        }

        override fun onLost(network: Network) =
            _snapshot.update { if (it.cell?.network == network) it.copy(cell = null) else it }
    }

    private inner class DefaultCallback : ConnectivityManager.NetworkCallback() {
        // A VPN reports its underlying transports too, so this still resolves to Wi-Fi or SIM.
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = _snapshot.update {
            val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            it.copy(
                defaultIsWifi = wifi,
                defaultIsCell = !wifi && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                ready = true,
            )
        }

        override fun onLost(network: Network) =
            _snapshot.update { it.copy(defaultIsWifi = false, defaultIsCell = false) }
    }
}
