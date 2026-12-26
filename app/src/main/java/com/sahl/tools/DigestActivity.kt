package com.sahl.tools

import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.DateFormat
import java.util.Date

class DigestActivity : Activity() {
    companion object {
        private const val TAB_CHECK = 0
        private const val TAB_DISMISSED = 1
        private const val TAB_SEEN = 2
        private const val TAB_SAVED = 3
        private const val TAB_ALL = 4
    }

    private lateinit var store: DigestStore
    private lateinit var rootCol: LinearLayout
    private lateinit var setupCard: LinearLayout
    private lateinit var usageCard: LinearLayout
    private lateinit var dayLabel: TextView
    private lateinit var prevDayBtn: TextView
    private lateinit var nextDayBtn: TextView
    private lateinit var summaryStats: TextView
    private lateinit var timeChip: TextView
    private lateinit var markAllBtn: TextView
    private lateinit var testBtn: TextView
    private lateinit var tabsRow: LinearLayout
    private lateinit var modeBtn: TextView
    private lateinit var listCol: LinearLayout

    private var selectedDay = DigestStore.todayKey()
    private var selectedTab = TAB_CHECK
    private var searchQuery = ""
    private var searchAllDays = true
    private val collapsedApps = HashSet<String>()
    private val iconCache = HashMap<String, Drawable?>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = DigestStore.get(this)
        DigestScheduler.ensureScheduled(this)

        rootCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(32))
        }

        // Header: Title + Settings
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            label(getString(R.string.dg_t), 26f, R.color.emerald, true),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        val settingsBtn = label("⚙", 22f, R.color.emerald, true).apply {
            gravity = Gravity.CENTER
            background = rounded(R.color.tonal, 12)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { showSettingsDialog() }
        }
        header.addView(settingsBtn)
        rootCol.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // Date Navigation Bar
        val dayBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(R.color.card, 16)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        prevDayBtn = label("‹", 22f, R.color.emerald, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(4), dp(14), dp(4))
            setOnClickListener { shiftDay(1) } // availableDays() is newest-first
        }
        dayLabel = label("", 16f, R.color.text, true).apply { gravity = Gravity.CENTER }
        nextDayBtn = label("›", 22f, R.color.emerald, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(4), dp(14), dp(4))
            setOnClickListener { shiftDay(-1) }
        }
        dayBar.addView(prevDayBtn)
        dayBar.addView(dayLabel, LinearLayout.LayoutParams(0, -2, 1f))
        dayBar.addView(nextDayBtn)
        rootCol.addSpaced(dayBar)

        // Setup card (Notification Access)
        setupCard = card().apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(getColor(R.color.tonal))
                setStroke(dp(1), getColor(R.color.gold))
            }
            addView(label(getString(R.string.dg_setup_title), 17f, R.color.emerald, true))
            addView(label(getString(R.string.dg_setup_desc), 13.5f, R.color.text).apply {
                setPadding(0, dp(4), 0, dp(6))
            })
            if (Build.VERSION.SDK_INT >= 33) {
                addView(label(getString(R.string.dg_setup_restricted), 12.5f, R.color.sub).apply {
                    setPadding(0, 0, 0, dp(8))
                })
            }
            val btnRow = actions(
                sahlButton(getString(R.string.dg_open_notif_access)) {
                    try {
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    } catch (_: Throwable) {
                        openAppInfo()
                    }
                },
                sahlButton(getString(R.string.dg_open_app_info)) { openAppInfo() }
            )
            addView(btnRow)
        }
        rootCol.addSpaced(setupCard)

        // Optional Usage Access card
        usageCard = card().apply {
            addView(label(getString(R.string.dg_usage_title), 15.5f, R.color.text, true))
            addView(label(getString(R.string.dg_usage_desc), 13f, R.color.sub).apply {
                setPadding(0, dp(4), 0, dp(6))
            })
            addView(row(
                sahlButton(getString(R.string.dg_allow_usage)) {
                    try {
                        startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    } catch (_: Throwable) {
                        openAppInfo()
                    }
                },
                sahlButton(getString(R.string.dg_dismiss_hint)) {
                    DigestPrefs.dismissUsageHint(this@DigestActivity)
                    refresh()
                }
            ))
        }
        rootCol.addSpaced(usageCard)

        // Summary Card
        val sumCard = card()
        summaryStats = label("", 14.5f, R.color.text, true)
        sumCard.addView(summaryStats)
        val sumTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        timeChip = label("", 13f, R.color.emerald, true).apply {
            background = rounded(R.color.tonal, 12)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { pickDigestTime() }
        }
        sumTopRow.addView(timeChip)
        sumCard.addView(sumTopRow)

        val sumActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        markAllBtn = pillAction(getString(R.string.dg_mark_all_seen), R.color.emerald, R.color.card) {
            store.markAllSeen(selectedDay)
            DigestScheduler.cancelNotification(this)
            refresh()
        }
        testBtn = pillAction(getString(R.string.dg_test_digest), R.color.tonal, R.color.emerald) {
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 10)
            } else {
                DigestScheduler.sendDigestNotification(this, isTest = true)
            }
        }
        sumActions.addView(markAllBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        sumActions.addView(testBtn)
        sumCard.addView(sumActions)
        rootCol.addSpaced(sumCard)

        // Search + Group/Timeline toggle
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val searchEdit = EditText(this).apply {
            hint = getString(R.string.dg_search_hint)
            typeface = sahlFont()
            textSize = 14.5f
            setSingleLine()
            setTextColor(getColor(R.color.text))
            setHintTextColor(getColor(R.color.sub))
            background = rounded(R.color.card, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString()?.trim()?.lowercase() ?: ""
                    renderList()
                }
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            })
        }
        modeBtn = label("", 13f, R.color.emerald, true).apply {
            background = rounded(R.color.tonal, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener {
                DigestPrefs.setGroupByApp(this@DigestActivity, !DigestPrefs.groupByApp(this@DigestActivity))
                refresh()
            }
        }
        searchRow.addView(searchEdit, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        searchRow.addView(modeBtn)
        rootCol.addSpaced(searchRow)

        // Filter Tabs
        tabsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rootCol.addView(
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(tabsRow)
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
        )

        // List Container
        listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rootCol.addView(listCol)

        val sv = ScrollView(this).apply { clipToPadding = false; addView(rootCol) }
        setContentView(sv)
        sv.applySafeInsets(includeIme = true)
        intent.getStringExtra("extra_day")?.toIntOrNull()?.let { if (it > 20000101) selectedDay = it }
        intent.getStringExtra("extra_query")?.takeIf { it.isNotBlank() }?.let { q ->
            searchEdit.setText(q)
            searchQuery = q.trim().lowercase()
        }
        refresh()
    }

    private var receiverRegistered = false

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 10 && grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            DigestScheduler.sendDigestNotification(this, isTest = true)
        }
    }

    override fun onResume() {
        super.onResume()
        val f = IntentFilter(DIGEST_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, f, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, f)
            }
            receiverRegistered = true
        } catch (_: Throwable) {
            receiverRegistered = false
        }
        refresh()
    }

    override fun onPause() {
        if (receiverRegistered) {
            receiverRegistered = false
            try { unregisterReceiver(receiver) } catch (_: Throwable) {}
        }
        super.onPause()
    }

    private fun shiftDay(deltaIndex: Int) {
        val days = store.availableDays()
        val idx = days.indexOf(selectedDay).let { if (it < 0) 0 else it }
        val nextIdx = (idx + deltaIndex).coerceIn(0, days.lastIndex)
        if (nextIdx != idx) {
            selectedDay = days[nextIdx]
            collapsedApps.clear()
            refresh()
        }
    }

    private fun refresh() {
        val listenerOn = DigestPrefs.isListenerEnabled(this)
        setupCard.visibility = if (listenerOn) View.GONE else View.VISIBLE
        usageCard.visibility = if (listenerOn && !DigestPrefs.hasUsageAccess(this) && !DigestPrefs.usageHintDismissed(this)) {
            View.VISIBLE
        } else {
            View.GONE
        }

        val days = store.availableDays()
        val idx = days.indexOf(selectedDay)
        dayLabel.text = DigestStore.formatDayKey(this, selectedDay)
        prevDayBtn.alpha = if (idx >= 0 && idx < days.lastIndex) 1f else 0.3f
        nextDayBtn.alpha = if (idx > 0) 1f else 0.3f

        val counts = store.countsForDay(selectedDay)
        summaryStats.text = "${counts.toCheck} ${getString(R.string.dg_tab_check)} · " +
            "${counts.dismissed} ${getString(R.string.dg_tab_dismissed)} · " +
            "${counts.seen} ${getString(R.string.dg_tab_seen)}"

        timeChip.text = if (DigestPrefs.enabled(this)) {
            "⏰  " + getString(R.string.dg_digest_at, DigestPrefs.formattedTime(this))
        } else {
            "⏸  " + getString(R.string.dg_digest_off)
        }

        markAllBtn.visibility = if (counts.toCheck > 0 && selectedTab != TAB_SAVED) View.VISIBLE else View.GONE
        modeBtn.text = if (DigestPrefs.groupByApp(this)) getString(R.string.dg_grouped) else getString(R.string.dg_timeline)

        renderTabs(counts)
        renderList()
    }

    private fun renderTabs(counts: DayCounts) {
        tabsRow.removeAllViews()
        val tabs = listOf(
            Triple(TAB_CHECK, getString(R.string.dg_tab_check), counts.toCheck),
            Triple(TAB_DISMISSED, getString(R.string.dg_tab_dismissed), counts.dismissed),
            Triple(TAB_SEEN, getString(R.string.dg_tab_seen), counts.seen),
            Triple(TAB_SAVED, getString(R.string.dg_tab_saved), null),
            Triple(TAB_ALL, getString(R.string.dg_tab_all), counts.total)
        )
        for ((id, name, count) in tabs) {
            val active = selectedTab == id
            val txt = if (count != null) "$name ($count)" else name
            val chip = label(txt, 13.5f, if (active) R.color.card else R.color.emerald, true).apply {
                background = rounded(if (active) R.color.emerald else R.color.tonal, 18)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener {
                    selectedTab = id
                    refresh()
                }
            }
            tabsRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
    }

    private fun renderList() {
        listCol.removeAllViews()
        val words = searchQuery.split(' ').filter { it.isNotBlank() }
        if (words.isNotEmpty()) {
            val toggleChip = label(
                if (searchAllDays) "🔎  " + getString(R.string.dg_search_all_days) else "📅  " + DigestStore.formatDayKey(this, selectedDay),
                12.5f, R.color.emerald, true
            ).apply {
                background = rounded(R.color.tonal, 14)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener { searchAllDays = !searchAllDays; renderList() }
            }
            listCol.addView(toggleChip, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8) })
        }

        val filtered = if (words.isNotEmpty() && searchAllDays) {
            val allHits = store.searchAll(searchQuery, 60)
            when (selectedTab) {
                TAB_CHECK -> allHits.filter { it.isToCheck }
                TAB_DISMISSED -> allHits.filter { it.status == STATUS_DISMISSED }
                TAB_SEEN -> allHits.filter { it.status == STATUS_SEEN }
                TAB_SAVED -> allHits.filter { it.saved }
                else -> allHits
            }
        } else {
            val base = if (selectedTab == TAB_SAVED) store.savedItems() else store.forDay(selectedDay)
            val tabFiltered = when (selectedTab) {
                TAB_CHECK -> base.filter { it.isToCheck }
                TAB_DISMISSED -> base.filter { it.status == STATUS_DISMISSED }
                TAB_SEEN -> base.filter { it.status == STATUS_SEEN }
                TAB_SAVED -> base
                else -> base
            }
            if (words.isEmpty()) tabFiltered
            else tabFiltered.filter { item ->
                val hay = "${item.appName} ${item.title} ${item.body}".lowercase()
                words.all { hay.contains(it) }
            }
        }

        if (filtered.isEmpty()) {
            val msg = if (words.isNotEmpty()) R.string.dg_empty_search else R.string.dg_empty_tab
            listCol.addView(label(getString(msg), 14.5f, R.color.sub).apply {
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(32), dp(16), dp(32))
            })
            return
        }

        val vips = DigestPrefs.vipApps(this)
        if (DigestPrefs.groupByApp(this) && selectedTab != TAB_SAVED) {
            val groups = filtered.groupBy { it.pkg }
            val sortedPkgs = groups.keys.sortedWith(
                compareByDescending<String> { vips.contains(it) }
                    .thenByDescending { groups[it]?.maxOfOrNull { x -> x.postedAt } ?: 0L }
            )
            for (pkg in sortedPkgs) {
                val items = groups[pkg] ?: continue
                renderAppGroup(pkg, items, vips.contains(pkg))
            }
        } else {
            val sorted = filtered.sortedWith(
                compareByDescending<DigestItem> { vips.contains(it.pkg) }
                    .thenByDescending { it.postedAt }
            )
            for (item in sorted) {
                listCol.addSpaced(itemCard(item, showAppHeader = true, isVip = vips.contains(item.pkg)))
            }
        }
    }

    private fun renderAppGroup(pkg: String, items: List<DigestItem>, isVip: Boolean) {
        val groupCard = card()
        val first = items.first()
        val isCollapsed = collapsedApps.contains(pkg)

        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                if (collapsedApps.contains(pkg)) collapsedApps.remove(pkg) else collapsedApps.add(pkg)
                renderList()
            }
        }
        val iconView = ImageView(this).apply {
            loadAppIcon(pkg)?.let { setImageDrawable(it) } ?: setImageResource(R.drawable.ic_digest)
        }
        hdr.addView(iconView, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(10) })

        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val appTitle = if (isVip) "${first.appName}  ${getString(R.string.dg_vip_badge)}" else first.appName
        titleCol.addView(label(appTitle, 16f, R.color.text, true))
        titleCol.addView(label("${items.size}", 12.5f, R.color.sub))
        hdr.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))

        if (items.any { it.status != STATUS_SEEN }) {
            val appSeenBtn = pillAction(getString(R.string.dg_mark_app_seen), R.color.tonal, R.color.emerald) {
                store.markAppSeen(selectedDay, pkg)
                refresh()
            }
            hdr.addView(appSeenBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
        hdr.addView(label(if (isCollapsed) "▾" else "▴", 18f, R.color.sub, true))
        groupCard.addView(hdr)

        if (!isCollapsed) {
            for (item in items) {
                val divider = View(this).apply { setBackgroundColor(getColor(R.color.line)) }
                groupCard.addView(divider, LinearLayout.LayoutParams(-1, dp(1)).apply {
                    topMargin = dp(10)
                    bottomMargin = dp(10)
                })
                groupCard.addView(itemInner(item, showAppHeader = false, isVip = isVip))
            }
        }
        listCol.addSpaced(groupCard)
    }

    private fun itemCard(item: DigestItem, showAppHeader: Boolean, isVip: Boolean): LinearLayout =
        card().apply { addView(itemInner(item, showAppHeader, isVip)) }

    private fun itemInner(item: DigestItem, showAppHeader: Boolean, isVip: Boolean): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Top row: App (if timeline) + Time + Status Badge
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (showAppHeader) {
            val iv = ImageView(this).apply {
                loadAppIcon(item.pkg)?.let { setImageDrawable(it) } ?: setImageResource(R.drawable.ic_digest)
            }
            top.addView(iv, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(8) })
            val nameTxt = if (isVip) "${item.appName} ★" else item.appName
            top.addView(label(nameTxt, 13.5f, R.color.emerald, true), LinearLayout.LayoutParams(0, -2, 1f))
        } else {
            top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        }

        val timeTxt = if (searchQuery.isNotBlank() && searchAllDays) {
            DigestStore.formatDayKey(this, item.dayKey) + " · " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(item.postedAt))
        } else {
            DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(item.postedAt))
        }
        top.addView(label(timeTxt, 12f, R.color.sub).apply { setPadding(0, 0, dp(8), 0) })

        val (badgeLabel, badgeBg, badgeFg) = statusBadge(item)
        top.addView(label(badgeLabel, 11.5f, badgeFg, true).apply {
            background = rounded(badgeBg, 10)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        })
        box.addView(top)

        if (item.title.isNotBlank()) {
            box.addView(label(item.title, 15f, R.color.text, true).apply { setPadding(0, dp(6), 0, 0) })
        }
        if (item.body.isNotBlank()) {
            box.addView(label(item.body, 14f, R.color.sub).apply { setPadding(0, dp(3), 0, 0) })
        }

        // Action bar
        val actionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        if (item.status != STATUS_SEEN) {
            actionBar.addView(smallAction(getString(R.string.dg_mark_seen)) {
                store.markSeen(item.id)
                refresh()
            })
        } else {
            actionBar.addView(smallAction(getString(R.string.dg_mark_unseen)) {
                store.markUnseen(item.id)
                refresh()
            })
        }
        actionBar.addView(smallAction(getString(if (item.saved) R.string.dg_unsave else R.string.dg_save)) {
            store.toggleSaved(item.id)
            refresh()
        })
        actionBar.addView(smallAction(getString(R.string.dg_open_app)) {
            openSourceApp(item.pkg)
        })
        actionBar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        actionBar.addView(smallAction("⋯") {
            showItemMoreDialog(item)
        })
        box.addView(actionBar)

        return box
    }

    private fun statusBadge(item: DigestItem): Triple<String, Int, Int> = when (item.status) {
        STATUS_SEEN -> when (item.reason) {
            NotificationListenerService.REASON_CLICK -> Triple(getString(R.string.dg_st_opened), R.color.tonal, R.color.ok)
            REASON_READ_IN_APP -> Triple(getString(R.string.dg_st_in_app), R.color.tonal, R.color.ok)
            else -> Triple(getString(R.string.dg_st_seen), R.color.tonal, R.color.ok)
        }
        STATUS_DISMISSED -> Triple(getString(R.string.dg_st_dismissed), R.color.tonal, R.color.sub)
        STATUS_MISSED -> when (item.reason) {
            NotificationListenerService.REASON_CANCEL_ALL -> Triple(getString(R.string.dg_st_clear_all), R.color.danger, R.color.card)
            else -> Triple(getString(R.string.dg_st_withdrew), R.color.tonal, R.color.danger)
        }
        else -> Triple(getString(R.string.dg_st_unseen), R.color.gold, R.color.emerald_dark)
    }

    private fun showItemMoreDialog(item: DigestItem) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val isVip = DigestPrefs.vipApps(this).contains(item.pkg)

        lateinit var dlg: AlertDialog
        box.addView(sahlButton(getString(if (isVip) R.string.dg_vip_rem else R.string.dg_vip_add)) {
            DigestPrefs.toggleVip(this, item.pkg)
            dlg.dismiss()
            refresh()
        })
        box.addView(sahlButton(getString(R.string.dg_mute_app)) {
            DigestPrefs.toggleMuted(this, item.pkg)
            dlg.dismiss()
            refresh()
        })
        box.addView(sahlButton(getString(R.string.dg_copy)) {
            val full = listOf(item.appName, item.title, item.body).filter { it.isNotBlank() }.joinToString("\n")
            copy(full)
            dlg.dismiss()
        })
        dlg = sahlDialog(item.appName, box, getString(R.string.dg_done) to { d -> d.dismiss() })
    }

    private fun showSettingsDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val enableRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(8))
        }
        enableRow.addView(label(getString(R.string.dg_enable_daily), 15f), LinearLayout.LayoutParams(0, -2, 1f))
        enableRow.addView(Switch(this).apply {
            isChecked = DigestPrefs.enabled(this@DigestActivity)
            setOnCheckedChangeListener { _, checked ->
                DigestPrefs.setEnabled(this@DigestActivity, checked)
                refresh()
            }
        })
        box.addView(enableRow)

        lateinit var dlg: AlertDialog

        box.addView(sahlButton(getString(R.string.dg_change_time) + ": " + DigestPrefs.formattedTime(this)) {
            dlg.dismiss()
            showTimesDialog()
        })

        box.addView(Switch(this).apply {
            text = getString(R.string.dg_quiet_focus)
            typeface = sahlFont(); textSize = 14.5f; setTextColor(getColor(R.color.text))
            setPadding(0, dp(6), 0, dp(6))
            isChecked = DigestPrefs.quietDuringFocus(this@DigestActivity)
            setOnCheckedChangeListener { _, on -> DigestPrefs.setQuietDuringFocus(this@DigestActivity, on) }
        })

        box.addView(Switch(this).apply {
            text = getString(R.string.dg_quiet_night)
            typeface = sahlFont(); textSize = 14.5f; setTextColor(getColor(R.color.text))
            setPadding(0, dp(6), 0, dp(6))
            isChecked = DigestPrefs.quietNight(this@DigestActivity)
            setOnCheckedChangeListener { _, on ->
                DigestPrefs.setQuietNight(this@DigestActivity, on)
                dlg.dismiss()
                showSettingsDialog()
            }
        })

        if (DigestPrefs.quietNight(this)) {
            val sMin = DigestPrefs.quietNightStartMin(this)
            val eMin = DigestPrefs.quietNightEndMin(this)
            fun fmtMin(m: Int) = String.format(java.util.Locale.US, "%02d:%02d", m / 60, m % 60)
            box.addView(row(
                sahlButton(getString(R.string.cg_quiet_from, fmtMin(sMin))) {
                    TimePickerDialog(this, { _, hr, mn ->
                        DigestPrefs.setQuietNightTimes(this, hr * 60 + mn, eMin)
                        dlg.dismiss(); showSettingsDialog()
                    }, sMin / 60, sMin % 60, true).show()
                },
                sahlButton(getString(R.string.cg_quiet_to, fmtMin(eMin))) {
                    TimePickerDialog(this, { _, hr, mn ->
                        DigestPrefs.setQuietNightTimes(this, sMin, hr * 60 + mn)
                        dlg.dismiss(); showSettingsDialog()
                    }, eMin / 60, eMin % 60, true).show()
                }
            ))
        }

        box.addView(sahlButton(getString(R.string.dg_retention, DigestPrefs.retentionDays(this))) {
            val choices = arrayOf("7", "14", "30", "60", "90")
            AlertDialog.Builder(this)
                .setItems(choices) { _, which ->
                    DigestPrefs.setRetentionDays(this, choices[which].toInt())
                    dlg.dismiss()
                    showSettingsDialog()
                }
                .show()
        })

        val vips = DigestPrefs.vipApps(this)
        box.addView(sahlButton(getString(R.string.dg_vip_apps, vips.size)) {
            dlg.dismiss()
            showAppListDialog(getString(R.string.dg_vip_apps, vips.size), vips) { pkg ->
                DigestPrefs.toggleVip(this, pkg)
                refresh()
            }
        })

        val muted = DigestPrefs.mutedApps(this)
        box.addView(sahlButton(getString(R.string.dg_muted_apps, muted.size)) {
            dlg.dismiss()
            showAppListDialog(getString(R.string.dg_muted_apps, muted.size), muted) { pkg ->
                DigestPrefs.toggleMuted(this, pkg)
                refresh()
            }
        })

        box.addView(sahlButton(getString(R.string.dg_clear_day)) {
            store.clearDay(selectedDay)
            dlg.dismiss()
            refresh()
        })

        box.addView(sahlButton(getString(R.string.dg_clear_all)) {
            dlg.dismiss()
            sahlDialog(
                getString(R.string.dg_clear_all),
                label(getString(R.string.dg_clear_confirm), 14.5f, R.color.sub),
                getString(R.string.dg_clear_all) to { d ->
                    store.clearAll()
                    d.dismiss()
                    refresh()
                },
                getString(android.R.string.cancel) to { d -> d.dismiss() }
            )
        }.apply { setTextColor(getColor(R.color.danger)) })

        dlg = sahlDialog(getString(R.string.dg_settings), box, getString(R.string.dg_done) to { d -> d.dismiss() })
    }

    private fun showAppListDialog(title: String, pkgs: Set<String>, onRemove: (String) -> Unit) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (pkgs.isEmpty()) {
            box.addView(label(getString(R.string.dg_none), 14f, R.color.sub))
            sahlDialog(title, box, getString(R.string.dg_done) to { d -> d.dismiss() })
            return
        }
        lateinit var dlg: AlertDialog
        for (pkg in pkgs.sorted()) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            r.addView(label(appLabel(pkg), 14.5f), LinearLayout.LayoutParams(0, -2, 1f))
            r.addView(sahlButton("✕") {
                onRemove(pkg)
                dlg.dismiss()
            })
            box.addView(r)
        }
        dlg = sahlDialog(title, box, getString(R.string.dg_done) to { d -> d.dismiss() })
    }

    private fun showTimesDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val times = DigestPrefs.times(this)
        lateinit var dlg: AlertDialog
        for ((h, m) in times) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            r.addView(label(DigestPrefs.formatClock(this, h, m), 15.5f), LinearLayout.LayoutParams(0, -2, 1f))
            if (times.size > 1) {
                r.addView(sahlButton("✕") {
                    DigestPrefs.removeTime(this, h, m)
                    dlg.dismiss()
                    refresh()
                    showTimesDialog()
                })
            }
            box.addView(r)
        }
        box.addView(sahlButton("＋ " + getString(R.string.dg_add_time)) {
            dlg.dismiss()
            TimePickerDialog(
                this,
                { _, h, m ->
                    DigestPrefs.addTime(this, h, m)
                    refresh()
                    showTimesDialog()
                },
                9, 0,
                android.text.format.DateFormat.is24HourFormat(this)
            ).show()
        })
        dlg = sahlDialog(getString(R.string.dg_change_time), box, getString(R.string.dg_done) to { d -> d.dismiss() })
    }

    private fun pickDigestTime() {
        TimePickerDialog(
            this,
            { _, h, m ->
                DigestPrefs.setTime(this, h, m)
                refresh()
            },
            DigestPrefs.hour(this),
            DigestPrefs.minute(this),
            android.text.format.DateFormat.is24HourFormat(this)
        ).show()
    }

    private fun openAppInfo() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        } catch (_: Throwable) {}
    }

    private fun openSourceApp(pkg: String) {
        val launch = packageManager.getLaunchIntentForPackage(pkg)
        if (launch != null) {
            startActivity(launch)
        } else {
            Toast.makeText(this, pkg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadAppIcon(pkg: String): Drawable? =
        iconCache.getOrPut(pkg) {
            try { packageManager.getApplicationIcon(pkg) } catch (_: Throwable) { null }
        }

    private fun appLabel(pkg: String): String = try {
        @Suppress("DEPRECATION")
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Throwable) {
        pkg
    }

    private fun pillAction(text: String, bg: Int, fg: Int, onClick: () -> Unit) =
        label(text, 12.5f, fg, true).apply {
            background = rounded(bg, 14)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { onClick() }
        }

    private fun smallAction(text: String, onClick: () -> Unit) =
        TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(getColor(R.color.emerald))
            typeface = Typeface.create(sahlFont(), Typeface.BOLD)
            setPadding(0, dp(4), dp(14), dp(4))
            setOnClickListener { onClick() }
        }
}
