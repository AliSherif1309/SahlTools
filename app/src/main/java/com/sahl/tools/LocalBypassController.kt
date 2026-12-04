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

/**
 * Configuration for the Adaptive Hotel/Public Wi-Fi Fixer (`SahlWifiFixVpnService`).
 */
data class WifiFixConfig(
    val blockQuic: Boolean = true,
    val cleanDns: Boolean = true,
    val safeMtu: Boolean = true,
    val dpiBypass: Boolean = false,
    val dpiPreset: DpiPreset = DpiPreset.STANDARD,
    val splitTunnelMode: SplitTunnelMode = SplitTunnelMode.ALL_APPS,
    val selectedPackages: Set<String> = emptySet(),
)

object WifiFixPrefs {
    private const val K_BLOCK_QUIC = "wf_block_quic"
    private const val K_CLEAN_DNS = "wf_clean_dns"
    private const val K_SAFE_MTU = "wf_safe_mtu"
    private const val K_DPI_BYPASS = "wf_dpi_bypass"
    private const val K_DPI_PRESET = "wf_dpi_preset"
    private const val K_SPLIT_MODE = "wf_split_mode"
    private const val K_SELECTED_PKGS = "wf_selected_pkgs"

    fun load(c: Context): WifiFixConfig {
        val p = Tools.prefs(c)
        return WifiFixConfig(
            blockQuic = p.getBoolean(K_BLOCK_QUIC, true),
            cleanDns = p.getBoolean(K_CLEAN_DNS, true),
            safeMtu = p.getBoolean(K_SAFE_MTU, true),
            dpiBypass = p.getBoolean(K_DPI_BYPASS, false),
            dpiPreset = DpiPreset.fromId(p.getString(K_DPI_PRESET, DpiPreset.STANDARD.id)),
            splitTunnelMode = SplitTunnelMode.fromId(p.getString(K_SPLIT_MODE, SplitTunnelMode.ALL_APPS.id)),
            selectedPackages = p.getStringSet(K_SELECTED_PKGS, emptySet())?.toSet() ?: emptySet(),
        )
    }

    fun save(c: Context, cfg: WifiFixConfig) {
        Tools.prefs(c).edit()
            .putBoolean(K_BLOCK_QUIC, cfg.blockQuic)
            .putBoolean(K_CLEAN_DNS, cfg.cleanDns)
            .putBoolean(K_SAFE_MTU, cfg.safeMtu)
            .putBoolean(K_DPI_BYPASS, cfg.dpiBypass)
            .putString(K_DPI_PRESET, cfg.dpiPreset.id)
            .putString(K_SPLIT_MODE, cfg.splitTunnelMode.id)
            .putStringSet(K_SELECTED_PKGS, cfg.selectedPackages)
            .apply()
    }
}

object WifiFixRuntimeState {
    private val _status = MutableStateFlow(BypassState.IDLE)
    val status: StateFlow<BypassState> = _status.asStateFlow()

    private val _startedAtMs = MutableStateFlow<Long?>(null)
    val startedAtMs: StateFlow<Long?> = _startedAtMs.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    fun update(state: BypassState, startedAtMs: Long? = _startedAtMs.value, error: String? = null) {
        _status.value = state
        _startedAtMs.value = if (state == BypassState.IDLE || state == BypassState.ERROR) null else startedAtMs
        _lastError.value = error
    }
}

interface LocalBypassController {
    val status: StateFlow<BypassState>

    suspend fun start(): Result<Unit>

    suspend fun stop(): Result<Unit>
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
}

class StubLocalBypassController : LocalBypassController {
    private val _status = MutableStateFlow(BypassState.IDLE)
    override val status: StateFlow<BypassState> = _status.asStateFlow()

    override suspend fun start(): Result<Unit> =
        Result.failure(UnsupportedOperationException("Stub controller"))

    override suspend fun stop(): Result<Unit> {
        _status.value = BypassState.IDLE
        return Result.success(Unit)
    }
}
