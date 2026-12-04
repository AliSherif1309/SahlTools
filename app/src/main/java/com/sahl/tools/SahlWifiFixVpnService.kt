package com.sahl.tools

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import java.util.concurrent.atomic.AtomicBoolean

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
 * Local adaptive Hotel/Public Wi-Fi Fixer VpnService.
 * Runs `ciadpi` (ByeDPI) on 127.0.0.1:10808 + `hev-socks5-tunnel` over the TUN fd.
 */
class SahlWifiFixVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.sahl.tools.WIFI_FIX_START"
        const val ACTION_STOP = "com.sahl.tools.WIFI_FIX_STOP"
        private const val NOTIF_ID = 42
        private const val SOCKS_HOST = "127.0.0.1"
        private const val SOCKS_PORT = 10808
    }

    private val stopping = AtomicBoolean(false)
    @Volatile private var tunInterface: ParcelFileDescriptor? = null
    @Volatile private var proxyThread: Thread? = null
    @Volatile private var tunnelThread: Thread? = null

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

    private fun startTunnel() {
        // Tear down any previous session cleanly before starting
        tearDownNativeAndTun()
        stopping.set(false)
        WifiFixRuntimeState.update(BypassState.STARTING, startedAtMs = null, error = null)
        refreshTile()

        val cfg = WifiFixPrefs.load(this)
        val mtu = if (cfg.safeMtu) 1280 else 1500

        val builder = Builder()
            .setSession(getString(R.string.wf_shield_title))
            .setMtu(mtu)
            .addAddress("198.18.0.1", 32)
            .addRoute("0.0.0.0", 0)

        if (cfg.cleanDns) {
            builder.addDnsServer("1.1.1.1")
            builder.addDnsServer("8.8.8.8")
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

        val tun = try {
            builder.establish()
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

        val proxyArgs = buildList {
            add("ciadpi")
            add("-i")
            add(SOCKS_HOST)
            add("-p")
            add(SOCKS_PORT.toString())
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

        val yamlConfig = """
            tunnel:
              mtu: $mtu
              ipv4: 198.18.0.1
            socks5:
              port: $SOCKS_PORT
              address: $SOCKS_HOST
              udp: 'udp'
            misc:
              log-level: warn
        """.trimIndent()

        val tThread = Thread({
            try {
                Thread.sleep(80)
                if (!stopping.get()) {
                    SahlWifiFixNative.nativeStartTunnel(yamlConfig, tun.fd, cfg.blockQuic)
                }
            } catch (_: Throwable) {
            } finally {
                if (!stopping.get()) {
                    stopAll(userInitiated = false)
                }
            }
        }, "SahlHevTunnel")
        tunnelThread = tThread
        tThread.start()

        WifiFixRuntimeState.update(BypassState.RUNNING, startedAtMs = System.currentTimeMillis(), error = null)
        refreshTile()
    }

    private fun tearDownNativeAndTun() {
        try { SahlWifiFixNative.nativeStopTunnel() } catch (_: Throwable) {}
        try { SahlWifiFixNative.nativeStopProxy() } catch (_: Throwable) {}
        try { tunnelThread?.join(500) } catch (_: Throwable) {}
        try { proxyThread?.join(500) } catch (_: Throwable) {}
        tunnelThread = null
        proxyThread = null
        try { tunInterface?.close() } catch (_: Throwable) {}
        tunInterface = null
    }

    private fun stopAll(userInitiated: Boolean) {
        if (!stopping.compareAndSet(false, true)) return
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
