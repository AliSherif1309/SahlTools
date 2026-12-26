package com.sahl.tools

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/**
 * UI screen for BT Call Guard:
 * - Zero-Effort Automatic Mode via CompanionDeviceManager (API 31+)
 * - Manual ON/OFF fallback (API 30 or unbound headsets)
 * - 1-Tap Quick Settings Tile & mid-call audio bounce
 * - Battery Optimization / Background Setup status row (Honor / MagicOS safe)
 * - 50-event ring-buffer diagnostic log with 1-tap Copy
 */
class BtCallGuardActivity : Activity() {

    companion object {
        private const val REQ_BT_CONNECT = 4410
        private const val REQ_COMPANION_SELECT = 4411
        private const val COLOR_AMBER = 0xFFD49B1A.toInt()
    }

    private enum class PendingPermAction { NONE, PAIR_HEADSET, MANUAL_START, FIX_NOW }

    private val handler = Handler(Looper.getMainLooper())
    private var pendingPermAction = PendingPermAction.NONE
    private var receiverRegistered = false
    private var pendingSelectedMac: String? = null
    private var pendingSelectedName: String? = null
    private var lastCompletedBindingKey: String? = null
    private var lastCompletedBindingAtMs: Long = 0L
    private var activePickerDialog: Dialog? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { activePickerDialog?.dismiss() } catch (_: Throwable) {}
        activePickerDialog = null
        super.onDestroy()
    }

    // Hero / Auto-Arm views
    private lateinit var heroStatusTitle: TextView
    private lateinit var heroStatusSub: TextView
    private lateinit var heroStatusBadge: TextView
    private lateinit var pairedBox: LinearLayout
    private lateinit var pairedNameTv: TextView
    private lateinit var pairedMacTv: TextView
    private lateinit var pairBtn: Button
    private lateinit var removeBtn: Button
    private lateinit var autoNoteTv: TextView

    // Manual fallback custom pill toggle views
    private lateinit var manualToggleTrack: FrameLayout
    private lateinit var manualToggleThumb: View
    private lateinit var manualStateTv: TextView

    // Battery optimization views
    private lateinit var batteryBadge: TextView
    private lateinit var batteryFixBtn: Button

    // Diagnostic log views
    private lateinit var logCountTv: TextView
    private lateinit var logBodyTv: TextView
    private lateinit var copyLogBtn: Button
    private lateinit var clearLogBtn: Button

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.bg))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }

        // Top header with crisp 24dp vector badge
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        headerRow.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_bt_headset)
                background = rounded(R.color.emerald, 14)
                setPadding(dp(9), dp(9), dp(9), dp(9))
            },
            LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(12) }
        )
        headerRow.addView(
            label(getString(R.string.bt_t), 24f, R.color.emerald, true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        col.addView(headerRow)
        col.addView(
            label(getString(R.string.bt_subtitle), 14f, R.color.sub).apply {
                setPadding(0, 0, 0, dp(14))
            }
        )

        col.addSpaced(buildAutoArmCard())
        col.addSpaced(buildManualAndTileCard())
        col.addSpaced(buildBatteryCard())
        col.addSpaced(buildDiagnosticLogCard())

        val sv = ScrollView(this).apply {
            clipToPadding = false
            addView(col)
        }
        root.addView(sv, LinearLayout.LayoutParams(-1, -1))
        setContentView(root)
        sv.applySafeInsets(includeIme = true)

        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        if (!receiverRegistered) {
            val f = IntentFilter(BtCallGuardState.ACTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(stateReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(stateReceiver, f)
            }
            receiverRegistered = true
        }
        refreshUi()
    }

    override fun onPause() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(stateReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
        super.onPause()
    }

    private fun buildAutoArmCard(): LinearLayout {
        val c = card().apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(getColor(R.color.card))
                setStroke(dp(1), getColor(R.color.gold))
            }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        heroStatusTitle = label("", 17f, R.color.text, true)
        heroStatusSub = label("", 13f, R.color.sub).apply { setPadding(0, dp(2), 0, 0) }
        titleCol.addView(heroStatusTitle)
        titleCol.addView(heroStatusSub)
        topRow.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })

        heroStatusBadge = label("", 11.5f, R.color.card, true).apply {
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        topRow.addView(heroStatusBadge, LinearLayout.LayoutParams(-2, -2))
        c.addView(topRow)

        // Bound headset info box
        pairedBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(getColor(R.color.tonal))
                setStroke(dp(1), getColor(R.color.line))
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
        }
        pairedBox.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_bt_headset)
                setColorFilter(getColor(R.color.emerald))
            },
            LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10) }
        )
        val pairedTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pairedNameTv = label("", 14.5f, R.color.text, true)
        pairedMacTv = label("", 12f, R.color.sub)
        pairedTextCol.addView(pairedNameTv)
        pairedTextCol.addView(pairedMacTv)
        pairedBox.addView(pairedTextCol, LinearLayout.LayoutParams(0, -2, 1f))
        c.addView(pairedBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        autoNoteTv = label(getString(R.string.bt_auto_desc), 13f, R.color.sub).apply {
            setPadding(0, dp(10), 0, dp(12))
        }
        c.addView(autoNoteTv)

        // Primary emerald CTA: Pair Headset for Auto-Guard
        pairBtn = sahlButton(getString(R.string.bt_pair_auto), SahlButtonStyle.PRIMARY) {
            startHeadsetPairingFlow()
        }
        removeBtn = sahlButton(getString(R.string.bt_remove_headset), SahlButtonStyle.OUTLINED) {
            confirmRemoveHeadset()
        }
        c.addView(pairBtn, LinearLayout.LayoutParams(-1, -2))
        c.addView(removeBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        return c
    }

    private fun buildManualAndTileCard(): LinearLayout {
        val c = card()
        c.addView(label(getString(R.string.bt_manual_section), 16f, R.color.emerald, true))
        c.addView(
            label(getString(R.string.bt_manual_desc), 13f, R.color.sub).apply {
                setPadding(0, dp(4), 0, dp(12))
            }
        )

        // Custom Sahl emerald pill toggle row (zero stock Switch)
        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(getColor(R.color.bg))
                setStroke(dp(1), getColor(R.color.line))
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener { onManualToggleTapped() }
        }
        val toggleTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        toggleTextCol.addView(label(getString(R.string.bt_manual_toggle_title), 14.5f, R.color.text, true))
        manualStateTv = label("", 12.5f, R.color.sub)
        toggleTextCol.addView(manualStateTv)
        toggleRow.addView(toggleTextCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(12) })

        manualToggleThumb = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            elevation = dp(2).toFloat()
        }
        manualToggleTrack = FrameLayout(this).apply {
            setPadding(dp(3), dp(3), dp(3), dp(3))
            addView(manualToggleThumb, FrameLayout.LayoutParams(dp(22), dp(22)))
        }
        toggleRow.addView(manualToggleTrack, LinearLayout.LayoutParams(dp(50), dp(28)))
        c.addView(toggleRow, LinearLayout.LayoutParams(-1, -2))

        val fixBtn = sahlButton(getString(R.string.bt_fix_now), SahlButtonStyle.TONAL) {
            triggerManualBounce()
        }
        val tileBtn = sahlButton(getString(R.string.add_tile), SahlButtonStyle.TONAL) {
            addQuickTile(BtCallFixTileService::class.java, R.string.bt_tile_label, R.drawable.ic_bt_headset)
        }
        c.addView(
            row(fixBtn, tileBtn).apply { setPadding(0, dp(12), 0, 0) },
            LinearLayout.LayoutParams(-1, -2)
        )
        return c
    }

    private fun buildBatteryCard(): LinearLayout {
        val c = card()
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_shield)
                setColorFilter(getColor(R.color.emerald))
            },
            LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(10) }
        )
        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        textCol.addView(label(getString(R.string.bt_battery_title), 15.5f, R.color.text, true))
        textCol.addView(
            label(getString(R.string.bt_battery_desc), 12.5f, R.color.sub).apply {
                setPadding(0, dp(2), 0, 0)
            }
        )
        topRow.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })

        batteryBadge = label("", 11.5f, R.color.card, true).apply {
            setTextColor(Color.WHITE)
            setPadding(dp(9), dp(4), dp(9), dp(4))
        }
        topRow.addView(batteryBadge, LinearLayout.LayoutParams(-2, -2))
        c.addView(topRow)

        batteryFixBtn = sahlButton(getString(R.string.bt_battery_btn), SahlButtonStyle.TONAL) {
            openBatterySettings()
        }
        c.addView(batteryFixBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        return c
    }

    private fun buildDiagnosticLogCard(): LinearLayout {
        val c = card()
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            label(getString(R.string.bt_log_title), 16f, R.color.emerald, true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        logCountTv = label("", 12.5f, R.color.sub, true)
        headerRow.addView(logCountTv, LinearLayout.LayoutParams(-2, -2))
        c.addView(headerRow)

        logBodyTv = TextView(this).apply {
            textSize = 12f
            setTextColor(getColor(R.color.text))
            typeface = Typeface.MONOSPACE
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(getColor(R.color.bg))
                setStroke(dp(1), getColor(R.color.line))
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextIsSelectable(true)
        }
        c.addView(logBodyTv, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        copyLogBtn = sahlButton(getString(R.string.bt_copy_log), SahlButtonStyle.TONAL) {
            val formatted = BtCallGuardState.log.formatLog(
                header = "Sahl Tools — BT Call Guard (${Build.MANUFACTURER} ${Build.MODEL}, API ${Build.VERSION.SDK_INT})"
            )
            if (formatted.isBlank()) {
                Toast.makeText(this, R.string.bt_log_empty, Toast.LENGTH_SHORT).show()
            } else {
                copy(formatted)
            }
        }
        clearLogBtn = sahlButton(getString(R.string.bt_clear_log), SahlButtonStyle.TEXT) {
            BtCallGuardState.log.clear()
            refreshUi()
        }
        c.addView(
            row(copyLogBtn, clearLogBtn).apply { setPadding(0, dp(10), 0, 0) },
            LinearLayout.LayoutParams(-1, -2)
        )
        return c
    }

    private fun refreshUi() {
        val supportsAuto = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val boundMac = BtCallGuardPrefs.boundMac(this)
        val boundName = BtCallGuardPrefs.boundName(this)
        val running = BtCallGuardState.isServiceRunning
        val autoRunning = running && BtCallGuardState.isAutoArmedRunning

        // Hero status
        when {
            autoRunning -> {
                heroStatusTitle.text = getString(R.string.bt_status_auto_active)
                heroStatusSub.text = getString(
                    R.string.bt_status_auto_active_sub,
                    BtCallGuardState.activeHeadsetName ?: boundName ?: getString(R.string.bt_headset_generic),
                )
                styleBadge(heroStatusBadge, getString(R.string.bt_badge_active), getColor(R.color.ok))
            }
            running -> {
                heroStatusTitle.text = getString(R.string.bt_status_manual_active)
                heroStatusSub.text = getString(R.string.bt_status_manual_active_sub)
                styleBadge(heroStatusBadge, getString(R.string.bt_badge_active), getColor(R.color.ok))
            }
            boundMac != null && supportsAuto -> {
                heroStatusTitle.text = getString(R.string.bt_status_armed_idle)
                heroStatusSub.text = getString(
                    R.string.bt_status_armed_idle_sub,
                    boundName ?: getString(R.string.bt_headset_generic),
                )
                styleBadge(heroStatusBadge, getString(R.string.bt_badge_armed), getColor(R.color.emerald))
            }
            else -> {
                heroStatusTitle.text = getString(R.string.bt_status_off)
                heroStatusSub.text = getString(
                    if (supportsAuto) R.string.bt_status_off_sub else R.string.bt_auto_api31_note
                )
                styleBadge(heroStatusBadge, getString(R.string.bt_badge_off), getColor(R.color.sub))
            }
        }

        // Bound headset info
        if (boundMac != null && supportsAuto) {
            pairedBox.visibility = View.VISIBLE
            pairedNameTv.text = boundName ?: getString(R.string.bt_headset_generic)
            pairedMacTv.text = boundMac
            pairBtn.text = getString(R.string.bt_change_headset)
            removeBtn.visibility = View.VISIBLE
        } else {
            pairedBox.visibility = View.GONE
            pairBtn.text = getString(R.string.bt_pair_auto)
            removeBtn.visibility = View.GONE
        }
        pairBtn.visibility = if (supportsAuto) View.VISIBLE else View.GONE
        autoNoteTv.text = getString(if (supportsAuto) R.string.bt_auto_desc else R.string.bt_auto_api31_note)

        // Custom pill toggle state
        stylePillToggle(running)
        manualStateTv.text = getString(if (running) R.string.bt_manual_on else R.string.bt_manual_off)

        // Battery optimization row
        val pm = getSystemService(PowerManager::class.java)
        val batteryExempt = try {
            pm?.isIgnoringBatteryOptimizations(packageName) == true
        } catch (_: Throwable) {
            false
        }
        styleBadge(
            batteryBadge,
            getString(if (batteryExempt) R.string.bt_battery_ok else R.string.bt_battery_needs_setup),
            if (batteryExempt) getColor(R.color.ok) else COLOR_AMBER,
        )

        // Diagnostic log
        val count = BtCallGuardState.log.size()
        logCountTv.text = getString(R.string.bt_log_count, count, BtCallGuardLogic.MAX_LOG_EVENTS)
        val formatted = BtCallGuardState.log.formatLog()
        logBodyTv.text = if (formatted.isBlank()) getString(R.string.bt_log_empty) else formatted
        clearLogBtn.visibility = if (count > 0) View.VISIBLE else View.GONE
    }

    private fun styleBadge(tv: TextView, text: String, bgColor: Int) {
        tv.text = text
        tv.background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(bgColor)
        }
    }

    private fun stylePillToggle(checked: Boolean) {
        manualToggleTrack.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(getColor(if (checked) R.color.emerald else R.color.line))
        }
        val lp = manualToggleThumb.layoutParams as FrameLayout.LayoutParams
        lp.gravity = if (checked) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL
        manualToggleThumb.layoutParams = lp
    }

    private fun ensureBluetoothPermission(action: PendingPermAction): Boolean {
        if (BtAudioHelper.hasBluetoothConnectPermission(this)) return true
        pendingPermAction = action
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT_CONNECT)
        }
        return false
    }

    private fun startHeadsetPairingFlow() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            Toast.makeText(this, R.string.bt_auto_api31_note, Toast.LENGTH_LONG).show()
            return
        }
        if (!ensureBluetoothPermission(PendingPermAction.PAIR_HEADSET)) return

        val cdm = getSystemService(CompanionDeviceManager::class.java)
        if (cdm == null) {
            Toast.makeText(this, R.string.bt_pair_unsupported, Toast.LENGTH_LONG).show()
            return
        }

        showPairedHeadsetBottomSheet()
    }

    @SuppressLint("MissingPermission")
    private fun readBondedDeviceCandidates(): Pair<List<BtCallGuardLogic.BondedDeviceCandidate>, Map<String, BluetoothDevice>> {
        val btManager = getSystemService(BluetoothManager::class.java)
        val bonded = try {
            btManager?.adapter?.bondedDevices?.toList().orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        if (bonded.isEmpty()) return emptyList<BtCallGuardLogic.BondedDeviceCandidate>() to emptyMap()

        val am = getSystemService(AudioManager::class.java)
        val commMacs = HashSet<String>()
        val commNames = HashSet<String>()
        val connectedAudioMacs = HashSet<String>()
        val connectedAudioNames = HashSet<String>()

        if (am != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commDevices = try {
                    am.availableCommunicationDevices
                } catch (_: Throwable) {
                    emptyList()
                }
                for (info in commDevices) {
                    if (!BtAudioHelper.isBluetoothCommDevice(info)) continue
                    BtCallGuardLogic.normalizeMac(info.address)?.takeIf { it != "00:00:00:00:00:00" }?.let {
                        commMacs.add(it)
                    }
                    info.productName?.toString()?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }?.let {
                        commNames.add(it)
                    }
                }
            }
            val outputs = try {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            } catch (_: Throwable) {
                emptyArray()
            }
            for (info in outputs) {
                val isBtAudio = info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    info.type == AudioDeviceInfo.TYPE_HEARING_AID ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                if (!isBtAudio) continue
                BtCallGuardLogic.normalizeMac(info.address)?.takeIf { it != "00:00:00:00:00:00" }?.let {
                    connectedAudioMacs.add(it)
                }
                info.productName?.toString()?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }?.let {
                    connectedAudioNames.add(it)
                }
            }
        }

        val candidates = ArrayList<BtCallGuardLogic.BondedDeviceCandidate>(bonded.size)
        val deviceMap = LinkedHashMap<String, BluetoothDevice>(bonded.size)

        for (device in bonded) {
            val mac = BtCallGuardLogic.normalizeMac(device.address) ?: continue
            deviceMap[mac] = device
            val alias = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) device.alias else null
            } catch (_: Throwable) {
                null
            }
            val name = try {
                device.name
            } catch (_: Throwable) {
                null
            }
            val isAudioClass = try {
                device.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO
            } catch (_: Throwable) {
                false
            }
            val aliasLower = alias?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
            val nameLower = name?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
            val inComm = mac in commMacs ||
                (aliasLower != null && aliasLower in commNames) ||
                (nameLower != null && nameLower in commNames)
            val connectedAudio = inComm ||
                mac in connectedAudioMacs ||
                (aliasLower != null && aliasLower in connectedAudioNames) ||
                (nameLower != null && nameLower in connectedAudioNames)

            candidates.add(
                BtCallGuardLogic.BondedDeviceCandidate(
                    macAddress = mac,
                    alias = alias,
                    name = name,
                    isAudioClass = isAudioClass,
                    isInAvailableCommDevices = inComm,
                    isConnectedAudio = connectedAudio,
                )
            )
        }
        return candidates to deviceMap
    }

    private fun showPairedHeadsetBottomSheet() {
        val genericLabel = getString(R.string.bt_headset_generic)
        val (candidates, deviceMap) = readBondedDeviceCandidates()
        val audioItems = BtCallGuardLogic.prepareBondedDevicesForPicker(
            candidates = candidates,
            includeNonAudio = false,
            fallbackLabel = genericLabel,
        )
        val allItems = BtCallGuardLogic.prepareBondedDevicesForPicker(
            candidates = candidates,
            includeNonAudio = true,
            fallbackLabel = genericLabel,
        )
        val hasHiddenNonAudio = allItems.size > audioItems.size

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val sheetRadius = dp(26).toFloat()
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(getColor(R.color.card))
                cornerRadii = floatArrayOf(sheetRadius, sheetRadius, sheetRadius, sheetRadius, 0f, 0f, 0f, 0f)
                setStroke(dp(1), getColor(R.color.line))
            }
            setPadding(dp(18), dp(12), dp(18), dp(22))
        }

        // Drag handle pill
        sheet.addView(
            View(this).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(3).toFloat()
                    setColor(getColor(R.color.line))
                }
            },
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        )

        sheet.addView(label(getString(R.string.bt_picker_title), 19f, R.color.emerald, true))
        sheet.addView(
            label(getString(R.string.bt_picker_subtitle), 13f, R.color.sub).apply {
                setPadding(0, dp(4), 0, dp(14))
            }
        )

        val listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val maxScrollHeight = (resources.displayMetrics.heightPixels * 0.52f).toInt().coerceAtLeast(dp(220))
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(maxScrollHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }.apply {
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(listContainer, ViewGroup.LayoutParams(-1, -2))
        }
        sheet.addView(scroll, LinearLayout.LayoutParams(-1, -2))

        var showAll = false
        var toggleBtn: Button? = null

        fun renderList() {
            listContainer.removeAllViews()
            val items = if (showAll) allItems else audioItems
            when {
                allItems.isEmpty() -> {
                    listContainer.addView(
                        label(getString(R.string.bt_picker_empty_all), 13.5f, R.color.sub).apply {
                            setPadding(dp(4), dp(6), dp(4), dp(14))
                        }
                    )
                    listContainer.addView(
                        sahlButton(getString(R.string.bt_picker_open_bt_settings), SahlButtonStyle.PRIMARY) {
                            dialog.dismiss()
                            try {
                                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                            } catch (_: Throwable) {
                            }
                        },
                        LinearLayout.LayoutParams(-1, -2)
                    )
                }
                items.isEmpty() -> {
                    listContainer.addView(
                        label(getString(R.string.bt_picker_empty_audio), 13.5f, R.color.sub).apply {
                            setPadding(dp(4), dp(6), dp(4), dp(10))
                        }
                    )
                }
                else -> {
                    for ((idx, item) in items.withIndex()) {
                        val rowBg = GradientDrawable().apply {
                            cornerRadius = dp(16).toFloat()
                            setColor(getColor(R.color.bg))
                            setStroke(dp(1), getColor(if (item.isConnected) R.color.emerald else R.color.line))
                        }
                        val rowMask = GradientDrawable().apply {
                            cornerRadius = dp(16).toFloat()
                            setColor(Color.WHITE)
                        }
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            background = RippleDrawable(ColorStateList.valueOf(getColor(R.color.ripple)), rowBg, rowMask)
                            setPadding(dp(12), dp(11), dp(12), dp(11))
                            setOnClickListener {
                                dialog.dismiss()
                                val btDevice = deviceMap[item.macAddress]
                                if (btDevice != null) {
                                    associateSelectedHeadset(btDevice, item.displayName)
                                } else {
                                    Toast.makeText(this@BtCallGuardActivity, R.string.bt_pair_failed, Toast.LENGTH_LONG).show()
                                }
                            }
                        }

                        row.addView(
                            ImageView(this).apply {
                                setImageResource(R.drawable.ic_bt_headset)
                                setColorFilter(getColor(if (item.isAudioHeadset) R.color.emerald else R.color.sub))
                            },
                            LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) }
                        )

                        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                        textCol.addView(
                            label(item.displayName, 15f, R.color.text, true).apply {
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            }
                        )
                        textCol.addView(
                            label(item.macAddress, 11.5f, R.color.sub).apply {
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                                setPadding(0, dp(2), 0, 0)
                            }
                        )
                        row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })

                        if (item.isConnected) {
                            val pill = label(getString(R.string.bt_picker_connected), 11f, R.color.card, true).apply {
                                setTextColor(Color.WHITE)
                                maxLines = 1
                                isSingleLine = true
                                setPadding(dp(9), dp(3), dp(9), dp(3))
                                background = GradientDrawable().apply {
                                    cornerRadius = dp(10).toFloat()
                                    setColor(getColor(R.color.ok))
                                }
                            }
                            row.addView(pill, LinearLayout.LayoutParams(-2, -2))
                        }

                        listContainer.addView(
                            row,
                            LinearLayout.LayoutParams(-1, -2).apply {
                                if (idx < items.lastIndex) bottomMargin = dp(8)
                            }
                        )
                    }
                }
            }
            toggleBtn?.text = getString(if (showAll) R.string.bt_picker_show_audio_only else R.string.bt_picker_show_all)
        }

        if (hasHiddenNonAudio) {
            toggleBtn = sahlButton(getString(R.string.bt_picker_show_all), SahlButtonStyle.TEXT) {
                showAll = !showAll
                renderList()
            }.apply {
                textSize = 13f
            }
            sheet.addView(
                toggleBtn,
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
            )
        }

        sheet.addView(
            sahlButton(getString(R.string.hub_cancel), SahlButtonStyle.OUTLINED) {
                dialog.dismiss()
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        )

        renderList()

        sheet.applySafeInsets()
        dialog.setContentView(sheet)
        dialog.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.BOTTOM)
            w.attributes = w.attributes.apply { windowAnimations = android.R.style.Animation_InputMethod }
        }
        try { activePickerDialog?.dismiss() } catch (_: Throwable) {}
        activePickerDialog = dialog
        dialog.setOnDismissListener { if (activePickerDialog === dialog) activePickerDialog = null }
        dialog.show()
    }

    @SuppressLint("MissingPermission")
    private fun associateSelectedHeadset(selectedDevice: BluetoothDevice, displayName: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val cdm = getSystemService(CompanionDeviceManager::class.java)
        if (cdm == null) {
            Toast.makeText(this, R.string.bt_pair_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        val selectedAddress = BtCallGuardLogic.normalizeMac(selectedDevice.address)
        if (selectedAddress == null) {
            Toast.makeText(this, R.string.bt_pair_failed, Toast.LENGTH_LONG).show()
            return
        }

        pendingSelectedMac = selectedAddress
        pendingSelectedName = displayName

        val requestBuilder = AssociationRequest.Builder()
            .setSingleDevice(true)

        val classicFilter = BluetoothDeviceFilter.Builder()
            .setAddress(selectedAddress)
            .build()
        requestBuilder.addDeviceFilter(classicFilter)

        val deviceType = try {
            selectedDevice.type
        } catch (_: Throwable) {
            BluetoothDevice.DEVICE_TYPE_UNKNOWN
        }
        if (deviceType == BluetoothDevice.DEVICE_TYPE_LE || deviceType == BluetoothDevice.DEVICE_TYPE_DUAL) {
            try {
                val scanFilter = ScanFilter.Builder()
                    .setDeviceAddress(selectedAddress)
                    .build()
                val leFilter = BluetoothLeDeviceFilter.Builder()
                    .setScanFilter(scanFilter)
                    .build()
                requestBuilder.addDeviceFilter(leFilter)
            } catch (_: Throwable) {
            }
        }

        val request = requestBuilder.build()

        val callback = object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) {
                launchIntentSender(intentSender)
            }

            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val mac = associationInfo.deviceMacAddress?.toString()
                    val name = associationInfo.displayName?.toString()
                    if (!mac.isNullOrBlank()) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                completeHeadsetBinding(mac, name, associationInfo.id)
                            }
                        }
                    }
                }
            }

            @Deprecated("Deprecated in Android 13; used on Android 12")
            @Suppress("DEPRECATION")
            override fun onDeviceFound(chooserLauncher: IntentSender) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !isFinishing && !isDestroyed) {
                    launchIntentSender(chooserLauncher)
                }
            }

            override fun onFailure(error: CharSequence?) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    pendingSelectedMac = null
                    pendingSelectedName = null
                    val msg = error?.toString()?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.bt_pair_failed)
                    Toast.makeText(this@BtCallGuardActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.associate(request, mainExecutor, callback)
            } else {
                @Suppress("DEPRECATION")
                cdm.associate(request, callback, handler)
            }
        } catch (_: Throwable) {
            pendingSelectedMac = null
            pendingSelectedName = null
            Toast.makeText(this, R.string.bt_pair_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun launchIntentSender(sender: IntentSender) {
        try {
            startIntentSenderForResult(sender, REQ_COMPANION_SELECT, null, 0, 0, 0)
        } catch (_: Throwable) {
            runOnUiThread {
                pendingSelectedMac = null
                pendingSelectedName = null
                Toast.makeText(this, R.string.bt_pair_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun lookupBondedDisplayName(mac: String): String? {
        if (!BtAudioHelper.hasBluetoothConnectPermission(this)) return null
        return try {
            val bonded = getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty()
            val match = bonded.firstOrNull { BtCallGuardLogic.normalizeMac(it.address) == mac } ?: return null
            val alias = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) match.alias else null
            alias?.trim()?.takeIf { it.isNotEmpty() } ?: match.name?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun completeHeadsetBinding(mac: String, name: String?, associationId: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val normalized = BtCallGuardLogic.normalizeMac(mac) ?: return

        // On Android 13+, both onAssociationCreated() and onActivityResult(REQ_COMPANION_SELECT)
        // fire for the same pairing flow; deduplicate the second call cleanly.
        val bindingKey = "$normalized:$associationId"
        val nowMs = System.currentTimeMillis()
        if (lastCompletedBindingKey == bindingKey && (nowMs - lastCompletedBindingAtMs) < 5_000L) {
            return
        }
        lastCompletedBindingKey = bindingKey
        lastCompletedBindingAtMs = nowMs

        val preferredName = if (pendingSelectedMac == normalized) pendingSelectedName else null
        pendingSelectedMac = null
        pendingSelectedName = null

        val resolvedName = BtCallGuardLogic.resolvePersistedHeadsetName(
            preferredName = preferredName ?: lookupBondedDisplayName(normalized),
            callbackName = name,
            macAddress = normalized,
            fallbackLabel = getString(R.string.bt_headset_generic),
        )

        // Clean up any previous bound headset (or stale duplicate CDM association) before binding
        val previousMac = BtCallGuardPrefs.boundMac(this)
        val previousAssocId = BtCallGuardPrefs.boundAssociationId(this)
        if (previousMac != null && (previousMac != normalized || (associationId >= 0 && previousAssocId >= 0 && previousAssocId != associationId))) {
            unbindCurrentHeadset(stopServiceIfAuto = false)
        }

        BtCallGuardPrefs.saveBoundHeadset(this, normalized, resolvedName, associationId)
        val cdm = getSystemService(CompanionDeviceManager::class.java)
        try {
            cdm?.startObservingDevicePresence(normalized)
        } catch (_: Throwable) {
        }

        // If the headset is already connected right now, arm the passive guard immediately
        if (BtAudioHelper.isAnyBluetoothHeadsetConnected(this) && !BtCallGuardState.isServiceRunning) {
            BtCallGuardService.startAuto(this, resolvedName)
        }
        Toast.makeText(
            this,
            getString(R.string.bt_pair_success, resolvedName),
            Toast.LENGTH_LONG,
        ).show()
        refreshUi()
    }

    private fun confirmRemoveHeadset() {
        val name = BtCallGuardPrefs.boundName(this) ?: BtCallGuardPrefs.boundMac(this) ?: return
        sahlDialog(
            getString(R.string.bt_remove_confirm_title),
            label(getString(R.string.bt_remove_confirm_body, name), 14f, R.color.sub),
            getString(R.string.hub_cancel) to { it.dismiss() },
            getString(R.string.bt_remove_headset) to { d ->
                d.dismiss()
                unbindCurrentHeadset(stopServiceIfAuto = true)
                Toast.makeText(this, R.string.bt_removed_toast, Toast.LENGTH_SHORT).show()
                refreshUi()
            },
        )
    }

    @Suppress("DEPRECATION")
    private fun unbindCurrentHeadset(stopServiceIfAuto: Boolean) {
        val mac = BtCallGuardPrefs.boundMac(this)
        val assocId = BtCallGuardPrefs.boundAssociationId(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cdm = getSystemService(CompanionDeviceManager::class.java)
            if (cdm != null && mac != null) {
                try {
                    cdm.stopObservingDevicePresence(mac)
                } catch (_: Throwable) {
                }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val matchId = if (assocId >= 0) assocId else {
                            cdm.myAssociations.firstOrNull {
                                BtCallGuardLogic.normalizeMac(it.deviceMacAddress?.toString()) == mac
                            }?.id ?: -1
                        }
                        if (matchId >= 0) cdm.disassociate(matchId)
                    } else {
                        cdm.disassociate(mac)
                    }
                } catch (_: Throwable) {
                }
            }
        }
        BtCallGuardPrefs.clearBoundHeadset(this)
        if (stopServiceIfAuto) {
            val controller = BtCallGuardLogic.AutoArmController(
                initialServiceRunning = BtCallGuardState.isServiceRunning,
                initialManualMode = BtCallGuardPrefs.isManualMode(this),
                initialHeadsetPresent = true,
            )
            if (controller.onUnbindHeadset() == BtCallGuardLogic.AutoArmAction.STOP_SERVICE) {
                BtCallGuardService.stop(this)
            }
        }
    }

    private fun onManualToggleTapped() {
        val running = BtCallGuardState.isServiceRunning
        if (running) {
            BtCallGuardService.stop(this)
            handler.postDelayed({ if (!isFinishing && !isDestroyed) refreshUi() }, 200L)
        } else {
            if (!ensureBluetoothPermission(PendingPermAction.MANUAL_START)) return
            BtCallGuardService.startManual(this)
            handler.postDelayed({ if (!isFinishing && !isDestroyed) refreshUi() }, 250L)
        }
    }

    private fun triggerManualBounce() {
        if (!ensureBluetoothPermission(PendingPermAction.FIX_NOW)) return
        val label = BtAudioHelper.bounceCommunicationToBluetooth(this, handler) { ok, name ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    val msg = if (ok) {
                        getString(R.string.bt_fix_done, name ?: getString(R.string.bt_headset_generic))
                    } else {
                        getString(R.string.bt_tile_no_headset)
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    refreshUi()
                }
            }
        }
        if (label == null) {
            Toast.makeText(this, R.string.bt_tile_no_headset, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openBatterySettings() {
        val intents = listOf(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        )
        for (i in intents) {
            try {
                startActivity(i)
                return
            } catch (_: Throwable) {
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_BT_CONNECT) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        val action = pendingPermAction
        pendingPermAction = PendingPermAction.NONE
        if (!granted) {
            Toast.makeText(this, R.string.bt_perm_required, Toast.LENGTH_LONG).show()
            refreshUi()
            return
        }
        when (action) {
            PendingPermAction.PAIR_HEADSET -> startHeadsetPairingFlow()
            PendingPermAction.MANUAL_START -> onManualToggleTapped()
            PendingPermAction.FIX_NOW -> triggerManualBounce()
            PendingPermAction.NONE -> refreshUi()
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_COMPANION_SELECT) return
        if (resultCode != RESULT_OK || data == null) {
            pendingSelectedMac = null
            pendingSelectedName = null
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val assoc = data.getParcelableExtra(
                CompanionDeviceManager.EXTRA_ASSOCIATION,
                AssociationInfo::class.java,
            )
            if (assoc != null) {
                val mac = assoc.deviceMacAddress?.toString()
                val name = assoc.displayName?.toString()
                if (!mac.isNullOrBlank()) {
                    completeHeadsetBinding(mac, name, assoc.id)
                    return
                }
            }
        }
        val btDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            data.getParcelableExtra(CompanionDeviceManager.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            data.getParcelableExtra(CompanionDeviceManager.EXTRA_DEVICE)
        }
        if (btDevice != null) {
            val mac = btDevice.address
            val name = try {
                if (BtAudioHelper.hasBluetoothConnectPermission(this)) {
                    val alias = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) btDevice.alias else null
                    alias?.trim()?.takeIf { it.isNotEmpty() } ?: btDevice.name
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
            if (!mac.isNullOrBlank()) {
                completeHeadsetBinding(mac, name, -1)
            }
        }
    }
}
