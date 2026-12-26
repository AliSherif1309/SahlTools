package com.sahl.tools

import android.app.Dialog
import android.content.Context
import android.content.pm.ResolveInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * SahlLink Design System tokens & zero-AlertDialog bottom sheet helpers.
 * Strictly follows Sahl dark emerald standards:
 *   #091E18 background | #0E2A22 elevated cards | #1B4332 borders
 *   #1FD199 emerald safe | #E5BC54 warm gold caution | #E05A5A danger
 *   Thmanyah font | crisp Material vector icons only | 100% EN/AR + RTL parity.
 */
object SahlLinkUi {
    const val BG = 0xFF091E18.toInt()
    const val CARD = 0xFF0E2A22.toInt()
    const val SURFACE = 0xFF13352B.toInt()
    const val BORDER = 0xFF1B4332.toInt()
    const val EMERALD = 0xFF1FD199.toInt()
    const val EMERALD_DARK_TEXT = 0xFF062018.toInt()
    const val GOLD = 0xFFE5BC54.toInt()
    const val GOLD_DARK_TEXT = 0xFF1F1806.toInt()
    const val DANGER = 0xFFE05A5A.toInt()
    const val TEXT = 0xFFF2F7F5.toInt()
    const val SUB = 0xFF95B3A8.toInt()
    const val RIPPLE = 0x2A1FD199

    fun withAlpha(color: Int, alphaFraction: Float): Int {
        val a = (alphaFraction.coerceIn(0f, 1f) * 255).toInt()
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    fun roundedBg(
        context: Context,
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
        strokeWidthDp: Int = 1
    ): GradientDrawable = GradientDrawable().apply {
        cornerRadius = context.dp(radiusDp).toFloat()
        setColor(fillColor)
        if (strokeColor != null) setStroke(context.dp(strokeWidthDp), strokeColor)
    }

    fun rippleBg(
        context: Context,
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
        rippleColor: Int = RIPPLE
    ): RippleDrawable {
        val content = roundedBg(context, fillColor, radiusDp, strokeColor)
        val mask = roundedBg(context, Color.WHITE, radiusDp)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    fun text(
        context: Context,
        value: CharSequence,
        sizeSp: Float = 14f,
        color: Int = TEXT,
        bold: Boolean = false
    ): TextView = TextView(context).apply {
        text = value
        textSize = sizeSp
        setTextColor(color)
        typeface = if (bold) Typeface.create(context.sahlFont(), Typeface.BOLD) else context.sahlFont()
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
    }

    fun icon(
        context: Context,
        resId: Int,
        sizeDp: Int = 20,
        tintColor: Int = TEXT
    ): ImageView = ImageView(context).apply {
        setImageResource(resId)
        setColorFilter(tintColor)
        scaleType = ImageView.ScaleType.FIT_CENTER
        layoutParams = LinearLayout.LayoutParams(context.dp(sizeDp), context.dp(sizeDp))
    }

    fun iconButton(
        context: Context,
        resId: Int,
        contentDesc: String,
        tintColor: Int = SUB,
        sizeDp: Int = 36,
        iconDp: Int = 19,
        onTap: () -> Unit
    ): FrameLayout = FrameLayout(context).apply {
        contentDescription = contentDesc
        isClickable = true
        isFocusable = true
        background = rippleBg(context, CARD, sizeDp / 2, BORDER)
        val iv = icon(context, resId, iconDp, tintColor).apply {
            layoutParams = FrameLayout.LayoutParams(context.dp(iconDp), context.dp(iconDp), Gravity.CENTER)
        }
        addView(iv)
        setOnClickListener { onTap() }
        layoutParams = LinearLayout.LayoutParams(context.dp(sizeDp), context.dp(sizeDp))
    }

    fun cardBox(
        context: Context,
        radiusDp: Int = 16,
        padH: Int = 14,
        padV: Int = 12,
        strokeColor: Int = BORDER,
        fillColor: Int = CARD
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg(context, fillColor, radiusDp, strokeColor)
        setPadding(context.dp(padH), context.dp(padV), context.dp(padH), context.dp(padV))
    }

    fun pillChip(
        context: Context,
        label: String,
        accentColor: Int,
        bgAlpha: Float = 0.14f
    ): TextView = text(context, label, 11f, accentColor, bold = true).apply {
        setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
        background = roundedBg(context, withAlpha(accentColor, bgAlpha), 10, withAlpha(accentColor, 0.35f))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
    }

    fun statusDot(context: Context, color: Int, sizeDp: Int = 8): View = View(context).apply {
        background = roundedBg(context, color, sizeDp)
        layoutParams = LinearLayout.LayoutParams(context.dp(sizeDp), context.dp(sizeDp))
    }

    fun pillButton(
        context: Context,
        label: String,
        fillColor: Int,
        textColor: Int,
        strokeColor: Int? = null,
        heightDp: Int = 44,
        textSizeSp: Float = 14.5f,
        onTap: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        textSize = textSizeSp
        setTextColor(textColor)
        typeface = Typeface.create(context.sahlFont(), Typeface.BOLD)
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        maxLines = 1
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        isFocusable = true
        background = rippleBg(context, fillColor, heightDp / 2, strokeColor)
        setPadding(context.dp(16), 0, context.dp(16), 0)
        setOnClickListener { onTap() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(heightDp))
    }

    /**
     * Styled Sahl bottom sheet modal using android.app.Dialog (zero AlertDialog).
     * Automatically respects edge-to-edge navigation bar insets and RTL.
     */
    fun showSheet(
        context: Context,
        title: String,
        contentBuilder: (LinearLayout, Dialog) -> Unit
    ): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val sheetRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(CARD)
                setStroke(context.dp(1), BORDER)
                val r = context.dp(24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(context.dp(18), context.dp(10), context.dp(18), context.dp(18))
        }

        // Top drag handle
        val handle = View(context).apply {
            background = roundedBg(context, BORDER, 4)
        }
        sheetRoot.addView(handle, LinearLayout.LayoutParams(context.dp(36), context.dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = context.dp(12)
        })

        // Header row with close vector icon
        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, context.dp(12))
        }
        header.addView(
            text(context, title, 18f, TEXT, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        header.addView(iconButton(context, R.drawable.ic_close, context.getString(R.string.sl_btn_close), SUB, 32, 16) {
            dialog.dismiss()
        })
        sheetRoot.addView(header)

        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        contentBuilder(body, dialog)
        val maxScrollH = (context.resources.displayMetrics.heightPixels * 0.72f).toInt().coerceAtLeast(context.dp(240))
        val scroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedH = MeasureSpec.makeMeasureSpec(maxScrollH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedH)
            }
        }.apply {
            isFillViewport = false
            addView(body)
        }
        sheetRoot.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Apply left/right/bottom safe-area + IME inset padding cleanly
        val baseLeft = sheetRoot.paddingLeft
        val baseRight = sheetRoot.paddingRight
        val baseBottom = sheetRoot.paddingBottom
        sheetRoot.setOnApplyWindowInsetsListener { v, insets ->
            val (lIns, rIns, bIns) = if (Build.VERSION.SDK_INT >= 30) {
                val ins = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                intArrayOf(ins.left, ins.right, ins.bottom)
            } else {
                @Suppress("DEPRECATION")
                intArrayOf(insets.systemWindowInsetLeft, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            v.setPadding(baseLeft + lIns, v.paddingTop, baseRight + rIns, baseBottom + bIns)
            insets
        }

        dialog.setContentView(sheetRoot)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setDimAmount(0.65f)
        }
        dialog.show()
        sheetRoot.requestApplyInsets()
        return dialog
    }

    fun showTrustedAndHistorySheet(
        context: Context,
        onSelectHistoryUrl: ((String) -> Unit)? = null,
        onTrustedChanged: (() -> Unit)? = null
    ) {
        showSheet(context, context.getString(R.string.sl_sheet_trusted_history)) { body, dialog ->
            // Section 1: Trusted Domains
            body.addView(text(context, context.getString(R.string.trusted_manage), 12f, EMERALD, bold = true).apply {
                setPadding(0, 0, 0, context.dp(6))
            })
            val trusted = LinkSafety.trustedDomains(context).sorted()
            if (trusted.isEmpty()) {
                body.addView(text(context, context.getString(R.string.trusted_empty), 13f, SUB).apply {
                    setPadding(0, 0, 0, context.dp(12))
                })
            } else {
                for (domain in trusted) {
                    val row = LinearLayout(context).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        background = roundedBg(context, SURFACE, 12, BORDER)
                        setPadding(context.dp(12), context.dp(8), context.dp(8), context.dp(8))
                    }
                    row.addView(icon(context, R.drawable.ic_shield, 16, EMERALD))
                    row.addView(
                        text(context, domain, 14f, TEXT, bold = true).apply {
                            setPadding(context.dp(8), 0, context.dp(8), 0)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    )
                    row.addView(iconButton(context, R.drawable.ic_delete, context.getString(R.string.clear), DANGER, 32, 16) {
                        LinkSafety.untrustDomain(context, domain)
                        onTrustedChanged?.invoke()
                        dialog.dismiss()
                        showTrustedAndHistorySheet(context, onSelectHistoryUrl, onTrustedChanged)
                    })
                    body.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = context.dp(6)
                    })
                }
            }

            // Divider
            body.addView(View(context).apply { setBackgroundColor(BORDER) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(1)).apply {
                topMargin = context.dp(6)
                bottomMargin = context.dp(10)
            })

            // Section 2: Recent Links History
            val recentHeader = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            recentHeader.addView(
                text(context, context.getString(R.string.sl_sheet_recent), 12f, EMERALD, bold = true),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            val history = LinkHistoryStore.list(context)
            if (history.isNotEmpty()) {
                recentHeader.addView(text(context, context.getString(R.string.sl_sheet_clear_history), 12f, DANGER, bold = true).apply {
                    setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
                    setOnClickListener {
                        LinkHistoryStore.clear(context)
                        dialog.dismiss()
                        showTrustedAndHistorySheet(context, onSelectHistoryUrl, onTrustedChanged)
                    }
                })
            }
            body.addView(recentHeader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(6)
            })

            if (history.isEmpty()) {
                body.addView(text(context, context.getString(R.string.sl_sheet_recent_empty), 13f, SUB))
            } else {
                for (item in history.take(10)) {
                    val dotColor = when (item.level) {
                        LinkVerdictLevel.SAFE -> EMERALD
                        LinkVerdictLevel.CAUTION -> GOLD
                        LinkVerdictLevel.DANGEROUS -> DANGER
                    }
                    val row = LinearLayout(context).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        background = rippleBg(context, SURFACE, 12, BORDER)
                        setPadding(context.dp(12), context.dp(9), context.dp(12), context.dp(9))
                        isClickable = true
                        setOnClickListener {
                            dialog.dismiss()
                            if (onSelectHistoryUrl != null) onSelectHistoryUrl(item.url)
                            else context.copy(item.url)
                        }
                    }
                    row.addView(statusDot(context, dotColor, 8))
                    val col = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(context.dp(10), 0, 0, 0)
                    }
                    col.addView(text(context, item.domain.ifEmpty { item.url }, 13.5f, TEXT, bold = true).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    col.addView(text(context, item.url, 11.5f, SUB).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    body.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = context.dp(6)
                    })
                }
            }
        }
    }

    fun showSettingsSheet(
        context: Context,
        onVtKeyUpdated: (() -> Unit)? = null
    ) {
        showSheet(context, context.getString(R.string.sl_sheet_settings)) { body, dialog ->
            // 1. VirusTotal API Key card
            val hasKey = LinkSafety.key(context).isNotEmpty()
            val vtCard = cardBox(context, 14, 12, 10, BORDER, SURFACE)
            vtCard.addView(text(context, context.getString(R.string.sl_settings_vt_title), 14f, TEXT, bold = true))
            vtCard.addView(text(
                context,
                context.getString(if (hasKey) R.string.sl_settings_vt_configured else R.string.sl_settings_vt_missing),
                12.5f,
                if (hasKey) EMERALD else SUB
            ).apply { setPadding(0, context.dp(2), 0, context.dp(8)) })
            val vtBtnRow = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            vtBtnRow.addView(
                pillButton(
                    context,
                    context.getString(if (hasKey) R.string.sl_val_vt_setup else R.string.vt_setup),
                    withAlpha(EMERALD, 0.16f),
                    EMERALD,
                    withAlpha(EMERALD, 0.4f),
                    36,
                    12.5f
                ) {
                    dialog.dismiss()
                    showVirusTotalKeySheet(context) { onVtKeyUpdated?.invoke() }
                },
                LinearLayout.LayoutParams(0, context.dp(36), 1f)
            )
            if (hasKey) {
                vtBtnRow.addView(View(context), LinearLayout.LayoutParams(context.dp(8), 1))
                vtBtnRow.addView(
                    pillButton(
                        context,
                        context.getString(R.string.sl_settings_vt_clear),
                        withAlpha(DANGER, 0.14f),
                        DANGER,
                        withAlpha(DANGER, 0.35f),
                        36,
                        12.5f
                    ) {
                        Tools.prefs(context).edit().remove("vtKey").apply()
                        onVtKeyUpdated?.invoke()
                        dialog.dismiss()
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(36))
                )
            }
            vtCard.addView(vtBtnRow)
            body.addView(vtCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(10)
            })

            // 2. Default Browser Opener card
            val savedPkg = Tools.prefs(context).getString("browser", null)
            val browserCard = cardBox(context, 14, 12, 10, BORDER, SURFACE)
            browserCard.addView(text(context, context.getString(R.string.sl_settings_browser_title), 14f, TEXT, bold = true))
            val savedLabel = if (savedPkg.isNullOrBlank()) {
                context.getString(R.string.sl_settings_browser_ask)
            } else {
                runCatching {
                    val pm = context.packageManager
                    pm.getApplicationLabel(pm.getApplicationInfo(savedPkg, 0)).toString()
                }.getOrDefault(savedPkg)
            }
            browserCard.addView(text(context, savedLabel, 12.5f, SUB).apply { setPadding(0, context.dp(2), 0, context.dp(8)) })
            if (!savedPkg.isNullOrBlank()) {
                browserCard.addView(pillButton(
                    context,
                    context.getString(R.string.sl_settings_browser_reset),
                    CARD,
                    TEXT,
                    BORDER,
                    36,
                    12.5f
                ) {
                    LinkActivity.forgetBrowser(context)
                    Toast.makeText(context, R.string.opener_reset, Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                })
            }
            body.addView(browserCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(10)
            })

            // 3. OpenPhish Offline Cache card
            val feedCard = cardBox(context, 14, 12, 10, BORDER, SURFACE)
            feedCard.addView(text(context, context.getString(R.string.sl_settings_feeds_title), 14f, TEXT, bold = true))
            val countLbl = text(
                context,
                context.getString(R.string.sl_settings_feeds_count, OpenPhishStore.cachedCount(context)),
                12.5f,
                SUB
            ).apply { setPadding(0, context.dp(2), 0, context.dp(8)) }
            feedCard.addView(countLbl)
            val refreshBtn = pillButton(
                context,
                context.getString(R.string.sl_settings_feeds_refresh),
                CARD,
                EMERALD,
                BORDER,
                36,
                12.5f
            ) {}
            val sheetJob = kotlinx.coroutines.SupervisorJob()
            val sheetScope = CoroutineScope(Dispatchers.Main + sheetJob)
            dialog.setOnDismissListener { sheetJob.cancel() }
            refreshBtn.setOnClickListener {
                refreshBtn.isEnabled = false
                countLbl.text = context.getString(R.string.sl_val_checking)
                sheetScope.launch {
                    val count = withContext(Dispatchers.IO) { OpenPhishStore.refreshFeed(context) }
                    if (!dialog.isShowing) return@launch
                    refreshBtn.isEnabled = true
                    countLbl.text = context.getString(R.string.sl_settings_feeds_count, count)
                    Toast.makeText(context, context.getString(R.string.sl_settings_feeds_refreshed, count), Toast.LENGTH_SHORT).show()
                }
            }
            feedCard.addView(refreshBtn)
            body.addView(feedCard)
        }
    }

    fun showVirusTotalKeySheet(context: Context, done: () -> Unit) {
        showSheet(context, context.getString(R.string.vt_key_title)) { body, dialog ->
            body.addView(text(context, context.getString(R.string.vt_why), 13f, SUB).apply {
                setPadding(0, 0, 0, context.dp(10))
            })
            body.addView(text(context, "1. " + context.getString(R.string.vt_step1), 13.5f, TEXT, bold = true))
            body.addView(
                pillButton(context, context.getString(R.string.vt_open_signup), SURFACE, EMERALD, BORDER, 36, 12.5f) {
                    context.openLink("https://www.virustotal.com/gui/join-us")
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(36)).apply {
                    topMargin = context.dp(4); bottomMargin = context.dp(8)
                }
            )
            body.addView(text(context, "2. " + context.getString(R.string.vt_step2), 13.5f, TEXT, bold = true))
            body.addView(
                pillButton(context, context.getString(R.string.vt_open_key), SURFACE, EMERALD, BORDER, 36, 12.5f) {
                    context.openLink("https://www.virustotal.com/gui/my-apikey")
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(36)).apply {
                    topMargin = context.dp(4); bottomMargin = context.dp(8)
                }
            )
            body.addView(text(context, "3. " + context.getString(R.string.vt_step3), 13.5f, TEXT, bold = true))

            val keyInput = EditText(context).apply {
                hint = "API key"
                setText(LinkSafety.key(context).ifEmpty { LinkSafety.keyFromClipboard(context) ?: "" })
                typeface = context.sahlFont()
                textSize = 13f
                setTextColor(TEXT)
                setHintTextColor(SUB)
                background = roundedBg(context, SURFACE, 12, BORDER)
                setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            }
            body.addView(keyInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(6); bottomMargin = context.dp(6)
            })

            val status = text(context, "", 12.5f, EMERALD, bold = true)
            body.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(8)
            })

            val keyShape = Regex("\\b[0-9a-f]{64}\\b")
            val btnRow = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            btnRow.addView(
                pillButton(context, context.getString(R.string.paste_link), SURFACE, TEXT, BORDER, 40, 13f) {
                    LinkSafety.keyFromClipboard(context)?.let { keyInput.setText(it) }
                        ?: run { status.setTextColor(GOLD); status.text = context.getString(R.string.vt_no_clip) }
                },
                LinearLayout.LayoutParams(0, context.dp(40), 1f).apply { marginEnd = context.dp(8) }
            )
            val vtSheetJob = kotlinx.coroutines.SupervisorJob()
            val vtSheetScope = CoroutineScope(Dispatchers.Main + vtSheetJob)
            dialog.setOnDismissListener { vtSheetJob.cancel() }
            btnRow.addView(
                pillButton(context, context.getString(R.string.save_key), EMERALD, EMERALD_DARK_TEXT, null, 40, 13.5f) {
                    val k = keyInput.text.toString().trim().lowercase()
                    if (!keyShape.matches(k)) {
                        status.setTextColor(GOLD)
                        status.text = context.getString(R.string.vt_wrong_shape)
                    } else {
                        status.setTextColor(SUB)
                        status.text = context.getString(R.string.vt_testing)
                        vtSheetScope.launch {
                            val ok = withContext(Dispatchers.IO) { LinkSafety.testKey(k) }
                            if (!dialog.isShowing) return@launch
                            if (ok) {
                                Tools.prefs(context).edit().putString("vtKey", k).apply()
                                Toast.makeText(context, R.string.vt_key_ok, Toast.LENGTH_LONG).show()
                                try { dialog.dismiss() } catch (_: Throwable) {}
                                done()
                            } else {
                                status.setTextColor(DANGER)
                                status.text = context.getString(R.string.vt_bad_key)
                            }
                        }
                    }
                },
                LinearLayout.LayoutParams(0, context.dp(40), 1f)
            )
            body.addView(btnRow)
        }
    }

    fun showAppPickerSheet(
        context: Context,
        url: String,
        apps: List<ResolveInfo>,
        chosen: (ResolveInfo, Boolean) -> Unit
    ) {
        val pm = context.packageManager
        showSheet(context, context.getString(R.string.open_with)) { body, dialog ->
            val hostLabel = runCatching { Uri.parse(url).host }.getOrNull() ?: url
            body.addView(text(context, hostLabel, 12.5f, SUB).apply {
                setPadding(0, 0, 0, context.dp(8))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val always = CheckBox(context).apply {
                text = context.getString(R.string.always_use)
                typeface = context.sahlFont()
                textSize = 13.5f
                setTextColor(TEXT)
                buttonTintList = ColorStateList.valueOf(EMERALD)
            }
            for (p in apps) {
                val row = LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    background = rippleBg(context, SURFACE, 12, BORDER)
                    setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
                    isClickable = true
                    setOnClickListener {
                        dialog.dismiss()
                        chosen(p, always.isChecked)
                    }
                }
                row.addView(ImageView(context).apply {
                    setImageDrawable(p.loadIcon(pm))
                }, LinearLayout.LayoutParams(context.dp(32), context.dp(32)))
                row.addView(
                    text(context, p.loadLabel(pm), 14.5f, TEXT, bold = true).apply {
                        setPadding(context.dp(12), 0, 0, 0)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
                body.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = context.dp(6)
                })
            }
            body.addView(always, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(4)
            })
        }
    }

    fun showDangerConfirmSheet(
        context: Context,
        url: String,
        onOpenAnyway: () -> Unit,
        onStaySafe: () -> Unit
    ) {
        showSheet(context, context.getString(R.string.sl_confirm_danger_title)) { body, dialog ->
            val warnRow = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(context, withAlpha(DANGER, 0.14f), 14, withAlpha(DANGER, 0.45f))
                setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            }
            warnRow.addView(icon(context, R.drawable.ic_shield_danger, 24, DANGER))
            warnRow.addView(
                text(context, context.getString(R.string.sl_confirm_danger_body, url), 13f, TEXT).apply {
                    setPadding(context.dp(10), 0, 0, 0)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            body.addView(warnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(14)
            })

            body.addView(
                pillButton(context, context.getString(R.string.sl_btn_close_safe), DANGER, Color.WHITE, null, 44, 14.5f) {
                    dialog.dismiss()
                    onStaySafe()
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(44)).apply {
                    bottomMargin = context.dp(8)
                }
            )
            body.addView(
                pillButton(context, context.getString(R.string.sl_btn_open_anyway), SURFACE, DANGER, withAlpha(DANGER, 0.4f), 40, 13.5f) {
                    dialog.dismiss()
                    onOpenAnyway()
                }
            )
        }
    }
}
