package com.sahl.tools

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * UI screen for Network Diagnostic (Wi-Fi Tester) + Adaptive Local Wi-Fi Shield (Phase 2).
 */
class NetworkDiagnosticActivity : Activity() {

    companion object {
        const val EXTRA_AUTO_START_VPN = "auto_start_vpn"
        private const val REQ_VPN_CONSENT = 4201
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val engine = NetworkDiagnosticEngine()
    private lateinit var bypassController: LocalBypassController
    private var runJob: Job? = null
    private var timerJob: Job? = null

    private lateinit var verdictBanner: LinearLayout
    private lateinit var verdictTitle: TextView
    private lateinit var verdictAdvice: TextView
    private lateinit var applyFixBtn: TextView
    private lateinit var copyReportBtn: TextView

    // Wi-Fi Shield Card views
    private lateinit var shieldStatusLabel: TextView
    private lateinit var shieldMasterSwitch: Switch
    private lateinit var swBlockQuic: Switch
    private lateinit var swCleanDns: Switch
    private lateinit var swSafeMtu: Switch
    private lateinit var swDpiBypass: Switch
    private lateinit var dpiPresetBtn: TextView
    private lateinit var dnsModeBtn: TextView
    private lateinit var splitModeBtn: TextView
    private lateinit var splitAppsBtn: TextView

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

        if (intent?.getBooleanExtra(EXTRA_AUTO_START_VPN, false) == true) {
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

        shieldMasterSwitch = Switch(this).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (syncingShieldUi) return@setOnCheckedChangeListener
                if (isChecked) requestStartVpn() else stopVpn()
            }
        }
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(shieldMasterSwitch)
        c.addView(header)

        fun toggleRow(titleRes: Int, onChange: (Boolean) -> Unit): Switch {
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
            return sw
        }

        swBlockQuic = toggleRow(R.string.wf_fix_quic) { updateConfig(currentConfig.copy(blockQuic = it)) }
        swCleanDns = toggleRow(R.string.wf_fix_dns) { updateConfig(currentConfig.copy(cleanDns = it)) }
        dnsModeBtn = label("", 12.5f, R.color.emerald, true).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rounded(R.color.tonal, 12)
            visibility = View.GONE
            setOnClickListener { showDnsPickerDialog() }
        }
        c.addView(dnsModeBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2); bottomMargin = dp(4) })
        swSafeMtu = toggleRow(R.string.wf_fix_mtu) { updateConfig(currentConfig.copy(safeMtu = it)) }
        swDpiBypass = toggleRow(R.string.wf_fix_dpi) { updateConfig(currentConfig.copy(dpiBypass = it)) }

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
        c.addView(chipsRow)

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
        if (st == BypassState.RUNNING) {
            requestStartVpn()
        }
    }

    private fun syncShieldConfigUi() {
        syncingShieldUi = true
        swBlockQuic.isChecked = currentConfig.blockQuic
        swCleanDns.isChecked = currentConfig.cleanDns
        swSafeMtu.isChecked = currentConfig.safeMtu
        swDpiBypass.isChecked = currentConfig.dpiBypass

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
        syncingShieldUi = false
    }

    private fun observeShieldState() {
        scope.launch {
            WifiFixRuntimeState.status.collect { st ->
                syncingShieldUi = true
                shieldMasterSwitch.isChecked = (st == BypassState.RUNNING || st == BypassState.STARTING)
                syncingShieldUi = false
                renderVerdictBanner()

                timerJob?.cancel()
                when (st) {
                    BypassState.IDLE -> {
                        shieldStatusLabel.text = getString(R.string.wf_state_off)
                        shieldStatusLabel.setTextColor(getColor(R.color.sub))
                    }
                    BypassState.STARTING -> {
                        shieldStatusLabel.text = getString(R.string.wf_state_connecting)
                        shieldStatusLabel.setTextColor(getColor(R.color.emerald))
                    }
                    BypassState.STOPPING -> {
                        shieldStatusLabel.text = getString(R.string.wf_state_stopping)
                        shieldStatusLabel.setTextColor(getColor(R.color.sub))
                    }
                    BypassState.ERROR -> {
                        val err = WifiFixRuntimeState.lastError.value ?: ""
                        shieldStatusLabel.text = getString(R.string.wf_state_error, err)
                        shieldStatusLabel.setTextColor(getColor(R.color.danger))
                    }
                    BypassState.RUNNING -> {
                        shieldStatusLabel.setTextColor(getColor(R.color.ok))
                        timerJob = scope.launch {
                            while (isActive) {
                                val startMs = WifiFixRuntimeState.startedAtMs.value ?: System.currentTimeMillis()
                                val sec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(0L)
                                val mm = sec / 60L
                                val ss = sec % 60L
                                val fmt = String.format(Locale.US, "%02d:%02d", mm, ss)
                                shieldStatusLabel.text = getString(R.string.wf_state_active, fmt)
                                delay(1000L)
                            }
                        }
                    }
                }
            }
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

    private fun retestDns() {
        dnsModeBtn.text = getString(R.string.wf_dns_auto_pending)
        scope.launch {
            val r = engine.benchmarkFastestDns()
            WifiFixPrefs.saveAutoDns(this@NetworkDiagnosticActivity, r)
            syncShieldConfigUi()
            if (WifiFixRuntimeState.status.value == BypassState.RUNNING && currentConfig.dnsPreset == DnsPreset.AUTO_FASTEST) {
                requestStartVpn()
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
        val pm = packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launchIntent, PackageManager.MATCH_ALL)
            .mapNotNull { it.activityInfo?.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != packageName }
            .map { it.packageName to it.loadLabel(pm).toString() }
            .sortedBy { it.second.lowercase() }

        val selected = currentConfig.selectedPackages.toMutableSet()
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for ((pkg, name) in apps) {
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
        sahlDialog(
            getString(R.string.wf_pick_apps),
            listBox,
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
        scope.cancel()
        super.onDestroy()
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
