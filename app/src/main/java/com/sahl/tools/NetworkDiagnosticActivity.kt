package com.sahl.tools

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/**
 * UI screen for Network Diagnostic (Wi-Fi Tester) + Adaptive Local Wi-Fi Shield (Phase 2).
 */
class NetworkDiagnosticActivity : Activity() {

    companion object {
        const val EXTRA_AUTO_START_VPN = "auto_start_vpn"
        private const val REQ_VPN_CONSENT = 4201
        private const val REQ_POST_NOTIF = 4202
        private const val LIVE_APPLY_DEBOUNCE_MS = 350L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val engine = NetworkDiagnosticEngine()
    private lateinit var bypassController: LocalBypassController
    private var runJob: Job? = null
    private var timerJob: Job? = null
    private var liveApplyJob: Job? = null
    private var verifyJob: Job? = null
    private var isForeground = false

    private lateinit var verdictBanner: LinearLayout
    private lateinit var verdictTitle: TextView
    private lateinit var verdictAdvice: TextView
    private lateinit var applyFixBtn: TextView
    private lateinit var copyReportBtn: TextView

    // Wi-Fi Shield Card views
    private lateinit var shieldStatusLabel: TextView
    private lateinit var telemetryLabel: TextView
    private lateinit var shieldMasterSwitch: Switch
    private val presetChips = LinkedHashMap<NetShieldPreset, TextView>()
    private lateinit var swBlockQuic: Switch
    private lateinit var swCleanDns: Switch
    private lateinit var swSafeMtu: Switch
    private lateinit var swDpiBypass: Switch
    private lateinit var dpiPresetBtn: TextView
    private lateinit var dnsModeBtn: TextView
    private lateinit var splitModeBtn: TextView
    private lateinit var splitAppsBtn: TextView
    private lateinit var excludePushRow: LinearLayout
    private lateinit var swExcludePush: Switch
    private lateinit var swNotifyWifiConnect: Switch
    private lateinit var trustedWifiBtn: TextView
    private lateinit var verifyShieldBtn: TextView
    private lateinit var verifyPillsRow: LinearLayout

    private lateinit var domainInput: EditText
    private lateinit var runButton: TextView
    private lateinit var progressRow: LinearLayout
    private lateinit var progressText: TextView

    private data class CheckCardViews(
        val container: LinearLayout,
        val badge: TextView,
        val latency: TextView,
        val summary: TextView,
        val rawDetails: TextView,
        val expandHint: TextView,
        var expanded: Boolean = false,
    )

    private val cardViews = LinkedHashMap<CheckKind, CheckCardViews>()
    private var lastReportText: String = ""
    private var lastOrderedResults: List<DiagnosticCheckResult> = emptyList()
    private var lastVerdict: DiagnosticVerdict? = null
    private var pendingRecommendedConfig: WifiFixConfig? = null
    private var currentConfig: WifiFixConfig = WifiFixConfig()
    private var syncingShieldUi = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bypassController = LocalBypassControllerImpl(this)
        currentConfig = WifiFixPrefs.load(this)

        // Root wrapper handles system bar / cutout / IME insets so scrolled content never overlaps the status bar
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.bg))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }
        col.addView(label(getString(R.string.net_diag_t), 26f, R.color.emerald, true).apply {
            setPadding(0, 0, 0, dp(8))
        })
        col.addView(label(getString(R.string.net_diag_d), 14f, R.color.sub).apply {
            setPadding(0, 0, 0, dp(12))
        })

        // 1. Summary Verdict Banner (visible once diagnostic completes)
        verdictBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(16), dp(14), dp(16), dp(14))
            elevation = dp(3).toFloat()
        }
        verdictTitle = label("", 18f, R.color.card, true)
        verdictAdvice = label("", 14f, R.color.card).apply { setPadding(0, dp(6), 0, dp(10)) }
        val bannerActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        applyFixBtn = label(getString(R.string.wf_apply_fix), 14f, R.color.emerald_dark, true).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = rounded(R.color.gold, 16)
            setOnClickListener {
                if (!isEnabled) return@setOnClickListener
                val rec = pendingRecommendedConfig ?: return@setOnClickListener
                currentConfig = rec
                WifiFixPrefs.save(this@NetworkDiagnosticActivity, rec)
                syncShieldConfigUi()
                requestStartVpn()
            }
        }
        copyReportBtn = label(getString(R.string.net_diag_copy), 14f, R.color.card, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0x33000000)
                setStroke(dp(1), 0x88FFFFFF.toInt())
            }
            setOnClickListener {
                if (lastReportText.isNotBlank()) copy(lastReportText)
            }
        }
        bannerActions.addView(applyFixBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        bannerActions.addView(copyReportBtn, LinearLayout.LayoutParams(-2, -2))
        verdictBanner.addView(verdictTitle)
        verdictBanner.addView(verdictAdvice)
        verdictBanner.addView(bannerActions)
        col.addSpaced(verdictBanner)

        // 2. Compact Wi-Fi Shield Card (Phase 2 Local VpnService)
        col.addSpaced(buildWifiShieldCard())

        // 3. Target domain input + single-action Run Wi-Fi Check button
        val inputCard = card()
        inputCard.addView(label(getString(R.string.net_diag_target_label), 13f, R.color.sub, true))
        domainInput = EditText(this).apply {
            hint = NetworkDiagnosticEngine.DEFAULT_DOMAIN
            typeface = sahlFont()
            textSize = 15f
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(getColor(R.color.text))
            setHintTextColor(getColor(R.color.sub))
        }
        inputCard.addView(domainInput, LinearLayout.LayoutParams(-1, -2))

        runButton = label(getString(R.string.net_diag_run), 17f, R.color.card, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(13), 0, dp(13))
            background = rounded(R.color.emerald, 24)
            setOnClickListener { startCheck() }
        }
        inputCard.addView(runButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        progressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        val spinner = ProgressBar(this, null, android.R.attr.progressBarStyleSmall)
        progressText = label("", 13f, R.color.sub).apply { setPadding(dp(10), 0, 0, 0) }
        progressRow.addView(spinner)
        progressRow.addView(progressText)
        inputCard.addView(progressRow)
        col.addSpaced(inputCard)

        // 4. Diagnostic Check Cards
        for (kind in CheckKind.entries) {
            val views = buildCheckCard(kind)
            cardViews[kind] = views
            col.addSpaced(views.container)
        }

        val sv = ScrollView(this).apply {
            clipToPadding = false
            addView(col)
        }
        root.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        root.applySafeInsets(includeIme = true)

        syncShieldConfigUi()
        observeShieldState()

        if (WifiFixPrefs.isNotifyOnWifiConnect(this)) {
            WifiShieldPromptReceiver.syncCallback(this)
        }

        if (intent?.getBooleanExtra(EXTRA_AUTO_START_VPN, false) == true) {
            SahlNotif.cancelWifiShieldPrompt(this)
            requestStartVpn()
        }
    }

    private fun buildWifiShieldCard(): LinearLayout {
        val c = card()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(label(getString(R.string.wf_shield_title), 18f, R.color.text, true))
        shieldStatusLabel = label(getString(R.string.wf_state_off), 13f, R.color.sub)
        titleCol.addView(shieldStatusLabel)
        telemetryLabel = label("", 12f, R.color.emerald).apply {
            visibility = View.GONE
            setPadding(0, dp(2), 0, 0)
        }
        titleCol.addView(telemetryLabel)

        shieldMasterSwitch = Switch(this).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (syncingShieldUi) return@setOnCheckedChangeListener
                if (isChecked) requestStartVpn() else stopVpn()
            }
        }
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(shieldMasterSwitch)
        c.addView(header)

        // 3 One-Tap Presets
        val presetScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(8), 0, dp(4))
        }
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val presetDefs = listOf(
            NetShieldPreset.HOTEL_TRAVEL to R.string.wf_preset_hotel,
            NetShieldPreset.ADBLOCK_DAILY to R.string.wf_preset_adblock,
            NetShieldPreset.UNBLOCK_DPI to R.string.wf_preset_unblock,
        )
        for ((preset, labelRes) in presetDefs) {
            val chip = label(getString(labelRes), 12.5f, R.color.emerald, true).apply {
                setPadding(dp(11), dp(6), dp(11), dp(6))
                background = rounded(R.color.tonal, 14)
                setOnClickListener {
                    updateConfig(preset.applyTo(currentConfig))
                }
            }
            presetChips[preset] = chip
            presetRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }
        presetScroll.addView(presetRow)
        c.addView(presetScroll)

        // Verify Shield button + inline pass/fail pills (visible when Active)
        verifyShieldBtn = label(getString(R.string.wf_verify_btn), 12.5f, R.color.card, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = rounded(R.color.emerald, 14)
            visibility = View.GONE
            setOnClickListener { runVerifyShield() }
        }
        c.addView(verifyShieldBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4); bottomMargin = dp(2) })

        verifyPillsRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(4), 0, dp(4))
        }
        c.addView(verifyPillsRow)

        fun toggleRow(titleRes: Int, onChange: (Boolean) -> Unit): Pair<LinearLayout, Switch> {
            val sw = Switch(this).apply {
                setOnCheckedChangeListener { _, checked ->
                    if (!syncingShieldUi) onChange(checked)
                }
            }
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(2))
            }
            r.addView(label(getString(titleRes), 14f, R.color.text), LinearLayout.LayoutParams(0, -2, 1f))
            r.addView(sw)
            c.addView(r)
            return r to sw
        }

        swBlockQuic = toggleRow(R.string.wf_fix_quic) { updateConfig(currentConfig.copy(blockQuic = it)) }.second
        swCleanDns = toggleRow(R.string.wf_fix_dns) { updateConfig(currentConfig.copy(cleanDns = it)) }.second
        dnsModeBtn = label("", 12.5f, R.color.emerald, true).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rounded(R.color.tonal, 12)
            visibility = View.GONE
            setOnClickListener { showDnsPickerDialog() }
        }
        c.addView(dnsModeBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2); bottomMargin = dp(4) })
        swSafeMtu = toggleRow(R.string.wf_fix_mtu) { updateConfig(currentConfig.copy(safeMtu = it)) }.second
        swDpiBypass = toggleRow(R.string.wf_fix_dpi) { updateConfig(currentConfig.copy(dpiBypass = it)) }.second

        val chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(2))
        }
        dpiPresetBtn = label("", 12.5f, R.color.emerald, true).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rounded(R.color.tonal, 12)
            setOnClickListener {
                val next = when (currentConfig.dpiPreset) {
                    DpiPreset.STANDARD -> DpiPreset.AGGRESSIVE
                    DpiPreset.AGGRESSIVE -> DpiPreset.TLS_ONLY
                    DpiPreset.TLS_ONLY -> DpiPreset.STANDARD
                }
                updateConfig(currentConfig.copy(dpiPreset = next))
            }
        }
        splitModeBtn = label("", 12.5f, R.color.emerald, true).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rounded(R.color.tonal, 12)
            setOnClickListener {
                val next = if (currentConfig.splitTunnelMode == SplitTunnelMode.ALL_APPS) {
                    SplitTunnelMode.SELECTED_APPS
                } else {
                    SplitTunnelMode.ALL_APPS
                }
                updateConfig(currentConfig.copy(splitTunnelMode = next))
            }
        }
        splitAppsBtn = label(getString(R.string.wf_pick_apps), 12.5f, R.color.emerald, true).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rounded(R.color.tonal, 12)
            setOnClickListener { showSplitAppsDialog() }
        }
        chipsRow.addView(dpiPresetBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        chipsRow.addView(splitModeBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        chipsRow.addView(splitAppsBtn)
        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipsRow)
        }
        c.addView(chipsScroll, LinearLayout.LayoutParams(-1, -2))

        val (pushRow, pushSwitch) = toggleRow(R.string.wf_exclude_push) {
            updateConfig(currentConfig.copy(excludePushApps = it))
        }
        excludePushRow = pushRow
        swExcludePush = pushSwitch

        swNotifyWifiConnect = toggleRow(R.string.wf_notify_wifi_connect) { enabled ->
            WifiFixPrefs.setNotifyOnWifiConnect(this, enabled)
            WifiShieldPromptReceiver.syncCallback(this)
            if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIF)
            }
            syncWifiPromptUi()
        }.second

        trustedWifiBtn = label("", 12.5f, R.color.emerald, true).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rounded(R.color.tonal, 12)
            setOnClickListener { showTrustedWifiDialog() }
        }
        c.addView(trustedWifiBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2); bottomMargin = dp(4) })

        c.addView(
            sahlButton(getString(R.string.add_tile)) {
                addQuickTile(WifiFixTile::class.java, R.string.wf_shield_title, R.drawable.ic_wifi)
            }
        )
        return c
    }

    private fun updateConfig(updated: WifiFixConfig) {
        currentConfig = updated
        WifiFixPrefs.save(this, updated)
        syncShieldConfigUi()
        renderVerdictBanner()
        val st = WifiFixRuntimeState.status.value
        if (st == BypassState.RUNNING || st == BypassState.STARTING) {
            liveApplyJob?.cancel()
            liveApplyJob = scope.launch {
                delay(LIVE_APPLY_DEBOUNCE_MS)
                val nowState = WifiFixRuntimeState.status.value
                if (nowState != BypassState.RUNNING && nowState != BypassState.STARTING) return@launch
                bypassController.reload().onFailure {
                    Toast.makeText(this@NetworkDiagnosticActivity, it.message ?: "Failed", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun syncShieldConfigUi() {
        syncingShieldUi = true
        swBlockQuic.isChecked = currentConfig.blockQuic
        swCleanDns.isChecked = currentConfig.cleanDns
        swSafeMtu.isChecked = currentConfig.safeMtu
        swDpiBypass.isChecked = currentConfig.dpiBypass
        swExcludePush.isChecked = currentConfig.excludePushApps
        swNotifyWifiConnect.isChecked = WifiFixPrefs.isNotifyOnWifiConnect(this)

        for ((preset, chip) in presetChips) {
            val matched = preset.matches(currentConfig)
            chip.background = rounded(if (matched) R.color.emerald else R.color.tonal, 14)
            chip.setTextColor(getColor(if (matched) R.color.card else R.color.emerald))
        }

        dnsModeBtn.visibility = if (currentConfig.cleanDns) View.VISIBLE else View.GONE
        dnsModeBtn.text = dnsModeLabel()

        dpiPresetBtn.visibility = if (currentConfig.dpiBypass) View.VISIBLE else View.GONE
        dpiPresetBtn.text = getString(
            when (currentConfig.dpiPreset) {
                DpiPreset.STANDARD -> R.string.wf_preset_std
                DpiPreset.AGGRESSIVE -> R.string.wf_preset_agg
                DpiPreset.TLS_ONLY -> R.string.wf_preset_tls
            }
        )

        val isSelectedMode = currentConfig.splitTunnelMode == SplitTunnelMode.SELECTED_APPS
        splitModeBtn.text = if (isSelectedMode) {
            getString(R.string.wf_split_selected, currentConfig.selectedPackages.size)
        } else {
            getString(R.string.wf_split_all)
        }
        splitAppsBtn.visibility = if (isSelectedMode) View.VISIBLE else View.GONE
        excludePushRow.visibility = if (isSelectedMode) View.GONE else View.VISIBLE
        syncingShieldUi = false
        syncWifiPromptUi()
    }

    private fun syncWifiPromptUi() {
        val enabled = WifiFixPrefs.isNotifyOnWifiConnect(this)
        val trusted = WifiFixPrefs.loadTrustedWifiSsids(this)
        val snoozed = WifiFixPrefs.loadWifiPromptSnoozeUntil(this) > System.currentTimeMillis()
        trustedWifiBtn.visibility = if (enabled || trusted.isNotEmpty() || snoozed) View.VISIBLE else View.GONE
        trustedWifiBtn.text = if (trusted.isNotEmpty()) {
            getString(R.string.wf_trusted_wifi_count, trusted.size)
        } else {
            getString(R.string.wf_trusted_wifi)
        }
    }

    private fun observeShieldState() {
        scope.launch {
            WifiFixRuntimeState.status.collect { st ->
                syncingShieldUi = true
                shieldMasterSwitch.isChecked = (st == BypassState.RUNNING || st == BypassState.STARTING)
                syncingShieldUi = false
                renderVerdictBanner()

                timerJob?.cancel()
                timerJob = null
                when (st) {
                    BypassState.IDLE -> {
                        shieldStatusLabel.text = getString(R.string.wf_state_off)
                        shieldStatusLabel.setTextColor(getColor(R.color.sub))
                        telemetryLabel.visibility = View.GONE
                        verifyShieldBtn.visibility = View.GONE
                        verifyPillsRow.visibility = View.GONE
                        verifyJob?.cancel()
                    }
                    BypassState.STARTING -> {
                        shieldStatusLabel.text = getString(R.string.wf_state_connecting)
                        shieldStatusLabel.setTextColor(getColor(R.color.emerald))
                        telemetryLabel.visibility = View.GONE
                        verifyShieldBtn.visibility = View.GONE
                        verifyPillsRow.visibility = View.GONE
                    }
                    BypassState.STOPPING -> {
                        shieldStatusLabel.text = getString(R.string.wf_state_stopping)
                        shieldStatusLabel.setTextColor(getColor(R.color.sub))
                        telemetryLabel.visibility = View.GONE
                        verifyShieldBtn.visibility = View.GONE
                        verifyPillsRow.visibility = View.GONE
                    }
                    BypassState.ERROR -> {
                        val err = WifiFixRuntimeState.lastError.value ?: ""
                        shieldStatusLabel.text = getString(R.string.wf_state_error, err)
                        shieldStatusLabel.setTextColor(getColor(R.color.danger))
                        telemetryLabel.visibility = View.GONE
                        verifyShieldBtn.visibility = View.GONE
                        verifyPillsRow.visibility = View.GONE
                    }
                    BypassState.RUNNING -> {
                        shieldStatusLabel.setTextColor(getColor(R.color.ok))
                        telemetryLabel.visibility = View.VISIBLE
                        verifyShieldBtn.visibility = View.VISIBLE
                        startForegroundPollingIfRunning()
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        isForeground = true
        syncWifiPromptUi()
        startForegroundPollingIfRunning()
    }

    override fun onStop() {
        isForeground = false
        timerJob?.cancel()
        timerJob = null
        super.onStop()
    }

    private fun startForegroundPollingIfRunning() {
        timerJob?.cancel()
        timerJob = null
        if (!isForeground || WifiFixRuntimeState.status.value != BypassState.RUNNING) return
        timerJob = scope.launch {
            while (isActive && isForeground && WifiFixRuntimeState.status.value == BypassState.RUNNING) {
                val startMs = WifiFixRuntimeState.startedAtMs.value ?: System.currentTimeMillis()
                val sec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(0L)
                val mm = sec / 60L
                val ss = sec % 60L
                val fmt = String.format(Locale.US, "%02d:%02d", mm, ss)
                shieldStatusLabel.text = getString(R.string.wf_state_active, fmt)

                val snap = WifiFixRuntimeState.telemetry.value
                val ipStack = if (snap.hasIpv6) "IPv4+IPv6" else "IPv4"
                val dnsLabel = if (currentConfig.cleanDns) {
                    val preset = snap.activeDns ?: DnsPreset.resolve(
                        currentConfig.dnsPreset,
                        WifiFixPrefs.loadAutoDns(this@NetworkDiagnosticActivity)?.preset,
                    )
                    NetShieldTunnelConfig.shortDnsName(preset)
                } else {
                    "System DNS"
                }
                val quicCount = bypassController.getQuicBlockedCount()
                telemetryLabel.text = if (currentConfig.blockQuic) {
                    getString(R.string.wf_telemetry_fmt, snap.transportLabel, ipStack, dnsLabel, quicCount)
                } else {
                    getString(R.string.wf_telemetry_quic_open, snap.transportLabel, ipStack, dnsLabel)
                }
                delay(1000L)
            }
        }
    }

    private fun runVerifyShield() {
        verifyJob?.cancel()
        verifyShieldBtn.isEnabled = false
        verifyShieldBtn.text = getString(R.string.wf_verify_running)
        verifyPillsRow.removeAllViews()
        verifyPillsRow.visibility = View.VISIBLE

        val cfgSnapshot = currentConfig
        val autoDnsSnapshot = WifiFixPrefs.loadAutoDns(this)?.preset

        verifyJob = scope.launch {
            try {
                val results = withContext(Dispatchers.IO) {
                    val proxyDeferred = async {
                        withTimeoutOrNull(2500L) { probeSocksProxy() } ?: (false to 0L)
                    }
                    val dnsDeferred = async {
                        withTimeoutOrNull(2500L) { probeActiveDns(cfgSnapshot, autoDnsSnapshot) }
                            ?: (false to getString(R.string.wf_verify_dns_fail))
                    }
                    val quicCount = bypassController.getQuicBlockedCount()
                    Triple(proxyDeferred.await(), dnsDeferred.await(), quicCount)
                }

                if (!isActive || WifiFixRuntimeState.status.value != BypassState.RUNNING) return@launch

                val (proxyOk, proxyMs) = results.first
                val (dnsOk, dnsText) = results.second
                val quicCount = results.third

                verifyPillsRow.removeAllViews()
                verifyPillsRow.addView(
                    verifyPill(
                        text = if (proxyOk) getString(R.string.wf_verify_proxy_ok, proxyMs) else getString(R.string.wf_verify_proxy_fail),
                        ok = proxyOk,
                    )
                )
                verifyPillsRow.addView(
                    verifyPill(
                        text = dnsText,
                        ok = dnsOk,
                    )
                )
                verifyPillsRow.addView(
                    verifyPill(
                        text = if (cfgSnapshot.blockQuic) {
                            getString(R.string.wf_verify_quic_on, quicCount)
                        } else {
                            getString(R.string.wf_verify_quic_off, quicCount)
                        },
                        ok = cfgSnapshot.blockQuic,
                    )
                )
            } finally {
                verifyShieldBtn.isEnabled = true
                verifyShieldBtn.text = getString(R.string.wf_verify_btn)
            }
        }
    }

    private fun verifyPill(text: String, ok: Boolean): TextView =
        label(text, 12f, R.color.card, true).apply {
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = rounded(if (ok) R.color.ok else R.color.danger, 10)
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) }
        }

    private fun probeSocksProxy(): Pair<Boolean, Long> {
        val start = System.nanoTime()
        return try {
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(NetShieldTunnelConfig.SOCKS_HOST, NetShieldTunnelConfig.SOCKS_PORT))
            val conn = (URL("https://connectivitycheck.gstatic.com/generate_204").openConnection(proxy) as HttpsURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 2000
                readTimeout = 2000
                instanceFollowRedirects = false
            }
            try {
                val code = conn.responseCode
                val ms = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
                (code in 200..399) to ms
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            false to 0L
        }
    }

    private fun probeActiveDns(cfg: WifiFixConfig, cachedAuto: DnsPreset?): Pair<Boolean, String> {
        if (!cfg.cleanDns) {
            return true to getString(R.string.wf_verify_dns_system)
        }
        val resolved = DnsPreset.resolve(cfg.dnsPreset, cachedAuto)
        val serverIp = resolved.v4.firstOrNull() ?: return false to getString(R.string.wf_verify_dns_fail)
        return try {
            // Query configured DNS server over TCP/53 through the live local SOCKS5 proxy
            // (falling back to UDP/53 only if TCP/53 is refused) so we verify the actual Shield path.
            val respOk = sendDnsTcpOverSocks(serverIp, "example.com") { buf, len ->
                len >= 12 && ((buf[3].toInt() and 0x0F) == 0)
            } || sendDnsUdpQuery(serverIp, "example.com") { buf, len ->
                len >= 12 && ((buf[3].toInt() and 0x0F) == 0)
            }
            if (!respOk) return false to getString(R.string.wf_verify_dns_fail)

            if (resolved == DnsPreset.ADGUARD_ADBLOCK) {
                val adBlocked = sendDnsTcpOverSocks(serverIp, "doubleclick.net") { buf, len ->
                    NetShieldTunnelConfig.isAdBlockDnsResponse(buf, len)
                } || sendDnsUdpQuery(serverIp, "doubleclick.net") { buf, len ->
                    NetShieldTunnelConfig.isAdBlockDnsResponse(buf, len)
                }
                if (adBlocked) {
                    return true to getString(R.string.wf_verify_dns_adblock)
                }
            }
            true to getString(R.string.wf_verify_dns_ok, NetShieldTunnelConfig.shortDnsName(resolved))
        } catch (_: Throwable) {
            false to getString(R.string.wf_verify_dns_fail)
        }
    }

    private fun sendDnsTcpOverSocks(
        serverIp: String,
        domain: String,
        predicate: (ByteArray, Int) -> Boolean,
    ): Boolean = try {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(NetShieldTunnelConfig.SOCKS_HOST, NetShieldTunnelConfig.SOCKS_PORT))
        java.net.Socket(proxy).use { sock ->
            sock.soTimeout = 2000
            sock.connect(InetSocketAddress(serverIp, 53), 2000)
            val labels = domain.split('.').filter { it.isNotEmpty() }
            val qnameLen = labels.sumOf { 1 + it.length } + 1
            val dnsBuf = java.nio.ByteBuffer.allocate(12 + qnameLen + 4)
            dnsBuf.putShort((java.security.SecureRandom().nextInt() and 0xFFFF).toShort())
            dnsBuf.putShort(0x0100.toShort())
            dnsBuf.putShort(1); dnsBuf.putShort(0); dnsBuf.putShort(0); dnsBuf.putShort(0)
            for (l in labels) {
                val b = l.toByteArray(Charsets.US_ASCII)
                dnsBuf.put(b.size.toByte()); dnsBuf.put(b)
            }
            dnsBuf.put(0); dnsBuf.putShort(1); dnsBuf.putShort(1)
            val payload = dnsBuf.array()
            val out = java.io.DataOutputStream(sock.getOutputStream())
            out.writeShort(payload.size)
            out.write(payload)
            out.flush()
            val inp = java.io.DataInputStream(sock.getInputStream())
            val respLen = inp.readUnsignedShort()
            if (respLen < 12 || respLen > 4096) return false
            val resp = ByteArray(respLen)
            inp.readFully(resp)
            predicate(resp, respLen)
        }
    } catch (_: Throwable) {
        false
    }

    private fun sendDnsUdpQuery(
        serverIp: String,
        domain: String,
        validator: (ByteArray, Int) -> Boolean,
    ): Boolean {
        val labels = domain.split('.').filter { it.isNotEmpty() }
        val qnameLen = labels.sumOf { 1 + it.length } + 1
        val packet = ByteBuffer.allocate(12 + qnameLen + 4).apply {
            putShort((SecureRandom().nextInt() and 0xFFFF).toShort())
            putShort(0x0100.toShort())
            putShort(1)
            putShort(0)
            putShort(0)
            putShort(0)
            for (lbl in labels) {
                val b = lbl.toByteArray(Charsets.US_ASCII)
                put(b.size.toByte())
                put(b)
            }
            put(0)
            putShort(1)
            putShort(1)
        }.array()

        DatagramSocket().use { socket ->
            socket.soTimeout = 1800
            val addr = InetAddress.getByName(serverIp)
            socket.send(DatagramPacket(packet, packet.size, addr, 53))
            val buf = ByteArray(512)
            val resp = DatagramPacket(buf, buf.size)
            socket.receive(resp)
            return validator(buf, resp.length)
        }
    }

    private fun requestStartVpn() {
        val prep = try {
            VpnService.prepare(this)
        } catch (t: Throwable) {
            Toast.makeText(this, t.message ?: "VPN unavailable", Toast.LENGTH_LONG).show()
            return
        }
        if (prep != null) {
            startActivityForResult(prep, REQ_VPN_CONSENT)
        } else {
            scope.launch {
                bypassController.start().onFailure {
                    Toast.makeText(this@NetworkDiagnosticActivity, it.message ?: "Failed", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun stopVpn() {
        liveApplyJob?.cancel()
        liveApplyJob = null
        scope.launch { bypassController.stop() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN_CONSENT) {
            if (resultCode == RESULT_OK) {
                scope.launch { bypassController.start() }
            } else {
                syncingShieldUi = true
                shieldMasterSwitch.isChecked = false
                syncingShieldUi = false
                Toast.makeText(this, R.string.wf_vpn_denied, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun dnsPresetName(p: DnsPreset): String = getString(
        when (p) {
            DnsPreset.AUTO_FASTEST -> R.string.wf_dns_opt_auto
            DnsPreset.ADGUARD_ADBLOCK -> R.string.wf_dns_opt_adguard
            DnsPreset.CLOUDFLARE -> R.string.wf_dns_opt_cloudflare
            DnsPreset.GOOGLE -> R.string.wf_dns_opt_google
            DnsPreset.QUAD9 -> R.string.wf_dns_opt_quad9
        }
    )

    private fun dnsModeLabel(): String {
        val p = currentConfig.dnsPreset
        if (p != DnsPreset.AUTO_FASTEST) return getString(R.string.wf_dns_fixed, dnsPresetName(p))
        val r = WifiFixPrefs.loadAutoDns(this) ?: return getString(R.string.wf_dns_auto_pending)
        return getString(R.string.wf_dns_auto, dnsPresetName(r.preset), r.latencyMs.coerceAtLeast(0))
    }

    private var retestDnsJob: Job? = null

    private fun retestDns() {
        retestDnsJob?.cancel()
        dnsModeBtn.text = getString(R.string.wf_dns_auto_pending)
        retestDnsJob = scope.launch {
            val r = engine.benchmarkFastestDns()
            WifiFixPrefs.saveAutoDns(this@NetworkDiagnosticActivity, r)
            syncShieldConfigUi()
            if (WifiFixRuntimeState.status.value == BypassState.RUNNING && currentConfig.dnsPreset == DnsPreset.AUTO_FASTEST) {
                bypassController.reload()
            }
        }
    }

    private fun showDnsPickerDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dlg: android.app.Dialog? = null
        fun row(text: String, onTap: () -> Unit) {
            box.addView(
                label(text, 15f, R.color.text, false).apply {
                    setPadding(dp(8), dp(12), dp(8), dp(12))
                    setOnClickListener { dlg?.dismiss(); onTap() }
                }
            )
        }
        for (p in DnsPreset.entries) {
            val mark = if (p == currentConfig.dnsPreset) "✓ " else ""
            row(mark + dnsPresetName(p)) { updateConfig(currentConfig.copy(dnsPreset = p)) }
        }
        row(getString(R.string.wf_dns_retest)) {
            if (currentConfig.dnsPreset != DnsPreset.AUTO_FASTEST) {
                updateConfig(currentConfig.copy(dnsPreset = DnsPreset.AUTO_FASTEST))
            }
            retestDns()
        }
        dlg = sahlDialog(
            getString(R.string.wf_dns_title),
            box,
            getString(android.R.string.cancel) to { d -> d.dismiss() },
        )
    }

    private fun showSplitAppsDialog() {
        val selected = currentConfig.selectedPackages.toMutableSet()
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val searchEt = EditText(this).apply {
            hint = getString(R.string.search_tools)
            typeface = sahlFont()
            isSingleLine = true
            textSize = 14f
        }
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listBox.addView(label("…", 14f, R.color.sub).apply { setPadding(dp(4), dp(8), dp(4), dp(8)) })
        container.addView(searchEt, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        container.addView(listBox, LinearLayout.LayoutParams(-1, -2))

        var allApps: List<Pair<String, String>> = emptyList()
        fun render(q: String) {
            listBox.removeAllViews()
            val query = q.trim().lowercase()
            val filtered = if (query.isEmpty()) allApps else allApps.filter {
                it.second.lowercase().contains(query) || it.first.lowercase().contains(query)
            }
            for ((pkg, name) in filtered) {
                val cb = CheckBox(this).apply {
                    text = name
                    typeface = sahlFont()
                    setTextColor(getColor(R.color.text))
                    isChecked = selected.contains(pkg)
                    setOnCheckedChangeListener { _, isChecked ->
                        if (isChecked) selected.add(pkg) else selected.remove(pkg)
                    }
                }
                listBox.addView(cb)
            }
        }
        searchEt.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { render(s?.toString().orEmpty()) }
        })

        val loadJob = scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val pm = packageManager
                val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                pm.queryIntentActivities(launchIntent, PackageManager.MATCH_ALL)
                    .mapNotNull { it.activityInfo?.applicationInfo }
                    .distinctBy { it.packageName }
                    .filter { it.packageName != packageName }
                    .map { it.packageName to it.loadLabel(pm).toString() }
                    .sortedBy { it.second.lowercase() }
            }
            if (!isFinishing && !isDestroyed) {
                allApps = loaded
                render(searchEt.text?.toString().orEmpty())
            }
        }

        val dlg = sahlDialog(
            getString(R.string.wf_pick_apps),
            container,
            getString(android.R.string.cancel) to { d -> d.dismiss() },
            getString(R.string.wf_save) to { d ->
                updateConfig(
                    currentConfig.copy(
                        splitTunnelMode = SplitTunnelMode.SELECTED_APPS,
                        selectedPackages = selected.toSet(),
                    )
                )
                d.dismiss()
            },
        )
        dlg.setOnDismissListener { loadJob.cancel() }
    }

    private fun showTrustedWifiDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dlg: android.app.AlertDialog? = null

        fun populate() {
            box.removeAllViews()
            val trusted = WifiFixPrefs.loadTrustedWifiSsids(this).sorted()
            val snoozed = WifiFixPrefs.loadWifiPromptSnoozeUntil(this) > System.currentTimeMillis()
            if (trusted.isEmpty() && !snoozed) {
                box.addView(label(getString(R.string.wf_trusted_wifi_empty), 14f, R.color.sub).apply {
                    setPadding(0, dp(4), 0, dp(8))
                })
                return
            }
            if (snoozed) {
                box.addView(label(getString(R.string.wf_trusted_wifi_snoozed), 13f, R.color.sub).apply {
                    setPadding(0, dp(2), 0, dp(8))
                })
            }
            if (trusted.isNotEmpty()) {
                box.addView(label(getString(R.string.wf_trusted_wifi_remove_hint), 12.5f, R.color.sub).apply {
                    setPadding(0, 0, 0, dp(6))
                })
                for (ssid in trusted) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(8), dp(10), dp(8), dp(10))
                        setOnClickListener {
                            WifiFixPrefs.removeTrustedWifiSsid(this@NetworkDiagnosticActivity, ssid)
                            syncWifiPromptUi()
                            populate()
                        }
                    }
                    row.addView(label(ssid, 15f, R.color.text), LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(label("✕", 14f, R.color.danger, true))
                    box.addView(row)
                }
            }
        }

        populate()
        val hasItems = WifiFixPrefs.loadTrustedWifiSsids(this).isNotEmpty() ||
            WifiFixPrefs.loadWifiPromptSnoozeUntil(this) > System.currentTimeMillis()
        val buttons = buildList {
            if (hasItems) {
                add(getString(R.string.wf_trusted_wifi_clear_all) to { d: android.app.AlertDialog ->
                    WifiFixPrefs.clearTrustedWifiSsids(this@NetworkDiagnosticActivity)
                    syncWifiPromptUi()
                    Toast.makeText(this@NetworkDiagnosticActivity, R.string.wf_trusted_wifi_cleared, Toast.LENGTH_SHORT).show()
                    d.dismiss()
                })
            }
            add(getString(android.R.string.ok) to { d: android.app.AlertDialog -> d.dismiss() })
        }
        dlg = sahlDialog(getString(R.string.wf_trusted_wifi), box, *buttons.toTypedArray())
        dlg.setOnDismissListener { syncWifiPromptUi() }
    }

    private fun buildCheckCard(kind: CheckKind): CheckCardViews {
        val c = card()
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = label(titleFor(kind), 16f, R.color.text, true)
        val latency = label("", 13f, R.color.sub)
        val badge = label(getString(R.string.net_diag_pending), 12f, R.color.sub, true).apply {
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = rounded(R.color.tonal, 12)
        }

        top.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(latency, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        top.addView(badge)
        c.addView(top)

        val summary = label(getString(R.string.net_diag_waiting), 14f, R.color.sub).apply {
            setPadding(0, dp(6), 0, 0)
        }
        c.addView(summary)

        val expandHint = label(getString(R.string.net_diag_tap_details), 12f, R.color.emerald).apply {
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        c.addView(expandHint)

        val rawDetails = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(getColor(R.color.sub))
            background = rounded(R.color.tonal, 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            visibility = View.GONE
        }
        c.addView(rawDetails, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val holder = CheckCardViews(c, badge, latency, summary, rawDetails, expandHint)
        c.setOnClickListener {
            if (rawDetails.text.isNullOrBlank()) return@setOnClickListener
            holder.expanded = !holder.expanded
            rawDetails.visibility = if (holder.expanded) View.VISIBLE else View.GONE
            expandHint.text = getString(
                if (holder.expanded) R.string.net_diag_hide_details else R.string.net_diag_tap_details
            )
        }
        return holder
    }

    private fun startCheck() {
        runJob?.cancel()
        verdictBanner.visibility = View.GONE
        applyFixBtn.visibility = View.GONE
        pendingRecommendedConfig = null
        lastOrderedResults = emptyList()
        lastVerdict = null
        lastReportText = ""
        runButton.isEnabled = false
        runButton.alpha = 0.55f
        runButton.text = getString(R.string.net_diag_running)
        progressRow.visibility = View.VISIBLE

        val target = domainInput.text?.toString()
        runJob = scope.launch {
            try {
                engine.runDiagnostics(target).collect { progress ->
                    renderProgress(progress)
                }
            } finally {
                runButton.isEnabled = true
                runButton.alpha = 1f
                runButton.text = getString(R.string.net_diag_run)
                progressRow.visibility = View.GONE
            }
        }
    }

    private fun renderProgress(progress: DiagnosticProgress) {
        progress.currentStep?.let { step ->
            progressText.text = getString(R.string.net_diag_step_fmt, titleFor(step))
        }

        for ((kind, result) in progress.results) {
            val views = cardViews[kind] ?: continue
            views.summary.text = result.summary
            views.latency.text = result.latencyMs?.let { "${it} ms" } ?: ""
            applyStatusStyle(views, result.status)

            if (result.rawDetails.isNotBlank()) {
                views.rawDetails.text = result.rawDetails
                views.expandHint.visibility = View.VISIBLE
                views.expandHint.text = getString(
                    if (views.expanded) R.string.net_diag_hide_details else R.string.net_diag_tap_details
                )
                views.rawDetails.visibility = if (views.expanded) View.VISIBLE else View.GONE
            } else {
                views.rawDetails.text = ""
                views.rawDetails.visibility = View.GONE
                views.expandHint.visibility = View.GONE
            }
        }

        progress.verdict?.let { verdict ->
            val orderedResults = CheckKind.entries.mapNotNull { progress.results[it] }
            lastOrderedResults = orderedResults
            lastVerdict = verdict
            lastReportText = NetworkDiagnosticEngine.formatReport(
                progress.targetDomain,
                orderedResults,
                verdict,
            )
            renderVerdictBanner()
        }
    }

    private fun renderVerdictBanner() {
        val verdict = lastVerdict ?: return
        pendingRecommendedConfig = NetworkDiagnosticEngine.recommendWifiFix(lastOrderedResults, currentConfig)
        val mitigated = NetworkDiagnosticEngine.isRecommendedFixSatisfied(
            report = lastOrderedResults,
            bypassState = WifiFixRuntimeState.status.value,
            currentConfig = currentConfig,
        )

        if (mitigated) {
            verdictTitle.text = getString(R.string.wf_mitigated_title)
            verdictAdvice.text = getString(R.string.wf_mitigated_advice, verdict.title)
            verdictBanner.background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(getColor(R.color.emerald))
            }
            applyFixBtn.visibility = View.VISIBLE
            applyFixBtn.text = getString(R.string.wf_fix_active)
            applyFixBtn.isEnabled = false
            applyFixBtn.alpha = 0.75f
            applyFixBtn.setTextColor(getColor(R.color.card))
            applyFixBtn.background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0x33FFFFFF)
                setStroke(dp(1), 0x88FFFFFF.toInt())
            }
        } else {
            verdictTitle.text = verdict.title
            verdictAdvice.text = verdict.advice
            val bgColor = when (verdict.level) {
                VerdictLevel.OK -> getColor(R.color.ok)
                VerdictLevel.WARNING -> 0xFFB8860B.toInt()
                VerdictLevel.BLOCKED -> getColor(R.color.danger)
            }
            verdictBanner.background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(bgColor)
            }
            if (pendingRecommendedConfig != null) {
                applyFixBtn.visibility = View.VISIBLE
                applyFixBtn.text = getString(R.string.wf_apply_fix)
                applyFixBtn.isEnabled = true
                applyFixBtn.alpha = 1f
                applyFixBtn.setTextColor(getColor(R.color.emerald_dark))
                applyFixBtn.background = rounded(R.color.gold, 16)
            } else {
                applyFixBtn.visibility = View.GONE
            }
        }
        verdictBanner.visibility = View.VISIBLE
    }

    private fun applyStatusStyle(views: CheckCardViews, status: CheckStatus) {
        val (labelRes, bgColor, textColor, strokeColor) = when (status) {
            CheckStatus.PENDING -> Quad(R.string.net_diag_pending, getColor(R.color.tonal), getColor(R.color.sub), null)
            CheckStatus.RUNNING -> Quad(R.string.net_diag_checking, getColor(R.color.tonal), getColor(R.color.emerald), getColor(R.color.emerald))
            CheckStatus.PASS -> Quad(R.string.net_diag_pass, getColor(R.color.ok), getColor(R.color.card), getColor(R.color.ok))
            CheckStatus.WARNING -> Quad(R.string.net_diag_warn, 0xFFD49B1A.toInt(), getColor(R.color.card), 0xFFD49B1A.toInt())
            CheckStatus.BLOCKED -> Quad(R.string.net_diag_blocked, getColor(R.color.danger), getColor(R.color.card), getColor(R.color.danger))
        }
        views.badge.text = getString(labelRes)
        views.badge.setTextColor(textColor)
        views.badge.background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(bgColor)
        }
        views.container.background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(getColor(R.color.card))
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }
    }

    private fun titleFor(kind: CheckKind): String = getString(
        when (kind) {
            CheckKind.CAPTIVE_PORTAL -> R.string.net_diag_chk_captive
            CheckKind.DNS_INTEGRITY -> R.string.net_diag_chk_dns
            CheckKind.TLS_SNI_DPI -> R.string.net_diag_chk_tls
            CheckKind.UDP_QUIC -> R.string.net_diag_chk_udp
        }
    )

    override fun onDestroy() {
        timerJob?.cancel()
        liveApplyJob?.cancel()
        verifyJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
