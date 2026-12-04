package com.sahl.tools

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * UI screen for the Network Diagnostic (Wi-Fi Tester) tool.
 * Detects captive portals, DNS tampering, TLS/SNI DPI resets, and UDP/QUIC blocking.
 */
class NetworkDiagnosticActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val engine = NetworkDiagnosticEngine()
    private var runJob: Job? = null

    private lateinit var verdictBanner: LinearLayout
    private lateinit var verdictTitle: TextView
    private lateinit var verdictAdvice: TextView
    private lateinit var copyReportBtn: TextView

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = sahlScreen(getString(R.string.net_diag_t))
        col.addView(
            label(getString(R.string.net_diag_d), 14f, R.color.sub)
                .apply { setPadding(0, 0, 0, dp(12)) }
        )

        // Summary verdict banner (at the top, visible once completed)
        verdictBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(16), dp(14), dp(16), dp(14))
            elevation = dp(3).toFloat()
        }
        verdictTitle = label("", 18f, R.color.card, true)
        verdictAdvice = label("", 14f, R.color.card).apply { setPadding(0, dp(6), 0, dp(10)) }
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
        verdictBanner.addView(verdictTitle)
        verdictBanner.addView(verdictAdvice)
        verdictBanner.addView(copyReportBtn, LinearLayout.LayoutParams(-2, -2))
        col.addSpaced(verdictBanner)

        // Optional custom domain input + single-action Run button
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
        inputCard.addView(
            runButton,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        )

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

        // Check cards
        for (kind in CheckKind.entries) {
            val views = buildCheckCard(kind)
            cardViews[kind] = views
            col.addSpaced(views.container)
        }

        // Phase 2 UI is intentionally gated behind NetworkDiagnosticFlags.ENABLE_LOCAL_DPI_BYPASS
        if (NetworkDiagnosticFlags.ENABLE_LOCAL_DPI_BYPASS) {
            // Reserved for Phase 2 LocalBypassController toggle once VpnService + ByeDPI are integrated.
        }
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
        c.addView(
            rawDetails,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        )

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
            lastReportText = NetworkDiagnosticEngine.formatReport(
                progress.targetDomain,
                orderedResults,
                verdict,
            )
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
            verdictBanner.visibility = View.VISIBLE
        }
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
        scope.cancel()
        super.onDestroy()
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
