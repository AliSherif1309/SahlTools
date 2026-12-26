package com.sahl.tools

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi

/**
 * Persistent preferences for BT Call Guard stored in Sahl Tools' shared prefs
 * so SAF settings backup includes them automatically.
 */
object BtCallGuardPrefs {
    private const val KEY_BOUND_MAC = "bt_guard_bound_mac"
    private const val KEY_BOUND_NAME = "bt_guard_bound_name"
    private const val KEY_BOUND_ASSOC_ID = "bt_guard_bound_assoc_id"
    private const val KEY_MANUAL_MODE = "bt_guard_manual_mode"

    fun boundMac(ctx: Context): String? =
        BtCallGuardLogic.normalizeMac(Tools.prefs(ctx).getString(KEY_BOUND_MAC, null))

    fun boundName(ctx: Context): String? =
        Tools.prefs(ctx).getString(KEY_BOUND_NAME, null)?.takeIf { it.isNotBlank() }

    fun boundAssociationId(ctx: Context): Int =
        Tools.prefs(ctx).getInt(KEY_BOUND_ASSOC_ID, -1)

    fun saveBoundHeadset(ctx: Context, mac: String, name: String?, associationId: Int = -1) {
        val norm = BtCallGuardLogic.normalizeMac(mac) ?: return
        Tools.prefs(ctx).edit()
            .putString(KEY_BOUND_MAC, norm)
            .putString(KEY_BOUND_NAME, name?.trim().orEmpty())
            .putInt(KEY_BOUND_ASSOC_ID, associationId)
            .apply()
    }

    fun clearBoundHeadset(ctx: Context) {
        Tools.prefs(ctx).edit()
            .remove(KEY_BOUND_MAC)
            .remove(KEY_BOUND_NAME)
            .remove(KEY_BOUND_ASSOC_ID)
            .apply()
    }

    fun isManualMode(ctx: Context): Boolean =
        Tools.prefs(ctx).getBoolean(KEY_MANUAL_MODE, false)

    fun setManualMode(ctx: Context, manual: Boolean) {
        Tools.prefs(ctx).edit().putBoolean(KEY_MANUAL_MODE, manual).apply()
    }
}

/**
 * Shared in-process runtime state and 50-event ring-buffer diagnostic log for BT Call Guard.
 */
object BtCallGuardState {
    const val ACTION_STATE_CHANGED = "com.sahl.tools.BT_CALL_GUARD_CHANGED"

    val log = BtCallGuardLogic.DiagnosticLogBuffer(BtCallGuardLogic.MAX_LOG_EVENTS)

    @Volatile var isServiceRunning: Boolean = false
    @Volatile var isAutoArmedRunning: Boolean = false
    @Volatile var activeHeadsetName: String? = null

    fun recordAndNotify(ctx: Context, type: BtCallGuardLogic.EventType, detail: String = "") {
        log.record(type, detail)
        notifyChanged(ctx)
    }

    fun notifyChanged(ctx: Context) {
        try {
            ctx.sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(ctx.packageName))
        } catch (_: Throwable) {
        }
        try {
            TileService.requestListeningState(ctx, ComponentName(ctx, BtCallFixTileService::class.java))
        } catch (_: Throwable) {
        }
    }
}

/**
 * Shared Bluetooth audio helper used by BtCallGuardService, BtCallFixTileService, and BtCallGuardActivity.
 */
object BtAudioHelper {
    fun hasBluetoothConnectPermission(ctx: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    fun isBluetoothCommDevice(device: AudioDeviceInfo?): Boolean {
        if (device == null) return false
        return when (device.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_HEARING_AID,
            -> true
            else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    fun findAvailableBluetoothCommDevice(am: AudioManager): AudioDeviceInfo? {
        val devices = try {
            am.availableCommunicationDevices
        } catch (_: Throwable) {
            emptyList()
        }
        // Prefer classic SCO headset, then BLE headset, then hearing aid
        return devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_HEARING_AID }
    }

    fun connectedHeadsetLabel(ctx: Context): String? {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return BtCallGuardPrefs.boundName(ctx)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val dev = findAvailableBluetoothCommDevice(am)
            val name = dev?.productName?.toString()?.trim()
            if (!name.isNullOrEmpty()) return name
        }
        return BtCallGuardState.activeHeadsetName ?: BtCallGuardPrefs.boundName(ctx)
    }

    @SuppressLint("MissingPermission")
    fun isAnyBluetoothHeadsetConnected(ctx: Context): Boolean {
        val am = ctx.getSystemService(AudioManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && am != null) {
            if (findAvailableBluetoothCommDevice(am) != null) return true
        }
        if (!hasBluetoothConnectPermission(ctx)) return false
        return try {
            val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
                ?: BluetoothAdapter.getDefaultAdapter()
            adapter?.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Bounces communication audio cleanly to Bluetooth (used by Quick Settings tile and 1-tap Fix button).
     * Returns the target headset name if a Bluetooth headset was found and bounce was scheduled, or null if none.
     */
    @Suppress("DEPRECATION")
    fun bounceCommunicationToBluetooth(
        ctx: Context,
        handler: Handler,
        onComplete: ((Boolean, String?) -> Unit)? = null,
    ): String? {
        val am = ctx.getSystemService(AudioManager::class.java) ?: run {
            onComplete?.invoke(false, null)
            return null
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val btDevice = findAvailableBluetoothCommDevice(am)
            if (btDevice == null) {
                onComplete?.invoke(false, null)
                return null
            }
            val label = btDevice.productName?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
                ?: BtCallGuardPrefs.boundName(ctx)
                ?: ctx.getString(R.string.bt_headset_generic)
            try {
                am.clearCommunicationDevice()
            } catch (_: Throwable) {
            }
            handler.postDelayed({
                val fresh = findAvailableBluetoothCommDevice(am) ?: btDevice
                val ok = try {
                    am.setCommunicationDevice(fresh)
                } catch (_: Throwable) {
                    false
                }
                BtCallGuardState.activeHeadsetName = label
                BtCallGuardState.recordAndNotify(
                    ctx,
                    BtCallGuardLogic.EventType.MANUAL_TILE_BOUNCE,
                    if (ok) label else "$label (failed)",
                )
                onComplete?.invoke(ok, label)
            }, 250L)
            return label
        } else {
            if (!isAnyBluetoothHeadsetConnected(ctx)) {
                onComplete?.invoke(false, null)
                return null
            }
            val label = BtCallGuardPrefs.boundName(ctx) ?: ctx.getString(R.string.bt_headset_generic)
            try {
                am.stopBluetoothSco()
                am.isBluetoothScoOn = false
            } catch (_: Throwable) {
            }
            handler.postDelayed({
                val ok = try {
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                    true
                } catch (_: Throwable) {
                    false
                }
                BtCallGuardState.activeHeadsetName = label
                BtCallGuardState.recordAndNotify(
                    ctx,
                    BtCallGuardLogic.EventType.MANUAL_TILE_BOUNCE,
                    if (ok) label else "$label (failed)",
                )
                onComplete?.invoke(ok, label)
            }, 250L)
            return label
        }
    }
}

/**
 * Passive foreground service (zero polling loops) that listens to Android audio/Bluetooth callbacks
 * and performs bounded VoIP recovery when audio drops off a connected Bluetooth headset during
 * MODE_IN_COMMUNICATION (Google Meet / WhatsApp / Teams).
 */
class BtCallGuardService : Service() {

    companion object {
        const val ACTION_AUTO_START = "com.sahl.tools.bt.ACTION_AUTO_START"
        const val ACTION_MANUAL_START = "com.sahl.tools.bt.ACTION_MANUAL_START"
        const val ACTION_STOP = "com.sahl.tools.bt.ACTION_STOP"
        const val EXTRA_HEADSET_NAME = "headset_name"

        private const val CHANNEL_ID = "bt_call_guard"
        private const val NOTIF_ID = 44
        private const val REQ_OPEN = 4401
        private const val REQ_STOP = 4402

        fun startAuto(ctx: Context, headsetName: String? = null) {
            val i = Intent(ctx, BtCallGuardService::class.java)
                .setAction(ACTION_AUTO_START)
                .apply { if (!headsetName.isNullOrBlank()) putExtra(EXTRA_HEADSET_NAME, headsetName) }
            try {
                ctx.startForegroundService(i)
            } catch (_: Throwable) {
            }
        }

        fun startManual(ctx: Context) {
            BtCallGuardPrefs.setManualMode(ctx, true)
            val i = Intent(ctx, BtCallGuardService::class.java).setAction(ACTION_MANUAL_START)
            try {
                ctx.startForegroundService(i)
            } catch (_: Throwable) {
            }
        }

        fun stop(ctx: Context) {
            BtCallGuardPrefs.setManualMode(ctx, false)
            try {
                ctx.stopService(Intent(ctx, BtCallGuardService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val recoveryController = BtCallGuardLogic.RecoveryController()
    private lateinit var audioManager: AudioManager

    private var hfpConnected: Boolean = true
    private var a2dpConnected: Boolean = false
    private var pendingRecovery: Runnable? = null
    private var commListenerRegistered = false
    private var receiverRegistered = false

    private var commDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? = null

    private val btReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                    // On API 31+, OnCommunicationDeviceChangedListener is the authoritative callback;
                    // firing both on the same SCO drop burns both bounded retries on a single drop.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && commListenerRegistered) {
                        return
                    }
                    val state = intent.getIntExtra(
                        AudioManager.EXTRA_SCO_AUDIO_STATE,
                        AudioManager.SCO_AUDIO_STATE_ERROR,
                    )
                    if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                        recoveryController.onBluetoothRestored()
                        cancelPendingRecovery()
                    } else if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) {
                        handlePotentialDrop(source = "SCO disconnected")
                    }
                }

                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
                    val devName = extractDeviceName(intent)
                    when (state) {
                        BluetoothProfile.STATE_CONNECTED -> {
                            hfpConnected = true
                            if (!devName.isNullOrBlank()) {
                                BtCallGuardState.activeHeadsetName = devName
                                updateNotification()
                            }
                            BtCallGuardState.notifyChanged(this@BtCallGuardService)
                        }
                        BluetoothProfile.STATE_DISCONNECTED -> {
                            hfpConnected = false
                            cancelPendingRecovery()
                            recoveryController.onCallEnded()
                            val detail = devName ?: BtCallGuardState.activeHeadsetName.orEmpty()
                            if (a2dpConnected) {
                                BtCallGuardState.recordAndNotify(
                                    this@BtCallGuardService,
                                    BtCallGuardLogic.EventType.A2DP_ACTIVE_HFP_DROPPED,
                                    detail,
                                )
                            } else {
                                BtCallGuardState.recordAndNotify(
                                    this@BtCallGuardService,
                                    BtCallGuardLogic.EventType.FULL_HFP_DISCONNECT,
                                    detail,
                                )
                            }
                        }
                    }
                }

                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
                    val devName = extractDeviceName(intent)
                    a2dpConnected = (state == BluetoothProfile.STATE_CONNECTED)
                    if (a2dpConnected && !hfpConnected && audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                        BtCallGuardState.recordAndNotify(
                            this@BtCallGuardService,
                            BtCallGuardLogic.EventType.A2DP_ACTIVE_HFP_DROPPED,
                            devName ?: BtCallGuardState.activeHeadsetName.orEmpty(),
                        )
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun extractDeviceName(intent: Intent): String? {
        if (!BtAudioHelper.hasBluetoothConnectPermission(this)) return null
        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        return try {
            device?.name?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)
        hfpConnected = BtAudioHelper.isAnyBluetoothHeadsetConnected(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            BtCallGuardPrefs.setManualMode(this, false)
            stopSelf()
            return START_NOT_STICKY
        }

        val isAuto = when (intent?.action) {
            ACTION_AUTO_START -> true
            ACTION_MANUAL_START -> false
            else -> !BtCallGuardPrefs.isManualMode(this)
        }
        val extraName = intent?.getStringExtra(EXTRA_HEADSET_NAME)?.trim()?.takeIf { it.isNotEmpty() }
        if (extraName != null) {
            BtCallGuardState.activeHeadsetName = extraName
        } else if (BtCallGuardState.activeHeadsetName == null) {
            BtCallGuardState.activeHeadsetName = BtAudioHelper.connectedHeadsetLabel(this)
        }

        if (!startForegroundSafe()) {
            stopSelf()
            return START_NOT_STICKY
        }

        val wasRunning = BtCallGuardState.isServiceRunning
        BtCallGuardState.isServiceRunning = true
        BtCallGuardState.isAutoArmedRunning = isAuto
        if (intent?.action == ACTION_MANUAL_START) {
            BtCallGuardPrefs.setManualMode(this, true)
        } else if (intent?.action == ACTION_AUTO_START) {
            BtCallGuardPrefs.setManualMode(this, false)
        }

        registerPassiveListeners()
        if (!wasRunning) {
            val label = BtCallGuardState.activeHeadsetName ?: BtCallGuardPrefs.boundName(this).orEmpty()
            BtCallGuardState.recordAndNotify(
                this,
                if (isAuto) BtCallGuardLogic.EventType.AUTO_ARM_STARTED else BtCallGuardLogic.EventType.SERVICE_STARTED,
                label,
            )
        } else {
            updateNotification()
            BtCallGuardState.notifyChanged(this)
        }

        return START_STICKY
    }

    private fun startForegroundSafe(): Boolean {
        val nm = getSystemService(NotificationManager::class.java) ?: return false
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.bt_notif_channel),
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
            }
        )
        val notif = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildNotification(): Notification {
        val openPending = PendingIntent.getActivity(
            this,
            REQ_OPEN,
            Intent(this, BtCallGuardActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopPending = PendingIntent.getService(
            this,
            REQ_STOP,
            Intent(this, BtCallGuardService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val headset = BtCallGuardState.activeHeadsetName ?: BtCallGuardPrefs.boundName(this)
        val body = if (!headset.isNullOrBlank()) {
            getString(R.string.bt_notif_body_headset, headset)
        } else {
            getString(R.string.bt_notif_body_standby)
        }
        return SahlNotif.apply(this, Notification.Builder(this, CHANNEL_ID))
            .setSmallIcon(R.drawable.ic_sahl_notif_bt)
            .setContentTitle(getString(R.string.bt_notif_title))
            .setContentText(body)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stopPending).build())
            .build()
    }

    private fun updateNotification() {
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }

    private fun registerPassiveListeners() {
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(btReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(btReceiver, filter)
            }
            receiverRegistered = true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !commListenerRegistered) {
            val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                onCommunicationDeviceChangedApi31(device)
            }
            commDeviceListener = listener
            try {
                audioManager.addOnCommunicationDeviceChangedListener(mainExecutor, listener)
                commListenerRegistered = true
            } catch (_: Throwable) {
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun onCommunicationDeviceChangedApi31(device: AudioDeviceInfo?) {
        if (BtAudioHelper.isBluetoothCommDevice(device)) {
            recoveryController.onBluetoothRestored()
            cancelPendingRecovery()
            val name = device?.productName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            if (name != null) {
                BtCallGuardState.activeHeadsetName = name
                updateNotification()
            }
            return
        }
        // Respect explicit manual Speakerphone selection (TYPE_BUILTIN_SPEAKER) while HFP is healthy;
        // silent VoIP/WhatsApp SCO drops typically fall back to null or earpiece rather than speakerphone.
        val manualSpeaker = device?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        val droppedTo = device?.productName?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: "non-BT"
        handlePotentialDrop(source = "comm device -> $droppedTo", userManuallySwitchedAway = manualSpeaker)
    }

    private fun handlePotentialDrop(source: String, userManuallySwitchedAway: Boolean = false) {
        val mode = audioManager.mode
        val currentIsBt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BtAudioHelper.isBluetoothCommDevice(audioManager.communicationDevice)
        } else {
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn
        }
        val availableBt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BtAudioHelper.findAvailableBluetoothCommDevice(audioManager) != null
        } else {
            BtAudioHelper.isAnyBluetoothHeadsetConnected(this)
        }

        val decision = recoveryController.evaluateDrop(
            audioMode = mode,
            isCurrentDeviceBluetooth = currentIsBt,
            hasAvailableBtHeadset = availableBt,
            isHfpConnected = hfpConnected,
            userManuallySwitchedAway = userManuallySwitchedAway,
            nowMs = System.currentTimeMillis(),
        )

        if (!decision.shouldRecover) {
            if (mode == AudioManager.MODE_IN_COMMUNICATION &&
                decision.skipReason != BtCallGuardLogic.SkipReason.ALREADY_ON_BLUETOOTH
            ) {
                BtCallGuardState.recordAndNotify(
                    this,
                    BtCallGuardLogic.EventType.RECOVERY_SKIPPED,
                    "${decision.skipReason?.name ?: "SKIP"} ($source)",
                )
            }
            return
        }

        BtCallGuardState.recordAndNotify(
            this,
            BtCallGuardLogic.EventType.SCO_DROPPED_HFP_CONNECTED,
            "$source · retry #${decision.attemptNumber} in ${decision.delayMs}ms",
        )

        cancelPendingRecovery()
        val task = Runnable {
            executeBoundedRecovery(decision.attemptNumber)
        }
        pendingRecovery = task
        handler.postDelayed(task, decision.delayMs)
    }

    @Suppress("DEPRECATION")
    private fun executeBoundedRecovery(attemptNumber: Int) {
        pendingRecovery = null
        if (audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
            recoveryController.onCallEnded()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (BtAudioHelper.isBluetoothCommDevice(audioManager.communicationDevice)) {
                recoveryController.onBluetoothRestored()
                return
            }
            val btDevice = BtAudioHelper.findAvailableBluetoothCommDevice(audioManager) ?: return
            val ok = try {
                audioManager.setCommunicationDevice(btDevice)
            } catch (_: Throwable) {
                false
            }
            val label = btDevice.productName?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
                ?: BtCallGuardState.activeHeadsetName
                ?: getString(R.string.bt_headset_generic)
            BtCallGuardState.recordAndNotify(
                this,
                BtCallGuardLogic.EventType.AUTO_REROUTED_BT,
                "$label (#$attemptNumber${if (ok) "" else " failed"})",
            )
        } else {
            if (audioManager.isBluetoothScoOn) {
                recoveryController.onBluetoothRestored()
                return
            }
            if (!BtAudioHelper.isAnyBluetoothHeadsetConnected(this)) return
            val ok = try {
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
                true
            } catch (_: Throwable) {
                false
            }
            val label = BtCallGuardState.activeHeadsetName ?: getString(R.string.bt_headset_generic)
            BtCallGuardState.recordAndNotify(
                this,
                BtCallGuardLogic.EventType.AUTO_REROUTED_BT,
                "$label (#$attemptNumber${if (ok) "" else " failed"})",
            )
        }
    }

    private fun cancelPendingRecovery() {
        pendingRecovery?.let { handler.removeCallbacks(it) }
        pendingRecovery = null
    }

    override fun onDestroy() {
        cancelPendingRecovery()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && commListenerRegistered) {
            commDeviceListener?.let {
                try {
                    audioManager.removeOnCommunicationDeviceChangedListener(it)
                } catch (_: Throwable) {
                }
            }
            commListenerRegistered = false
        }
        if (receiverRegistered) {
            try {
                unregisterReceiver(btReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
        val wasAuto = BtCallGuardState.isAutoArmedRunning
        BtCallGuardState.isServiceRunning = false
        BtCallGuardState.isAutoArmedRunning = false
        BtCallGuardState.recordAndNotify(
            this,
            if (wasAuto) BtCallGuardLogic.EventType.AUTO_ARM_STOPPED else BtCallGuardLogic.EventType.SERVICE_STOPPED,
            BtCallGuardState.activeHeadsetName.orEmpty(),
        )
        super.onDestroy()
    }
}
