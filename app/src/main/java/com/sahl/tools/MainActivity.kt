package com.sahl.tools

import android.app.Activity
import android.app.StatusBarManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

class MainActivity : Activity() {
    private val switches = HashMap<String, Switch>()
    private var soundBtn: Button? = null
    private val sections = ArrayList<Pair<View, MutableList<Pair<View, String>>>>()
    private lateinit var scroller: ScrollView
    private lateinit var noMatch: TextView
    private lateinit var favBox: LinearLayout
    private val favEntries = LinkedHashMap<String, Triple<Int, Int, () -> Unit>>() // id -> (titleRes, iconRes, onTap)
    private var currentQuery = ""
    private var netShieldPill: LinearLayout? = null
    private var netShieldVal: TextView? = null
    private var shizukuPill: LinearLayout? = null
    private var shizukuVal: TextView? = null
    private var freezerPill: LinearLayout? = null
    private var freezerVal: TextView? = null
    private var focusPill: LinearLayout? = null
    private var focusVal: TextView? = null
    private var activeNowBox: LinearLayout? = null
    private var gentleRemembranceView: TextView? = null
    private var lastPrayerState: SahlPrayerStateClient.PrayerState = SahlPrayerStateClient.standaloneFallback()
    private var receiverRegistered = false
    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        runOnUiThread { refreshStatusStrip() }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Sahl.wrap(newBase))
    }

    private fun pinnedIds(): MutableSet<String> =
        Tools.prefs(this).getStringSet("pinned_tools", emptySet())?.toMutableSet() ?: HashSet()

    private fun togglePin(id: String, btn: TextView) {
        val s = pinnedIds()
        val nowPinned = if (s.contains(id)) { s.remove(id); false } else { s.add(id); true }
        Tools.prefs(this).edit().putStringSet("pinned_tools", s).apply()
        btn.text = if (nowPinned) "★" else "☆"
        btn.setTextColor(getColor(if (nowPinned) R.color.gold else R.color.sub))
        renderFavorites()
    }

    private fun pinButton(id: String): TextView {
        val pinned = pinnedIds().contains(id)
        return text(if (pinned) "★" else "☆", 20f, if (pinned) R.color.gold else R.color.sub, true).apply {
            setPadding(dp(8), dp(4), dp(4), dp(4))
            setOnClickListener { togglePin(id, this) }
        }
    }

    private fun renderFavorites() {
        favBox.removeAllViews()
        val pins = pinnedIds().filter { favEntries.containsKey(it) }
        if (pins.isEmpty() || currentQuery.isNotBlank()) {
            favBox.visibility = View.GONE
            return
        }
        favBox.visibility = View.VISIBLE
        favBox.addView(text("★  " + getString(R.string.home_favorites), 18f, R.color.emerald, true).apply {
            setPadding(dp(4), dp(6), 0, dp(8))
        })
        var rowLayout = LinearLayout(this)
        for ((idx, id) in pins.withIndex()) {
            if (idx % 2 == 0) {
                rowLayout = LinearLayout(this)
                favBox.addView(rowLayout, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
            val (titleRes, iconRes, onTap) = favEntries[id]!!
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(R.color.card, 16)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                elevation = dp(2).toFloat()
                setOnClickListener { onTap() }
            }
            tile.addView(ImageView(this).apply {
                setImageResource(iconRes)
                background = rounded(R.color.emerald, 10)
                setPadding(dp(6), dp(6), dp(6), dp(6))
            }, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(8) })
            tile.addView(text(getString(titleRes), 14f, R.color.text, true).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            rowLayout.addView(tile, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (idx % 2 == 0) marginEnd = dp(8)
            })
        }
        if (pins.size % 2 == 1) {
            rowLayout.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        }
    }

    private fun collapsedSections(): MutableSet<String> =
        Tools.prefs(this).getStringSet("collapsed_sections", emptySet())?.toMutableSet() ?: HashSet()

    /** A section title; returns the list its tool cards register in (for search). */
    private fun section(parent: LinearLayout, title: String): MutableList<Pair<View, String>> {
        val h = text("", 20f, R.color.emerald, true).apply { setPadding(dp(4), dp(14), 0, dp(8)) }
        parent.addView(h)
        val l = ArrayList<Pair<View, String>>()
        sections.add(h to l)
        fun syncHeader() {
            val collapsed = currentQuery.isBlank() && collapsedSections().contains(title)
            h.text = (if (collapsed) "▸  " else "▾  ") + title
            for ((v, _) in l) v.visibility = if (collapsed) View.GONE else View.VISIBLE
        }
        h.tag = title
        h.setOnClickListener {
            val s = collapsedSections()
            if (s.contains(title)) s.remove(title) else s.add(title)
            Tools.prefs(this).edit().putStringSet("collapsed_sections", s).apply()
            syncHeader()
        }
        syncHeader()
        return l
    }

    /** Shows only the tools whose name or description contains the search words. */
    private fun filter(q: String) {
        currentQuery = q
        renderFavorites()
        val words = q.lowercase().split(' ').filter { it.isNotBlank() }
        val collapsed = collapsedSections()
        var any = false
        for ((h, cards) in sections) {
            val title = h.tag as? String ?: ""
            val tv = h as TextView
            if (words.isEmpty()) {
                val isCol = collapsed.contains(title)
                tv.visibility = View.VISIBLE
                tv.text = (if (isCol) "▸  " else "▾  ") + title
                for ((v, _) in cards) v.visibility = if (isCol) View.GONE else View.VISIBLE
                any = true
            } else {
                var vis = false
                for ((v, t) in cards) {
                    val ok = words.all { t.contains(it) }
                    v.visibility = if (ok) View.VISIBLE else View.GONE
                    if (ok) vis = true
                }
                tv.visibility = if (vis) View.VISIBLE else View.GONE
                tv.text = "▾  $title"
                if (vis) any = true
            }
        }
        noMatch.visibility = if (any) View.GONE else View.VISIBLE
    }
    private var linkOffBar: TextView? = null
    private lateinit var font: Typeface
    private lateinit var updateBar: TextView
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = sync()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: CharSequence, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(getColor(color))
        typeface = if (bold) Typeface.create(font, Typeface.BOLD) else font
    }

    private fun rounded(color: Int, r: Int = 20) = GradientDrawable().apply {
        cornerRadius = dp(r).toFloat(); setColor(getColor(color))
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        applySahlSystemBars()
        font = resources.getFont(R.font.thmanyah)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(20), dp(16), dp(32)) }

        // Header
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val seal = text("۞", 19f, R.color.gold, true).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(13).toFloat()
                setColor(getColor(R.color.tonal))
                setStroke(dp(1), getColor(R.color.gold))
            }
            setOnClickListener { openSahlSuiteSwitcher() }
        }
        headerRow.addView(seal, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) })
        headerRow.addView(text(getString(R.string.app_name), 26f, R.color.emerald, true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        headerRow.addView(
            sahlButton(getString(R.string.hub_setup_short), SahlButtonStyle.TONAL) {
                AppToolsHub.showSetupHealthDialog(this)
            }.apply {
                textSize = 12.5f
                minimumHeight = dp(34)
                setPadding(dp(11), dp(5), dp(11), dp(5))
            },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) }
        )
        headerRow.addView(
            sahlButton("⋮", SahlButtonStyle.TONAL) {
                AppToolsHub.showSettingsBackupMenu(this) {
                    renderGentleRemembrance(lastPrayerState)
                }
            }.apply {
                textSize = 16f
                minimumHeight = dp(34)
                minimumWidth = dp(36)
                setPadding(dp(10), dp(4), dp(10), dp(4))
            },
            LinearLayout.LayoutParams(-2, -2)
        )
        list.addView(headerRow)
        list.addView(text(getString(R.string.tagline), 15f, R.color.sub).apply { setPadding(0, dp(2), 0, dp(8)) })
        gentleRemembranceView = text("", 12.5f, R.color.emerald, false).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(getColor(R.color.tonal))
                setStroke(dp(1), (getColor(R.color.gold) and 0x00FFFFFF) or 0x55000000)
            }
        }
        list.addView(gentleRemembranceView, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        renderGentleRemembrance(lastPrayerState)
        sahlOccasionText()?.let { occ ->
            list.addView(text(occ, 12.5f, R.color.emerald, true).apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(getColor(R.color.tonal))
                    setStroke(dp(1), getColor(R.color.gold))
                }
                setPadding(dp(12), dp(6), dp(12), dp(6))
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        }
        updateBar = text("", 14f, R.color.emerald_dark, true).apply {
            visibility = View.GONE; background = rounded(R.color.gold, 14)
            setPadding(dp(14), dp(10), dp(14), dp(10)); gravity = Gravity.CENTER
        }
        list.addView(updateBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        linkOffBar = text("⚠  " + getString(R.string.links_off), 14f, R.color.card, true).apply {
            visibility = View.GONE; setPadding(dp(14), dp(10), dp(14), dp(10)); gravity = Gravity.CENTER
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0xFFC62828.toInt()) }
            setOnClickListener { askBrowserRole() }
        }
        list.addView(linkOffBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        Tools.prefs(this).getString("crash", null)?.let { report ->
            val c = card()
            c.addView(text(getString(R.string.crash_t), 16f, R.color.text, true))
            c.addView(text(report.lineSequence().take(4).joinToString("\n"), 12f, R.color.sub))
            val r = row(
                button(getString(R.string.crash_copy)) { copy(report) },
                button(getString(R.string.crash_dismiss)) { Tools.prefs(this).edit().remove("crash").apply(); c.visibility = View.GONE }
            ).apply { setPadding(0, dp(6), 0, 0) }
            c.addView(r)
            list.addView(c, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        }

        // Active Now banner (only visible when >= 1 tool/service is actively running)
        activeNowBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutTransition = android.animation.LayoutTransition()
        }
        list.addView(activeNowBox, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // Live 2x2 Bento Hero Control Deck (refreshed only in onResume / state changes)
        list.addView(buildStatusStripCard(), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        // Search + category shortcuts
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(getColor(R.color.card))
                setStroke(dp(1), getColor(R.color.line))
            }
            setPadding(dp(12), dp(2), dp(6), dp(2))
        }
        searchBox.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_search)
            imageTintList = ColorStateList.valueOf(getColor(R.color.sub))
        }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
        val clearSearch = text("✕", 16f, R.color.sub, true).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
        }
        val search = android.widget.EditText(this).apply {
            hint = getString(R.string.search_tools); typeface = font; setSingleLine(); textSize = 15.5f
            background = null
            setTextColor(getColor(R.color.text))
            setHintTextColor(getColor(R.color.sub))
            setPadding(0, dp(10), 0, dp(10))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(e: android.text.Editable?) {
                    val s = e?.toString().orEmpty()
                    clearSearch.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
                    filter(s)
                }
                override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            })
        }
        clearSearch.setOnClickListener { search.setText("") }
        searchBox.addView(search, LinearLayout.LayoutParams(0, -2, 1f))
        searchBox.addView(clearSearch, LinearLayout.LayoutParams(-2, -2))
        list.addView(searchBox, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        val chips = LinearLayout(this)
        list.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        noMatch = text(getString(R.string.search_none), 15f, R.color.sub).apply { visibility = View.GONE; setPadding(dp(4), dp(12), 0, dp(12)) }
        list.addView(noMatch)

        favBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        list.addView(favBox)

        val quick = section(list, getString(R.string.sec_quick))
        val collapsedQuick = collapsedSections().contains(getString(R.string.sec_quick))
        for (k in Tools.ALL) {
            val v = card(k)
            if (collapsedQuick) v.visibility = View.GONE
            list.addView(v, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
            quick.add(v to (getString(Tools.title(k)) + " " + getString(Tools.desc(k))).lowercase())
            favEntries["quick_$k"] = Triple(Tools.title(k), Tools.icon(k)) {
                if (!Tools.toggle(this, k)) {
                    Tools.missingPermission(this, k)?.let { startActivity(it) }
                }
                sync()
            }
        }
        utilityCards(list)
        renderFavorites()
        for ((header, _) in sections) {
            val secTitle = (header.tag as? String)?.ifBlank { (header as TextView).text.toString() }
                ?: (header as TextView).text.toString()
            chips.addView(text(secTitle, 13.5f, R.color.card, true).apply {
                setPadding(dp(14), dp(8), dp(14), dp(8)); background = rounded(R.color.emerald, 18)
                setOnClickListener {
                    search.setText("")
                    val collapsed = collapsedSections()
                    if (collapsed.remove(secTitle)) {
                        Tools.prefs(this@MainActivity).edit().putStringSet("collapsed_sections", collapsed).apply()
                        filter("")
                    }
                    scroller.post { scroller.smoothScrollTo(0, header.top) }
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8); topMargin = dp(6) })
        }

        list.addView(
            button(getString(R.string.check_updates) + "  ·  v" + BuildConfig.VERSION_NAME) { checkUpdate(true) },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) }
        )
        list.addView(text(getString(R.string.battery_hint), 13f, R.color.sub).apply { setPadding(dp(4), dp(8), dp(4), 0) })
        val uCard = card().apply { setPadding(dp(16), dp(12), dp(16), dp(12)) }
        val goldHdr = if ((resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES) 0xFFF5C84C.toInt() else 0xFFB88922.toInt()
        uCard.addView(text(getString(R.string.union_title), 13f, R.color.emerald, true).apply { setTextColor(goldHdr) })
        uCard.addView(SahlUnionApps.strip(this, getColor(R.color.sub)))
        list.addView(uCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        scroller = ScrollView(this).apply { clipToPadding = false; addView(list) }
        setContentView(scroller)
        scroller.applySafeInsets(includeIme = true)

        try { Shizuku.addRequestPermissionResultListener(shizukuPermListener) } catch (_: Throwable) {}
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        checkUpdate()
        Updater.scheduleDaily(this)
    }

    private fun card(k: String): View {
        val c = card()
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val icon = ImageView(this).apply {
            setImageResource(Tools.icon(k)); background = rounded(R.color.emerald, 14)
            setPadding(dp(9), dp(9), dp(9), dp(9))
        }
        top.addView(icon, LinearLayout.LayoutParams(dp(42), dp(42)))
        top.addView(text(getString(Tools.title(k)), 19f, R.color.text, true).apply { setPadding(dp(12), 0, dp(12), 0) },
            LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(pinButton("quick_$k"))
        val sw = Switch(this).apply {
            setOnClickListener {
                if (!Tools.toggle(this@MainActivity, k)) {
                    Toast.makeText(this@MainActivity,
                        if (k == Tools.SCREEN) R.string.need_settings else R.string.need_overlay, Toast.LENGTH_LONG).show()
                    Tools.missingPermission(this@MainActivity, k)?.let { startActivity(it) }
                }
                sync()
            }
        }
        if (k == Tools.SOUND) sw.visibility = View.GONE else switches[k] = sw
        top.addView(sw)
        c.addView(top)
        c.addView(text(getString(Tools.desc(k)), 14f, R.color.sub).apply { setPadding(0, dp(8), 0, dp(4)) })

        if (k == Tools.TIMER) {
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val min = EditText(this).apply {
                hint = getString(R.string.minutes); inputType = InputType.TYPE_CLASS_NUMBER; typeface = font
                setText("5"); setTextColor(getColor(R.color.text))
            }
            row.addView(min, LinearLayout.LayoutParams(dp(90), -2))
            row.addView(button(getString(R.string.countdown)) {
                val m = min.text.toString().toIntOrNull()?.coerceIn(1, 999) ?: 5
                if (!Tools.toggle(this, k, m)) Tools.missingPermission(this, k)?.let { startActivity(it) }
                sync()
            })
            c.addView(row)
            c.addView(button("⏱  " + getString(R.string.stopwatch)) {
                if (!Tools.toggle(this, k, -1)) Tools.missingPermission(this, k)?.let { startActivity(it) }
                sync()
            })
        }
        if (k == Tools.SOUND) {
            soundBtn = button("") { Tools.toggle(this, k); sync() }
            c.addView(soundBtn)
            val nm = getSystemService(android.app.NotificationManager::class.java)
            if (!nm.isNotificationPolicyAccessGranted) c.addView(button(getString(R.string.allow_silent)) {
                startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            })
        }
        if (k == Tools.DIM) {
            val bar = android.widget.SeekBar(this).apply {
                max = 70; progress = Tools.prefs(this@MainActivity).getInt("dimLevel", 40) - 10
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, user: Boolean) {
                        Tools.prefs(this@MainActivity).edit().putInt("dimLevel", p + 10).apply()
                        if (Tools.isOn(this@MainActivity, k)) startForegroundService(Intent(this@MainActivity, DimService::class.java))
                    }
                    override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                    override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
                })
            }
            c.addView(bar)
        }
        c.addView(button(getString(R.string.add_tile)) {
            addTile(Tools.tileClass(k), Tools.title(k), Tools.icon(k))
        })
        return c
    }

    private fun button(label: String, style: SahlButtonStyle = SahlButtonStyle.TONAL, onTap: () -> Unit) =
        sahlButton(label, style, onTap)

    private fun buildStatusStripCard(): LinearLayout {
        val deck = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun makeTile(titleRes: Int, iconRes: Int, onTap: () -> Unit): Pair<LinearLayout, TextView> {
            val pill = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                elevation = dp(1).toFloat()
                setOnClickListener { it.sahlHaptic(); onTap() }
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(ImageView(this).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(getColor(R.color.emerald))
            }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
            top.addView(text(getString(titleRes), 13.5f, R.color.text, true).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            pill.addView(top)
            val valTv = text("", 12.5f, R.color.sub, true).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(6), 0, 0)
            }
            pill.addView(valTv)
            return pill to valTv
        }

        val (nsPill, nsVal) = makeTile(R.string.status_net_shield, R.drawable.ic_wifi) { toggleNetShieldFromStrip() }
        val (frPill, frVal) = makeTile(R.string.status_freezer, R.drawable.ic_freeze) {
            startActivity(Intent(this, FreezerActivity::class.java))
        }
        val (foPill, foVal) = makeTile(R.string.fo_t, R.drawable.ic_focus) {
            startActivity(Intent(this, FocusActivity::class.java))
        }
        val (shPill, shVal) = makeTile(R.string.status_shizuku, R.drawable.ic_shield) { handleShizukuPillTap() }

        netShieldPill = nsPill; netShieldVal = nsVal
        freezerPill = frPill; freezerVal = frVal
        focusPill = foPill; focusVal = foVal
        shizukuPill = shPill; shizukuVal = shVal

        deck.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(nsPill, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(frPill, LinearLayout.LayoutParams(0, -2, 1f))
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        deck.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(foPill, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(shPill, LinearLayout.LayoutParams(0, -2, 1f))
        })

        refreshStatusStrip()
        return deck
    }

    private fun styleStatusPill(pill: LinearLayout?, valTv: TextView?, labelText: String, accentColor: Int, active: Boolean) {
        val p = pill ?: return
        val tv = valTv ?: return
        tv.text = labelText
        tv.setTextColor(accentColor)
        val contentBg = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(getColor(if (active) R.color.tonal else R.color.card))
            setStroke(dp(1), if (active) accentColor else getColor(R.color.line))
        }
        val mask = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.WHITE)
        }
        p.background = RippleDrawable(ColorStateList.valueOf(getColor(R.color.ripple)), contentBg, mask)
    }

    private fun renderActiveNow() {
        val box = activeNowBox ?: return
        box.removeAllViews()
        val running = ArrayList<Pair<String, () -> Unit>>()
        val vpnState = WifiFixRuntimeState.status.value
        if (vpnState == BypassState.RUNNING || vpnState == BypassState.STARTING) {
            running.add(getString(R.string.wf_shield_title) to { toggleNetShieldFromStrip() })
        }
        if (Focus.running(this) != 0L) {
            running.add(getString(R.string.fo_t) to { Focus.stop(this); sync() })
        }
        if (FloatingNotesService.isOn(this)) {
            running.add(getString(R.string.fn_t) to {
                FloatingNotesService.stop(this)
                window.decorView.postDelayed({ if (!isFinishing && !isDestroyed) sync() }, 200)
            })
        }
        for (k in listOf(Tools.SCREEN, Tools.VOLUME, Tools.TOUCH, Tools.TIMER, Tools.FLASH, Tools.DIM)) {
            if (Tools.isOn(this, k)) {
                running.add(getString(Tools.title(k)) to { Tools.toggle(this, k); sync() })
            }
        }
        if (running.isEmpty()) {
            box.visibility = View.GONE
            return
        }
        box.visibility = View.VISIBLE
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(getColor(R.color.tonal))
                setStroke(dp(1), getColor(R.color.emerald))
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        banner.addView(text("●  " + getString(R.string.home_active_now), 12.5f, R.color.emerald, true).apply {
            setPadding(0, 0, 0, dp(6))
        })
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((name, stopAction) in running) {
            chipRow.addView(
                sahlButton("$name  ✕", SahlButtonStyle.OUTLINED) {
                    stopAction()
                }.apply {
                    textSize = 12f
                    minimumHeight = dp(32)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) }
            )
        }
        banner.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        })
        box.addView(banner)
    }

    private fun refreshStatusStrip() {
        val emerald = getColor(R.color.ok)
        val muted = getColor(R.color.sub)
        val amber = 0xFFD49B1A.toInt()

        val vpnState = WifiFixRuntimeState.status.value
        val netActive = vpnState == BypassState.RUNNING || vpnState == BypassState.STARTING
        styleStatusPill(
            netShieldPill,
            netShieldVal,
            "● " + getString(if (netActive) R.string.status_active else R.string.status_off),
            if (netActive) emerald else muted,
            netActive
        )

        val shizukuConnected = WifiPasswords.state() == 2
        styleStatusPill(
            shizukuPill,
            shizukuVal,
            "● " + getString(if (shizukuConnected) R.string.status_connected else R.string.status_offline),
            if (shizukuConnected) emerald else amber,
            shizukuConnected
        )

        val apps = Freezer.list(this)
        val total = apps.size
        val frozen = apps.count { Freezer.isHandled(this, it) }
        styleStatusPill(
            freezerPill,
            freezerVal,
            getString(R.string.status_freezer_fmt, frozen, total),
            if (frozen > 0) emerald else muted,
            frozen > 0
        )

        val focusActive = Focus.running(this) != 0L
        val todayMin = Focus.minutesOn(this, 0)
        styleStatusPill(
            focusPill,
            focusVal,
            if (focusActive) "● " + getString(R.string.status_active) else Focus.hm(todayMin),
            if (focusActive) emerald else muted,
            focusActive
        )
        renderActiveNow()
    }

    private fun toggleNetShieldFromStrip() {
        val st = WifiFixRuntimeState.status.value
        val active = st == BypassState.RUNNING || st == BypassState.STARTING
        if (active) {
            try {
                WifiFixRuntimeState.update(BypassState.STOPPING, error = null)
                startService(Intent(this, SahlWifiFixVpnService::class.java).setAction(SahlWifiFixVpnService.ACTION_STOP))
            } catch (_: Exception) {
                WifiFixRuntimeState.update(BypassState.IDLE, startedAtMs = null, error = null)
            }
            refreshStatusStrip()
            window.decorView.postDelayed({ if (!isFinishing && !isDestroyed) refreshStatusStrip() }, 350)
            return
        }
        if (VpnService.prepare(this) == null) {
            try {
                WifiFixRuntimeState.update(BypassState.STARTING, startedAtMs = null, error = null)
                startForegroundService(Intent(this, SahlWifiFixVpnService::class.java).setAction(SahlWifiFixVpnService.ACTION_START))
            } catch (_: Exception) {
                WifiFixRuntimeState.update(BypassState.IDLE, startedAtMs = null, error = null)
            }
            refreshStatusStrip()
            window.decorView.postDelayed({ if (!isFinishing && !isDestroyed) refreshStatusStrip() }, 350)
        } else {
            startActivity(Intent(this, NetworkDiagnosticActivity::class.java))
        }
    }

    private fun handleShizukuPillTap() {
        if (WifiPasswords.state() == 1) {
            try {
                Shizuku.requestPermission(8)
                return
            } catch (_: Throwable) {
            }
        }
        AppToolsHub.showSetupHealthDialog(this)
    }

    /** Asks Android to put this tool's tile in the Quick Settings panel (Android 13+). */
    private fun addTile(cls: Class<*>, title: Int, icon: Int) = addQuickTile(cls, title, icon)

    /** Makes Sahl Tools the link opener, so every tapped link is checked first. */
    private fun askBrowserRole() {
        Tools.prefs(this).edit().putBoolean("wantLinks", true).apply()
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = getSystemService(android.app.role.RoleManager::class.java)
            if (rm.isRoleHeld(android.app.role.RoleManager.ROLE_BROWSER)) {
                Toast.makeText(this, R.string.links_on, Toast.LENGTH_LONG).show()
                startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)); return
            }
            if (rm.isRoleAvailable(android.app.role.RoleManager.ROLE_BROWSER)) {
                startActivityForResult(rm.createRequestRoleIntent(android.app.role.RoleManager.ROLE_BROWSER), 5); return
            }
        }
        startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
    }

    /** True when Sahl Tools is the link opener (every tapped link is checked). */
    private fun linksChecked(): Boolean = Build.VERSION.SDK_INT >= 29 &&
        getSystemService(android.app.role.RoleManager::class.java).isRoleHeld(android.app.role.RoleManager.ROLE_BROWSER)

    private fun sync() {
        // Show the red bar only after the user turned link checking on once (then lost it, e.g. after an update)
        val wanted = Tools.prefs(this).getBoolean("wantLinks", false)
        if (linksChecked()) Tools.prefs(this).edit().putBoolean("wantLinks", true).apply()
        linkOffBar?.visibility = if (wanted && !linksChecked()) View.VISIBLE else View.GONE
        for ((k, s) in switches) s.isChecked = Tools.isOn(this, k)
        soundBtn?.text = getString(R.string.sound_now, SoundMode.name(this))
        refreshStatusStrip()
    }

    /** Scan & share tools: each opens its own screen, or works from Android's Share menu. */
    private fun utilityCards(col: LinearLayout) {
        var currentTitle = ""
        var current = ArrayList<Pair<View, String>>() as MutableList<Pair<View, String>>
        fun add(title: Int, desc: Int, icon: Int, vararg actions: Pair<Int, () -> Unit>) {
            val favId = "util_${resources.getResourceEntryName(title)}"
            actions.firstOrNull()?.let { (_, firstAct) -> favEntries[favId] = Triple(title, icon, firstAct) }
            val c = card()
            val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            top.addView(ImageView(this).apply {
                setImageResource(icon); background = rounded(R.color.emerald, 14); setPadding(dp(9), dp(9), dp(9), dp(9))
            }, LinearLayout.LayoutParams(dp(42), dp(42)))
            top.addView(text(getString(title), 19f, R.color.text, true).apply { setPadding(dp(12), 0, dp(12), 0) },
                LinearLayout.LayoutParams(0, -2, 1f))
            if (actions.isNotEmpty()) top.addView(pinButton(favId))
            c.addView(top)
            c.addView(text(getString(desc), 14f, R.color.sub).apply { setPadding(0, dp(8), 0, dp(4)) })
            c.addView(actions(*actions.map { (label, act) -> button(getString(label)) { act() } }.toTypedArray()))
            if (collapsedSections().contains(currentTitle)) c.visibility = View.GONE
            col.addSpaced(c)
            current.add(c to (getString(title) + " " + getString(desc)).lowercase())
        }
        currentTitle = "🔗  " + getString(R.string.sec_links)
        current = section(col, currentTitle)
        add(R.string.link_t, R.string.link_d, R.drawable.ic_link,
            R.string.open to { startActivity(Intent(this, LinkActivity::class.java)) },
            R.string.check_all_links to { askBrowserRole() },
            R.string.trusted_manage to { LinkActivity.showTrustedDialog(this) },
            R.string.vt_key_title to { LinkSafety.askKey(this) {} },
            R.string.change_opener to { LinkActivity.forgetBrowser(this); Toast.makeText(this, R.string.opener_reset, Toast.LENGTH_SHORT).show() })
        add(R.string.map_t, R.string.map_d, R.drawable.ic_map,
            R.string.open to { startActivity(Intent(this, MapLinkActivity::class.java)) })
        add(R.string.scan_t, R.string.scan_d, R.drawable.ic_scan,
            R.string.open to { startActivity(Intent(this, ScanActivity::class.java)) },
            R.string.add_tile to { addTile(ScanTile::class.java, R.string.scan_t, R.drawable.ic_scan) })
        add(R.string.cg_t, R.string.cg_d, R.drawable.ic_shield,
            R.string.open to { startActivity(Intent(this, CallGuardActivity::class.java)) })
        add(R.string.bt_t, R.string.bt_d, R.drawable.ic_bt_headset,
            R.string.open to { startActivity(Intent(this, BtCallGuardActivity::class.java)) },
            R.string.add_tile to { addTile(BtCallFixTileService::class.java, R.string.bt_tile_label, R.drawable.ic_bt_headset) })
        add(R.string.sg_t, R.string.sg_d, R.drawable.ic_shield,
            R.string.open to { startActivity(Intent(this, ScamGuardActivity::class.java)) })
        currentTitle = getString(R.string.sec_apps)
        current = section(col, currentTitle)
        add(R.string.fr_t, R.string.fr_d, R.drawable.ic_freeze,
            R.string.open to { startActivity(Intent(this, FreezerActivity::class.java)) },
            R.string.add_tile to { addTile(FreezeTile::class.java, R.string.fr_t, R.drawable.ic_freeze) })
        add(R.string.db_t, R.string.db_d, R.drawable.ic_debloat,
            R.string.open to { startActivity(Intent(this, DebloatActivity::class.java)) })
        add(R.string.launcher_t, R.string.launcher_d, R.drawable.ic_apps,
            R.string.open to { startActivity(Intent(this, LauncherActivity::class.java)) })
        add(R.string.deeplink_t, R.string.deeplink_d, R.drawable.ic_link,
            R.string.open to { startActivity(Intent(this, DeepLinkActivity::class.java)) })
        add(R.string.apk_t, R.string.apk_d, R.drawable.ic_apps,
            R.string.open to { startActivity(Intent(this, ApkExtractorActivity::class.java)) })
        add(R.string.bat_t, R.string.bat_d, R.drawable.ic_flash,
            R.string.open to { startActivity(Intent(this, BatteryInspectorActivity::class.java)) })
        currentTitle = "📶  " + getString(R.string.sec_net)
        current = section(col, currentTitle)
        add(R.string.wifi_t, R.string.wifi_d, R.drawable.ic_wifi,
            R.string.open to { startActivity(Intent(this, WifiActivity::class.java)) })
        add(R.string.wpass_t, R.string.wpass_d, R.drawable.ic_wifi,
            R.string.open to { startActivity(Intent(this, WifiPassActivity::class.java)) })
        add(R.string.speed_t, R.string.speed_d, R.drawable.ic_speed,
            R.string.open to { startActivity(Intent(this, SpeedActivity::class.java)) })
        add(R.string.net_diag_t, R.string.net_diag_d, R.drawable.ic_wifi,
            R.string.open to { startActivity(Intent(this, NetworkDiagnosticActivity::class.java)) })
        add(R.string.data_t, R.string.data_d, R.drawable.ic_data,
            R.string.open to { startActivity(Intent(this, DataActivity::class.java)) })
        currentTitle = "🖼  " + getString(R.string.sec_files)
        current = section(col, currentTitle)
        add(R.string.photo_t, R.string.photo_d, R.drawable.ic_photo,
            R.string.pick_photos to { startActivity(Intent(this, PickPhotosActivity::class.java)) })
        add(R.string.chk_t, R.string.chk_d, R.drawable.ic_shield_check,
            R.string.open to { startActivity(Intent(this, ChecksumActivity::class.java)) })
        add(R.string.save_t, R.string.save_d, R.drawable.ic_save)
        currentTitle = "✍  " + getString(R.string.sec_writing)
        current = section(col, currentTitle)
        add(R.string.fn_t, R.string.fn_d, R.drawable.ic_note,
            R.string.open to { startActivity(Intent(this, NotesActivity::class.java)) },
            R.string.fn_bubble to {
                if (!android.provider.Settings.canDrawOverlays(this)) startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                else FloatingNotesService.start(this)
            },
            R.string.add_tile to { addTile(NotesTile::class.java, R.string.fn_t, R.drawable.ic_note) })
        add(R.string.pr_t, R.string.pr_d, R.drawable.ic_proof,
            R.string.open to { startActivity(Intent(this, ProofActivity::class.java)) })
        add(R.string.th_t, R.string.th_d, R.drawable.ic_note,
            R.string.open to { startActivity(Intent(this, TextHelperActivity::class.java)) },
            R.string.add_tile to { addTile(ClipboardTile::class.java, R.string.th_clear_clip, R.drawable.ic_note) })
        add(R.string.snip_t, R.string.snip_d, R.drawable.ic_copy,
            R.string.open to { startActivity(Intent(this, SnippetsActivity::class.java)) })
        add(R.string.otp_t, R.string.otp_d, R.drawable.ic_otp,
            R.string.open to { startActivity(Intent(this, OtpAutoCopyActivity::class.java)) })
        currentTitle = "🎯  " + getString(R.string.sec_focus)
        current = section(col, currentTitle)
        add(R.string.dg_t, R.string.dg_d, R.drawable.ic_digest,
            R.string.open to { startActivity(Intent(this, DigestActivity::class.java)) },
            R.string.add_tile to { addTile(DigestTile::class.java, R.string.dg_t, R.drawable.ic_digest) })
        add(R.string.fo_t, R.string.fo_d, R.drawable.ic_focus,
            R.string.open to { startActivity(Intent(this, FocusActivity::class.java)) },
            R.string.add_tile to { addTile(FocusTile::class.java, R.string.fo_t, R.drawable.ic_focus) })
        add(R.string.light_t, R.string.light_d, R.drawable.ic_light,
            R.string.open to { startActivity(Intent(this, ScreenLightActivity::class.java)) })
    }

    override fun onResume() {
        super.onResume()
        val f = IntentFilter(Tools.CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(receiver, f)
            receiverRegistered = true
        } catch (_: Throwable) {
            receiverRegistered = false
        }
        sync()
        refreshGentleRemembrance()
    }

    private fun refreshGentleRemembrance() {
        SahlPrayerStateClient.loadAsync(this) { state ->
            lastPrayerState = state
            if (!isFinishing && !isDestroyed) renderGentleRemembrance(state)
        }
    }

    private fun renderGentleRemembrance(state: SahlPrayerStateClient.PrayerState) {
        val view = gentleRemembranceView ?: return
        val localOn = SahlPrayerStateClient.isLocalEnabled(this)
        if (!SahlPrayerStateClient.shouldShowGentleRemembrance(localOn, state)) {
            view.visibility = View.GONE
            return
        }
        val ar = resources.configuration.locales[0].language == "ar"
        view.text = SahlPrayerStateClient.resolveRemembranceText(state.isFriday, ar)
        view.visibility = View.VISIBLE
    }

    override fun onPause() {
        if (receiverRegistered) {
            receiverRegistered = false
            try { unregisterReceiver(receiver) } catch (_: Throwable) {}
        }
        super.onPause()
    }

    override fun onDestroy() {
        try { Shizuku.removeRequestPermissionResultListener(shizukuPermListener) } catch (_: Throwable) {}
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (AppToolsHub.handleActivityResult(this, requestCode, resultCode, data) {
                renderFavorites()
                sync()
            }
        ) {
            return
        }
        sync()
    }

    /** Checks GitHub for a newer version (Sahl Maps/Adhan way): never swallows errors as UpToDate. */
    private fun checkUpdate(manual: Boolean = false) {
        if (manual) { updateBar.text = Updater.checkingText(this); updateBar.visibility = View.VISIBLE; updateBar.setOnClickListener(null) }
        Thread {
            val result = Updater.checkForUpdate()
            runOnUiThread {
                when (result) {
                    is Updater.CheckResult.UpToDate -> {
                        if (manual) {
                            updateBar.text = Updater.upToDateText(this)
                            Toast.makeText(this, Updater.upToDateText(this), Toast.LENGTH_LONG).show()
                        } else {
                            updateBar.visibility = View.GONE
                        }
                    }
                    is Updater.CheckResult.Failed -> {
                        if (manual) {
                            val msg = Updater.failedText(this, result.reason)
                            updateBar.text = msg
                            updateBar.setOnClickListener { checkUpdate(true) }
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        } else {
                            updateBar.visibility = View.GONE
                        }
                    }
                    is Updater.CheckResult.UpdateAvailable -> {
                        val r = result.release
                        val notes = if (r.notes.isNotBlank()) "\n" + r.notes else ""
                        updateBar.text = Updater.availableText(this, r) + notes + "\n\n" + Updater.updateNowText(this)
                        updateBar.visibility = View.VISIBLE
                        updateBar.setOnClickListener {
                            Updater.downloadAndInstall(this, r)
                            Toast.makeText(this, Updater.downloadingText(this), Toast.LENGTH_LONG).show()
                        }
                        if (!isFinishing && !isDestroyed) {
                            val msg = label(
                                r.notes.ifBlank { Updater.tr(this, "A new version of Sahl Tools is ready.", "إصدار جديد من أدوات سهل جاهز.") },
                                14.5f,
                                R.color.sub
                            )
                            sahlDialog(
                                Updater.availableText(this, r),
                                msg,
                                Updater.tr(this, "Later", "لاحقًا") to { d -> d.dismiss() },
                                Updater.updateNowText(this) to { d ->
                                    d.dismiss()
                                    Updater.downloadAndInstall(this, r)
                                    Toast.makeText(this, Updater.downloadingText(this), Toast.LENGTH_LONG).show()
                                }
                            )
                        }
                        if (manual) {
                            Toast.makeText(this, Updater.availableText(this, r), Toast.LENGTH_LONG).show()
                            (updateBar.parent?.parent as? ScrollView)?.smoothScrollTo(0, 0)
                        }
                    }
                }
            }
        }.start()
    }

    private fun openSahlSuiteSwitcher() {
        try {
            val i = Intent().apply {
                setClassName("com.sahl.home", "com.sahl.home.SahlPopupActivity")
                putExtra("folder", "all_sahl")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(i)
        } catch (_: Exception) {
            showSahlSuiteSheet()
        }
    }

    private fun showSahlSuiteSheet() {
        val pkgs = listOf(
            "com.sahl.home",
            "com.sahl.phone",
            "com.sahl.contacts",
            "com.sahl.messages",
            "com.sahl.adhan",
            "com.aly.trueqibla",
            "com.sahl.qibla",
            "com.sahl.files",
            "com.sahl.gallery",
            "com.sahl.camera",
            "com.sahl.pdf",
            "com.sahl.timer",
            "com.aly.sahlsync"
        )
        val pm = packageManager
        val ar = resources.configuration.locales[0].language == "ar"
        val installed = pkgs.mapNotNull { pkg ->
            val launch = pm.getLaunchIntentForPackage(pkg) ?: return@mapNotNull null
            val label = try {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (_: Exception) { pkg }
            val appIcon = try { pm.getApplicationIcon(pkg) } catch (_: Exception) { null }
            Triple(label, appIcon, launch)
        }
        val d = android.app.Dialog(this)
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(26).toFloat()
                setColor(getColor(R.color.card))
                setStroke(dp(1), getColor(R.color.gold))
            }
            setPadding(dp(16), dp(18), dp(16), dp(16))
        }
        box.addView(text(if (ar) "۞  تطبيقات سهل" else "۞  Sahl Suite", 19f, R.color.emerald, true).apply {
            setPadding(dp(6), 0, dp(6), dp(12))
        })
        if (installed.isEmpty()) {
            box.addView(text(if (ar) "لا توجد تطبيقات سهل أخرى مثبتة" else "No other Sahl apps installed", 14f, R.color.sub).apply {
                setPadding(dp(6), dp(4), dp(6), dp(8))
            })
        } else {
            val scroll = ScrollView(this)
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            for ((label, appIcon, launch) in installed) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                    setOnClickListener {
                        d.dismiss()
                        try { startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                    }
                }
                if (appIcon != null) {
                    row.addView(ImageView(this).apply { setImageDrawable(appIcon) },
                        LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(12) })
                }
                row.addView(text(label, 15.5f, R.color.text, true), LinearLayout.LayoutParams(0, -2, 1f))
                list.addView(row)
            }
            scroll.addView(list)
            box.addView(scroll, LinearLayout.LayoutParams(-1, -2))
        }
        d.setContentView(box)
        d.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.BOTTOM)
            setLayout(-1, -2)
            attributes.y = dp(16)
        }
        d.show()
    }

    private fun sahlOccasionText(): String? {
        val ar = resources.configuration.locales[0].language == "ar"
        try {
            val h = java.time.chrono.HijrahDate.now()
            val m = h.get(java.time.temporal.ChronoField.MONTH_OF_YEAR)
            val d = h.get(java.time.temporal.ChronoField.DAY_OF_MONTH)
            when {
                m == 9 -> return if (ar) "🌙  رمضان مبارك · تقبل الله صيامكم" else "🌙  Ramadan Mubarak"
                m == 10 && d in 1..3 -> return if (ar) "✨  عيد فطر مبارك · تقبل الله منا ومنكم" else "✨  Eid al-Fitr Mubarak"
                m == 12 && d == 9 -> return if (ar) "🤲  يوم عرفة المبارك" else "🤲  Blessed Day of Arafah"
                m == 12 && d in 10..13 -> return if (ar) "✨  عيد أضحى مبارك" else "✨  Eid al-Adha Mubarak"
                m == 1 && d == 1 -> return if (ar) "۞  عام هجري مبارك" else "۞  Blessed Hijri New Year"
                m == 1 && d == 10 -> return if (ar) "۞  عاشوراء المبارك" else "۞  Day of Ashura"
            }
        } catch (_: Exception) {}
        val cal = java.util.Calendar.getInstance()
        if (cal.get(java.util.Calendar.DAY_OF_WEEK) == java.util.Calendar.FRIDAY) {
            return if (ar) "۞  جمعة مباركة · لا تنسَ سورة الكهف" else "۞  Jumu'ah Mubarak · Blessed Friday"
        }
        return null
    }
}
