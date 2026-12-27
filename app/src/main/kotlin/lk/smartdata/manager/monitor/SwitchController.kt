package lk.smartdata.manager.monitor

import android.content.Context
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.util.Log
import lk.smartdata.core.AppConfig
import lk.smartdata.core.ConnectionId
import lk.smartdata.core.WifiBand
import lk.smartdata.core.WifiSecurity
import lk.smartdata.manager.data.SecretBox

enum class SuggestionStatus { NOT_USED, ACCEPTED, DISALLOWED, SECRET_UNREADABLE, REJECTED }

/**
 * Steers Wi-Fi with WifiNetworkSuggestion, the supported API for this.
 *
 * Adding a suggestion lets Android join a router; withdrawing one makes Android leave it. The
 * system makes the final decision, and networks the user saved in system settings are outside our
 * control. There is no API at all to turn mobile data on: withdrawing every router lets Android
 * fall back to the SIM if the user has mobile data enabled.
 */
class SwitchController(context: Context) {
    private val wifiManager = context.getSystemService(WifiManager::class.java)
    private var published: List<WifiNetworkSuggestion>? = null
    private var signature: List<Any>? = null

    /**
     * Publishes exactly [routers], best first.
     * [preferredBand] orders Router SSIDs when a router uses a separate name per band.
     */
    @Synchronized
    fun publish(config: AppConfig, routers: List<ConnectionId>, preferredBand: WifiBand): SuggestionStatus {
        val wanted = routers.map { config.connection(it) }
        val newSignature = listOf(wanted.map { it.id to it.router }, preferredBand)
        if (newSignature == signature) return SuggestionStatus.ACCEPTED

        val suggestions = mutableListOf<WifiNetworkSuggestion>()
        // Higher number = preferred by Android; two slots per router, one for each band.
        var priority = wanted.size * 2
        wanted.forEach { connection ->
            val router = connection.router ?: return@forEach
            val secret = SecretBox.decrypt(router.encryptedPassphrase) ?: return SuggestionStatus.SECRET_UNREADABLE
            val names = if (preferredBand == WifiBand.GHZ_2_4) router.ssids.reversed() else router.ssids
            names.forEach { ssid ->
                val builder = WifiNetworkSuggestion.Builder().setSsid(ssid).setPriority(priority--)
                try {
                    when (router.security) {
                        WifiSecurity.WPA2 -> builder.setWpa2Passphrase(secret)
                        WifiSecurity.WPA3 -> builder.setWpa3Passphrase(secret)
                        WifiSecurity.OPEN -> Unit
                    }
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Password for ${connection.id} is not valid: ${e.message}")
                    return SuggestionStatus.SECRET_UNREADABLE
                }
                suggestions += builder.build()
            }
        }

        // Add before removing, so Android already knows the target when the old network drops.
        if (suggestions.isNotEmpty()) {
            when (val code = wifiManager.addNetworkSuggestions(suggestions)) {
                WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS,
                WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE -> Unit
                WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_APP_DISALLOWED -> return SuggestionStatus.DISALLOWED
                else -> {
                    Log.w(TAG, "Suggestions rejected with code $code")
                    return SuggestionStatus.REJECTED
                }
            }
        }
        val existing = if (Build.VERSION.SDK_INT >= 30) wifiManager.networkSuggestions else published.orEmpty()
        val obsolete = existing.filter { it !in suggestions }
        // An empty list would mean "remove everything", so it must never be passed by accident.
        if (obsolete.isNotEmpty()) wifiManager.removeNetworkSuggestions(obsolete)
        published = suggestions
        signature = newSignature
        return SuggestionStatus.ACCEPTED
    }

    /** Withdraws everything and hands Wi-Fi choice back to Android. */
    @Synchronized
    fun withdrawAll() {
        wifiManager.removeNetworkSuggestions(emptyList())
        published = emptyList()
        signature = null
    }

    private companion object {
        const val TAG = "SwitchController"
    }
}
