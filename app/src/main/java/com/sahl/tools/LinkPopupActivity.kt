package com.sahl.tools

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The popup that appears when you tap or share a link (like URLCheck):
 * live steps, tracking codes you can tick on/off, redirects, warning signs,
 * a live VirusTotal scan, then Open / Open with / Copy / Share.
 */
class LinkPopupActivity : Activity() {
    private lateinit var urlView: TextView
    private lateinit var banner: TextView
    private lateinit var beforeView: TextView
    private var original = ""
    private lateinit var hostView: TextView
    private lateinit var steps: LinearLayout
    private lateinit var params: LinearLayout
    private lateinit var safetyBox: LinearLayout
    private lateinit var warningsBox: LinearLayout
    private lateinit var vtView: TextView
    private lateinit var vtButtons: LinearLayout
    private lateinit var riskPill: TextView
    private lateinit var openBtn: TextView
    private var resolvedUrl = ""
    private var currentRisk = RiskLevel.SAFE

    private var base = ""                                   // address without the ?query part
    private val query = ArrayList<Triple<String, String, CheckBox>>()  // name, value, "remove" box
    private var fragment: String? = null
    private var scanned = ""

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val input = intent.getStringExtra("url") ?: intent.dataString ?: intent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
        val first = LinkCleaner.findUrl(input)
        if (first == null) { startActivity(Intent(this, LinkActivity::class.java).putExtra(Intent.EXTRA_TEXT, input)); finish(); return }
        if (LinkSafety.isTrusted(this, first) && LinkSafety.warnings(first).isEmpty() && LinkSafety.downloadExt(first) == null) {
            LinkActivity.openInBrowser(this, LinkCleaner.clean(first)) { finish() }
            return
        }
        build()
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        window.setGravity(Gravity.BOTTOM)
        start(first)
    }

    // ───── layout ─────
    private fun build() {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = rounded(R.color.card, 24)
            setPadding(dp(18), dp(16), dp(18), dp(10))
        }
        col.addView(row(
            label("🔗  " + getString(R.string.link_t), 15f, R.color.emerald, true).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) },
            label("✕", 18f, R.color.sub).apply { setPadding(dp(12), 0, dp(4), 0); setOnClickListener { finish() } }))
        hostView = label("", 22f, R.color.text, true).apply { setPadding(0, dp(6), 0, dp(4)) }
        riskPill = label("", 12.5f, R.color.card, true).apply {
            setPadding(dp(10), dp(4), dp(10), dp(4))
            visibility = View.GONE
        }
        banner = label("", 15f, R.color.card, true).apply {
            setPadding(dp(12), dp(8), dp(12), dp(8)); background = rounded(R.color.emerald, 12); visibility = View.GONE
        }
        beforeView = label("", 12f, R.color.sub).apply { maxLines = 4; visibility = View.GONE }
        urlView = label("", 14f, R.color.text, true).apply { setTextIsSelectable(true); maxLines = 5 }
        col.addView(hostView)
        col.addView(riskPill, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(6) })
        col.addView(banner)
        col.addView(label(getString(R.string.pop_before), 12f, R.color.sub).apply { setPadding(0, dp(8), 0, 0); tag = "beforeLabel" })
        col.addView(beforeView)
        col.addView(label(getString(R.string.pop_after), 12f, R.color.emerald, true).apply { setPadding(0, dp(6), 0, 0) })
        col.addView(urlView)

        steps = section(col, R.string.pop_steps)
        params = section(col, R.string.pop_tracking)
        safetyBox = section(col, R.string.safety_t)
        warningsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        vtView = label("", 15f, bold = true)
        vtButtons = LinearLayout(this)
        safetyBox.addView(warningsBox); safetyBox.addView(vtView); safetyBox.addView(vtButtons)

        val actions = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0) }
        openBtn = action(getString(R.string.open), true) {
            if (currentRisk == RiskLevel.HIGH_RISK) {
                finish()
            } else {
                LinkActivity.openInBrowser(this, current()) { finish() }
            }
        }
        actions.addView(openBtn)
        actions.addView(action(getString(R.string.open_with), false) {
            if (currentRisk == RiskLevel.HIGH_RISK) confirmOpenRisky(ask = true)
            else LinkActivity.openInBrowser(this, current(), ask = true) { finish() }
        })
        actions.addView(action(getString(R.string.copy), false) { copy(current()) })
        actions.addView(action(getString(R.string.share), false) { shareText(current()) })
        col.addView(actions)
        val mapShortcut = sahlButton("🗺  " + getString(R.string.map_open_converter)) {
            startActivity(Intent(this, MapLinkActivity::class.java).putExtra("url", current()))
            finish()
        }.apply { tag = "mapShortcut"; visibility = View.GONE }
        col.addView(mapShortcut)
        val sv = ScrollView(this).apply { clipToPadding = false; addView(col); isFillViewport = true }
        setContentView(sv)
        sv.applySafeInsets()
    }

    private fun section(parent: LinearLayout, title: Int): LinearLayout {
        parent.addView(View(this).apply { setBackgroundColor(getColor(R.color.sub)); alpha = 0.2f },
            LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(10); bottomMargin = dp(8) })
        parent.addView(label(getString(title), 13f, R.color.emerald, true))
        return LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { parent.addView(it) }
    }

    private fun action(text: String, main: Boolean, onTap: () -> Unit) = TextView(this).apply {
        this.text = text; textSize = 15f; gravity = Gravity.CENTER
        typeface = Typeface.create(sahlFont(), Typeface.BOLD)
        setTextColor(getColor(if (main) R.color.card else R.color.emerald))
        background = if (main) rounded(R.color.emerald, 20) else null
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { onTap() }
        layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) }
    }

    private fun step(text: String) = label(text, 14f).also { steps.addView(it) }

    // ───── checking ─────
    private fun start(url: String) {
        original = url
        resolvedUrl = url
        show(url)
        val offlineWarnings = LinkSafety.warnings(url)
        val offlineReport = UrlRiskAnalyzer(this).analyze(original, resolvedUrl, current())
        if (offlineWarnings.isNotEmpty() || offlineReport.level == RiskLevel.HIGH_RISK) {
            val s1 = step("🛡  " + getString(R.string.pop_held_network))
            val checkBtn = sahlButton(getString(R.string.pop_check_now)) {}
            checkBtn.setOnClickListener {
                checkBtn.visibility = View.GONE
                s1.text = "⏳  " + getString(R.string.pop_following)
                followAndCheck(current(), s1, checkHead = true)
            }
            steps.addView(checkBtn)
            val n = query.count { it.third.isChecked }
            step(if (n > 0) "✂  " + getString(R.string.pop_removed_n, n) else "✓  " + getString(R.string.already_clean))
            safety(checkHead = false)
            return
        }
        val s1 = step("⏳  " + getString(R.string.pop_following))
        followAndCheck(url, s1, checkHead = true)
    }

    private fun followAndCheck(url: String, s1: TextView, checkHead: Boolean) {
        Thread {
            val hops = try { SafeUnshortener.resolve(url) } catch (_: Exception) { listOf(url) }
            runOnUiThread {
                if (hops.size > 1) {
                    s1.text = "↪  " + getString(R.string.pop_redirects, hops.size - 1)
                    for (h in hops.drop(1)) steps.addView(label("   → " + Uri.parse(h).host, 13f, R.color.sub))
                } else s1.text = "✓  " + getString(R.string.pop_no_redirect)
                resolvedUrl = hops.last()
                show(hops.last())
                val n = query.count { it.third.isChecked }
                step(if (n > 0) "✂  " + getString(R.string.pop_removed_n, n) else "✓  " + getString(R.string.already_clean))
                safety(checkHead = checkHead)
            }
        }.start()
    }

    /** Splits the address into its parts and lists every ?parameter with a tick box. */
    private fun show(url: String) {
        val u = Uri.parse(url)
        base = url.substringBefore('#').substringBefore('?')
        fragment = u.encodedFragment
        query.clear(); params.removeAllViews()
        for (name in u.queryParameterNames) for (value in u.getQueryParameters(name)) {
            val tracking = LinkCleaner.isTracking(name)
            val box = CheckBox(this).apply {
                isChecked = tracking
                text = (if (tracking) "🎯 " else "") + name + " = " + value.take(40)
                typeface = sahlFont(); textSize = 13f; setTextColor(getColor(R.color.text))
                setOnCheckedChangeListener { _, _ -> refresh() }
            }
            query.add(Triple(name, value, box))
            params.addView(box)
        }
        if (query.isEmpty()) params.addView(label("✓  " + getString(R.string.pop_no_params), 14f, R.color.sub))
        else params.addView(row(
            sahlButton(getString(R.string.pop_remove_all)) { query.forEach { it.third.isChecked = true } },
            sahlButton(getString(R.string.pop_keep_all)) { query.forEach { it.third.isChecked = false } }))
        hostView.text = u.host ?: url
        window?.decorView?.findViewWithTag<View>("mapShortcut")?.visibility =
            if (MapLinkConverter.isMapUrl(url) || MapLinkConverter.isMapUrl(original)) View.VISIBLE else View.GONE
        refresh()
    }

    /** The address with the ticked parameters removed — updates live as boxes change. */
    private fun current(): String {
        val b = Uri.parse(base).buildUpon()
        for ((n, v, box) in query) if (!box.isChecked) b.appendQueryParameter(n, v)
        fragment?.let { b.encodedFragment(it) }
        return b.build().toString()
    }

    /** Shows the original link with the removed parts struck through in red, the clean link, and a green summary. */
    private fun refresh() {
        val now = current()
        urlView.text = now
        val removed = query.filter { it.third.isChecked }
        val changed = now != original
        beforeView.visibility = if (changed) View.VISIBLE else View.GONE
        (beforeView.parent as LinearLayout).findViewWithTag<View>("beforeLabel")?.visibility = beforeView.visibility
        if (changed) {
            val sp = android.text.SpannableString(original)
            for ((n, v, _) in removed) {
                val enc = n + "=" + Uri.encode(v)
                for (piece in listOf(enc, "$n=$v")) {
                    val i = original.indexOf(piece)
                    if (i >= 0) {
                        sp.setSpan(android.text.style.StrikethroughSpan(), i, i + piece.length, 0)
                        sp.setSpan(android.text.style.ForegroundColorSpan(0xFFE53935.toInt()), i, i + piece.length, 0)
                        break
                    }
                }
            }
            beforeView.text = sp
        }
        val saved = original.length - now.length
        banner.visibility = View.VISIBLE
        banner.text = when {
            removed.isNotEmpty() && saved > 0 -> "✂  " + getString(R.string.pop_banner, removed.size, saved)
            changed -> "↪  " + getString(R.string.pop_banner_redirect)
            else -> "✓  " + getString(R.string.pop_banner_clean)
        }
    }

    private fun applyUrl(newUrl: String) {
        scanned = ""
        show(newUrl)
        safety(checkHead = false)
    }

    private fun safety(checkHead: Boolean = false) {
        val url = current()
        val w = LinkSafety.warnings(url)
        val report = UrlRiskAnalyzer(this).analyze(original, resolvedUrl.ifEmpty { url }, url)
        currentRisk = report.level
        riskPill.visibility = View.VISIBLE
        when (report.level) {
            RiskLevel.TRUSTED -> {
                riskPill.text = "✓  " + getString(R.string.lg_risk_trusted, report.matchedEntity ?: report.registrableDomain)
                riskPill.background = rounded(R.color.ok, 12)
                openBtn.text = getString(R.string.open)
                openBtn.background = rounded(R.color.emerald, 20)
            }
            RiskLevel.SAFE -> {
                riskPill.text = "✓  " + getString(R.string.lg_risk_safe, report.registrableDomain)
                riskPill.background = rounded(R.color.emerald, 12)
                openBtn.text = getString(R.string.open)
                openBtn.background = rounded(R.color.emerald, 20)
            }
            RiskLevel.CAUTION -> {
                riskPill.text = "⚠  " + getString(R.string.lg_risk_caution, report.score)
                riskPill.background = rounded(R.color.gold, 12)
                openBtn.text = getString(R.string.open)
                openBtn.background = rounded(R.color.emerald, 20)
            }
            RiskLevel.HIGH_RISK -> {
                riskPill.text = "⛔  " + getString(R.string.lg_risk_high, report.score)
                riskPill.background = rounded(R.color.danger, 12)
                openBtn.text = getString(R.string.lg_close_safe)
                openBtn.background = rounded(R.color.danger, 20)
            }
        }
        warningsBox.removeAllViews()
        vtButtons.removeAllViews()
        hostView.text = report.registrableDomain.ifEmpty { Uri.parse(url).host ?: url }
        hostView.setTextColor(if (report.level == RiskLevel.HIGH_RISK) getColor(R.color.danger) else getColor(R.color.text))
        for (sig in report.signals) {
            val sigColor = if (sig.weight >= 50) getColor(R.color.danger) else 0xFFD08A00.toInt()
            warningsBox.addView(label("⚠  " + sig.title(this), 14f, bold = sig.weight >= 50).apply { setTextColor(sigColor) })
        }
        if (report.level == RiskLevel.HIGH_RISK) {
            warningsBox.addView(sahlButton(getString(R.string.lg_open_anyway)) { confirmOpenRisky(ask = false) }.apply {
                setTextColor(getColor(R.color.danger))
            })
        }
        // Downloads (APK, EXE, ZIP …) get a big warning before anything opens
        val dl = label("", 15f, R.color.card, true).apply {
            visibility = View.GONE; setPadding(dp(12), dp(8), dp(12), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(0xFFD08A00.toInt()) }
        }
        warningsBox.addView(dl)
        val extKind = LinkSafety.downloadExt(url)
        if (extKind != null) {
            dl.text = "⬇⚠  " + getString(R.string.dl_warning, extKind)
            dl.visibility = View.VISIBLE
            banner.text = "⬇  " + getString(R.string.dl_banner, extKind)
        } else if (checkHead) {
            Thread {
                val kind = LinkSafety.downloadHead(url)
                if (kind != null) runOnUiThread {
                    dl.text = "⬇⚠  " + getString(R.string.dl_warning, kind)
                    dl.visibility = View.VISIBLE
                    banner.text = "⬇  " + getString(R.string.dl_banner, kind)
                }
            }.start()
        }
        val host = Uri.parse(url).host
        if (!host.isNullOrBlank()) {
            val norm = LinkSafety.normHost(host)
            val trusted = LinkSafety.isTrusted(this, url)
            val trustBtn = sahlButton(getString(if (trusted) R.string.trusted_remove else R.string.trusted_add, norm)) {}
            trustBtn.setOnClickListener {
                if (LinkSafety.isTrusted(this, url)) LinkSafety.untrustDomain(this, norm)
                else LinkSafety.trustDomain(this, norm)
                safety(checkHead = false)
            }
            warningsBox.addView(trustBtn)
        }
        // Do not claim the URL has no warning signs here: the VirusTotal result is not known yet.
        for (r in w) {
            warningsBox.addView(label("⚠  " + getString(r), 14f).apply { setTextColor(0xFFD08A00.toInt()) })
            LinkSafety.fixFor(r, url)?.let { fix ->
                warningsBox.addView(sahlButton(getString(fix.labelId)) { applyUrl(fix.apply(current())) })
            }
            if (r == R.string.ws_short) {
                val expandBtn = sahlButton(getString(R.string.ws_fix_expand)) {}
                expandBtn.setOnClickListener {
                    expandBtn.isEnabled = false
                    val now = current()
                    Thread {
                        val hops = try { LinkCleaner.chain(now) } catch (_: Exception) { listOf(now) }
                        runOnUiThread {
                            expandBtn.isEnabled = true
                            if (hops.last() != now) applyUrl(hops.last())
                            else android.widget.Toast.makeText(this, R.string.ws_expand_fail, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }.start()
                }
                warningsBox.addView(expandBtn)
            }
        }
        vtButtons.addView(sahlButton(getString(R.string.vt_scan)) { scan() })
        vtButtons.addView(sahlButton(getString(R.string.vt_report)) { LinkActivity.openInBrowser(this, LinkSafety.vtReport(current())) })
        if (LinkSafety.key(this).isNotEmpty()) scan()
        else {
            vtView.text = getString(R.string.vt_no_key)
            vtButtons.addView(sahlButton(getString(R.string.vt_setup)) { LinkSafety.askKey(this) { scan() } }, 0)
        }
    }

    private fun scan() {
        val key = LinkSafety.key(this)
        if (key.isEmpty()) { LinkSafety.askKey(this) { scan() }; return }
        val url = current()
        if (scanned == url) return
        scanned = url
        vtView.setTextColor(getColor(R.color.text)); vtView.text = "⏳  " + getString(R.string.vt_scanning)
        Thread {
            var msg: String; var bad = false
            try {
                val v = LinkSafety.virusTotal(key, url) { n -> runOnUiThread { vtView.text = "⏳  " + getString(R.string.vt_live, n * 5) } }
                val flags = (v?.malicious ?: 0) + (v?.suspicious ?: 0)
                val severity = if (v == null) null else SafetyMessagePolicy.virusTotalSeverity(flags)
                msg = when (severity) {
                    null -> getString(R.string.vt_slow)
                    VirusTotalSeverity.CLEAN -> "✓  " + getString(R.string.vt_clean, v!!.total)
                    VirusTotalSeverity.LOW_CONFIDENCE -> "⚠  " + getString(R.string.vt_low_confidence, flags, v!!.total)
                    VirusTotalSeverity.DANGEROUS -> { bad = true; "⛔  " + getString(R.string.vt_bad, flags, v!!.total) }
                }
            } catch (e: SecurityException) { msg = getString(R.string.vt_bad_key) }
              catch (e: Exception) { msg = getString(R.string.vt_error) }
            runOnUiThread {
                if (!bad && !msg.startsWith("✓")) scanned = ""   // allow trying again
                vtView.text = msg
                val lowConfidence = msg.startsWith("⚠")
                vtView.setTextColor(when { bad -> 0xFFC62828.toInt(); lowConfidence -> 0xFFD08A00.toInt(); else -> getColor(R.color.emerald) })
                if (bad) {
                    hostView.setTextColor(0xFFC62828.toInt())
                    currentRisk = RiskLevel.HIGH_RISK
                    riskPill.text = "⛔  " + getString(R.string.lg_risk_high, 100)
                    riskPill.background = rounded(R.color.danger, 12)
                    openBtn.text = getString(R.string.lg_close_safe)
                    openBtn.background = rounded(R.color.danger, 20)
                } else if (lowConfidence) {
                    currentRisk = RiskLevel.CAUTION
                    riskPill.text = "⚠  " + getString(R.string.lg_risk_caution, 25)
                    riskPill.background = rounded(R.color.gold, 12)
                    openBtn.text = getString(R.string.open)
                    openBtn.background = rounded(R.color.emerald, 20)
                } else if (msg.startsWith("✓") &&
                    SafetyMessagePolicy.canShowNoWarningSigns(
                        LinkSafety.warnings(url).isNotEmpty() || currentRisk == RiskLevel.HIGH_RISK,
                        LinkSafety.downloadExt(url) != null,
                        0,
                        report.signals.any { it.code == "BLOCKLIST_HIT" || it.code == "BRAND_SPOOF" }
                    )
                ) {
                    warningsBox.addView(label("✓  " + getString(R.string.ws_none), 14f))
                }
            }
        }.start()
    }

    private fun confirmOpenRisky(ask: Boolean) {
        sahlDialog(
            getString(R.string.lg_risk_high, 100),
            label(getString(R.string.lg_confirm_body, current()), 14f, R.color.sub),
            getString(R.string.lg_open_anyway) to { d ->
                d.dismiss()
                LinkActivity.openInBrowser(this, current(), ask = ask) { finish() }
            },
            getString(R.string.lg_close_safe) to { d ->
                d.dismiss()
                finish()
            }
        )
    }
}
