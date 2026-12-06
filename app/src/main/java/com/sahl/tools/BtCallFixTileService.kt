package com.sahl.tools

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 1-tap Quick Settings tile that bounces VoIP communication audio cleanly back to Bluetooth
 * mid-call (Google Meet / WhatsApp / Teams) without leaving the active call screen.
 */
class BtCallFixTileService : TileService() {

    private val handler = Handler(Looper.getMainLooper())

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (!BtAudioHelper.hasBluetoothConnectPermission(this)) {
            openGuardActivity()
            return
        }

        val targetName = BtAudioHelper.bounceCommunicationToBluetooth(this, handler) { ok, label ->
            val tile = qsTile ?: return@bounceCommunicationToBluetooth
            tile.state = if (ok) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = when {
                    ok && !label.isNullOrBlank() -> label
                    ok -> getString(R.string.bt_tile_rerouted)
                    else -> getString(R.string.bt_tile_no_headset)
                }
            }
            tile.updateTile()
        }

        val tile = qsTile ?: return
        if (targetName == null) {
            tile.state = Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = getString(R.string.bt_tile_no_headset)
            }
        } else {
            tile.state = Tile.STATE_ACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = getString(R.string.bt_tile_fixing)
            }
        }
        tile.updateTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val hasPerm = BtAudioHelper.hasBluetoothConnectPermission(this)
        val connected = hasPerm && BtAudioHelper.isAnyBluetoothHeadsetConnected(this)
        val guardRunning = BtCallGuardState.isServiceRunning
        val headset = if (hasPerm) BtAudioHelper.connectedHeadsetLabel(this) else null

        tile.state = if (connected || guardRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !hasPerm -> getString(R.string.bt_tile_need_perm)
                !headset.isNullOrBlank() && (connected || guardRunning) -> headset
                connected -> getString(R.string.bt_tile_ready)
                else -> getString(R.string.bt_tile_no_headset)
            }
        }
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openGuardActivity() {
        val intent = Intent(this, BtCallGuardActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this,
                    4409,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            )
        } else {
            startActivityAndCollapse(intent)
        }
    }
}
