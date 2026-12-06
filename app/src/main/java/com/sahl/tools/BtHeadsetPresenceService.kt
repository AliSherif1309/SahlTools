package com.sahl.tools

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Android 12+ (API 31+) CompanionDeviceService that automatically starts BtCallGuardService
 * when the user's paired headset connects (using the official FGS background exemption) and
 * stops it when the headset disconnects so standby battery usage is zero.
 */
@RequiresApi(Build.VERSION_CODES.S)
class BtHeadsetPresenceService : CompanionDeviceService() {

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        val mac = associationInfo.deviceMacAddress?.toString()
        val name = associationInfo.displayName?.toString()
        handleAppeared(mac, name)
    }

    @Deprecated("Deprecated in Android 13; kept for Android 12 (API 31-32)")
    @Suppress("DEPRECATION")
    override fun onDeviceAppeared(address: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        handleAppeared(address, BtCallGuardPrefs.boundName(this))
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        val mac = associationInfo.deviceMacAddress?.toString()
        handleDisappeared(mac)
    }

    @Deprecated("Deprecated in Android 13; kept for Android 12 (API 31-32)")
    @Suppress("DEPRECATION")
    override fun onDeviceDisappeared(address: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        handleDisappeared(address)
    }

    private fun handleAppeared(mac: String?, displayName: String?) {
        val boundMac = BtCallGuardPrefs.boundMac(this)
        val controller = BtCallGuardLogic.AutoArmController(
            initialServiceRunning = BtCallGuardState.isServiceRunning,
            initialManualMode = BtCallGuardPrefs.isManualMode(this),
            initialHeadsetPresent = false,
        )
        if (controller.onDeviceAppeared(mac, boundMac) == BtCallGuardLogic.AutoArmAction.START_SERVICE) {
            val label = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: BtCallGuardPrefs.boundName(this)
            BtCallGuardService.startAuto(this, label)
        }
    }

    private fun handleDisappeared(mac: String?) {
        val boundMac = BtCallGuardPrefs.boundMac(this)
        val controller = BtCallGuardLogic.AutoArmController(
            initialServiceRunning = BtCallGuardState.isServiceRunning,
            initialManualMode = BtCallGuardPrefs.isManualMode(this),
            initialHeadsetPresent = true,
        )
        if (controller.onDeviceDisappeared(mac, boundMac) == BtCallGuardLogic.AutoArmAction.STOP_SERVICE) {
            BtCallGuardService.stop(this)
        }
    }
}
