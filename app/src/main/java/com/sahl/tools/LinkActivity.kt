package com.sahl.tools

import android.app.Activity
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast

/**
 * SahlLink manual entry & recent history hub.
 * Uses the same SahlLink dark emerald design system (#091E18 / #0E2A22 / #1B4332),
 * crisp Material vector icons only, zero AlertDialog, and opens LinkPopupActivity for full inspection.
 */
class LinkActivity : Activity() {
    private lateinit var box: EditText
    private lateinit var results: LinearLayout
    private lateinit var topBar: LinearLayout

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        }
        val input = intent.getStringExtra(Intent.EXTRA_TEXT) ?: intent.dataString ?: ""
        val found = LinkCleaner.findAll(input)
        // Single incoming link jumps straight into the zero-scroll inspection screen
        if (found.size == 1) {
            startActivity(Intent(this, LinkPopupActivity::class.java).putExtra("url", found.first()))
            finish()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(SahlLinkUi.BG)
        }

        // Top Bar
        topBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        topBar.addView(
            SahlLinkUi.iconButton(this, R.drawable.ic_back, getString(R.string.sl_btn_close), SahlLinkUi.TEXT, 36, 18) {
                finish()
            },
            LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) }
        )
        topBar.addView(
            SahlLinkUi.text(this, getString(R.string.sl_title), 19f, SahlLinkUi.TEXT, bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        topBar.addView(
            SahlLinkUi.iconButton(this, R.drawable.ic_history, getString(R.string.sl_sheet_trusted_history), SahlLinkUi.SUB, 36, 18) {
                SahlLinkUi.showTrustedAndHistorySheet(this, onSelectHistoryUrl = { launchInspect(it) })
            },
            LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(8) }
        )
        topBar.addView(
            SahlLinkUi.iconButton(this, R.drawable.ic_settings, getString(R.string.sl_sheet_settings), SahlLinkUi.SUB, 36, 18) {
                SahlLinkUi.showSettingsSheet(this)
            }
        )
        root.addView(topBar)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(24))
        }

        // URL Input Card
        val inputCard = SahlLinkUi.cardBox(this, 16, 14, 12)
        box = EditText(this).apply {
            hint = getString(R.string.sl_input_hint)
            typeface = sahlFont()
            textSize = 14f
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(SahlLinkUi.TEXT)
            setHintTextColor(SahlLinkUi.SUB)
            background = SahlLinkUi.roundedBg(this@LinkActivity, SahlLinkUi.SURFACE, 12, SahlLinkUi.BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setText(input)
        }
        inputCard.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        val btnRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        btnRow.addView(
            SahlLinkUi.pillButton(
                this, getString(R.string.sl_paste_inspect), SahlLinkUi.SURFACE, SahlLinkUi.EMERALD, SahlLinkUi.BORDER, 40, 13f
            ) {
                val clip = getSystemService(ClipboardManager::class.java).primaryClip
                val t = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
                if (t.isBlank()) {
                    Toast.makeText(this, R.string.no_link, Toast.LENGTH_SHORT).show()
                } else {
                    box.setText(t)
                    check()
                }
            },
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) }
        )
        btnRow.addView(
            SahlLinkUi.pillButton(
                this, getString(R.string.sl_inspect_btn), SahlLinkUi.EMERALD, SahlLinkUi.EMERALD_DARK_TEXT, null, 40, 13.5f
            ) { check() },
            LinearLayout.LayoutParams(0, dp(40), 1f)
        )
        inputCard.addView(btnRow)
        col.addView(inputCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(results)

        val scroll = ScrollView(this).apply {
            clipToPadding = false
            addView(col)
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        val topBase = topBar.paddingTop
        val scrollBaseBottom = col.paddingBottom
        root.setOnApplyWindowInsetsListener { _, insets ->
            val (topInset, botInset, leftInset, rightInset) = if (Build.VERSION.SDK_INT >= 30) {
                val ins = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                intArrayOf(ins.top, ins.bottom, ins.left, ins.right)
            } else {
                @Suppress("DEPRECATION")
                intArrayOf(insets.systemWindowInsetTop, insets.systemWindowInsetBottom, insets.systemWindowInsetLeft, insets.systemWindowInsetRight)
            }
            topBar.setPadding(dp(14) + leftInset, topBase + topInset, dp(14) + rightInset, topBar.paddingBottom)
            col.setPadding(dp(14) + leftInset, col.paddingTop, dp(14) + rightInset, scrollBaseBottom + botInset)
            insets
        }
        root.requestApplyInsets()

        if (found.size > 1) check() else renderHistory()
    }

    override fun onResume() {
        super.onResume()
        if (box.text.isNullOrBlank()) renderHistory()
    }

    private fun check() {
        val urls = LinkCleaner.findAll(box.text.toString())
        if (urls.isEmpty()) {
            Toast.makeText(this, R.string.no_link, Toast.LENGTH_SHORT).show()
            renderHistory()
            return
        }
        if (urls.size == 1) {
            launchInspect(urls.first())
            return
        }
        results.removeAllViews()
        for (u in urls) {
            val dec = OfflineDeceptionDetector.analyze(u)
            val verdict = UnifiedVerdictEngine.evaluate(
                deception = dec,
                redirect = RedirectResult(CheckState.DONE, listOf(u)),
                rdap = RdapResult(RdapStatus.UNAVAILABLE),
                doh = DohThreatResult(CheckState.DONE),
                openPhishHit = OpenPhishStore.isListedOffline(this, u),
                hashBlocklistHit = HashBlocklistStore.contains(this, dec.host)
            )
            results.addView(buildLinkRowCard(u, dec.registrableDomain.ifEmpty { dec.host }, verdict.level))
        }
    }

    private fun renderHistory() {
        results.removeAllViews()
        val history = LinkHistoryStore.list(this)
        if (history.isEmpty()) return
        results.addView(
            SahlLinkUi.text(this, getString(R.string.sl_sheet_recent), 12f, SahlLinkUi.SUB, bold = true).apply {
                setPadding(dp(4), 0, 0, dp(6))
            }
        )
        for (entry in history.take(10)) {
            results.addView(buildLinkRowCard(entry.url, entry.domain, entry.level))
        }
    }

    private fun buildLinkRowCard(url: String, domain: String, level: LinkVerdictLevel): LinearLayout {
        val color = when (level) {
            LinkVerdictLevel.SAFE -> SahlLinkUi.EMERALD
            LinkVerdictLevel.CAUTION -> SahlLinkUi.GOLD
            LinkVerdictLevel.DANGEROUS -> SahlLinkUi.DANGER
        }
        val iconRes = when (level) {
            LinkVerdictLevel.SAFE -> R.drawable.ic_shield
            LinkVerdictLevel.CAUTION -> R.drawable.ic_shield_alert
            LinkVerdictLevel.DANGEROUS -> R.drawable.ic_shield_danger
        }
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = SahlLinkUi.rippleBg(this@LinkActivity, SahlLinkUi.CARD, 14, SahlLinkUi.BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { launchInspect(url) }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val badge = FrameLayout(this).apply {
            background = SahlLinkUi.roundedBg(this@LinkActivity, SahlLinkUi.withAlpha(color, 0.16f), 10)
            addView(SahlLinkUi.icon(this@LinkActivity, iconRes, 18, color).apply {
                layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
            })
        }
        row.addView(badge, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(10) })
        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        textCol.addView(SahlLinkUi.text(this, domain.ifEmpty { url }, 14f, SahlLinkUi.TEXT, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        textCol.addView(SahlLinkUi.text(this, url, 11.5f, SahlLinkUi.SUB).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun launchInspect(url: String) {
        startActivity(Intent(this, LinkPopupActivity::class.java).putExtra("url", url))
    }

    companion object {
        fun showTrustedDialog(c: Context) {
            SahlLinkUi.showTrustedAndHistorySheet(c)
        }

        /**
         * Opens a link outside Sahl Tools. Uses your remembered app if you chose "Always";
         * otherwise shows Sahl's styled bottom sheet picker (zero AlertDialog).
         */
        fun openInBrowser(c: Context, url: String, ask: Boolean = false, done: () -> Unit = {}) {
            val view = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            val pm = c.packageManager
            val browserPkgs = pm.queryIntentActivities(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).addCategory(Intent.CATEGORY_BROWSABLE),
                PackageManager.MATCH_ALL
            ).map { it.activityInfo.packageName }.toSet()
            val apps = pm.queryIntentActivities(view, PackageManager.MATCH_ALL)
                .filter { it.activityInfo.packageName != c.packageName }
                .distinctBy { it.activityInfo.packageName }
                .sortedWith(compareBy({ it.activityInfo.packageName !in browserPkgs }, { it.loadLabel(pm).toString() }))
            fun go(p: android.content.pm.ResolveInfo) = try {
                c.startActivity(
                    Intent(view).setComponent(ComponentName(p.activityInfo.packageName, p.activityInfo.name))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
                c.copy(url)
            }.also { done() }
            val saved = Tools.prefs(c).getString("browser", null)
            val remembered = apps.firstOrNull { it.activityInfo.packageName == saved }
            when {
                apps.isEmpty() -> c.copy(url)
                !ask && remembered != null -> go(remembered)
                else -> SahlLinkUi.showAppPickerSheet(c, url, apps) { p, always ->
                    if (always) Tools.prefs(c).edit().putString("browser", p.activityInfo.packageName).apply()
                    go(p)
                }
            }
        }

        private fun isBrowser(c: Context, pkg: String) = c.packageManager.queryIntentActivities(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")), PackageManager.MATCH_ALL
        ).any { it.activityInfo.packageName == pkg }

        /** Forget the remembered app so the picker shows again. */
        fun forgetBrowser(c: Context) = Tools.prefs(c).edit().remove("browser").apply()
    }
}
