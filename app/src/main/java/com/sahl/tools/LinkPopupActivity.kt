package com.sahl.tools

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * SahlLink Zero-Scroll Link Inspection Screen.
 * Fits the complete security decision above the fold on standard phones using Sahl dark emerald UI,
 * 5 free zero-API-key real-time security layers in parallel coroutines, and a 1-tap non-breaking
 * "Recommended Actions" optimizer.
 */
class LinkPopupActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var inspectJob: Job? = null
    private var vtJob: Job? = null

    // Inspection state
    private var initialRawUrl = ""
    private var activeUrl = ""
    private var undoUrl: String? = null
    private var hardenedApplied = false
    private var pathExpanded = false
    private var paramsExpanded = false

    private var deception = OfflineDeceptionDetector.analyze("")
    private var redirectResult = RedirectResult(CheckState.PENDING, emptyList())
    private var rdapResult = RdapResult(RdapStatus.PENDING)
    private var dohResult = DohThreatResult(state = CheckState.PENDING)
    private var openPhishHit = false
    private var hashBlocklistHit = false
    private var openPhishDone = false
    private var vtResult = VirusTotalResult(VtCheckState.IDLE)
    private var currentPlan: RecommendedActionsPlan? = null
    private var currentVerdict = UnifiedVerdict(LinkVerdictLevel.SAFE, emptyList())
    private var paramItems: List<QueryParamItem> = emptyList()
    private val removedParamIndices = mutableSetOf<Int>()

    // Views — Top Bar & Verdict
    private lateinit var topBar: LinearLayout
    private lateinit var verdictCard: LinearLayout
    private lateinit var verdictIconBg: FrameLayout
    private lateinit var verdictIcon: ImageView
    private lateinit var verdictTitle: TextView
    private lateinit var verdictSummary: TextView
    private lateinit var verdictPill: TextView

    // Views — Domain Card
    private lateinit var domainCard: LinearLayout
    private lateinit var domainIcon: ImageView
    private lateinit var domainTitle: TextView
    private lateinit var mapPill: TextView
    private lateinit var urlPreview: TextView
    private lateinit var chipsRow: LinearLayout
    private lateinit var httpsNote: TextView

    // Views — Recommended Actions Pill & Hardened Bar
    private lateinit var recActionsCard: LinearLayout
    private lateinit var recActionsTitle: TextView
    private lateinit var recActionsSub: TextView
    private lateinit var hardenedBar: LinearLayout

    // Views — Query Parameters Accordion
    private lateinit var paramsHeader: LinearLayout
    private lateinit var paramsTitle: TextView
    private lateinit var paramsTrackBadge: TextView
    private lateinit var paramsChevron: ImageView
    private lateinit var paramsBody: LinearLayout

    // Views — Security Checks Card
    private lateinit var chkRedirectDot: View
    private lateinit var chkRedirectVal: TextView
    private lateinit var chkAgeDot: View
    private lateinit var chkAgeVal: TextView
    private lateinit var chkFeedsDot: View
    private lateinit var chkFeedsVal: TextView
    private lateinit var chkVtDot: View
    private lateinit var chkVtVal: TextView
    private lateinit var chkVtAction: TextView
    private lateinit var trustButton: LinearLayout
    private lateinit var trustIcon: ImageView
    private lateinit var trustLabel: TextView
    private lateinit var safePreviewBtn: LinearLayout

    // Views — Pinned Bottom Action Bar
    private lateinit var bottomBar: LinearLayout
    private lateinit var primaryBtn: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(0.55f)
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        }
        val input = intent.getStringExtra("url")
            ?: intent.dataString
            ?: intent.getStringExtra(Intent.EXTRA_TEXT)
            ?: ""
        val first = LinkCleaner.findUrl(input)
        if (first == null) {
            startActivity(Intent(this, LinkActivity::class.java).putExtra(Intent.EXTRA_TEXT, input))
            finish()
            return
        }

        // Trusted hosts still run the full inspection pipeline so confirmed threat-feed blocks win.

        buildUi()
        inspectUrl(first, resetHardened = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val input = intent.getStringExtra("url")
            ?: intent.dataString
            ?: intent.getStringExtra(Intent.EXTRA_TEXT)
            ?: return
        val nextUrl = LinkCleaner.findUrl(input)
        if (nextUrl == null) {
            finish()
            return
        }
        if (!::topBar.isInitialized) buildUi()
        inspectUrl(nextUrl, resetHardened = true)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ───────────────────────── Zero-Scroll Layout ─────────────────────────

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(SahlLinkUi.BG)
                cornerRadii = floatArrayOf(dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(), 0f, 0f, 0f, 0f)
            }
            clipToOutline = true
            isClickable = true
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        // Subtle sheet handle, centered above the existing SahlLink card stack.
        root.addView(View(this).apply {
            background = SahlLinkUi.roundedBg(this@LinkPopupActivity, SahlLinkUi.SUB, 3)
            alpha = 0.55f
        }, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(7)
            bottomMargin = dp(2)
        })

        // 1. Top Bar (status bar inset applied dynamically)
        topBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(4))
        }
        val brandBadge = FrameLayout(this).apply {
            background = SahlLinkUi.roundedBg(this@LinkPopupActivity, SahlLinkUi.withAlpha(SahlLinkUi.EMERALD, 0.16f), 10)
            addView(SahlLinkUi.icon(this@LinkPopupActivity, R.drawable.ic_shield, 18, SahlLinkUi.EMERALD).apply {
                layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
            })
        }
        topBar.addView(brandBadge, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(10) })
        topBar.addView(
            SahlLinkUi.text(this, getString(R.string.sl_title), 18f, SahlLinkUi.TEXT, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        topBar.addView(
            SahlLinkUi.iconButton(
                this, R.drawable.ic_history, getString(R.string.sl_sheet_trusted_history), SahlLinkUi.SUB, 36, 18
            ) {
                SahlLinkUi.showTrustedAndHistorySheet(
                    this,
                    onSelectHistoryUrl = { url -> inspectUrl(url, resetHardened = true) },
                    onTrustedChanged = { renderAll() }
                )
            },
            LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(8) }
        )
        topBar.addView(
            SahlLinkUi.iconButton(
                this, R.drawable.ic_settings, getString(R.string.sl_sheet_settings), SahlLinkUi.SUB, 36, 18
            ) {
                SahlLinkUi.showSettingsSheet(this) {
                    if (LinkSafety.key(this).isNotEmpty()) triggerVirusTotalScan()
                    renderAll()
                }
            }
        )
        root.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Middle Content Area (fits above fold with zero scroll; ScrollView only activates if user expands params)
        val contentCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(3), dp(12), dp(4))
        }

        // 2. Unified Verdict Header Card
        verdictCard = SahlLinkUi.cardBox(this, radiusDp = 16, padH = 12, padV = 9)
        val verdictRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        verdictIconBg = FrameLayout(this).apply {
            background = SahlLinkUi.roundedBg(this@LinkPopupActivity, SahlLinkUi.withAlpha(SahlLinkUi.EMERALD, 0.16f), 12)
        }
        verdictIcon = SahlLinkUi.icon(this, R.drawable.ic_shield, 22, SahlLinkUi.EMERALD).apply {
            layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
        }
        verdictIconBg.addView(verdictIcon)
        verdictRow.addView(verdictIconBg, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) })

        val verdictTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        verdictTitle = SahlLinkUi.text(this, getString(R.string.sl_verdict_checking), 16.5f, SahlLinkUi.TEXT, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        verdictSummary = SahlLinkUi.text(this, getString(R.string.sl_summary_checking), 12f, SahlLinkUi.SUB).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        verdictTextCol.addView(verdictTitle)
        verdictTextCol.addView(verdictSummary)
        verdictRow.addView(verdictTextCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })

        verdictPill = SahlLinkUi.pillChip(this, getString(R.string.sl_pill_checking), SahlLinkUi.EMERALD)
        verdictRow.addView(verdictPill)
        verdictCard.addView(verdictRow)
        contentCol.addView(verdictCard, cardLp(6))

        // 3. Highlighted Domain & Link Type Card
        domainCard = SahlLinkUi.cardBox(this, radiusDp = 16, padH = 12, padV = 10)
        val domainTop = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        domainIcon = SahlLinkUi.icon(this, R.drawable.ic_lock, 18, SahlLinkUi.EMERALD)
        domainTop.addView(domainIcon, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
        domainTitle = SahlLinkUi.text(this, "", 16.5f, SahlLinkUi.TEXT, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textDirection = View.TEXT_DIRECTION_LTR
        }
        domainTop.addView(domainTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        mapPill = SahlLinkUi.pillChip(this, getString(R.string.map_open_converter), SahlLinkUi.EMERALD).apply {
            visibility = View.GONE
            setOnClickListener {
                startActivity(Intent(this@LinkPopupActivity, MapLinkActivity::class.java).putExtra("url", currentUrl()))
                finish()
            }
        }
        domainTop.addView(mapPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        })
        domainCard.addView(domainTop)

        urlPreview = SahlLinkUi.text(this, "", 12f, SahlLinkUi.SUB).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            textDirection = View.TEXT_DIRECTION_LTR
            setPadding(0, dp(4), 0, 0)
            setOnClickListener {
                pathExpanded = !pathExpanded
                maxLines = if (pathExpanded) 12 else 2
            }
        }
        domainCard.addView(urlPreview)

        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, 0)
        }
        chipsScroll.addView(chipsRow)
        domainCard.addView(chipsScroll)

        httpsNote = SahlLinkUi.text(this, getString(R.string.sl_https_unsupported), 11.5f, SahlLinkUi.GOLD, bold = true).apply {
            visibility = View.GONE
            setPadding(0, dp(5), 0, 0)
        }
        domainCard.addView(httpsNote)
        contentCol.addView(domainCard, cardLp(6))

        // 4. Smart 1-Tap "Recommended Actions" Pill (shown only when >= 1 safe fix exists)
        recActionsCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = SahlLinkUi.rippleBg(
                this@LinkPopupActivity,
                SahlLinkUi.withAlpha(SahlLinkUi.EMERALD, 0.12f),
                16,
                SahlLinkUi.withAlpha(SahlLinkUi.EMERALD, 0.45f)
            )
            setPadding(dp(12), dp(9), dp(12), dp(9))
            visibility = View.GONE
            setOnClickListener { applyRecommendedActions() }
        }
        val fixBadge = FrameLayout(this).apply {
            background = SahlLinkUi.roundedBg(this@LinkPopupActivity, SahlLinkUi.withAlpha(SahlLinkUi.EMERALD, 0.2f), 10)
            addView(SahlLinkUi.icon(this@LinkPopupActivity, R.drawable.ic_auto_fix, 17, SahlLinkUi.EMERALD).apply {
                layoutParams = FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER)
            })
        }
        recActionsCard.addView(fixBadge, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(10) })
        val recTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        recActionsTitle = SahlLinkUi.text(this, "", 13.5f, SahlLinkUi.EMERALD, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        recActionsSub = SahlLinkUi.text(this, "", 11.5f, SahlLinkUi.SUB).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        recTextCol.addView(recActionsTitle)
        recTextCol.addView(recActionsSub)
        recActionsCard.addView(recTextCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        contentCol.addView(recActionsCard, cardLp(6))

        // Compact "Link Hardened" bar (shown after applying Recommended Actions, with Undo)
        hardenedBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = SahlLinkUi.roundedBg(
                this@LinkPopupActivity,
                SahlLinkUi.withAlpha(SahlLinkUi.EMERALD, 0.1f),
                14,
                SahlLinkUi.withAlpha(SahlLinkUi.EMERALD, 0.35f)
            )
            setPadding(dp(12), dp(7), dp(10), dp(7))
            visibility = View.GONE
        }
        hardenedBar.addView(SahlLinkUi.icon(this, R.drawable.ic_check, 16, SahlLinkUi.EMERALD), LinearLayout.LayoutParams(dp(16), dp(16)).apply {
            marginEnd = dp(8)
        })
        hardenedBar.addView(
            SahlLinkUi.text(this, getString(R.string.sl_fix_hardened), 13f, SahlLinkUi.EMERALD, bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val undoBtn = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            background = SahlLinkUi.rippleBg(this@LinkPopupActivity, SahlLinkUi.SURFACE, 10, SahlLinkUi.BORDER)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { undoHardening() }
        }
        undoBtn.addView(SahlLinkUi.icon(this, R.drawable.ic_undo, 14, SahlLinkUi.SUB), LinearLayout.LayoutParams(dp(14), dp(14)).apply {
            marginEnd = dp(4)
        })
        undoBtn.addView(SahlLinkUi.text(this, getString(R.string.sl_fix_undo), 11.5f, SahlLinkUi.TEXT, bold = true))
        hardenedBar.addView(undoBtn)
        contentCol.addView(hardenedBar, cardLp(6))

        // 5. Collapsed Query Parameters Accordion
        val paramsCard = SahlLinkUi.cardBox(this, radiusDp = 14, padH = 12, padV = 0)
        paramsHeader = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(9), 0, dp(9))
            isClickable = true
            setOnClickListener {
                if (paramItems.isEmpty()) return@setOnClickListener
                paramsExpanded = !paramsExpanded
                paramsBody.visibility = if (paramsExpanded) View.VISIBLE else View.GONE
                paramsChevron.animate().rotation(if (paramsExpanded) 180f else 0f).setDuration(150).start()
            }
        }
        paramsHeader.addView(SahlLinkUi.icon(this, R.drawable.ic_tune, 16, SahlLinkUi.SUB), LinearLayout.LayoutParams(dp(16), dp(16)).apply {
            marginEnd = dp(8)
        })
        paramsTitle = SahlLinkUi.text(this, getString(R.string.sl_params_header, 0), 13f, SahlLinkUi.TEXT, bold = true)
        paramsHeader.addView(paramsTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        paramsTrackBadge = SahlLinkUi.pillChip(this, "", SahlLinkUi.GOLD).apply { visibility = View.GONE }
        paramsHeader.addView(paramsTrackBadge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(6)
        })
        paramsChevron = SahlLinkUi.icon(this, R.drawable.ic_chevron_down, 18, SahlLinkUi.SUB)
        paramsHeader.addView(paramsChevron)
        paramsCard.addView(paramsHeader)

        paramsBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, 0, 0, dp(10))
        }
        paramsCard.addView(paramsBody)
        contentCol.addView(paramsCard, cardLp(6))

        // 6. Compact Security Checks Card
        val checksCard = SahlLinkUi.cardBox(this, radiusDp = 16, padH = 12, padV = 10)
        checksCard.addView(SahlLinkUi.text(this, getString(R.string.sl_checks_header), 10.5f, SahlLinkUi.SUB, bold = true).apply {
            letterSpacing = 0.08f
            setPadding(0, 0, 0, dp(6))
        })

        val (rRow, rDot, rVal) = buildCheckRow(getString(R.string.sl_chk_redirect))
        chkRedirectDot = rDot; chkRedirectVal = rVal
        checksCard.addView(rRow)

        val (aRow, aDot, aVal) = buildCheckRow(getString(R.string.sl_chk_age))
        chkAgeDot = aDot; chkAgeVal = aVal
        checksCard.addView(aRow)

        val (fRow, fDot, fVal) = buildCheckRow(getString(R.string.sl_chk_feeds))
        chkFeedsDot = fDot; chkFeedsVal = fVal
        checksCard.addView(fRow)

        // VirusTotal row with optional compact Scan button
        val vtRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, dp(3))
        }
        chkVtDot = SahlLinkUi.statusDot(this, SahlLinkUi.SUB, 8)
        vtRow.addView(chkVtDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
        vtRow.addView(SahlLinkUi.text(this, getString(R.string.sl_chk_vt), 12.5f, SahlLinkUi.SUB), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })
        chkVtVal = SahlLinkUi.text(this, "", 12.5f, SahlLinkUi.TEXT, bold = true).apply {
            gravity = Gravity.END
            textAlignment = View.TEXT_ALIGNMENT_VIEW_END
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener {
                if (vtResult.state == VtCheckState.DONE) {
                    val target = redirectResult.finalUrl.takeIf { it.isNotBlank() && redirectResult.hopCount > 0 } ?: currentUrl()
                    LinkActivity.openInBrowser(this@LinkPopupActivity, LinkSafety.vtReport(target))
                }
            }
        }
        vtRow.addView(chkVtVal, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        chkVtAction = SahlLinkUi.pillChip(this, getString(R.string.sl_val_vt_scan), SahlLinkUi.EMERALD).apply {
            isClickable = true
            setOnClickListener {
                if (LinkSafety.key(this@LinkPopupActivity).isEmpty()) {
                    SahlLinkUi.showVirusTotalKeySheet(this@LinkPopupActivity) { triggerVirusTotalScan() }
                } else {
                    triggerVirusTotalScan()
                }
            }
        }
        vtRow.addView(chkVtAction, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        })
        checksCard.addView(vtRow)

        // Divider + Secondary footer (Always trust + Safe Preview)
        checksCard.addView(View(this).apply { setBackgroundColor(SahlLinkUi.BORDER) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(6); bottomMargin = dp(6)
        })

        val secondaryRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        trustButton = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            isEnabled = true
            minimumHeight = dp(30)
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = SahlLinkUi.rippleBg(
                this@LinkPopupActivity, SahlLinkUi.SURFACE, 12, SahlLinkUi.BORDER
            )
            setOnClickListener {
                val exactHost = LinkSafety.normHost(android.net.Uri.parse(currentUrl()).host.orEmpty())
                    .ifEmpty { deception.host.ifEmpty { deception.registrableDomain } }
                if (exactHost.isNotEmpty()) {
                    if (LinkSafety.isTrusted(this@LinkPopupActivity, currentUrl())) {
                        LinkSafety.untrustDomain(this@LinkPopupActivity, exactHost)
                    } else {
                        LinkSafety.trustDomain(this@LinkPopupActivity, exactHost)
                    }
                    recomputeVerdict()
                    renderAll()
                }
            }
        }
        trustIcon = SahlLinkUi.icon(this, R.drawable.ic_shield_check, 14, SahlLinkUi.GOLD)
        trustButton.addView(trustIcon, LinearLayout.LayoutParams(dp(14), dp(14)).apply {
            marginEnd = dp(5)
        })
        trustLabel = SahlLinkUi.text(this, "", 11.5f, SahlLinkUi.TEXT, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        trustButton.addView(trustLabel)
        secondaryRow.addView(trustButton, LinearLayout.LayoutParams(0, dp(30), 1f).apply {
            marginEnd = dp(6)
        })

        safePreviewBtn = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = SahlLinkUi.rippleBg(
                this@LinkPopupActivity, SahlLinkUi.SURFACE, 12, SahlLinkUi.BORDER
            )
            setPadding(dp(9), dp(5), dp(9), dp(5))
            setOnClickListener {
                val host = deception.host.ifEmpty { deception.registrableDomain }
                if (host.isNotEmpty()) {
                    LinkActivity.openInBrowser(this@LinkPopupActivity, UnifiedVerdictEngine.urlScanPreviewUrl(host))
                }
            }
        }
        safePreviewBtn.addView(SahlLinkUi.icon(this, R.drawable.ic_visibility, 14, SahlLinkUi.GOLD), LinearLayout.LayoutParams(dp(14), dp(14)).apply {
            marginEnd = dp(5)
        })
        safePreviewBtn.addView(SahlLinkUi.text(this, getString(R.string.sl_safe_preview), 11.5f, SahlLinkUi.TEXT, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        secondaryRow.addView(safePreviewBtn)
        checksCard.addView(secondaryRow)
        contentCol.addView(checksCard, cardLp(4))

        val scroll = ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isVerticalScrollBarEnabled = false
            addView(contentCol)
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 7. Pinned Bottom Action Bar (navigationBarsPadding applied cleanly)
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(SahlLinkUi.BG)
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        root.addView(View(this).apply { setBackgroundColor(SahlLinkUi.BORDER) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))

        primaryBtn = SahlLinkUi.pillButton(
            this,
            getString(R.string.sl_btn_open_link),
            SahlLinkUi.EMERALD,
            SahlLinkUi.EMERALD_DARK_TEXT,
            null,
            46,
            15f
        ) {
            when (currentVerdict.level) {
                LinkVerdictLevel.DANGEROUS -> finish()
                LinkVerdictLevel.SAFE, LinkVerdictLevel.CAUTION -> LinkActivity.openInBrowser(this, currentUrl()) { finish() }
            }
        }
        bottomBar.addView(primaryBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
            bottomMargin = dp(8)
        })

        val secondaryActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        secondaryActions.addView(buildSecondaryAction(R.drawable.ic_open_in_new, getString(R.string.sl_btn_open_with)) {
            if (currentVerdict.level == LinkVerdictLevel.DANGEROUS) {
                SahlLinkUi.showDangerConfirmSheet(
                    this,
                    currentUrl(),
                    onOpenAnyway = { LinkActivity.openInBrowser(this, currentUrl(), ask = true) { finish() } },
                    onStaySafe = { finish() }
                )
            } else {
                LinkActivity.openInBrowser(this, currentUrl(), ask = true) { finish() }
            }
        })
        secondaryActions.addView(buildSecondaryAction(R.drawable.ic_copy, getString(R.string.sl_btn_copy)) {
            copy(currentUrl())
        })
        secondaryActions.addView(buildSecondaryAction(R.drawable.ic_share, getString(R.string.sl_btn_share)) {
            shareText(currentUrl())
        })
        secondaryActions.addView(buildSecondaryAction(R.drawable.ic_close, getString(R.string.sl_btn_close)) {
            finish()
        })
        bottomBar.addView(secondaryActions)
        root.addView(bottomBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { finish() }
        }
        val sheetHeight = (resources.displayMetrics.heightPixels * 0.84f).toInt()
        overlay.addView(root, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, sheetHeight, Gravity.BOTTOM
        ))
        setContentView(overlay)

        // Edge-to-edge WindowInsets: ensure sheet clears status bar + cutout + nav bar in portrait & landscape
        val topBase = topBar.paddingTop
        val botBase = bottomBar.paddingBottom
        overlay.setOnApplyWindowInsetsListener { _, insets ->
            val (topInset, botInset, leftInset, rightInset) = if (Build.VERSION.SDK_INT >= 30) {
                val ins = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                intArrayOf(ins.top, ins.bottom, ins.left, ins.right)
            } else {
                @Suppress("DEPRECATION")
                intArrayOf(insets.systemWindowInsetTop, insets.systemWindowInsetBottom, insets.systemWindowInsetLeft, insets.systemWindowInsetRight)
            }
            val availH = (resources.displayMetrics.heightPixels - topInset - dp(12)).coerceAtLeast(dp(320))
            val targetH = minOf((resources.displayMetrics.heightPixels * 0.84f).toInt(), availH)
            val lp = root.layoutParams as? FrameLayout.LayoutParams
            if (lp != null && lp.height != targetH) {
                lp.height = targetH
                root.layoutParams = lp
            }
            topBar.setPadding(dp(14) + leftInset, topBase, dp(14) + rightInset, topBar.paddingBottom)
            bottomBar.setPadding(dp(14) + leftInset, bottomBar.paddingTop, dp(14) + rightInset, botBase + botInset)
            insets
        }
        overlay.requestApplyInsets()
    }

    private fun cardLp(bottomDp: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = dp(bottomDp) }

    private fun buildCheckRow(labelText: String): Triple<LinearLayout, View, TextView> {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val dot = SahlLinkUi.statusDot(this, SahlLinkUi.SUB, 8)
        row.addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
        row.addView(
            SahlLinkUi.text(this, labelText, 12.5f, SahlLinkUi.SUB),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            }
        )
        val value = SahlLinkUi.text(this, getString(R.string.sl_val_checking), 12.5f, SahlLinkUi.TEXT, bold = true).apply {
            gravity = Gravity.END
            textAlignment = View.TEXT_ALIGNMENT_VIEW_END
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        row.addView(value, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return Triple(row, dot, value)
    }

    private fun buildSecondaryAction(iconRes: Int, labelText: String, onTap: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = SahlLinkUi.rippleBg(this@LinkPopupActivity, Color.TRANSPARENT, 12)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(SahlLinkUi.icon(this@LinkPopupActivity, iconRes, 19, SahlLinkUi.SUB))
            addView(SahlLinkUi.text(this@LinkPopupActivity, labelText, 11f, SahlLinkUi.SUB, bold = true).apply {
                gravity = Gravity.CENTER
                textAlignment = View.TEXT_ALIGNMENT_CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            })
            setOnClickListener { onTap() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

    // ───────────────────────── Inspection Pipeline ─────────────────────────

    private fun inspectUrl(rawUrl: String, resetHardened: Boolean) {
        inspectJob?.cancel()
        vtJob?.cancel()

        if (resetHardened) {
            initialRawUrl = rawUrl
            undoUrl = null
            hardenedApplied = false
        }
        activeUrl = rawUrl
        removedParamIndices.clear()
        rebuildParamAccordion(activeUrl)

        // Instant offline layer (0 ms, no blocking disk I/O on UI thread)
        deception = OfflineDeceptionDetector.analyze(activeUrl)
        openPhishHit = false
        hashBlocklistHit = false
        redirectResult = RedirectResult(CheckState.PENDING, listOf(activeUrl))
        rdapResult = RdapResult(RdapStatus.PENDING)
        dohResult = DohThreatResult(state = CheckState.PENDING)
        openPhishDone = false
        vtResult = VirusTotalResult(if (LinkSafety.key(this).isEmpty()) VtCheckState.NO_KEY else VtCheckState.IDLE)
        currentPlan = null

        recomputeVerdict()
        renderAll()

        // Launch all 5 security layers + Recommended Actions probe in parallel coroutines
        inspectJob = scope.launch {
            val startUrl = activeUrl

            // Step A: Unwrap known link wrappers and shortener redirects (so all checks inspect the FINAL destination)
            val (preUnwrapped, _) = LinkOptimizer.unwrapKnownWrappers(LinkOptimizer.stripInvisibleChars(startUrl))
            val preDeception = OfflineDeceptionDetector.analyze(preUnwrapped)
            val unwrappedRedirect = RedirectUnwrapper.unwrap(
                preUnwrapped,
                onlyIfShortener = !preDeception.isShortener
            )
            redirectResult = unwrappedRedirect
            val inspectTarget = unwrappedRedirect.finalUrl.ifBlank { preUnwrapped }
            val targetDeception = OfflineDeceptionDetector.analyze(inspectTarget)

            // Update deception with final destination awareness (preserving initial deception flags too!)
            deception = targetDeception.copy(
                hasInvisibleChars = deception.hasInvisibleChars || targetDeception.hasInvisibleChars,
                hasUserInfoSpoof = deception.hasUserInfoSpoof || targetDeception.hasUserInfoSpoof,
                hasPunycodeOrHomograph = deception.hasPunycodeOrHomograph || targetDeception.hasPunycodeOrHomograph,
                impersonatedBrand = deception.impersonatedBrand ?: targetDeception.impersonatedBrand
            )
            recomputeVerdict()
            renderAll()

            // Step B: Run RDAP, Dual DoH, OpenPhish refresh, and Recommended Actions HTTPS probe in parallel (<2.5s)
            val rdapDeferred = async {
                RdapClient.lookup(deception.registrableDomain, FileRdapCache(this@LinkPopupActivity))
            }
            val dohDeferred = async {
                DualDohClient.checkHost(deception.host.ifEmpty { deception.registrableDomain })
            }
            val openPhishDeferred = async(Dispatchers.IO) {
                OpenPhishStore.ensureFreshAndCheck(this@LinkPopupActivity, inspectTarget) ||
                    OpenPhishStore.isListedOffline(this@LinkPopupActivity, startUrl)
            }
            val blocklistDeferred = async(Dispatchers.IO) {
                HashBlocklistStore.contains(this@LinkPopupActivity, deception.host) ||
                    HashBlocklistStore.contains(this@LinkPopupActivity, deception.registrableDomain)
            }
            val planDeferred = async {
                LinkOptimizer.buildPlan(
                    url = startUrl,
                    resolvedRedirectUrl = if (unwrappedRedirect.hopCount > 0) unwrappedRedirect.finalUrl else null,
                    redirectHopCount = unwrappedRedirect.hopCount
                )
            }

            rdapResult = rdapDeferred.await()
            dohResult = dohDeferred.await()
            openPhishHit = openPhishDeferred.await()
            hashBlocklistHit = blocklistDeferred.await()
            openPhishDone = true
            currentPlan = planDeferred.await()

            recomputeVerdict()
            renderAll()

            LinkHistoryStore.record(
                this@LinkPopupActivity,
                currentUrl(),
                deception.registrableDomain.ifEmpty { deception.host },
                currentVerdict.level
            )

            // Auto-scan VirusTotal if user configured a free key — NEVER auto-submit private/LAN URLs
            // or URLs with sensitive tokens/credentials in query parameters (user can still tap Scan manually).
            val vtCandidate = redirectResult.finalUrl.takeIf { it.isNotBlank() && redirectResult.hopCount > 0 } ?: currentUrl()
            if (LinkSafety.key(this@LinkPopupActivity).isNotEmpty() &&
                !deception.isPrivateOrLocalHost &&
                !LinkOptimizer.hasSensitiveQueryParams(vtCandidate)
            ) {
                triggerVirusTotalScan()
            }
        }
    }

    private fun triggerVirusTotalScan() {
        val key = LinkSafety.key(this)
        if (key.isEmpty()) {
            vtResult = VirusTotalResult(VtCheckState.NO_KEY)
            renderAll()
            return
        }
        val target = redirectResult.finalUrl.takeIf { it.isNotBlank() && redirectResult.hopCount > 0 } ?: currentUrl()
        if (deception.isPrivateOrLocalHost) {
            android.widget.Toast.makeText(this, R.string.sl_chip_local, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        vtJob?.cancel()
        vtResult = VirusTotalResult(VtCheckState.SCANNING)
        renderAll()

        vtJob = scope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val v = LinkSafety.virusTotal(key, target)
                    if (v == null) VirusTotalResult(VtCheckState.ERROR, errorResId = R.string.vt_slow)
                    else VirusTotalResult(VtCheckState.DONE, v.malicious, v.suspicious, v.total, tier1Flagged = v.tier1Flagged)
                } catch (_: SecurityException) {
                    VirusTotalResult(VtCheckState.ERROR, errorResId = R.string.vt_bad_key)
                } catch (_: Throwable) {
                    VirusTotalResult(VtCheckState.ERROR, errorResId = R.string.vt_error)
                }
            }
            vtResult = res
            recomputeVerdict()
            renderAll()
        }
    }

    private fun applyRecommendedActions() {
        val plan = currentPlan ?: return
        if (!plan.hasActions) return
        undoUrl = activeUrl
        hardenedApplied = true
        inspectUrl(plan.hardenedUrl, resetHardened = false)
    }

    private fun undoHardening() {
        val prev = undoUrl ?: return
        undoUrl = null
        hardenedApplied = false
        inspectUrl(prev, resetHardened = false)
    }

    /** Always returns the currently active/cleaned/hardened URL with any manual parameter toggles applied. */
    private fun currentUrl(): String {
        if (paramItems.isEmpty() || removedParamIndices.isEmpty()) return activeUrl
        var idx = 0
        return LinkOptimizer.rebuildWithParams(activeUrl) {
            val keep = idx !in removedParamIndices
            idx++
            keep
        }
    }

    private fun rebuildParamAccordion(url: String) {
        paramItems = LinkOptimizer.parseQueryParams(url)
        paramsBody.removeAllViews()
        paramsTitle.text = getString(R.string.sl_params_header, paramItems.size)
        val trackingCount = paramItems.count { it.isTracking }
        if (trackingCount > 0) {
            paramsTrackBadge.visibility = View.VISIBLE
            paramsTrackBadge.text = getString(R.string.sl_params_tracking_badge) + " ($trackingCount)"
        } else {
            paramsTrackBadge.visibility = View.GONE
        }
        paramsChevron.visibility = if (paramItems.isEmpty()) View.INVISIBLE else View.VISIBLE
        if (paramItems.isEmpty()) {
            paramsExpanded = false
            paramsBody.visibility = View.GONE
            paramsChevron.rotation = 0f
            return
        }

        val checkboxes = mutableListOf<Pair<Int, CheckBox>>()
        paramItems.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, dp(2))
            }
            val cb = CheckBox(this).apply {
                isChecked = index !in removedParamIndices // Checked = KEPT
                text = "${item.name}=${item.value.take(36)}"
                typeface = sahlFont()
                textSize = 12f
                setTextColor(SahlLinkUi.TEXT)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                buttonTintList = ColorStateList.valueOf(SahlLinkUi.EMERALD)
                setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) removedParamIndices.remove(index) else removedParamIndices.add(index)
                    urlPreview.text = currentUrl()
                    recomputeVerdict()
                    renderAll()
                }
            }
            checkboxes += index to cb
            row.addView(cb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (item.isTracking) {
                row.addView(SahlLinkUi.pillChip(this, getString(R.string.sl_params_tracking_badge), SahlLinkUi.GOLD))
            } else if (item.isProtected) {
                row.addView(SahlLinkUi.pillChip(this, getString(R.string.sl_params_protected_badge), SahlLinkUi.EMERALD))
            }
            paramsBody.addView(row)
        }

        val btnRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        btnRow.addView(
            SahlLinkUi.pillButton(
                this, getString(R.string.sl_params_strip_trackers), SahlLinkUi.SURFACE, SahlLinkUi.EMERALD, SahlLinkUi.BORDER, 34, 12f
            ) {
                checkboxes.forEach { (idx, cb) ->
                    cb.isChecked = !paramItems[idx].isTracking
                }
            },
            LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(8) }
        )
        btnRow.addView(
            SahlLinkUi.pillButton(
                this, getString(R.string.sl_params_keep_all), SahlLinkUi.SURFACE, SahlLinkUi.SUB, SahlLinkUi.BORDER, 34, 12f
            ) {
                checkboxes.forEach { (_, cb) -> cb.isChecked = true }
            },
            LinearLayout.LayoutParams(0, dp(34), 1f)
        )
        paramsBody.addView(btnRow)
    }

    private fun recomputeVerdict() {
        currentVerdict = UnifiedVerdictEngine.evaluate(
            deception = deception,
            redirect = redirectResult,
            rdap = rdapResult,
            doh = dohResult,
            openPhishHit = openPhishHit,
            hashBlocklistHit = hashBlocklistHit,
            virusTotal = vtResult,
            trustedDomain = LinkSafety.isTrusted(this, currentUrl()),
            openPhishDone = openPhishDone
        )
    }

    // ───────────────────────── Unified Rendering ─────────────────────────

    private fun renderAll() {
        val checking = redirectResult.state == CheckState.PENDING ||
            dohResult.state == CheckState.PENDING ||
            rdapResult.status == RdapStatus.PENDING
        val trusted = LinkSafety.isTrusted(this, currentUrl())

        // 1. Unified Verdict Header Card (single non-contradictory state)
        val accent: Int
        val iconRes: Int
        val titleStr: String
        val pillStr: String
        when {
            currentVerdict.level == LinkVerdictLevel.DANGEROUS -> {
                accent = SahlLinkUi.DANGER
                iconRes = R.drawable.ic_shield_danger
                titleStr = getString(R.string.sl_verdict_danger)
                pillStr = getString(R.string.sl_pill_danger)
            }
            currentVerdict.level == LinkVerdictLevel.CAUTION -> {
                accent = SahlLinkUi.GOLD
                iconRes = R.drawable.ic_shield_alert
                titleStr = getString(R.string.sl_verdict_caution)
                pillStr = getString(R.string.sl_pill_caution)
            }
            checking -> {
                accent = SahlLinkUi.EMERALD
                iconRes = R.drawable.ic_shield
                titleStr = getString(R.string.sl_verdict_checking)
                pillStr = getString(R.string.sl_pill_checking)
            }
            else -> {
                accent = SahlLinkUi.EMERALD
                iconRes = R.drawable.ic_shield
                titleStr = getString(R.string.sl_verdict_safe)
                pillStr = getString(R.string.sl_pill_secure)
            }
        }

        verdictCard.background = SahlLinkUi.roundedBg(
            this, SahlLinkUi.CARD, 16, SahlLinkUi.withAlpha(accent, if (currentVerdict.level == LinkVerdictLevel.SAFE) 0.45f else 0.7f)
        )
        verdictIconBg.background = SahlLinkUi.roundedBg(this, SahlLinkUi.withAlpha(accent, 0.16f), 12)
        verdictIcon.setImageResource(iconRes)
        verdictIcon.setColorFilter(accent)
        verdictTitle.text = titleStr
        verdictTitle.setTextColor(if (currentVerdict.level == LinkVerdictLevel.SAFE) SahlLinkUi.TEXT else accent)
        verdictPill.text = pillStr
        verdictPill.setTextColor(accent)
        verdictPill.background = SahlLinkUi.roundedBg(this, SahlLinkUi.withAlpha(accent, 0.16f), 10, SahlLinkUi.withAlpha(accent, 0.45f))
        verdictSummary.text = buildVerdictSummary(checking, trusted)

        // 2. Domain & Link Type Card
        val urlNow = currentUrl()
        val parsed = LinkOptimizer.parseUrl(LinkOptimizer.stripInvisibleChars(urlNow))
        val isHttps = parsed?.scheme == "https"
        domainIcon.setImageResource(
            when {
                deception.isRawIp -> R.drawable.ic_globe
                isHttps -> R.drawable.ic_lock
                else -> R.drawable.ic_lock_open
            }
        )
        domainIcon.setColorFilter(
            when {
                currentVerdict.level == LinkVerdictLevel.DANGEROUS -> SahlLinkUi.DANGER
                !isHttps && !deception.isPrivateOrLocalHost -> SahlLinkUi.GOLD
                else -> SahlLinkUi.EMERALD
            }
        )
        domainTitle.text = deception.registrableDomain.ifEmpty { deception.host.ifEmpty { urlNow } }
        urlPreview.text = urlNow
        mapPill.visibility = if (MapLinkConverter.isMapUrl(urlNow) || MapLinkConverter.isMapUrl(initialRawUrl)) {
            View.VISIBLE
        } else {
            View.GONE
        }

        chipsRow.removeAllViews()
        fun addChip(label: String, color: Int) {
            chipsRow.addView(
                SahlLinkUi.pillChip(this, label, color),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(6)
                }
            )
        }
        if (redirectResult.state == CheckState.DONE) {
            if (redirectResult.hopCount > 0) {
                addChip(
                    getString(R.string.sl_chip_redirect, redirectResult.hopCount),
                    if (redirectResult.isCrossDomainShortlinkRedirect) SahlLinkUi.GOLD else SahlLinkUi.SUB
                )
            } else {
                addChip(getString(R.string.sl_chip_direct), SahlLinkUi.EMERALD)
            }
        }
        if (isHttps) {
            addChip(getString(R.string.sl_chip_https), SahlLinkUi.EMERALD)
        } else if (deception.isPrivateOrLocalHost) {
            addChip(getString(R.string.sl_chip_local), SahlLinkUi.SUB)
        } else if (parsed?.scheme == "http") {
            addChip(getString(R.string.sl_chip_http), SahlLinkUi.GOLD)
        }
        if (deception.isExecutableDownload) {
            val isApk = deception.downloadLabel?.contains("APK", ignoreCase = true) == true
            addChip(getString(if (isApk) R.string.sl_chip_apk else R.string.sl_chip_download), SahlLinkUi.GOLD)
        } else if (deception.downloadLabel != null) {
            addChip(getString(R.string.sl_chip_download), SahlLinkUi.SUB)
        }
        if (rdapResult.isNewDomain) {
            addChip(getString(R.string.sl_chip_new_domain), SahlLinkUi.GOLD)
        }
        if (deception.hasPunycodeOrHomograph || deception.hasUserInfoSpoof || deception.hasInvisibleChars) {
            addChip(getString(R.string.sl_chip_deception), SahlLinkUi.DANGER)
        }

        httpsNote.visibility = if (currentPlan?.httpsUnsupported == true) View.VISIBLE else View.GONE

        // 3. Recommended Actions Pill vs Hardened Bar
        val plan = currentPlan
        if (plan != null && plan.hasActions) {
            recActionsCard.visibility = View.VISIBLE
            hardenedBar.visibility = View.GONE
            val count = plan.fixes.size
            recActionsTitle.text = if (count == 1) {
                getString(R.string.sl_fix_title_one)
            } else {
                getString(R.string.sl_fix_title_many, count)
            }
            recActionsSub.text = plan.fixes.joinToString(" • ") { fix ->
                when (fix.type) {
                    FixType.UPGRADE_HTTPS -> getString(R.string.sl_fix_https)
                    FixType.STRIP_TRACKERS -> if (fix.detailCount == 1) {
                        getString(R.string.sl_fix_trackers_one)
                    } else {
                        getString(R.string.sl_fix_trackers_many, fix.detailCount)
                    }
                    FixType.UNWRAP_REDIRECT -> getString(R.string.sl_fix_unwrap)
                    FixType.CLEAN_DECEPTION -> getString(R.string.sl_fix_deception)
                }
            }
        } else {
            recActionsCard.visibility = View.GONE
            hardenedBar.visibility = if (hardenedApplied && undoUrl != null) View.VISIBLE else View.GONE
        }

        // 4. Security Checks Card Rows
        renderSecurityRows(trusted)

        // 5. Pinned Bottom Primary Action Button (single-line pill, verdict-coded)
        when (currentVerdict.level) {
            LinkVerdictLevel.DANGEROUS -> {
                primaryBtn.text = getString(R.string.sl_btn_close_safe)
                primaryBtn.setTextColor(Color.WHITE)
                primaryBtn.background = SahlLinkUi.rippleBg(this, SahlLinkUi.DANGER, 23)
            }
            LinkVerdictLevel.CAUTION -> {
                primaryBtn.text = getString(R.string.sl_btn_open_anyway)
                primaryBtn.setTextColor(SahlLinkUi.GOLD_DARK_TEXT)
                primaryBtn.background = SahlLinkUi.rippleBg(this, SahlLinkUi.GOLD, 23)
            }
            LinkVerdictLevel.SAFE -> {
                primaryBtn.text = getString(R.string.sl_btn_open_link)
                primaryBtn.setTextColor(SahlLinkUi.EMERALD_DARK_TEXT)
                primaryBtn.background = SahlLinkUi.rippleBg(this, SahlLinkUi.EMERALD, 23)
            }
        }
    }

    private fun buildVerdictSummary(checking: Boolean, trusted: Boolean): String {
        val reason = currentVerdict.primaryReason
        if (reason != null) {
            return when (reason) {
                VerdictReason.CLOUDFLARE_BLOCKED -> getString(R.string.sl_val_blocked_cf)
                VerdictReason.QUAD9_BLOCKED -> getString(R.string.sl_val_blocked_q9)
                VerdictReason.OPENPHISH_LISTED -> getString(R.string.sl_val_blocked_openphish)
                VerdictReason.BLOCKLIST_HIT -> getString(R.string.sl_val_blocked_local)
                VerdictReason.VIRUSTOTAL_DANGEROUS -> getString(R.string.sl_summary_threats_n, vtResult.flagged, vtResult.total)
                VerdictReason.BRAND_SPOOF -> getString(R.string.sl_reason_brand)
                VerdictReason.HOMOGRAPH_PUNYCODE -> getString(R.string.sl_reason_homograph)
                VerdictReason.USERINFO_SPOOF -> getString(R.string.sl_reason_userinfo)
                VerdictReason.INVISIBLE_CHARS -> getString(R.string.sl_reason_invisible)
                VerdictReason.NEW_DOMAIN_UNDER_30D -> getString(R.string.sl_reason_new_domain)
                VerdictReason.EXECUTABLE_DOWNLOAD -> getString(
                    R.string.sl_reason_download,
                    deception.downloadLabel ?: getString(R.string.sl_chip_download)
                )
                VerdictReason.VIRUSTOTAL_LOW_CONFIDENCE -> getString(R.string.sl_val_vt_low, vtResult.flagged, vtResult.total)
                VerdictReason.UNENCRYPTED_HTTP -> getString(R.string.sl_reason_http)
                VerdictReason.CROSS_DOMAIN_SHORTLINK -> getString(R.string.sl_reason_shortlink)
                VerdictReason.RAW_IP_PUBLIC -> getString(R.string.sl_reason_raw_ip)
                VerdictReason.RISKY_TLD -> getString(R.string.sl_reason_risky_tld)
            }
        }
        if (checking) return getString(R.string.sl_summary_checking)

        val parts = mutableListOf<String>()
        parts += getString(if (trusted) R.string.sl_summary_verified else R.string.sl_summary_clean)
        if (vtResult.state == VtCheckState.DONE && vtResult.total > 0) {
            parts += getString(R.string.sl_summary_threats_zero, vtResult.total)
        }
        val ageDays = rdapResult.ageDays
        if (rdapResult.status == RdapStatus.FOUND && ageDays != null) {
            parts += if (ageDays >= 365) {
                getString(R.string.sl_summary_age_yrs, (ageDays / 365).toInt())
            } else {
                getString(R.string.sl_summary_age_days, ageDays.toInt())
            }
        }
        return parts.joinToString(" • ")
    }

    private fun renderSecurityRows(trusted: Boolean) {
        // 1. Redirect Chain
        when (redirectResult.state) {
            CheckState.PENDING -> setCheckRow(chkRedirectDot, chkRedirectVal, SahlLinkUi.SUB, getString(R.string.sl_val_checking))
            CheckState.DONE -> {
                if (redirectResult.hopCount > 0) {
                    val col = if (redirectResult.isCrossDomainShortlinkRedirect) SahlLinkUi.GOLD else SahlLinkUi.EMERALD
                    setCheckRow(chkRedirectDot, chkRedirectVal, col, getString(R.string.sl_val_unwrapped, redirectResult.hopCount + 1))
                } else {
                    setCheckRow(chkRedirectDot, chkRedirectVal, SahlLinkUi.EMERALD, getString(R.string.sl_val_direct))
                }
            }
        }

        // 2. Domain Age (RDAP)
        when (rdapResult.status) {
            RdapStatus.PENDING -> setCheckRow(chkAgeDot, chkAgeVal, SahlLinkUi.SUB, getString(R.string.sl_val_checking))
            RdapStatus.FOUND -> {
                val days = rdapResult.ageDays ?: 0L
                when {
                    days < 30 -> setCheckRow(chkAgeDot, chkAgeVal, SahlLinkUi.GOLD, getString(R.string.sl_val_age_new, days.toInt()))
                    days >= 365 -> setCheckRow(chkAgeDot, chkAgeVal, SahlLinkUi.EMERALD, getString(R.string.sl_val_age_years, (days / 365).toInt()))
                    else -> setCheckRow(chkAgeDot, chkAgeVal, SahlLinkUi.EMERALD, getString(R.string.sl_val_age_months, (days / 30).coerceAtLeast(1).toInt()))
                }
            }
            RdapStatus.UNAVAILABLE, RdapStatus.SKIPPED -> {
                setCheckRow(chkAgeDot, chkAgeVal, SahlLinkUi.SUB, getString(R.string.sl_val_age_unavailable))
            }
        }

        // 3. Threat Feeds (Quad9 + Cloudflare Security + OpenPhish)
        when {
            dohResult.cloudflareBlocked -> setCheckRow(chkFeedsDot, chkFeedsVal, SahlLinkUi.DANGER, getString(R.string.sl_val_blocked_cf))
            dohResult.quad9Blocked -> setCheckRow(chkFeedsDot, chkFeedsVal, SahlLinkUi.DANGER, getString(R.string.sl_val_blocked_q9))
            openPhishHit -> setCheckRow(chkFeedsDot, chkFeedsVal, SahlLinkUi.DANGER, getString(R.string.sl_val_blocked_openphish))
            hashBlocklistHit -> setCheckRow(chkFeedsDot, chkFeedsVal, SahlLinkUi.DANGER, getString(R.string.sl_val_blocked_local))
            dohResult.state == CheckState.PENDING || !openPhishDone -> {
                setCheckRow(chkFeedsDot, chkFeedsVal, SahlLinkUi.SUB, getString(R.string.sl_val_checking))
            }
            !dohResult.cloudflareChecked && !dohResult.quad9Checked -> {
                setCheckRow(chkFeedsDot, chkFeedsVal, SahlLinkUi.SUB, getString(R.string.sl_val_feeds_offline))
            }
            else -> setCheckRow(chkFeedsDot, chkFeedsVal, SahlLinkUi.EMERALD, getString(R.string.sl_val_feeds_clean))
        }

        // 4. VirusTotal
        when (vtResult.state) {
            VtCheckState.SCANNING -> {
                setCheckRow(chkVtDot, chkVtVal, SahlLinkUi.SUB, getString(R.string.sl_val_vt_scanning))
                chkVtAction.visibility = View.GONE
            }
            VtCheckState.DONE -> {
                val trustedVtOverride = trusted && vtResult.flagged in 1..4
                val sev = if (trustedVtOverride) VirusTotalSeverity.LOW_CONFIDENCE
                    else SafetyMessagePolicy.virusTotalSeverity(vtResult.flagged, vtResult.tier1Flagged)
                val established = UnifiedVerdictEngine.isEstablishedDomain(
                    deception.registrableDomain, rdapResult, LinkSafety.isTrusted(this, currentUrl())
                )
                if (vtResult.flagged == 1 && currentVerdict.level == LinkVerdictLevel.SAFE && established) {
                    setCheckRow(chkVtDot, chkVtVal, SahlLinkUi.SUB,
                        getString(R.string.sl_val_vt_likely_false_positive, vtResult.flagged, vtResult.total))
                } else if (trustedVtOverride) {
                    setCheckRow(chkVtDot, chkVtVal, SahlLinkUi.SUB,
                        getString(R.string.sl_val_vt_low, vtResult.flagged, vtResult.total))
                } else when (sev) {
                    VirusTotalSeverity.CLEAN -> setCheckRow(
                        chkVtDot, chkVtVal, SahlLinkUi.EMERALD, getString(R.string.sl_val_vt_clean, vtResult.total)
                    )
                    VirusTotalSeverity.LOW_CONFIDENCE -> setCheckRow(
                        chkVtDot, chkVtVal, SahlLinkUi.GOLD, getString(R.string.sl_val_vt_low, vtResult.flagged, vtResult.total)
                    )
                    VirusTotalSeverity.DANGEROUS -> setCheckRow(
                        chkVtDot, chkVtVal, SahlLinkUi.DANGER, getString(R.string.sl_val_vt_bad, vtResult.flagged, vtResult.total)
                    )
                }
                chkVtAction.visibility = View.GONE
            }
            VtCheckState.NO_KEY -> {
                setCheckRow(chkVtDot, chkVtVal, SahlLinkUi.SUB, "")
                chkVtAction.text = getString(R.string.sl_val_vt_scan)
                chkVtAction.visibility = View.VISIBLE
            }
            VtCheckState.IDLE -> {
                setCheckRow(chkVtDot, chkVtVal, SahlLinkUi.SUB, "")
                chkVtAction.text = getString(R.string.sl_val_vt_scan)
                chkVtAction.visibility = View.VISIBLE
            }
            VtCheckState.ERROR -> {
                val msg = vtResult.errorResId?.let { getString(it) } ?: getString(R.string.vt_error)
                setCheckRow(chkVtDot, chkVtVal, SahlLinkUi.GOLD, msg)
                chkVtAction.text = getString(R.string.sl_val_vt_scan)
                chkVtAction.visibility = View.VISIBLE
            }
        }

        // Exact-host trust control remains interactive in every verdict / scan state.
        val host = deception.host.ifEmpty { deception.registrableDomain }
        if (host.isNotEmpty()) {
            trustButton.visibility = View.VISIBLE
            trustButton.isEnabled = true
            trustButton.isClickable = true
            trustLabel.text = if (trusted) getString(R.string.sl_trusted_host, host)
                else getString(R.string.sl_always_trust, host)
            val accent = if (trusted) SahlLinkUi.EMERALD else SahlLinkUi.GOLD
            trustIcon.setColorFilter(accent)
            trustLabel.setTextColor(if (trusted) SahlLinkUi.EMERALD else SahlLinkUi.TEXT)
            trustButton.background = SahlLinkUi.rippleBg(
                this,
                if (trusted) SahlLinkUi.withAlpha(SahlLinkUi.EMERALD, 0.13f) else SahlLinkUi.SURFACE,
                12,
                SahlLinkUi.withAlpha(accent, 0.55f)
            )
            trustIcon.setImageResource(if (trusted) R.drawable.ic_shield_check else R.drawable.ic_shield)
        } else {
            trustButton.visibility = View.GONE
        }

        val dom = host
        val showSafePreview = dom.isNotEmpty() && !deception.isPrivateOrLocalHost &&
            (currentVerdict.level != LinkVerdictLevel.SAFE || !trusted)
        safePreviewBtn.visibility = if (showSafePreview) View.VISIBLE else View.GONE
    }

    private fun setCheckRow(dot: View, labelView: TextView, color: Int, text: String) {
        dot.background = SahlLinkUi.roundedBg(this, color, 8)
        labelView.text = text
        labelView.setTextColor(if (color == SahlLinkUi.SUB) SahlLinkUi.SUB else if (color == SahlLinkUi.EMERALD) SahlLinkUi.TEXT else color)
    }
}
