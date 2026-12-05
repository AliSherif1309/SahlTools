package com.sahl.tools

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build

/**
 * Pure-Kotlin anti-spam policy for the zero-battery Wi-Fi Connect Prompt.
 */
object WifiShieldPromptPolicy {
    const val COOLDOWN_MS = 15L * 60L * 1000L
    const val SNOOZE_MS = 24L * 60L * 60L * 1000L
    const val MAX_HISTORY_ENTRIES = 24

    enum class SkipReason {
        DISABLED,
        SHIELD_ACTIVE,
        NO_NETWORK_ID,
        TRUSTED_WIFI,
        SNOOZED,
        COOLDOWN,
    }

    data class Decision(
        val shouldPrompt: Boolean,
        val networkKey: String? = null,
        val ssid: String? = null,
        val skipReason: SkipReason? = null,
    )

    fun normalizeSsid(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        val unquoted = if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            trimmed.substring(1, trimmed.length - 1).trim()
        } else {
            trimmed
        }
        if (unquoted.isEmpty()) return null
        if (unquoted.equals("<unknown ssid>", ignoreCase = true)) return null
        if (unquoted.equals("0x", ignoreCase = true)) return null
        return unquoted
    }

    fun networkKey(ssid: String?, networkHandle: Long?): String? {
        val cleanSsid = normalizeSsid(ssid)
        if (cleanSsid != null) return "ssid:$cleanSsid"
        if (networkHandle != null && networkHandle != 0L) return "handle:$networkHandle"
        return null
    }

    fun evaluate(
        enabled: Boolean,
        bypassState: BypassState,
        rawSsid: String?,
        networkHandle: Long?,
        trustedSsids: Set<String>,
        lastPromptByNetwork: Map<String, Long>,
        snoozeUntilMs: Long,
        nowMs: Long,
    ): Decision {
        if (!enabled) {
            return Decision(shouldPrompt = false, skipReason = SkipReason.DISABLED)
        }
        if (bypassState == BypassState.RUNNING || bypassState == BypassState.STARTING) {
            return Decision(shouldPrompt = false, skipReason = SkipReason.SHIELD_ACTIVE)
        }

        val cleanSsid = normalizeSsid(rawSsid)
        val key = networkKey(cleanSsid, networkHandle)
            ?: return Decision(shouldPrompt = false, skipReason = SkipReason.NO_NETWORK_ID)

        if (cleanSsid != null && cleanSsid in trustedSsids) {
            return Decision(
                shouldPrompt = false,
                networkKey = key,
                ssid = cleanSsid,
                skipReason = SkipReason.TRUSTED_WIFI,
            )
        }
        if (cleanSsid == null && networkHandle != null && networkHandle.toString() in trustedSsids) {
            return Decision(
                shouldPrompt = false,
                networkKey = key,
                ssid = null,
                skipReason = SkipReason.TRUSTED_WIFI,
            )
        }
        if (cleanSsid == null && snoozeUntilMs > nowMs) {
            return Decision(
                shouldPrompt = false,
                networkKey = key,
                ssid = null,
                skipReason = SkipReason.SNOOZED,
            )
        }

        val lastAt = lastPromptByNetwork[key]
        if (lastAt != null && nowMs >= lastAt && (nowMs - lastAt) < COOLDOWN_MS) {
            return Decision(
                shouldPrompt = false,
                networkKey = key,
                ssid = cleanSsid,
                skipReason = SkipReason.COOLDOWN,
            )
        }

        return Decision(
            shouldPrompt = true,
            networkKey = key,
            ssid = cleanSsid,
            skipReason = null,
        )
    }

    fun recordPrompt(
        history: Map<String, Long>,
        networkKey: String,
        nowMs: Long,
    ): Map<String, Long> {
        val cutoff = nowMs - SNOOZE_MS
        val filtered = history
            .filterValues { it >= cutoff && it <= nowMs + COOLDOWN_MS }
            .toMutableMap()
        filtered[networkKey] = nowMs
        if (filtered.size <= MAX_HISTORY_ENTRIES) return filtered
        return filtered.entries
            .sortedByDescending { it.value }
            .take(MAX_HISTORY_ENTRIES)
            .associate { it.key to it.value }
    }

    fun serializeHistory(history: Map<String, Long>): Set<String> =
        history.entries.map { (k, v) -> "$v|$k" }.toSet()

    fun parseHistory(raw: Set<String>?): Map<String, Long> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Long>()
        for (entry in raw) {
            val sep = entry.indexOf('|')
            if (sep <= 0 || sep >= entry.length - 1) continue
            val ts = entry.substring(0, sep).toLongOrNull() ?: continue
            val key = entry.substring(sep + 1)
            val prev = out[key]
            if (prev == null || ts > prev) {
                out[key] = ts
            }
        }
        return out
    }
}

/**
 * Zero-battery BroadcastReceiver driven by system `ConnectivityManager.registerNetworkCallback`
 * PendingIntent for Wi-Fi connect prompts, boot re-registration, and notification actions.
 */
class WifiShieldPromptReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_WIFI_AVAILABLE = "com.sahl.tools.WIFI_SHIELD_PROMPT_AVAILABLE"
        const val ACTION_TURN_ON = "com.sahl.tools.WIFI_SHIELD_PROMPT_TURN_ON"
        const val ACTION_TRUST_WIFI = "com.sahl.tools.WIFI_SHIELD_PROMPT_TRUST"
        const val EXTRA_SSID = "extra_ssid"
        private const val REQ_WIFI_CALLBACK = 4300

        /**
         * Registers or unregisters the system `PendingIntent` network callback based on persisted preference.
         */
        fun syncCallback(context: Context) {
            val app = context.applicationContext
            val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
            if (WifiFixPrefs.isNotifyOnWifiConnect(app)) {
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                val pi = buildCallbackPendingIntent(app, createIfMissing = true) ?: return
                try {
                    cm.registerNetworkCallback(request, pi)
                } catch (_: Throwable) {
                }
            } else {
                val pi = buildCallbackPendingIntent(app, createIfMissing = false)
                if (pi != null) {
                    try {
                        cm.unregisterNetworkCallback(pi)
                    } catch (_: Throwable) {
                    }
                    try {
                        pi.cancel()
                    } catch (_: Throwable) {
                    }
                }
                SahlNotif.cancelWifiShieldPrompt(app)
            }
        }

        private fun buildCallbackPendingIntent(app: Context, createIfMissing: Boolean): PendingIntent? {
            val intent = Intent(app, WifiShieldPromptReceiver::class.java).setAction(ACTION_WIFI_AVAILABLE)
            val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val modeFlag = if (createIfMissing) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE
            return PendingIntent.getBroadcast(app, REQ_WIFI_CALLBACK, intent, mutableFlag or modeFlag)
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> syncCallback(app)

            ACTION_WIFI_AVAILABLE -> handleWifiAvailable(app, intent)
            ACTION_TURN_ON -> handleTurnOn(app)
            ACTION_TRUST_WIFI -> handleTrustWifi(app, intent)
        }
    }

    private fun handleWifiAvailable(app: Context, intent: Intent) {
        if (!WifiFixPrefs.isNotifyOnWifiConnect(app)) {
            syncCallback(app)
            return
        }

        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        val network = extractNetwork(intent) ?: cm.activeNetwork ?: return
        val caps = cm.getNetworkCapabilities(network) ?: return
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        ) {
            return
        }

        val rawSsid = readCurrentWifiSsid(app, caps)
        val nowMs = System.currentTimeMillis()
        val history = WifiFixPrefs.loadWifiPromptHistory(app)
        val decision = WifiShieldPromptPolicy.evaluate(
            enabled = true,
            bypassState = WifiFixRuntimeState.status.value,
            rawSsid = rawSsid,
            networkHandle = network.networkHandle,
            trustedSsids = WifiFixPrefs.loadTrustedWifiSsids(app),
            lastPromptByNetwork = history,
            snoozeUntilMs = WifiFixPrefs.loadWifiPromptSnoozeUntil(app),
            nowMs = nowMs,
        )
        if (!decision.shouldPrompt || decision.networkKey == null) return

        val updatedHistory = WifiShieldPromptPolicy.recordPrompt(history, decision.networkKey, nowMs)
        WifiFixPrefs.saveWifiPromptHistory(app, updatedHistory)
        SahlNotif.showWifiShieldPrompt(app, decision.ssid)
    }

    private fun handleTurnOn(app: Context) {
        SahlNotif.cancelWifiShieldPrompt(app)
        val prep = try {
            VpnService.prepare(app)
        } catch (_: Throwable) {
            Intent()
        }
        if (prep == null) {
            WifiFixRuntimeState.update(BypassState.STARTING, startedAtMs = null, error = null)
            try {
                app.startForegroundService(
                    Intent(app, SahlWifiFixVpnService::class.java)
                        .setAction(SahlWifiFixVpnService.ACTION_START)
                )
            } catch (_: Throwable) {
                openDiagnosticToStart(app)
            }
        } else {
            openDiagnosticToStart(app)
        }
    }

    private fun openDiagnosticToStart(app: Context) {
        try {
            app.startActivity(
                Intent(app, NetworkDiagnosticActivity::class.java)
                    .putExtra(NetworkDiagnosticActivity.EXTRA_AUTO_START_VPN, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
        } catch (_: Throwable) {
        }
    }

    private fun handleTrustWifi(app: Context, intent: Intent) {
        val ssid = WifiShieldPromptPolicy.normalizeSsid(intent.getStringExtra(EXTRA_SSID))
        if (ssid != null) {
            WifiFixPrefs.addTrustedWifiSsid(app, ssid)
        } else {
            WifiFixPrefs.setWifiPromptSnoozeUntil(app, System.currentTimeMillis() + WifiShieldPromptPolicy.SNOOZE_MS)
        }
        SahlNotif.cancelWifiShieldPrompt(app)
    }

    private fun extractNetwork(intent: Intent): Network? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(ConnectivityManager.EXTRA_NETWORK, Network::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(ConnectivityManager.EXTRA_NETWORK)
        }
    } catch (_: Throwable) {
        null
    }

    private fun readCurrentWifiSsid(app: Context, caps: NetworkCapabilities): String? {
        val hasFine = app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine) return null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val info = caps.transportInfo as? WifiInfo
            val fromCaps = WifiShieldPromptPolicy.normalizeSsid(info?.ssid)
            if (fromCaps != null) return fromCaps
        }

        return try {
            val wm = app.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            WifiShieldPromptPolicy.normalizeSsid(wm?.connectionInfo?.ssid)
        } catch (_: Throwable) {
            null
        }
    }
}
