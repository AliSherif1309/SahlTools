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
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import java.net.InetAddress
import java.util.concurrent.Executors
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

    fun defaultRoutes(): List<Pair<String, Int>> = listOf(
        "0.0.0.0" to 0,
        "::" to 0,
    )

    fun excludedLanPrefixes(): List<Pair<String, Int>> = listOf(
        "192.168.0.0" to 16,
        "172.16.0.0" to 12,
        "169.254.0.0" to 16,
        "fe80::" to 10,
    )

    fun dnsServers(cleanDns: Boolean): List<String> =
        if (cleanDns) DNS_SERVERS_V4 + DNS_SERVERS_V6 else emptyList()

    fun buildTunnelYaml(
        mtu: Int,
        socksHost: String = SOCKS_HOST,
        socksPort: Int = SOCKS_PORT,
    ): String = """
        tunnel:
          mtu: $mtu
          ipv4: $TUN_IPV4
          ipv6: $TUN_IPV6
        socks5:
          port: $socksPort
          address: $socksHost
          udp: 'udp'
        misc:
          log-level: warn
    """.trimIndent()
}

/**
 * Local adaptive Net Shield VpnService (Wi-Fi & 4G/5G).
 * Runs `ciadpi` (ByeDPI) on 127.0.0.1:10808 + `hev-socks5-tunnel` over the TUN fd.
 */
class SahlWifiFixVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.sahl.tools.WIFI_FIX_START"
        const val ACTION_STOP = "com.sahl.tools.WIFI_FIX_STOP"
        private const val NOTIF_ID = 42
        private const val TRANSPORT_WIFI_BIT = 1
        private const val TRANSPORT_CELL_BIT = 2
        private const val TRANSPORT_ETH_BIT = 4
    }

    private val stopping = AtomicBoolean(false)
    private val tunnelGeneration = AtomicLong(0L)
    private val controlExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var tunInterface: ParcelFileDescriptor? = null
    @Volatile private var proxyThread: Thread? = null
    @Volatile private var tunnelThread: Thread? = null
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var currentUnderlyingNetwork: Network? = null
    @Volatile private var currentTransportMask: Int = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAll(userInitiated = true)
            return START_NOT_STICKY
        }

        startForegroundNotification()
        startTunnel()
        return START_STICKY
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("tools", getString(R.string.channel), NotificationManager.IMPORTANCE_LOW)
        )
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
        val notif = Notification.Builder(this, "tools")
            .setSmallIcon(R.drawable.ic_wifi)
            .setColor(SahlNotif.EMERALD)
            .setContentTitle(getString(R.string.wf_notif_title))
            .setContentText(getString(R.string.wf_notif_text))
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stopPending).build())
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun buildVpnBuilder(cfg: WifiFixConfig, mtu: Int): Builder {
        val builder = Builder()
            .setSession(getString(R.string.wf_shield_title))
            .setMtu(mtu)
            .addAddress(NetShieldTunnelConfig.TUN_IPV4, NetShieldTunnelConfig.TUN_IPV4_PREFIX)
            .addAddress(NetShieldTunnelConfig.TUN_IPV6, NetShieldTunnelConfig.TUN_IPV6_PREFIX)

        for ((addr, prefix) in NetShieldTunnelConfig.defaultRoutes()) {
            builder.addRoute(addr, prefix)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            for ((addr, prefix) in NetShieldTunnelConfig.excludedLanPrefixes()) {
                try {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), prefix))
                } catch (_: Throwable) {
                }
            }
        }

        for (dns in NetShieldTunnelConfig.dnsServers(cfg.cleanDns)) {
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
        }

        return builder
    }

    private fun startTunnel() {
        // Tear down any previous session cleanly before starting
        tunnelGeneration.incrementAndGet()
        tearDownNativeAndTun()
        stopping.set(false)
        WifiFixRuntimeState.update(BypassState.STARTING, startedAtMs = null, error = null)
        refreshTile()

        val cfg = WifiFixPrefs.load(this)
        val mtu = if (cfg.safeMtu) 1280 else 1500

        val tun = try {
            buildVpnBuilder(cfg, mtu).establish()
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

        registerNetworkCallback()
        startNativeProxyAndTunnel(cfg, mtu, tun)

        WifiFixRuntimeState.update(BypassState.RUNNING, startedAtMs = System.currentTimeMillis(), error = null)
        refreshTile()
    }

    private fun startNativeProxyAndTunnel(cfg: WifiFixConfig, mtu: Int, tun: ParcelFileDescriptor) {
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
            try {
                SahlWifiFixNative.nativeStartProxy(proxyArgs)
            } catch (_: Throwable) {
            }
        }, "SahlByeDPI")
        proxyThread = pThread
        pThread.start()

        val yamlConfig = NetShieldTunnelConfig.buildTunnelYaml(mtu)

        val tThread = Thread({
            try {
                Thread.sleep(80)
                if (!stopping.get() && tunnelGeneration.get() == gen) {
                    SahlWifiFixNative.nativeStartTunnel(yamlConfig, tun.fd, cfg.blockQuic)
                }
            } catch (_: Throwable) {
            } finally {
                if (!stopping.get() && tunnelGeneration.get() == gen) {
                    stopAll(userInitiated = false)
                }
            }
        }, "SahlHevTunnel")
        tunnelThread = tThread
        tThread.start()
    }

    private fun refreshTunnelForHandover() {
        controlExecutor.execute {
            if (stopping.get()) return@execute
            val tun = tunInterface ?: return@execute
            val cfg = WifiFixPrefs.load(this)
            val mtu = if (cfg.safeMtu) 1280 else 1500
            tunnelGeneration.incrementAndGet()
            tearDownNativeOnly()
            if (!stopping.get() && tunInterface === tun) {
                startNativeProxyAndTunnel(cfg, mtu, tun)
            }
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = cm.getNetworkCapabilities(network) ?: return
                handleUnderlyingNetwork(network, caps)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                handleUnderlyingNetwork(network, networkCapabilities)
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
        currentTransportMask = 0
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (_: Throwable) {
        }
    }

    private fun handleUnderlyingNetwork(network: Network, caps: NetworkCapabilities) {
        if (stopping.get()) return
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return

        val prevNet = currentUnderlyingNetwork
        if (network != prevNet) {
            currentUnderlyingNetwork = network
            try {
                setUnderlyingNetworks(arrayOf(network))
            } catch (_: Throwable) {
            }
        }

        val newMask = transportMask(caps)
        val prevMask = currentTransportMask
        if (newMask != 0) {
            currentTransportMask = newMask
            if (prevMask != 0 && prevMask != newMask) {
                refreshTunnelForHandover()
            }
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
        try { tunnelThread?.join(500) } catch (_: Throwable) {}
        try { proxyThread?.join(500) } catch (_: Throwable) {}
        tunnelThread = null
        proxyThread = null
    }

    private fun tearDownNativeAndTun() {
        tearDownNativeOnly()
        try { tunInterface?.close() } catch (_: Throwable) {}
        tunInterface = null
    }

    private fun stopAll(userInitiated: Boolean) {
        if (!stopping.compareAndSet(false, true)) return
        tunnelGeneration.incrementAndGet()
        unregisterNetworkCallback()
        WifiFixRuntimeState.update(BypassState.STOPPING, error = null)
        tearDownNativeAndTun()
        WifiFixRuntimeState.update(
            if (userInitiated) BypassState.IDLE else WifiFixRuntimeState.status.value.let {
                if (it == BypassState.ERROR) BypassState.ERROR else BypassState.IDLE
            },
            startedAtMs = null,
            error = WifiFixRuntimeState.lastError.value,
        )
        refreshTile()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        stopAll(userInitiated = true)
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
            startService(Intent(this, SahlWifiFixVpnService::class.java).setAction(SahlWifiFixVpnService.ACTION_STOP))
            WifiFixRuntimeState.update(BypassState.STOPPING, error = null)
            refresh()
            return
        }

        val prep = VpnService.prepare(this)
        if (prep == null) {
            WifiFixRuntimeState.update(BypassState.STARTING, startedAtMs = null, error = null)
            startForegroundService(Intent(this, SahlWifiFixVpnService::class.java).setAction(SahlWifiFixVpnService.ACTION_START))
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
