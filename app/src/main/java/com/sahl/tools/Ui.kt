package com.sahl.tools

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Small helpers so every Sahl Tools screen looks the same (Thmanyah, emerald & gold cards). */
fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()
fun Context.sahlFont(): Typeface = resources.getFont(R.font.thmanyah)

fun View.applySafeInsets(includeIme: Boolean = false) {
    val l = paddingLeft; val t = paddingTop; val r = paddingRight; val b = paddingBottom
    setOnApplyWindowInsetsListener { v, insets ->
        val (il, it, ir, ib) = if (android.os.Build.VERSION.SDK_INT >= 30) {
            val mask = android.view.WindowInsets.Type.systemBars() or
                android.view.WindowInsets.Type.displayCutout() or
                (if (includeIme) android.view.WindowInsets.Type.ime() else 0)
            val ins = insets.getInsets(mask)
            intArrayOf(ins.left, ins.top, ins.right, ins.bottom)
        } else {
            @Suppress("DEPRECATION")
            intArrayOf(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
        }
        v.setPadding(l + il, t + it, r + ir, b + ib)
        insets
    }
    requestApplyInsets()
}

fun Context.label(s: CharSequence, size: Float = 15f, color: Int = R.color.text, bold: Boolean = false) = TextView(this).apply {
    text = s; textSize = size; setTextColor(getColor(color))
    typeface = if (bold) Typeface.create(sahlFont(), Typeface.BOLD) else sahlFont()
}

fun Context.rounded(color: Int, r: Int = 20) = GradientDrawable().apply {
    cornerRadius = dp(r).toFloat(); setColor(getColor(color))
}

enum class SahlButtonStyle { PRIMARY, TONAL, OUTLINED, TEXT }

fun Context.sahlButton(
    text: String,
    style: SahlButtonStyle = SahlButtonStyle.TONAL,
    onTap: () -> Unit
) = Button(this).apply {
    this.text = text
    isAllCaps = false
    textSize = 14f
    gravity = Gravity.CENTER
    typeface = Typeface.create(sahlFont(), Typeface.BOLD)
    stateListAnimator = null
    minHeight = 0
    minimumHeight = dp(38)
    minWidth = 0
    minimumWidth = dp(48)
    setPadding(dp(14), dp(8), dp(14), dp(8))
    val radius = dp(20).toFloat()
    val contentBg = when (style) {
        SahlButtonStyle.PRIMARY -> GradientDrawable().apply {
            cornerRadius = radius
            setColor(getColor(R.color.emerald))
        }
        SahlButtonStyle.TONAL -> GradientDrawable().apply {
            cornerRadius = radius
            setColor(getColor(R.color.tonal))
            setStroke(dp(1), getColor(R.color.line))
        }
        SahlButtonStyle.OUTLINED -> GradientDrawable().apply {
            cornerRadius = radius
            setColor(Color.TRANSPARENT)
            setStroke(dp(1), getColor(R.color.emerald))
        }
        SahlButtonStyle.TEXT -> null
    }
    val mask = GradientDrawable().apply {
        cornerRadius = radius
        setColor(Color.WHITE)
    }
    background = RippleDrawable(ColorStateList.valueOf(getColor(R.color.ripple)), contentBg, mask)
    setTextColor(if (style == SahlButtonStyle.PRIMARY) Color.WHITE else getColor(R.color.emerald))
    setOnClickListener { onTap() }
}

fun Context.card() = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = GradientDrawable().apply {
        cornerRadius = dp(20).toFloat()
        setColor(getColor(R.color.card))
        setStroke(dp(1), getColor(R.color.line))
    }
    setPadding(dp(16), dp(14), dp(16), dp(14))
    elevation = dp(2).toFloat()
}

/** Applies Sahl light/dark system-bar appearance cleanly on Android 10–15 edge-to-edge. */
fun Activity.applySahlSystemBars() {
    val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES
    val bg = getColor(R.color.bg)
    @Suppress("DEPRECATION")
    run {
        window.statusBarColor = bg
        window.navigationBarColor = bg
    }
    val decor = window.decorView
    if (android.os.Build.VERSION.SDK_INT >= 30) {
        val flags = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        try {
            decor.windowInsetsController?.setSystemBarsAppearance(if (!night) flags else 0, flags)
        } catch (_: Throwable) {
        }
    } else {
        @Suppress("DEPRECATION")
        var v = decor.systemUiVisibility
        @Suppress("DEPRECATION")
        v = if (!night) v or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else v and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        @Suppress("DEPRECATION")
        decor.systemUiVisibility = v
    }
}

/** Subtle tactile feedback on toggles and quick actions. */
fun View.sahlHaptic() {
    try { performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) } catch (_: Throwable) {}
}

/** A full screen with a back button, Emerald title, and subtle gold accent bar; returns the content column. */
fun Activity.sahlScreen(title: String): LinearLayout {
    applySahlSystemBars()
    val col = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(32))
    }
    val topBar = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, dp(10))
    }
    val backBtn = android.widget.ImageView(this).apply {
        setImageResource(R.drawable.ic_back)
        imageTintList = ColorStateList.valueOf(getColor(R.color.text))
        val pad = dp(9)
        setPadding(pad, pad, pad, pad)
        val mask = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
        background = RippleDrawable(
            ColorStateList.valueOf(getColor(R.color.ripple)),
            GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(getColor(R.color.tonal)) },
            mask
        )
        contentDescription = getString(android.R.string.cancel)
        setOnClickListener { it.sahlHaptic(); finish() }
    }
    topBar.addView(backBtn, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) })
    val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    titleCol.addView(label(title, 22f, R.color.emerald, true).apply {
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    })
    titleCol.addView(View(this).apply {
        background = rounded(R.color.gold, 2)
    }, LinearLayout.LayoutParams(dp(34), dp(3)).apply { topMargin = dp(2) })
    topBar.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
    col.addView(topBar)
    val sv = ScrollView(this).apply { clipToPadding = false; addView(col) }
    setContentView(sv)
    sv.applySafeInsets(includeIme = true)
    return col
}

fun LinearLayout.addSpaced(v: View) = addView(v, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(12) })

fun Context.row(vararg views: View) = LinearLayout(this).apply {
    gravity = Gravity.CENTER_VERTICAL or Gravity.START
    for ((idx, v) in views.withIndex()) {
        val lp = (v.layoutParams as? LinearLayout.LayoutParams) ?: LinearLayout.LayoutParams(-2, -2)
        if (idx < views.lastIndex && lp.marginEnd == 0) lp.marginEnd = dp(8)
        addView(v, lp)
    }
}

fun Context.copy(text: String) {
    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Sahl", text))
    Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
}

/** Copies sensitive secrets (Wi-Fi passwords, OTPs) with Android 13+ EXTRA_IS_SENSITIVE masking. */
fun Context.copySensitive(text: String, showToast: Boolean = true) {
    val clip = ClipData.newPlainText("Sahl", text)
    if (android.os.Build.VERSION.SDK_INT >= 33) {
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    if (showToast) Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
}

fun Context.shareText(text: String) = startActivity(Intent.createChooser(
    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))

fun Context.openLink(text: String) = try {
    if (text.startsWith("http", true)) LinkActivity.openInBrowser(this, text)
    else startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(text)))
} catch (_: Exception) { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }

/** A dialog in the Sahl colours (works in dark mode): pinned title & action bar, scrollable content. */
fun Context.sahlDialog(title: String, content: android.view.View, vararg buttons: Pair<String, (android.app.AlertDialog) -> Unit>): android.app.AlertDialog {
    val col = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(18), dp(20), dp(14))
    }
    col.addView(label(title, 20f, R.color.text, true).apply { setPadding(0, 0, 0, dp(10)) })
    val bodyScroll = ScrollView(this).apply {
        isScrollbarFadingEnabled = false
        addView(content)
    }
    col.addView(bodyScroll, LinearLayout.LayoutParams(-1, 0, 1f))
    val bar = LinearLayout(this).apply {
        gravity = Gravity.END
        setPadding(0, dp(14), 0, 0)
    }
    col.addView(bar, LinearLayout.LayoutParams(-1, -2))
    val d = android.app.AlertDialog.Builder(this).setView(col).create()
    for ((idx, pair) in buttons.withIndex()) {
        val (t, act) = pair
        bar.addView(
            sahlButton(t, SahlButtonStyle.TONAL) { act(d) },
            LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = dp(8) }
        )
    }
    d.window?.setBackgroundDrawable(GradientDrawable().apply {
        cornerRadius = dp(24).toFloat()
        setColor(getColor(R.color.card))
        setStroke(dp(1), getColor(R.color.line))
    })
    d.show()
    return d
}

/** Buttons that wrap onto new lines instead of squashing (simple vertical list when there are many). */
fun Context.actions(vararg buttons: android.view.View): LinearLayout =
    if (buttons.size <= 2) row(*buttons).apply { setPadding(0, dp(6), 0, 0) }
    else LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.START
        setPadding(0, dp(6), 0, 0)
        for ((idx, b) in buttons.withIndex()) {
            addView(b, LinearLayout.LayoutParams(-2, -2).apply { if (idx < buttons.lastIndex) bottomMargin = dp(6) })
        }
    }

/**
 * Adds a Quick Settings tile. Uses Android's "Add tile" pop-up when the phone supports it;
 * on phones that block or ignore it (often Honor/MagicOS), shows clear steps to add it by hand.
 */
fun Activity.addQuickTile(cls: Class<*>, title: Int, icon: Int) {
    var answered = false
    val guide = Runnable {
        if (answered || isFinishing) return@Runnable
        answered = true
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(label(getString(R.string.tile_guide_intro, getString(title)), 14f, R.color.sub).apply { setPadding(0, 0, 0, dp(8)) })
        for ((i, step) in listOf(R.string.tile_step1, R.string.tile_step2, R.string.tile_step3, R.string.tile_step4).withIndex())
            box.addView(label("${i + 1}.  " + getString(step, getString(title)), 15f).apply { setPadding(0, dp(4), 0, dp(4)) })
        sahlDialog(getString(R.string.add_tile), box, getString(android.R.string.ok) to { d: android.app.AlertDialog -> d.dismiss() })
    }
    if (android.os.Build.VERSION.SDK_INT < 33) { guide.run(); return }
    try {
        getSystemService(android.app.StatusBarManager::class.java).requestAddTileService(
            android.content.ComponentName(this, cls), getString(title),
            android.graphics.drawable.Icon.createWithResource(this, icon), mainExecutor) { code ->
            when (code) {
                android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> {
                    answered = true; Toast.makeText(this, R.string.tile_added, Toast.LENGTH_SHORT).show()
                }
                android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> {
                    answered = true; Toast.makeText(this, R.string.tile_already, Toast.LENGTH_LONG).show()
                }
                android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> {
                    answered = true; Toast.makeText(this, R.string.tile_declined, Toast.LENGTH_SHORT).show()
                }
                else -> guide.run()    // blocked or not supported by this phone
            }
        }
        // If the phone never shows the pop-up, explain how to add it by hand
        // (if Android's pop-up is on screen, our window has lost focus — then we wait for the answer instead)
        window.decorView.postDelayed({ if (hasWindowFocus()) guide.run() }, 2500)
    } catch (_: Throwable) { guide.run() }
}
