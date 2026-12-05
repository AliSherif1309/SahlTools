package com.sahl.tools

import android.content.Context
import android.content.Intent
import android.net.VpnService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object NetworkDiagnosticFlags {
    const val ENABLE_LOCAL_DPI_BYPASS = true
}

enum class BypassState {
    IDLE,
    STARTING,
    RUNNING,
    STOPPING,
    ERROR,
}

enum class DpiPreset(val id: String, val args: List<String>) {
    STANDARD("standard", listOf("-s1", "-o1", "-Ar", "-o1", "-At", "-f-1", "-r1+s", "-As")),
    AGGRESSIVE("aggressive", listOf("-s1", "-q1", "-Y", "-Ar", "-o1", "-At", "-f-1", "-r1+s", "-As", "-a1")),
    TLS_ONLY("tls_only", listOf("-r1+s")),
    ;

    companion object {
        fun fromId(id: String?): DpiPreset = entries.firstOrNull { it.id == id } ?: STANDARD
    }
}

enum class SplitTunnelMode(val id: String) {
    ALL_APPS("all"),
    SELECTED_APPS("selected"),
    ;

    companion object {
        fun fromId(id: String?): SplitTunnelMode = entries.firstOrNull { it.id == id } ?: ALL_APPS
    }
}

enum class DnsPreset(val id: String, val v4: List<String>, val v6: List<String>) {
    AUTO_FASTEST("auto", emptyList(), emptyList()),
    ADGUARD_ADBLOCK("adguard", listOf("94.140.14.14", "94.140.15.15"), listOf("2a10:50c0::ad1:ff", "2a10:50c0::ad2:ff")),
    CLOUDFLARE("cloudflare", listOf("1.1.1.1", "1.0.0.1"), listOf("2606:4700:4700::1111", "2606:4700:4700::1001")),
    GOOGLE("google", listOf("8.8.8.8", "8.8.4.4"), listOf("2001:4860:4860::8888", "2001:4860:4860::8844")),
    QUAD9("quad9", listOf("9.9.9.9", "149.112.112.112"), listOf("2620:fe::fe", "2620:fe::9")),
    ;

    companion object {
        fun fromId(id: String?): DnsPreset = entries.firstOrNull { it.id == id } ?: AUTO_FASTEST

        /**
         * Resolves the concrete preset to apply. [AUTO_FASTEST] maps to [fastest] (fallback [CLOUDFLARE]);
         * other presets resolve to themselves.
         */
        fun resolve(selected: DnsPreset, fastest: DnsPreset?): DnsPreset = when {
            selected != AUTO_FASTEST -> selected
            fastest != null && fastest != AUTO_FASTEST && fastest != ADGUARD_ADBLOCK -> fastest
            else -> CLOUDFLARE
        }
    }
}

enum class NetShieldPreset(
    val blockQuic: Boolean,
    val safeMtu: Boolean,
    val cleanDns: Boolean,
    val dnsPreset: DnsPreset,
    val dpiBypass: Boolean,
) {
    HOTEL_TRAVEL(blockQuic = true, safeMtu = true, cleanDns = true, dnsPreset = DnsPreset.AUTO_FASTEST, dpiBypass = false),
    ADBLOCK_DAILY(blockQuic = false, safeMtu = false, cleanDns = true, dnsPreset = DnsPreset.ADGUARD_ADBLOCK, dpiBypass = false),
    UNBLOCK_DPI(blockQuic = true, safeMtu = true, cleanDns = true, dnsPreset = DnsPreset.AUTO_FASTEST, dpiBypass = true),
    ;

    fun applyTo(cfg: WifiFixConfig): WifiFixConfig = cfg.copy(
        blockQuic = blockQuic,
        safeMtu = safeMtu,
        cleanDns = cleanDns,
        dnsPreset = dnsPreset,
        dpiBypass = dpiBypass,
    )

    fun matches(cfg: WifiFixConfig): Boolean =
        cfg.blockQuic == blockQuic &&
            cfg.safeMtu == safeMtu &&
            cfg.cleanDns == cleanDns &&
            cfg.dnsPreset == dnsPreset &&
            cfg.dpiBypass == dpiBypass
}

/** Cached outcome of the fastest-DNS probe. */
data class DnsBenchmarkResult(val preset: DnsPreset, val latencyMs: Long)

/**
 * Configuration for the Adaptive Hotel/Public Wi-Fi Fixer (`SahlWifiFixVpnService`).
 */
data class WifiFixConfig(
    val blockQuic: Boolean = true,
    val cleanDns: Boolean = true,
    val dnsPreset: DnsPreset = DnsPreset.AUTO_FASTEST,
    val safeMtu: Boolean = true,
    val dpiBypass: Boolean = false,
    val dpiPreset: DpiPreset = DpiPreset.STANDARD,
    val splitTunnelMode: SplitTunnelMode = SplitTunnelMode.ALL_APPS,
    val selectedPackages: Set<String> = emptySet(),
    val excludePushApps: Boolean = true,
)

object WifiFixPrefs {
    private const val K_BLOCK_QUIC = "wf_block_quic"
    private const val K_CLEAN_DNS = "wf_clean_dns"
    private const val K_DNS_PRESET = "wf_dns_preset"
    private const val K_AUTO_DNS_PRESET = "wf_auto_dns_preset"
    private const val K_AUTO_DNS_MS = "wf_auto_dns_ms"
    private const val K_AUTO_DNS_AT = "wf_auto_dns_at"
    const val AUTO_DNS_TTL_MS = 10 * 60 * 1000L
    private const val K_SAFE_MTU = "wf_safe_mtu"
    private const val K_DPI_BYPASS = "wf_dpi_bypass"
    private const val K_DPI_PRESET = "wf_dpi_preset"
    private const val K_SPLIT_MODE = "wf_split_mode"
    private const val K_SELECTED_PKGS = "wf_selected_pkgs"
    private const val K_EXCLUDE_PUSH_APPS = "wf_exclude_push_apps"
    private const val K_NOTIFY_WIFI_CONNECT = "wf_notify_wifi_connect"
    const val K_TRUSTED_WIFI_SSIDS = "trusted_wifi_ssids"
    private const val K_WIFI_PROMPT_HISTORY = "wf_prompt_history"
    private const val K_WIFI_PROMPT_SNOOZE_UNTIL = "wf_prompt_snooze_until"

    fun load(c: Context): WifiFixConfig {
        val p = Tools.prefs(c)
        return WifiFixConfig(
            blockQuic = p.getBoolean(K_BLOCK_QUIC, true),
            cleanDns = p.getBoolean(K_CLEAN_DNS, true),
            dnsPreset = DnsPreset.fromId(p.getString(K_DNS_PRESET, DnsPreset.AUTO_FASTEST.id)),
            safeMtu = p.getBoolean(K_SAFE_MTU, true),
            dpiBypass = p.getBoolean(K_DPI_BYPASS, false),
            dpiPreset = DpiPreset.fromId(p.getString(K_DPI_PRESET, DpiPreset.STANDARD.id)),
            splitTunnelMode = SplitTunnelMode.fromId(p.getString(K_SPLIT_MODE, SplitTunnelMode.ALL_APPS.id)),
            selectedPackages = p.getStringSet(K_SELECTED_PKGS, emptySet())?.toSet() ?: emptySet(),
            excludePushApps = p.getBoolean(K_EXCLUDE_PUSH_APPS, true),
        )
    }

    /** Last Auto-fastest probe result, or null if none. Pass [maxAgeMs] to ignore stale entries. */
    fun loadAutoDns(c: Context, maxAgeMs: Long = Long.MAX_VALUE, now: Long = System.currentTimeMillis()): DnsBenchmarkResult? {
        val p = Tools.prefs(c)
        val id = p.getString(K_AUTO_DNS_PRESET, null) ?: return null
        if (now - p.getLong(K_AUTO_DNS_AT, 0L) > maxAgeMs) return null
        val preset = DnsPreset.fromId(id)
        if (preset == DnsPreset.AUTO_FASTEST) return null
        return DnsBenchmarkResult(preset, p.getLong(K_AUTO_DNS_MS, -1L))
    }

    fun saveAutoDns(c: Context, r: DnsBenchmarkResult) {
        Tools.prefs(c).edit()
            .putString(K_AUTO_DNS_PRESET, r.preset.id)
            .putLong(K_AUTO_DNS_MS, r.latencyMs)
            .putLong(K_AUTO_DNS_AT, System.currentTimeMillis())
            .apply()
    }

    fun save(c: Context, cfg: WifiFixConfig) {
        Tools.prefs(c).edit()
            .putBoolean(K_BLOCK_QUIC, cfg.blockQuic)
            .putBoolean(K_CLEAN_DNS, cfg.cleanDns)
            .putString(K_DNS_PRESET, cfg.dnsPreset.id)
            .putBoolean(K_SAFE_MTU, cfg.safeMtu)
            .putBoolean(K_DPI_BYPASS, cfg.dpiBypass)
            .putString(K_DPI_PRESET, cfg.dpiPreset.id)
            .putString(K_SPLIT_MODE, cfg.splitTunnelMode.id)
            .putStringSet(K_SELECTED_PKGS, cfg.selectedPackages)
            .putBoolean(K_EXCLUDE_PUSH_APPS, cfg.excludePushApps)
            .apply()
    }

    fun isNotifyOnWifiConnect(c: Context): Boolean =
        Tools.prefs(c).getBoolean(K_NOTIFY_WIFI_CONNECT, false)

    fun setNotifyOnWifiConnect(c: Context, enabled: Boolean) {
        Tools.prefs(c).edit().putBoolean(K_NOTIFY_WIFI_CONNECT, enabled).apply()
    }

    fun loadTrustedWifiSsids(c: Context): Set<String> =
        Tools.prefs(c).getStringSet(K_TRUSTED_WIFI_SSIDS, emptySet())?.toSet() ?: emptySet()

    fun addTrustedWifiSsid(c: Context, ssid: String) {
        val clean = WifiShieldPromptPolicy.normalizeSsid(ssid) ?: return
        val updated = HashSet(loadTrustedWifiSsids(c))
        updated.add(clean)
        Tools.prefs(c).edit().putStringSet(K_TRUSTED_WIFI_SSIDS, updated).apply()
    }

    fun removeTrustedWifiSsid(c: Context, ssid: String) {
        val updated = HashSet(loadTrustedWifiSsids(c))
        updated.remove(ssid)
        Tools.prefs(c).edit().putStringSet(K_TRUSTED_WIFI_SSIDS, updated).apply()
    }

    fun clearTrustedWifiSsids(c: Context) {
        Tools.prefs(c).edit()
            .remove(K_TRUSTED_WIFI_SSIDS)
            .remove(K_WIFI_PROMPT_SNOOZE_UNTIL)
            .apply()
    }

    fun loadWifiPromptHistory(c: Context): Map<String, Long> =
        WifiShieldPromptPolicy.parseHistory(Tools.prefs(c).getStringSet(K_WIFI_PROMPT_HISTORY, emptySet()))

    fun saveWifiPromptHistory(c: Context, history: Map<String, Long>) {
        Tools.prefs(c).edit()
            .putStringSet(K_WIFI_PROMPT_HISTORY, HashSet(WifiShieldPromptPolicy.serializeHistory(history)))
            .apply()
    }

    fun loadWifiPromptSnoozeUntil(c: Context): Long =
        Tools.prefs(c).getLong(K_WIFI_PROMPT_SNOOZE_UNTIL, 0L)

    fun setWifiPromptSnoozeUntil(c: Context, untilMs: Long) {
        Tools.prefs(c).edit().putLong(K_WIFI_PROMPT_SNOOZE_UNTIL, untilMs).apply()
    }
}

data class NetShieldTelemetrySnapshot(
    val transportLabel: String = "Network",
    val hasIpv6: Boolean = false,
    val activeDns: DnsPreset? = null,
)

object WifiFixRuntimeState {
    private val _status = MutableStateFlow(BypassState.IDLE)
    val status: StateFlow<BypassState> = _status.asStateFlow()

    private val _startedAtMs = MutableStateFlow<Long?>(null)
    val startedAtMs: StateFlow<Long?> = _startedAtMs.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _telemetry = MutableStateFlow(NetShieldTelemetrySnapshot())
    val telemetry: StateFlow<NetShieldTelemetrySnapshot> = _telemetry.asStateFlow()

    fun update(state: BypassState, startedAtMs: Long? = _startedAtMs.value, error: String? = null) {
        _status.value = state
        _startedAtMs.value = if (state == BypassState.IDLE || state == BypassState.ERROR) null else startedAtMs
        _lastError.value = error
    }

    fun updateTelemetry(transportLabel: String, hasIpv6: Boolean, activeDns: DnsPreset?) {
        _telemetry.value = NetShieldTelemetrySnapshot(
            transportLabel = transportLabel,
            hasIpv6 = hasIpv6,
            activeDns = activeDns,
        )
    }
}

interface LocalBypassController {
    val status: StateFlow<BypassState>

    suspend fun start(): Result<Unit>

    suspend fun reload(): Result<Unit>

    suspend fun stop(): Result<Unit>

    fun getQuicBlockedCount(): Long
}

/**
 * Controls [SahlWifiFixVpnService], running `hev-socks5-tunnel` + `ciadpi` (ByeDPI) locally.
 */
class LocalBypassControllerImpl(private val context: Context) : LocalBypassController {
    override val status: StateFlow<BypassState> = WifiFixRuntimeState.status

    override suspend fun start(): Result<Unit> {
        val app = context.applicationContext
        if (VpnService.prepare(app) != null) {
            return Result.failure(SecurityException("VPN permission not yet granted"))
        }
        return try {
            WifiFixRuntimeState.update(BypassState.STARTING, startedAtMs = null, error = null)
            val intent = Intent(app, SahlWifiFixVpnService::class.java)
                .setAction(SahlWifiFixVpnService.ACTION_START)
            app.startForegroundService(intent)
            Result.success(Unit)
        } catch (t: Throwable) {
            WifiFixRuntimeState.update(BypassState.ERROR, startedAtMs = null, error = t.message)
            Result.failure(t)
        }
    }

    override suspend fun reload(): Result<Unit> {
        val app = context.applicationContext
        if (VpnService.prepare(app) != null) {
            return Result.failure(SecurityException("VPN permission not yet granted"))
        }
        return try {
            val intent = Intent(app, SahlWifiFixVpnService::class.java)
                .setAction(SahlWifiFixVpnService.ACTION_RELOAD)
            app.startForegroundService(intent)
            Result.success(Unit)
        } catch (t: Throwable) {
            WifiFixRuntimeState.update(BypassState.ERROR, startedAtMs = null, error = t.message)
            Result.failure(t)
        }
    }

    override suspend fun stop(): Result<Unit> {
        val app = context.applicationContext
        return try {
            WifiFixRuntimeState.update(BypassState.STOPPING, error = null)
            val intent = Intent(app, SahlWifiFixVpnService::class.java)
                .setAction(SahlWifiFixVpnService.ACTION_STOP)
            app.startService(intent)
            Result.success(Unit)
        } catch (t: Throwable) {
            WifiFixRuntimeState.update(BypassState.IDLE, startedAtMs = null, error = null)
            Result.failure(t)
        }
    }

    override fun getQuicBlockedCount(): Long = try {
        SahlWifiFixNative.nativeGetQuicBlockedCount().coerceAtLeast(0L)
    } catch (_: Throwable) {
        0L
    }
}

class StubLocalBypassController : LocalBypassController {
    private val _status = MutableStateFlow(BypassState.IDLE)
    override val status: StateFlow<BypassState> = _status.asStateFlow()

    override suspend fun start(): Result<Unit> =
        Result.failure(UnsupportedOperationException("Stub controller"))

    override suspend fun reload(): Result<Unit> =
        Result.failure(UnsupportedOperationException("Stub controller"))

    override suspend fun stop(): Result<Unit> {
        _status.value = BypassState.IDLE
        return Result.success(Unit)
    }

    override fun getQuicBlockedCount(): Long = 0L
}
