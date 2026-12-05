package com.sahl.tools

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build

internal object SahlNotif {
    const val EMERALD = 0xFF0B5D4B.toInt()
    const val WIFI_PROMPT_NOTIF_ID = 43
    private const val WIFI_PROMPT_CHANNEL_ID = "wifi_shield_prompt"
    private const val REQ_WIFI_PROMPT_OPEN = 4301
    private const val REQ_WIFI_PROMPT_TURN_ON = 4302
    private const val REQ_WIFI_PROMPT_TRUST = 4303

    fun apply(@Suppress("UNUSED_PARAMETER") ctx: Context, b: Notification.Builder): Notification.Builder =
        b.setSmallIcon(R.drawable.ic_sahl_notif)
            .setColor(EMERALD)

    fun showWifiShieldPrompt(ctx: Context, ssid: String?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                WIFI_PROMPT_CHANNEL_ID,
                ctx.getString(R.string.wf_prompt_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            )
        )

        val openIntent = Intent(ctx, NetworkDiagnosticActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val openPending = PendingIntent.getActivity(
            ctx,
            REQ_WIFI_PROMPT_OPEN,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val vpnAlreadyGranted = try {
            VpnService.prepare(ctx) == null
        } catch (_: Throwable) {
            false
        }
        val turnOnPending = if (vpnAlreadyGranted) {
            PendingIntent.getBroadcast(
                ctx,
                REQ_WIFI_PROMPT_TURN_ON,
                Intent(ctx, WifiShieldPromptReceiver::class.java)
                    .setAction(WifiShieldPromptReceiver.ACTION_TURN_ON),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        } else {
            PendingIntent.getActivity(
                ctx,
                REQ_WIFI_PROMPT_TURN_ON,
                Intent(ctx, NetworkDiagnosticActivity::class.java)
                    .putExtra(NetworkDiagnosticActivity.EXTRA_AUTO_START_VPN, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }

        val trustIntent = Intent(ctx, WifiShieldPromptReceiver::class.java)
            .setAction(WifiShieldPromptReceiver.ACTION_TRUST_WIFI)
            .apply {
                if (ssid != null) putExtra(WifiShieldPromptReceiver.EXTRA_SSID, ssid)
            }
        val trustPending = PendingIntent.getBroadcast(
            ctx,
            REQ_WIFI_PROMPT_TRUST,
            trustIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val bodyText = if (ssid != null) {
            ctx.getString(R.string.wf_prompt_text_ssid, ssid)
        } else {
            ctx.getString(R.string.wf_prompt_text_generic)
        }

        val notif = apply(ctx, Notification.Builder(ctx, WIFI_PROMPT_CHANNEL_ID))
            .setContentTitle(ctx.getString(R.string.wf_prompt_title))
            .setContentText(bodyText)
            .setContentIntent(openPending)
            .setOngoing(false)
            .setAutoCancel(true)
            .addAction(
                Notification.Action.Builder(null, ctx.getString(R.string.wf_prompt_action_turn_on), turnOnPending)
                    .build()
            )
            .addAction(
                Notification.Action.Builder(null, ctx.getString(R.string.wf_prompt_action_trust), trustPending)
                    .build()
            )
            .build()

        try {
            nm.notify(WIFI_PROMPT_NOTIF_ID, notif)
        } catch (_: Throwable) {
        }
    }

    fun cancelWifiShieldPrompt(ctx: Context) {
        try {
            ctx.getSystemService(NotificationManager::class.java)?.cancel(WIFI_PROMPT_NOTIF_ID)
        } catch (_: Throwable) {
        }
    }
}
