package com.sahl.tools

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Feature flags for staged capabilities.
 *
 * Phase 2 (Local DPI Bypass via VpnService) is intentionally disabled until
 * the native tun2socks / ByeDPI binaries and VpnService integration are added.
 */
object NetworkDiagnosticFlags {
    const val ENABLE_LOCAL_DPI_BYPASS = false
}

/**
 * Lifecycle state of the local VPN-based DPI bypass engine (Phase 2).
 */
enum class BypassState {
    IDLE,
    STARTING,
    RUNNING,
    STOPPING,
    ERROR,
}

/**
 * Abstraction for controlling a local on-device DPI bypass tunnel without external VPN servers.
 *
 * ## Phase 2 Integration Plan (`VpnService` + `tun2socks` / ByeDPI)
 * 1. **Consent & Service Binding**:
 *    - Before calling [start], the UI will invoke `android.net.VpnService.prepare(context)` and, if
 *      non-null, launch the system VPN consent dialog via `ActivityResultLauncher`.
 *    - `LocalBypassController` will bind to or start a foreground `LocalBypassVpnService : VpnService`.
 *
 * 2. **TUN Interface Creation**:
 *    - Inside `LocalBypassVpnService.onStartCommand`, configure `VpnService.Builder()`:
 *      - `addAddress("10.8.0.1", 24)` (and/or IPv6 ULA)
 *      - `addRoute("0.0.0.0", 0)`
 *      - `addDisallowedApplication(context.packageName)` (prevent routing loops)
 *      - `addDnsServer("1.1.1.1")` (or local DoH/DNS forwarder to bypass DNS poisoning)
 *      - `setMtu(1500)`
 *    - Call `builder.establish()` to obtain the `ParcelFileDescriptor` (`tunFd`).
 *
 * 3. **Local DPI Desync Proxy (ByeDPI / `libbyedpi.so`)**:
 *    - Spawn the lightweight local SOCKS5 proxy (e.g., ByeDPI listening on `127.0.0.1:1080`)
 *      configured with hotel-friendly desync strategies (TLS ClientHello split/fragmentation,
 *      fake packet TTL/badsum, or OOB) so SNI-based DPI middleboxes cannot reassemble the SNI.
 *
 * 4. **Packet Forwarding (`tun2socks`)**:
 *    - Pass `tunFd.fd` and `127.0.0.1:1080` to `tun2socks` (e.g., `hev-socks5-tunnel` JNI)
 *      on a dedicated background thread/coroutine.
 *    - Update [status] to [BypassState.RUNNING] once both the proxy and TUN loop are active.
 *
 * 5. **Teardown ([stop])**:
 *    - Transition [status] to [BypassState.STOPPING], signal `tun2socks` to exit, stop ByeDPI,
 *      close `tunFd`, call `stopForeground(STOP_FOREGROUND_REMOVE)` + `stopSelf()`, and reset
 *      [status] to [BypassState.IDLE].
 */
interface LocalBypassController {
    val status: StateFlow<BypassState>

    suspend fun start(): Result<Unit>

    suspend fun stop(): Result<Unit>
}

/**
 * Phase 1 no-op stub implementation of [LocalBypassController].
 * Safe to instantiate without NDK binaries or VPN permissions.
 */
class StubLocalBypassController : LocalBypassController {
    private val _status = MutableStateFlow(BypassState.IDLE)
    override val status: StateFlow<BypassState> = _status.asStateFlow()

    override suspend fun start(): Result<Unit> {
        return Result.failure(
            UnsupportedOperationException("Local DPI bypass is scheduled for Phase 2.")
        )
    }

    override suspend fun stop(): Result<Unit> {
        _status.value = BypassState.IDLE
        return Result.success(Unit)
    }
}
