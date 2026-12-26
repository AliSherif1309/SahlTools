package com.sahl.tools

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object SahlWifiFixNative {
    init {
        System.loadLibrary("sahl_net")
    }

    external fun nativeStartProxy(args: Array<String>): Int
    external fun nativeStopProxy()
    external fun nativeStartTunnel(configYaml: String, tunFd: Int, blockQuic: Boolean): Int
    external fun nativeStopTunnel()
    external fun nativeGetQuicBlockedCount(): Long
}

/**
 * Pure-Kotlin tunnel/routing configuration for Net Shield (`SahlWifiFixVpnService`).
 */
object NetShieldTunnelConfig {
    const val TUN_IPV4 = "198.18.0.1"
    const val TUN_IPV4_PREFIX = 32
    const val TUN_IPV6 = "fd00:1:fd00::1"
    const val TUN_IPV6_PREFIX = 128
    const val SOCKS_HOST = "127.0.0.1"
    const val SOCKS_PORT = 10808

    val DNS_SERVERS_V4 = listOf("1.1.1.1", "8.8.8.8")
    val DNS_SERVERS_V6 = listOf("2606:4700:4700::1111", "2001:4860:4860::8888")

    val PUSH_SAFE_PACKAGES = listOf(
        "com.google.android.gms",
        "com.whatsapp",
        "org.thoughtcrime.securesms",
        "com.microsoft.teams",
        "com.microsoft.office.outlook",
        "com.google.android.gm",
        "eu.faircode.email",
    )

    fun shortDnsName(preset: DnsPreset): String = when (preset) {
        DnsPreset.ADGUARD_ADBLOCK -> "AdGuard"
        DnsPreset.CLOUDFLARE -> "Cloudflare"
        DnsPreset.GOOGLE -> "Google"
        DnsPreset.QUAD9 -> "Quad9"
        DnsPreset.AUTO_FASTEST -> "Auto"
    }

    fun buildStatusSummary(
        transportLabel: String,
        cfg: WifiFixConfig,
        resolvedDns: DnsPreset?,
    ): String {
        val parts = ArrayList<String>(4)
        parts.add(transportLabel.ifBlank { "Network" })
        if (cfg.cleanDns) {
            parts.add(shortDnsName(resolvedDns ?: DnsPreset.resolve(cfg.dnsPreset, null)))
        } else {
            parts.add("System DNS")
        }
        if (cfg.blockQuic) parts.add("Block QUIC")
        if (cfg.dpiBypass) parts.add("DPI Bypass")
        return parts.joinToString(" · ")
    }

    /**
     * Parses a raw DNS UDP response and returns true if it indicates ad-blocking
     * (NXDOMAIN, empty answer with NOERROR, or an A/AAAA answer of 0.0.0.0 / ::).
     */
    fun isAdBlockDnsResponse(packet: ByteArray, length: Int = packet.size): Boolean {
        if (length < 12) return false
        val flags = ((packet[2].toInt() and 0xFF) shl 8) or (packet[3].toInt() and 0xFF)
        val rcode = flags and 0x0F
        if (rcode == 3) return true // NXDOMAIN
        if (rcode != 0) return false
        val qdCount = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
        val anCount = ((packet[6].toInt() and 0xFF) shl 8) or (packet[7].toInt() and 0xFF)
        if (anCount == 0) return true

        var offset = 12
        fun skipName(): Boolean {
            var jumps = 0
            while (offset < length) {
                val b = packet[offset].toInt() and 0xFF
                if (b == 0) {
                    offset++
                    return true
                }
                if ((b and 0xC0) == 0xC0) {
                    if (offset + 1 >= length) return false
                    offset += 2
                    return true
                }
                offset += 1 + b
                if (++jumps > 64) return false
            }
            return false
        }

        for (i in 0 until qdCount) {
            if (!skipName() || offset + 4 > length) return false
            offset += 4
        }
        for (i in 0 until anCount) {
            if (!skipName() || offset + 10 > length) return false
            val type = ((packet[offset].toInt() and 0xFF) shl 8) or (packet[offset + 1].toInt() and 0xFF)
            val rdLength = ((packet[offset + 8].toInt() and 0xFF) shl 8) or (packet[offset + 9].toInt() and 0xFF)
            offset += 10
            if (offset + rdLength > length) return false
            if (type == 1 && rdLength == 4) {
                if (packet[offset].toInt() == 0 && packet[offset + 1].toInt() == 0 &&
                    packet[offset + 2].toInt() == 0 && packet[offset + 3].toInt() == 0
                ) {
                    return true
                }
            } else if (type == 28 && rdLength == 16) {
                var allZero = true
                for (k in 0 until 16) {
                    if (packet[offset + k].toInt() != 0) {
                        allZero = false
                        break
                    }
                }
                if (allZero) return true
            }
            offset += rdLength
        }
        return false
    }

    fun isGlobalRoutableIpv6(addr: Inet6Address): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) {
            return false
        }
        val b0 = addr.address[0].toInt() and 0xFF
        // Exclude ULA fc00::/7
        return (b0 and 0xFE) != 0xFC
    }

    fun hasGlobalIpv6(addresses: Iterable<InetAddress>, hasDefaultIpv6Route: Boolean): Boolean {
        if (!hasDefaultIpv6Route) return false
        return addresses.any { it is Inet6Address && isGlobalRoutableIpv6(it) }
    }

    fun hasGlobalIpv6(linkProperties: LinkProperties?): Boolean {
        if (linkProperties == null) return false
        val hasDefaultV6Route = linkProperties.routes.any { route ->
            route.isDefaultRoute &&
                route.destination.address is Inet6Address &&
                route.destination.prefixLength == 0
        }
        if (!hasDefaultV6Route) return false
        return hasGlobalIpv6(linkProperties.linkAddresses.mapNotNull { it.address }, hasDefaultIpv6Route = true)
    }

    fun defaultRoutes(enableIpv6: Boolean = true): List<Pair<String, Int>> = if (enableIpv6) {
        listOf(
            "0.0.0.0" to 0,
            "::" to 0,
        )
    } else {
        listOf("0.0.0.0" to 0)
    }

    fun excludedLanPrefixes(enableIpv6: Boolean = true): List<Pair<String, Int>> = buildList {
        add("192.168.0.0" to 16)
        add("172.16.0.0" to 12)
        add("169.254.0.0" to 16)
        if (enableIpv6) {
            add("fe80::" to 10)
        }
    }

    fun dnsServers(cleanDns: Boolean, enableIpv6: Boolean = true, preset: DnsPreset? = null): List<String> = when {
        !cleanDns -> emptyList()
        preset != null -> {
            val p = DnsPreset.resolve(preset, null)
            if (enableIpv6) p.v4 + p.v6 else p.v4
        }
        enableIpv6 -> DNS_SERVERS_V4 + DNS_SERVERS_V6
        else -> DNS_SERVERS_V4
    }

    fun buildTunnelYaml(
        mtu: Int,
        socksHost: String = SOCKS_HOST,
        socksPort: Int = SOCKS_PORT,
        enableIpv6: Boolean = true,
    ): String = buildString {
        appendLine("tunnel:")
        appendLine("  mtu: $mtu")
        appendLine("  ipv4: $TUN_IPV4")
        if (enableIpv6) {
            appendLine("  ipv6: $TUN_IPV6")
        }
        appendLine("socks5:")
        appendLine("  port: $socksPort")
        appendLine("  address: $socksHost")
        appendLine("  udp: 'udp'")
        appendLine("misc:")
        append("  log-level: warn")
    }
}

/**
 * Local adaptive Net Shield VpnService (Wi-Fi & 4G/5G).
 * Runs `ciadpi` (ByeDPI) on 127.0.0.1:10808 + `hev-socks5-tunnel` over the TUN fd.
 */
class SahlWifiFixVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.sahl.tools.WIFI_FIX_START"
        const val ACTION_RELOAD = "com.sahl.tools.WIFI_FIX_RELOAD"
        const val ACTION_STOP = "com.sahl.tools.WIFI_FIX_STOP"
        private const val NOTIF_ID = 42
        private const val HANDOVER_DEBOUNCE_MS = 500L
        private const val TRANSPORT_WIFI_BIT = 1
        private const val TRANSPORT_CELL_BIT = 2
        private const val TRANSPORT_ETH_BIT = 4
    }

    private data class UnderlyingNetworkState(
        val networkHandle: Long,
        val transportType: Int,
        val hasGlobalIpv6: Boolean,
    )

    private val stopping = AtomicBoolean(false)
    private val tunnelGeneration = AtomicLong(0L)
    private val controlExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var pendingHandoverTask: ScheduledFuture<*>? = null
    @Volatile private var tunInterface: ParcelFileDescriptor? = null
    @Volatile private var proxyThread: Thread? = null
    @Volatile private var tunnelThread: Thread? = null
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var currentUnderlyingNetwork: Network? = null
    @Volatile private var currentNetworkState: UnderlyingNetworkState? = null
    @Volatile private var activeTunHasIpv6: Boolean = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            try {
                controlExecutor.execute { stopAll(userInitiated = true) }
            } catch (_: Throwable) {
                stopAll(userInitiated = true)
            }
            return START_NOT_STICKY
        }

        if (!startForegroundNotification()) {
            WifiFixRuntimeState.update(BypassState.ERROR, startedAtMs = null, error = "Foreground service start blocked")
            refreshTile()
            stopSelf()
            return START_NOT_STICKY
        }
        val action = intent?.action
        try {
            controlExecutor.execute {
                if (action == ACTION_RELOAD && tunInterface != null && !stopping.get()) {
                    reloadTunnelForHandover()
                } else {
                    startTunnel()
                }
            }
        } catch (_: Throwable) {
            stopSelf()
        }
        return START_STICKY
    }

    private fun buildNotification(text: String): Notification {
        val stopPending = PendingIntent.getService(
            this,
            NOTIF_ID,
            Intent(this, SahlWifiFixVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val openPending = PendingIntent.getActivity(
            this,
            NOTIF_ID + 1,
            Intent(this, NetworkDiagnosticActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, "tools")
            .setSmallIcon(R.drawable.ic_sahl_notif_wifi)
            .setColor(SahlNotif.EMERALD)
            .setContentTitle(getString(R.string.wf_notif_title))
            .setContentText(text)
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stopPending).build())
            .build()
    }

    private fun startForegroundNotification(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("tools", getString(R.string.channel), NotificationManager.IMPORTANCE_LOW)
        )
        val cfg = WifiFixPrefs.load(this)
        val initialText = NetShieldTunnelConfig.buildStatusSummary(
            transportLabel = transportLabel(currentNetworkState?.transportType ?: 0),
            cfg = cfg,
            resolvedDns = if (cfg.cleanDns) effectiveDnsPreset(cfg) else null,
        )
        val notif = buildNotification(initialText)

        return try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun updateNotificationAndTelemetry(cfg: WifiFixConfig, transportMask: Int, hasIpv6: Boolean) {
        val resolvedDns = if (cfg.cleanDns) effectiveDnsPreset(cfg) else null
        val tLabel = transportLabel(transportMask)
        WifiFixRuntimeState.updateTelemetry(tLabel, hasIpv6, resolvedDns)
        val summary = NetShieldTunnelConfig.buildStatusSummary(tLabel, cfg, resolvedDns)
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(summary))
        } catch (_: Throwable) {
        }
    }

    private fun transportLabel(mask: Int): String = when {
        (mask and TRANSPORT_WIFI_BIT) != 0 -> "Wi-Fi"
        (mask and TRANSPORT_CELL_BIT) != 0 -> "4G/5G"
        (mask and TRANSPORT_ETH_BIT) != 0 -> "Ethernet"
        else -> "Network"
    }

    /** Concrete DNS preset for [cfg]; Auto uses the cached probe result (refreshed in [resolveAutoDns]). */
    private fun effectiveDnsPreset(cfg: WifiFixConfig): DnsPreset {
        val cached = if (cfg.dnsPreset == DnsPreset.AUTO_FASTEST) WifiFixPrefs.loadAutoDns(this)?.preset else null
        return DnsPreset.resolve(cfg.dnsPreset, cached)
    }

    /** Runs the fastest-DNS probe off the main thread when Auto is selected and the cache is stale. */
    private fun resolveAutoDns(cfg: WifiFixConfig) {
        if (!cfg.cleanDns || cfg.dnsPreset != DnsPreset.AUTO_FASTEST) return
        if (WifiFixPrefs.loadAutoDns(this, WifiFixPrefs.AUTO_DNS_TTL_MS) != null) return
        val t = Thread {
            try {
                val r = kotlinx.coroutines.runBlocking { NetworkDiagnosticEngine().benchmarkFastestDns() }
                WifiFixPrefs.saveAutoDns(this, r)
            } catch (_: Throwable) {
            }
        }
        t.start()
        try {
            t.join(NetworkDiagnosticEngine.DNS_BENCHMARK_TIMEOUT_MS + 500L)
        } catch (_: InterruptedException) {
        }
    }

    private fun buildVpnBuilder(cfg: WifiFixConfig, mtu: Int, enableIpv6: Boolean): Builder {
        val builder = Builder()
            .setSession(getString(R.string.wf_shield_title))
            .setMtu(mtu)
            .addAddress(NetShieldTunnelConfig.TUN_IPV4, NetShieldTunnelConfig.TUN_IPV4_PREFIX)

        if (enableIpv6) {
            builder.addAddress(NetShieldTunnelConfig.TUN_IPV6, NetShieldTunnelConfig.TUN_IPV6_PREFIX)
        }

        for ((addr, prefix) in NetShieldTunnelConfig.defaultRoutes(enableIpv6)) {
            builder.addRoute(addr, prefix)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            for ((addr, prefix) in NetShieldTunnelConfig.excludedLanPrefixes(enableIpv6)) {
                try {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), prefix))
                } catch (_: Throwable) {
                }
            }
        }

        for (dns in NetShieldTunnelConfig.dnsServers(cfg.cleanDns, enableIpv6, effectiveDnsPreset(cfg))) {
            builder.addDnsServer(dns)
        }

        val useSelected = cfg.splitTunnelMode == SplitTunnelMode.SELECTED_APPS && cfg.selectedPackages.isNotEmpty()
        if (useSelected) {
            for (pkg in cfg.selectedPackages) {
                if (pkg != packageName) {
                    try {
                        builder.addAllowedApplication(pkg)
                    } catch (_: Exception) {
                    }
                }
            }
        } else {
            try {
                builder.addDisallowedApplication(packageName)
            } catch (_: Exception) {
            }
            if (cfg.excludePushApps) {
                for (pkg in NetShieldTunnelConfig.PUSH_SAFE_PACKAGES) {
                    try {
                        builder.addDisallowedApplication(pkg)
                    } catch (_: Exception) {
                    }
                }
            }
        }

        return builder
    }

    private fun findActiveNonVpnNetwork(cm: ConnectivityManager?): Network? {
        if (cm == null) return null
        val active = cm.activeNetwork
        if (active != null) {
            val caps = cm.getNetworkCapabilities(active)
            if (caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                return active
            }
        }
        return currentUnderlyingNetwork
    }

    private fun startTunnel() {
        SahlNotif.cancelWifiShieldPrompt(this)
        // Tear down any previous session cleanly before starting
        pendingHandoverTask?.cancel(false)
        pendingHandoverTask = null
        tunnelGeneration.incrementAndGet()
        tearDownNativeAndTun()
        stopping.set(false)
        WifiFixRuntimeState.update(BypassState.STARTING, startedAtMs = null, error = null)
        refreshTile()

        val cfg = WifiFixPrefs.load(this)
        val mtu = if (cfg.safeMtu) 1280 else 1500
        resolveAutoDns(cfg)

        val cm = getSystemService(ConnectivityManager::class.java)
        val activeNet = findActiveNonVpnNetwork(cm)
        val initialCaps = activeNet?.let { cm?.getNetworkCapabilities(it) }
        val initialLp = activeNet?.let { cm?.getLinkProperties(it) }
        val enableIpv6 = NetShieldTunnelConfig.hasGlobalIpv6(initialLp)
        activeTunHasIpv6 = enableIpv6
        currentUnderlyingNetwork = activeNet
        currentNetworkState = if (activeNet != null && initialCaps != null) {
            UnderlyingNetworkState(
                networkHandle = activeNet.networkHandle,
                transportType = transportMask(initialCaps),
                hasGlobalIpv6 = enableIpv6,
            )
        } else {
            null
        }

        val tun = try {
            buildVpnBuilder(cfg, mtu, enableIpv6).establish()
        } catch (t: Throwable) {
            WifiFixRuntimeState.update(BypassState.ERROR, error = t.message ?: "Failed to establish VPN")
            refreshTile()
            stopSelf()
            return
        }

        if (tun == null) {
            WifiFixRuntimeState.update(BypassState.ERROR, error = "VPN interface not established")
            refreshTile()
            stopSelf()
            return
        }
        tunInterface = tun

        if (activeNet != null) {
            try {
                setUnderlyingNetworks(arrayOf(activeNet))
            } catch (_: Throwable) {
            }
        }

        registerNetworkCallback()
        startNativeProxyAndTunnel(cfg, mtu, tun, enableIpv6)

        updateNotificationAndTelemetry(cfg, currentNetworkState?.transportType ?: 0, enableIpv6)
        WifiFixRuntimeState.update(BypassState.RUNNING, startedAtMs = System.currentTimeMillis(), error = null)
        refreshTile()
    }

    private fun startNativeProxyAndTunnel(
        cfg: WifiFixConfig,
        mtu: Int,
        tun: ParcelFileDescriptor,
        enableIpv6: Boolean,
    ) {
        val gen = tunnelGeneration.incrementAndGet()

        val proxyArgs = buildList {
            add("ciadpi")
            add("-i")
            add(NetShieldTunnelConfig.SOCKS_HOST)
            add("-p")
            add(NetShieldTunnelConfig.SOCKS_PORT.toString())
            if (cfg.dpiBypass) {
                addAll(cfg.dpiPreset.args)
            }
        }.toTypedArray()

        val pThread = Thread({
            val rc = try {
                SahlWifiFixNative.nativeStartProxy(proxyArgs)
            } catch (_: Throwable) {
                -1
            }
            if (rc != 0 && !stopping.get() && tunnelGeneration.get() == gen) {
                try {
                    controlExecutor.execute {
                        if (!stopping.get() && tunnelGeneration.get() == gen) {
                            stopAll(userInitiated = false, failureMessage = "Local DPI proxy exited ($rc)")
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }, "SahlByeDPI")
        proxyThread = pThread
        pThread.start()

        val yamlConfig = NetShieldTunnelConfig.buildTunnelYaml(mtu = mtu, enableIpv6 = enableIpv6)

        val tThread = Thread({
            try {
                if (awaitLocalSocksReady(gen) && !stopping.get() && tunnelGeneration.get() == gen) {
                    SahlWifiFixNative.nativeStartTunnel(yamlConfig, tun.fd, cfg.blockQuic)
                } else if (!stopping.get() && tunnelGeneration.get() == gen) {
                    controlExecutor.execute {
                        if (!stopping.get() && tunnelGeneration.get() == gen) {
                            stopAll(userInitiated = false, failureMessage = "Local SOCKS proxy did not become ready")
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                if (!stopping.get() && tunnelGeneration.get() == gen) {
                    try {
                        controlExecutor.execute {
                            if (!stopping.get() && tunnelGeneration.get() == gen) {
                                stopAll(userInitiated = false)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        }, "SahlHevTunnel")
        tunnelThread = tThread
        tThread.start()
    }

    private fun awaitLocalSocksReady(gen: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500L)
        while (!stopping.get() && tunnelGeneration.get() == gen && System.nanoTime() < deadline) {
            val s = java.net.Socket()
            try {
                s.connect(java.net.InetSocketAddress(NetShieldTunnelConfig.SOCKS_HOST, NetShieldTunnelConfig.SOCKS_PORT), 120)
                return true
            } catch (_: Throwable) {
                try { Thread.sleep(25) } catch (_: InterruptedException) { return false }
            } finally {
                try { s.close() } catch (_: Throwable) {}
            }
        }
        return false
    }

    private fun scheduleHandoverReload() {
        if (stopping.get()) return
        pendingHandoverTask?.cancel(false)
        pendingHandoverTask = controlExecutor.schedule({
            reloadTunnelForHandover()
        }, HANDOVER_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
    }

    private fun reloadTunnelForHandover() {
        if (stopping.get()) return
        val oldTun = tunInterface ?: return
        val cfg = WifiFixPrefs.load(this)
        val mtu = if (cfg.safeMtu) 1280 else 1500
        resolveAutoDns(cfg)
        val targetIpv6 = currentNetworkState?.hasGlobalIpv6 ?: activeTunHasIpv6

        tunnelGeneration.incrementAndGet()
        tearDownNativeOnly()
        if (stopping.get()) return

        val newTun = try {
            buildVpnBuilder(cfg, mtu, targetIpv6).establish()
        } catch (_: Throwable) {
            null
        }

        val finalIpv6: Boolean
        if (newTun != null) {
            tunInterface = newTun
            if (oldTun !== newTun) {
                try {
                    oldTun.close()
                } catch (_: Throwable) {
                }
            }
            activeTunHasIpv6 = targetIpv6
            finalIpv6 = targetIpv6
            currentUnderlyingNetwork?.let { net ->
                try {
                    setUnderlyingNetworks(arrayOf(net))
                } catch (_: Throwable) {
                }
            }
            startNativeProxyAndTunnel(cfg, mtu, newTun, targetIpv6)
        } else {
            finalIpv6 = activeTunHasIpv6
            startNativeProxyAndTunnel(cfg, mtu, oldTun, activeTunHasIpv6)
        }
        updateNotificationAndTelemetry(cfg, currentNetworkState?.transportType ?: 0, finalIpv6)
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = cm.getNetworkCapabilities(network) ?: return
                val lp = cm.getLinkProperties(network)
                handleUnderlyingNetwork(network, caps, lp)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val lp = cm.getLinkProperties(network)
                handleUnderlyingNetwork(network, networkCapabilities, lp)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val caps = cm.getNetworkCapabilities(network) ?: return
                handleUnderlyingNetwork(network, caps, linkProperties)
            }

            override fun onLost(network: Network) {
                if (network == currentUnderlyingNetwork) {
                    currentUnderlyingNetwork = null
                    try {
                        setUnderlyingNetworks(null)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        networkCallback = cb
        try {
            cm.registerDefaultNetworkCallback(cb)
        } catch (_: Throwable) {
            networkCallback = null
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        currentUnderlyingNetwork = null
        currentNetworkState = null
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (_: Throwable) {
        }
    }

    private fun handleUnderlyingNetwork(
        network: Network,
        caps: NetworkCapabilities,
        linkProperties: LinkProperties?,
    ) {
        if (stopping.get()) return
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        ) {
            return
        }

        val prevNet = currentUnderlyingNetwork
        if (network != prevNet) {
            currentUnderlyingNetwork = network
            try {
                setUnderlyingNetworks(arrayOf(network))
            } catch (_: Throwable) {
            }
        }

        val prevState = currentNetworkState
        val rawTransport = transportMask(caps)
        val newTransport = if (rawTransport != 0) rawTransport else (prevState?.transportType ?: 0)
        val newHasIpv6 = NetShieldTunnelConfig.hasGlobalIpv6(linkProperties)

        val transportChanged = prevState != null &&
            newTransport != 0 &&
            prevState.transportType != 0 &&
            newTransport != prevState.transportType
        val ipv6Flipped = if (prevState != null) {
            newHasIpv6 != prevState.hasGlobalIpv6
        } else {
            newHasIpv6 != activeTunHasIpv6
        }

        currentNetworkState = UnderlyingNetworkState(
            networkHandle = network.networkHandle,
            transportType = newTransport,
            hasGlobalIpv6 = newHasIpv6,
        )

        if (transportChanged || ipv6Flipped) {
            scheduleHandoverReload()
        } else if (prevState == null || prevState.transportType != newTransport) {
            updateNotificationAndTelemetry(WifiFixPrefs.load(this), newTransport, activeTunHasIpv6)
        }
    }

    private fun transportMask(caps: NetworkCapabilities): Int {
        var mask = 0
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask = mask or TRANSPORT_WIFI_BIT
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask = mask or TRANSPORT_CELL_BIT
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) mask = mask or TRANSPORT_ETH_BIT
        return mask
    }

    private fun tearDownNativeOnly() {
        try { SahlWifiFixNative.nativeStopTunnel() } catch (_: Throwable) {}
        try { SahlWifiFixNative.nativeStopProxy() } catch (_: Throwable) {}
        val cur = Thread.currentThread()
        val tt = tunnelThread
        val pt = proxyThread
        if (tt != null && tt !== cur) {
            try { tt.join(700) } catch (_: Throwable) {}
        }
        if (pt != null && pt !== cur) {
            try { pt.join(700) } catch (_: Throwable) {}
        }
        tunnelThread = null
        proxyThread = null
    }

    private fun tearDownNativeAndTun() {
        tearDownNativeOnly()
        try { tunInterface?.close() } catch (_: Throwable) {}
        tunInterface = null
    }

    private fun stopAll(userInitiated: Boolean, failureMessage: String? = null) {
        if (!stopping.compareAndSet(false, true)) return
        val prevStatus = WifiFixRuntimeState.status.value
        val prevError = failureMessage ?: WifiFixRuntimeState.lastError.value
        pendingHandoverTask?.cancel(false)
        pendingHandoverTask = null
        tunnelGeneration.incrementAndGet()
        unregisterNetworkCallback()
        WifiFixRuntimeState.update(BypassState.STOPPING, error = prevError)
        tearDownNativeAndTun()
        val keepError = !userInitiated && (failureMessage != null || prevStatus == BypassState.ERROR)
        WifiFixRuntimeState.update(
            if (keepError) BypassState.ERROR else BypassState.IDLE,
            startedAtMs = null,
            error = if (keepError) prevError else null,
        )
        refreshTile()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        try {
            controlExecutor.execute { stopAll(userInitiated = true) }
        } catch (_: Throwable) {
            stopAll(userInitiated = true)
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        stopAll(userInitiated = true)
        controlExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun refreshTile() {
        try {
            TileService.requestListeningState(this, ComponentName(this, WifiFixTile::class.java))
        } catch (_: Throwable) {
        }
    }
}

/** Quick Settings Tile for toggling Sahl Wi-Fi Shield. */
class WifiFixTile : TileService() {
    override fun onStartListening() {
        refresh()
    }

    override fun onClick() {
        val state = WifiFixRuntimeState.status.value
        if (state == BypassState.RUNNING || state == BypassState.STARTING) {
            try {
                startService(Intent(this, SahlWifiFixVpnService::class.java).setAction(SahlWifiFixVpnService.ACTION_STOP))
                WifiFixRuntimeState.update(BypassState.STOPPING, error = null)
            } catch (_: Throwable) {
                WifiFixRuntimeState.update(BypassState.IDLE, startedAtMs = null, error = null)
            }
            refresh()
            return
        }

        val prep = try { VpnService.prepare(this) } catch (_: Throwable) { Intent() }
        if (prep == null) {
            WifiFixRuntimeState.update(BypassState.STARTING, startedAtMs = null, error = null)
            try {
                startForegroundService(Intent(this, SahlWifiFixVpnService::class.java).setAction(SahlWifiFixVpnService.ACTION_START))
            } catch (_: Throwable) {
                WifiFixRuntimeState.update(BypassState.IDLE, startedAtMs = null, error = null)
                openAndCollapse(
                    Intent(this, NetworkDiagnosticActivity::class.java)
                        .putExtra(NetworkDiagnosticActivity.EXTRA_AUTO_START_VPN, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            refresh()
        } else {
            openAndCollapse(
                Intent(this, NetworkDiagnosticActivity::class.java)
                    .putExtra(NetworkDiagnosticActivity.EXTRA_AUTO_START_VPN, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private fun refresh() {
        val t = qsTile ?: return
        val st = WifiFixRuntimeState.status.value
        t.state = when (st) {
            BypassState.RUNNING, BypassState.STARTING -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= 29) {
            t.subtitle = when (st) {
                BypassState.RUNNING -> getString(R.string.wf_state_active_short)
                BypassState.STARTING -> getString(R.string.wf_state_connecting)
                BypassState.STOPPING -> getString(R.string.wf_state_stopping)
                else -> getString(R.string.wf_state_off)
            }
        }
        t.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openAndCollapse(i: Intent) {
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 42, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            )
        } else {
            startActivityAndCollapse(i)
        }
    }
}
