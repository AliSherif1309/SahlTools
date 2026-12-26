package com.sahl.tools

import android.app.Activity
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.Date

const val ACTION_OTP_UPDATED = "com.sahl.tools.OTP_UPDATED"

object OtpPrefs {
    private const val KEY_ENABLED = "otp_enabled"
    private const val KEY_AUTO_CLEAR_SEC = "otp_auto_clear_sec"

    fun enabled(c: Context): Boolean = Tools.prefs(c).getBoolean(KEY_ENABLED, false)

    fun setEnabled(c: Context, on: Boolean) {
        Tools.prefs(c).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    fun autoClearSec(c: Context): Int {
        val raw = Tools.prefs(c).getInt(KEY_AUTO_CLEAR_SEC, 120)
        return when (raw) {
            0, 60, 120 -> raw
            else -> 120
        }
    }

    fun setAutoClearSec(c: Context, sec: Int) {
        val clean = when (sec) {
            0, 60, 120 -> sec
            else -> 120
        }
        Tools.prefs(c).edit().putInt(KEY_AUTO_CLEAR_SEC, clean).apply()
    }

    fun isListenerEnabled(c: Context): Boolean {
        val otpFlat = ComponentName(c, OtpNotificationListenerService::class.java).flattenToString()
        val digestFlat = ComponentName(c, SahlDigestListener::class.java).flattenToString()
        val enabled = Settings.Secure.getString(c.contentResolver, "enabled_notification_listeners") ?: return false
        return enabled.split(':').any {
            it.equals(otpFlat, ignoreCase = true) || it.equals(digestFlat, ignoreCase = true)
        }
    }
}

object OtpRuntimeState {
    @Volatile var lastCode: String? = null
    @Volatile var lastAppName: String? = null
    @Volatile var lastDetectedAtMs: Long = 0L

    fun update(code: String, appName: String?, atMs: Long = System.currentTimeMillis()) {
        lastCode = code
        lastAppName = appName
        lastDetectedAtMs = atMs
    }

    fun clear() {
        lastCode = null
        lastAppName = null
        lastDetectedAtMs = 0L
    }
}

object OtpAutoCopy {
    const val CLIP_LABEL = "SahlOTP"

    private val deduplicator = OtpDeduplicator(30_000L)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingClear: Runnable? = null

    fun handleNotification(context: Context, sbn: StatusBarNotification?) {
        if (!OtpPrefs.enabled(context)) return
        if (sbn == null) return
        if (sbn.packageName == context.packageName) return

        val n = sbn.notification ?: return
        val flags = n.flags
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if ((flags and Notification.FLAG_FOREGROUND_SERVICE) != 0) return
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val combined = extractNotificationText(n)
        if (combined.isBlank()) return

        val code = OtpParser.extract(combined) ?: return
        if (!deduplicator.shouldProcess(code)) return

        val appName = resolveAppName(context, sbn.packageName)
        copyOtp(context.applicationContext, code, appName, updateState = true)
    }

    private fun extractNotificationText(n: Notification): String {
        val ex = n.extras ?: return ""
        val parts = LinkedHashSet<String>()

        fun addIfNotBlank(cs: CharSequence?) {
            val s = cs?.toString()?.trim()
            if (!s.isNullOrEmpty()) parts.add(s)
        }

        addIfNotBlank(ex.getCharSequence(Notification.EXTRA_TITLE))
        addIfNotBlank(ex.getCharSequence(Notification.EXTRA_TEXT))
        addIfNotBlank(ex.getCharSequence(Notification.EXTRA_BIG_TEXT))

        @Suppress("DEPRECATION")
        val msgs = ex.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (msgs != null) {
            for (item in msgs) {
                val b = item as? Bundle ?: continue
                val sender = b.getCharSequence("sender")?.toString()?.trim()
                val text = b.getCharSequence("text")?.toString()?.trim()
                when {
                    !sender.isNullOrEmpty() && !text.isNullOrEmpty() -> parts.add("$sender: $text")
                    !text.isNullOrEmpty() -> parts.add(text)
                }
            }
        }

        return parts.joinToString("\n")
    }

    private fun resolveAppName(context: Context, pkg: String): String = try {
        val pm = context.packageManager
        val ai = if (Build.VERSION.SDK_INT >= 33) {
            pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(pkg, 0)
        }
        pm.getApplicationLabel(ai).toString()
    } catch (_: Throwable) {
        pkg
    }

    fun copyOtp(
        context: Context,
        code: String,
        appName: String? = null,
        updateState: Boolean = true
    ) {
        val appCtx = context.applicationContext
        val task = Runnable {
            val cm = appCtx.getSystemService(ClipboardManager::class.java) ?: return@Runnable
            // Do NOT set EXTRA_IS_SENSITIVE so HeliBoard shows the digits on the suggestion chip.
            cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, code))
            if (updateState) {
                OtpRuntimeState.update(code, appName)
            }
            appCtx.sendBroadcast(Intent(ACTION_OTP_UPDATED).setPackage(appCtx.packageName))
            scheduleAutoClear(appCtx, OtpPrefs.autoClearSec(appCtx))
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run()
        } else {
            mainHandler.post(task)
        }
    }

    fun scheduleAutoClear(context: Context, delaySec: Int) {
        val appCtx = context.applicationContext
        val cancelAndSchedule = Runnable {
            pendingClear?.let { mainHandler.removeCallbacks(it) }
            pendingClear = null
            if (delaySec <= 0) return@Runnable

            val r = Runnable {
                pendingClear = null
                clearIfStillSahlOtp(appCtx)
            }
            pendingClear = r
            mainHandler.postDelayed(r, delaySec * 1000L)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cancelAndSchedule.run()
        } else {
            mainHandler.post(cancelAndSchedule)
        }
    }

    private fun clearIfStillSahlOtp(context: Context) {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return
        val desc = try { cm.primaryClipDescription } catch (_: Throwable) { null }
        // On Android 10–15, apps without window focus receive null from primaryClipDescription;
        // if we can read the label and it belongs to another app, preserve the user's newer clip.
        if (desc != null && desc.label?.toString() != CLIP_LABEL) return
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                cm.clearPrimaryClip()
            } catch (_: Throwable) {
                try { cm.setPrimaryClip(ClipData.newPlainText("", "")) } catch (_: Throwable) {}
            }
        } else {
            try { cm.setPrimaryClip(ClipData.newPlainText("", "")) } catch (_: Throwable) {}
        }
    }

    fun clearLastAndClipboard(context: Context) {
        val appCtx = context.applicationContext
        val task = Runnable {
            pendingClear?.let { mainHandler.removeCallbacks(it) }
            pendingClear = null
            OtpRuntimeState.clear()
            clearIfStillSahlOtp(appCtx)
            appCtx.sendBroadcast(Intent(ACTION_OTP_UPDATED).setPackage(appCtx.packageName))
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run()
        } else {
            mainHandler.post(task)
        }
    }
}

class OtpNotificationListenerService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        OtpAutoCopy.handleNotification(this, sbn)
    }
}

class OtpAutoCopyActivity : Activity() {
    private lateinit var statusBadge: TextView
    private lateinit var statusDesc: TextView
    private lateinit var restrictedHint: TextView
    private lateinit var appInfoBtn: View
    private lateinit var masterSwitch: Switch
    private lateinit var clearChips: List<Pair<Int, TextView>>
    private lateinit var lastCodeLabel: TextView
    private lateinit var lastMetaLabel: TextView
    private lateinit var lastEmptyLabel: TextView
    private lateinit var lastActionsRow: View

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = sahlScreen(getString(R.string.otp_t))

        // 1. Notification Access Status Card
        val statusCard = card()
        statusBadge = label("", 17f, R.color.ok, true)
        statusDesc = label(getString(R.string.otp_status_desc), 14f, R.color.sub).apply {
            setPadding(0, dp(6), 0, dp(6))
        }
        restrictedHint = label(getString(R.string.dg_setup_restricted), 12.5f, R.color.sub).apply {
            setPadding(0, dp(2), 0, dp(6))
        }
        val openAccessBtn = sahlButton(getString(R.string.otp_open_access)) {
            try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } catch (_: Throwable) {}
        }
        appInfoBtn = sahlButton(getString(R.string.dg_open_app_info)) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Throwable) {}
        }
        statusCard.addView(statusBadge)
        statusCard.addView(statusDesc)
        statusCard.addView(restrictedHint)
        statusCard.addView(actions(openAccessBtn, appInfoBtn))
        col.addSpaced(statusCard)

        // 2. Controls Card (Master Switch + Auto-Clear Selector)
        val controlsCard = card()
        val switchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        switchRow.addView(
            label(getString(R.string.otp_master_switch), 17f, R.color.text, true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        masterSwitch = Switch(this).apply {
            setOnCheckedChangeListener { _, isChecked ->
                OtpPrefs.setEnabled(this@OtpAutoCopyActivity, isChecked)
            }
        }
        switchRow.addView(masterSwitch)
        controlsCard.addView(switchRow)

        controlsCard.addView(
            label(getString(R.string.otp_autoclear_title), 16f, R.color.emerald, true).apply {
                setPadding(0, dp(14), 0, dp(2))
            }
        )
        controlsCard.addView(
            label(getString(R.string.otp_autoclear_desc), 13.5f, R.color.sub).apply {
                setPadding(0, 0, 0, dp(10))
            }
        )

        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
        }
        val options = listOf(
            0 to R.string.otp_clear_off,
            60 to R.string.otp_clear_60,
            120 to R.string.otp_clear_120
        )
        clearChips = options.map { (sec, strRes) ->
            val chip = label(getString(strRes), 14f, R.color.text, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(8), dp(16), dp(8))
                setOnClickListener {
                    OtpPrefs.setAutoClearSec(this@OtpAutoCopyActivity, sec)
                    refreshChips()
                }
            }
            chipRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            sec to chip
        }
        controlsCard.addView(chipRow)
        col.addSpaced(controlsCard)

        // 3. Last Detected Code Card
        val lastCard = card()
        lastCard.addView(
            label(getString(R.string.otp_last_title), 16f, R.color.emerald, true).apply {
                setPadding(0, 0, 0, dp(6))
            }
        )
        lastCodeLabel = label("", 28f, R.color.emerald, true).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            setPadding(0, dp(2), 0, dp(2))
        }
        lastMetaLabel = label("", 13f, R.color.sub).apply {
            setPadding(0, 0, 0, dp(6))
        }
        lastEmptyLabel = label(getString(R.string.otp_last_empty), 14f, R.color.sub).apply {
            setPadding(0, dp(4), 0, dp(4))
        }
        lastActionsRow = row(
            sahlButton(getString(R.string.copy)) {
                val code = OtpRuntimeState.lastCode ?: return@sahlButton
                OtpAutoCopy.copyOtp(
                    this,
                    code,
                    OtpRuntimeState.lastAppName,
                    updateState = false
                )
                Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
            },
            sahlButton(getString(R.string.clear)) {
                OtpAutoCopy.clearLastAndClipboard(this)
            }
        )
        lastCard.addView(lastCodeLabel)
        lastCard.addView(lastMetaLabel)
        lastCard.addView(lastEmptyLabel)
        lastCard.addView(lastActionsRow)
        col.addSpaced(lastCard)

        // 4. HeliBoard Tip Card
        val tipCard = card()
        tipCard.addView(
            label(getString(R.string.otp_heliboard_title), 16f, R.color.emerald, true).apply {
                setPadding(0, 0, 0, dp(4))
            }
        )
        tipCard.addView(label(getString(R.string.otp_heliboard_tip), 14f, R.color.sub))
        col.addSpaced(tipCard)
    }

    private var receiverRegistered = false

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(ACTION_OTP_UPDATED)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            receiverRegistered = true
        } catch (_: Throwable) {
            receiverRegistered = false
        }
        refresh()
    }

    override fun onPause() {
        if (receiverRegistered) {
            receiverRegistered = false
            try { unregisterReceiver(receiver) } catch (_: Throwable) {}
        }
        super.onPause()
    }

    private fun refresh() {
        val granted = OtpPrefs.isListenerEnabled(this)
        statusBadge.text = getString(if (granted) R.string.otp_status_granted else R.string.otp_status_missing)
        statusBadge.setTextColor(getColor(if (granted) R.color.ok else R.color.danger))
        val showRestricted = !granted && Build.VERSION.SDK_INT >= 33
        restrictedHint.visibility = if (showRestricted) View.VISIBLE else View.GONE
        appInfoBtn.visibility = if (showRestricted) View.VISIBLE else View.GONE

        masterSwitch.isChecked = OtpPrefs.enabled(this)
        refreshChips()

        val code = OtpRuntimeState.lastCode
        if (code.isNullOrEmpty()) {
            lastCodeLabel.visibility = View.GONE
            lastMetaLabel.visibility = View.GONE
            lastActionsRow.visibility = View.GONE
            lastEmptyLabel.visibility = View.VISIBLE
        } else {
            lastCodeLabel.visibility = View.VISIBLE
            lastMetaLabel.visibility = View.VISIBLE
            lastActionsRow.visibility = View.VISIBLE
            lastEmptyLabel.visibility = View.GONE

            lastCodeLabel.text = code
            val timeStr = DateFormat.getTimeFormat(this).format(Date(OtpRuntimeState.lastDetectedAtMs))
            val app = OtpRuntimeState.lastAppName?.takeIf { it.isNotBlank() }
            lastMetaLabel.text = if (app != null) "$app · $timeStr" else timeStr
        }
    }

    private fun refreshChips() {
        val selected = OtpPrefs.autoClearSec(this)
        for ((sec, chip) in clearChips) {
            val active = sec == selected
            chip.background = rounded(if (active) R.color.emerald else R.color.tonal, 14)
            chip.setTextColor(getColor(if (active) R.color.card else R.color.text))
        }
    }
}
