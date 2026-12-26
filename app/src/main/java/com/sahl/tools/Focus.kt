package com.sahl.tools

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/** Focus sessions: open-ended timer per activity, daily goal, streak and statistics. All stored on the phone only. */
object Focus {
    data class Session(val start: Long, val end: Long, val act: String) { val ms get() = end - start }

    fun p(c: Context) = Tools.prefs(c)
    fun running(c: Context) = p(c).getLong("focus_start", 0L)
    fun activity(c: Context) = p(c).getString("focus_act", null) ?: c.getString(R.string.fo_general)
    fun goalMin(c: Context) = p(c).getInt("focus_goal", 120)
    fun acts(c: Context) = (listOf(c.getString(R.string.fo_general)) +
        p(c).getString("focus_acts", "")!!.split('\n').filter { it.isNotBlank() }).distinct()

    @Volatile private var cachedSessions: List<Session>? = null

    fun sessions(c: Context): List<Session> {
        cachedSessions?.let { return it }
        val a = try { JSONArray(p(c).getString("focus_sessions", "[]")) } catch (_: Exception) { JSONArray() }
        val parsed = (0 until a.length()).map { a.getJSONObject(it).let { o -> Session(o.getLong("s"), o.getLong("e"), o.optString("a")) } }
        cachedSessions = parsed
        return parsed
    }

    private fun save(c: Context, l: List<Session>) {
        val trimmed = l.takeLast(3000)
        cachedSessions = trimmed
        p(c).edit().putString("focus_sessions",
            JSONArray(trimmed.map { JSONObject().put("s", it.start).put("e", it.end).put("a", it.act) }).toString()).apply()
    }

    /** Optional session length in minutes (0 = open-ended). */
    fun lengthMin(c: Context) = p(c).getInt("focus_len", 0)

    fun deepWork(c: Context) = p(c).getBoolean("focus_deep_work", false)

    fun start(c: Context) {
        if (running(c) == 0L) {
            p(c).edit().putLong("focus_start", System.currentTimeMillis()).putBoolean("focus_goal_told", minutesOn(c, 0) >= goalMin(c)).apply()
            if (p(c).getBoolean("focus_dnd", false) || deepWork(c)) enableDnd(c)
            if (deepWork(c)) {
                p(c).edit().putBoolean("focus_dw_active", true).apply()
                if (Shell.ready()) {
                    Thread { try { Freezer.freezeAll(c.applicationContext) } catch (_: Throwable) {} }.start()
                }
            }
        }
        notify(c)
        schedule(c)
        FocusTile.refresh(c)
    }

    private fun alarmIntent(c: Context, kind: String): PendingIntent {
        val code = when (kind) { "len" -> 32; "goal" -> 33; else -> 36 }
        return PendingIntent.getBroadcast(c, code,
            Intent(c, FocusAlarm::class.java).putExtra("kind", kind), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun setExact(am: android.app.AlarmManager, atMs: Long, pi: PendingIntent) {
        val canExact = android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        if (canExact) am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, atMs, pi)
        else am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, atMs, pi)
    }

    /** Alarms for "session time is up" and "daily goal reached". */
    fun schedule(c: Context) {
        val am = c.getSystemService(android.app.AlarmManager::class.java)
        val now = System.currentTimeMillis()
        val r = running(c); if (r == 0L) return
        val len = lengthMin(c)
        val lenAt = r + len * 60_000L
        if (len > 0 && lenAt > now) setExact(am, lenAt, alarmIntent(c, "len"))
        val left = goalMin(c) - minutesOn(c, 0)
        if (left > 0) setExact(am, now + left * 60_000L, alarmIntent(c, "goal"))
    }

    fun scheduleBreak(c: Context, breakMin: Int) {
        val am = c.getSystemService(android.app.AlarmManager::class.java)
        setExact(am, System.currentTimeMillis() + breakMin * 60_000L, alarmIntent(c, "break"))
    }

    fun cancelAlarms(c: Context) {
        val am = c.getSystemService(android.app.AlarmManager::class.java)
        am.cancel(alarmIntent(c, "len")); am.cancel(alarmIntent(c, "goal")); am.cancel(alarmIntent(c, "break"))
    }

    private fun enableDnd(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (!nm.isNotificationPolicyAccessGranted) return
        try {
            p(c).edit().putInt("focus_prev_dnd", nm.currentInterruptionFilter).apply()
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        } catch (_: Throwable) {}
    }

    private fun restoreDnd(c: Context) {
        val prev = p(c).getInt("focus_prev_dnd", -1)
        if (prev < 0) return
        p(c).edit().remove("focus_prev_dnd").apply()
        val nm = c.getSystemService(NotificationManager::class.java)
        if (!nm.isNotificationPolicyAccessGranted) return
        try { nm.setInterruptionFilter(prev) } catch (_: Throwable) {}
    }

    /** Loud-enough alert (sound + vibration) shown as its own notification. */
    fun alert(c: Context, title: String, text: String) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel("focus_alert", c.getString(R.string.fo_alerts), NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true); vibrationPattern = longArrayOf(0, 400, 200, 400)
        })
        val open = PendingIntent.getActivity(c, 34, Intent(c, FocusActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        try {
            nm.notify(35, SahlNotif.apply(c, Notification.Builder(c, "focus_alert"))
                .setContentTitle(title).setContentText(text).setContentIntent(open).setAutoCancel(true).build())
        } catch (_: SecurityException) {}
    }

    /** Stops and saves the session (sessions under 1 minute are dropped). */
    fun stop(c: Context, keep: Boolean = true, flushDigest: Boolean = true) {
        val s = running(c); if (s == 0L) return
        val now = System.currentTimeMillis()
        if (keep && now - s >= 60_000) save(c, sessions(c) + Session(s, now, activity(c)))
        p(c).edit().putLong("focus_start", 0L).apply()
        c.getSystemService(NotificationManager::class.java)?.cancel(31)
        cancelAlarms(c)
        if (flushDigest) {
            restoreDnd(c)
            p(c).edit().putBoolean("focus_dw_active", false).apply()
            DigestScheduler.flushQuietBatch(c)
        }
        FocusTile.refresh(c)
    }

    fun exportCsv(c: Context): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val sb = StringBuilder("start,end,minutes,activity\n")
        for (s in sessions(c)) {
            val mins = (s.ms / 60_000).coerceAtLeast(1)
            val act = s.act.replace("\"", "\"\"")
            sb.append("${fmt.format(java.util.Date(s.start))},${fmt.format(java.util.Date(s.end))},$mins,\"$act\"\n")
        }
        return sb.toString()
    }

    fun delete(c: Context, s: Session) = save(c, sessions(c).filterNot { it.start == s.start })

    fun dayStart(offset: Int = 0) = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_YEAR, -offset)
    }.timeInMillis

    /** Minutes worked on a given day (0 = today), including the running session (DST-safe). */
    fun minutesOn(c: Context, offset: Int): Long {
        val from = dayStart(offset); val to = dayStart(offset - 1)
        var ms = sessions(c).sumOf { maxOf(0L, minOf(it.end, to) - maxOf(it.start, from)) }
        val r = running(c)
        if (r != 0L) ms += maxOf(0L, minOf(System.currentTimeMillis(), to) - maxOf(r, from))
        return ms / 60_000
    }

    /** Days in a row (ending today or yesterday) where the daily goal was reached. */
    fun streak(c: Context): Int {
        val g = goalMin(c)
        var n = 0
        var d = if (minutesOn(c, 0) >= g) 0 else 1
        while (minutesOn(c, d) >= g && n < 3650) { n++; d++ }
        return n
    }

    fun fmt(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
               else String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
    }

    fun hm(min: Long) = if (min >= 60) "${min / 60}h ${min % 60}m" else "${min}m"

    /** A notification with a live timer while a session runs (no background service needed). */
    fun notify(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel("focus", c.getString(R.string.fo_t), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(c, 31, Intent(c, FocusActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        try {
            nm.notify(31, SahlNotif.apply(c, Notification.Builder(c, "focus"))
                .setContentTitle(c.getString(R.string.fo_running, activity(c)))
                .setWhen(running(c)).setUsesChronometer(true).setShowWhen(true).setOngoing(true).setContentIntent(open).build())
        } catch (_: SecurityException) {}
    }
}

/** Fires when the chosen session length is over, today's goal is reached, a break ends, or on reboot. */
class FocusAlarm : android.content.BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val act = i.action
        if (act == Intent.ACTION_BOOT_COMPLETED || act == Intent.ACTION_MY_PACKAGE_REPLACED) {
            if (Focus.running(c) != 0L) {
                Focus.notify(c)
                Focus.schedule(c)
            }
            return
        }
        when (i.getStringExtra("kind")) {
            "break" -> {
                Focus.alert(c, c.getString(R.string.fo_break_done_t), c.getString(R.string.fo_break_done))
                return
            }
            "len" -> {
                if (Focus.running(c) == 0L) return
                val len = Focus.lengthMin(c)
                Focus.alert(c, c.getString(R.string.fo_len_done_t), c.getString(R.string.fo_len_done, Focus.hm(len.toLong()), Focus.activity(c)))
                if (Tools.prefs(c).getBoolean("focus_autostop", false)) Focus.stop(c)
                if (Tools.prefs(c).getBoolean("focus_break", false)) {
                    val breakMin = if (len <= 30) 5 else 10
                    Focus.scheduleBreak(c, breakMin)
                }
            }
            "goal" -> {
                if (Focus.running(c) == 0L) return
                if (!Tools.prefs(c).getBoolean("focus_goal_told", false) && Focus.minutesOn(c, 0) >= Focus.goalMin(c)) {
                    Tools.prefs(c).edit().putBoolean("focus_goal_told", true).apply()
                    Focus.alert(c, c.getString(R.string.fo_goal_alert_t), c.getString(R.string.fo_goal_done, Focus.hm(Focus.minutesOn(c, 0))))
                } else Focus.schedule(c)
            }
        }
    }
}

class FocusTile : android.service.quicksettings.TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            val running = Focus.running(this@FocusTile)
            state = if (running != 0L) android.service.quicksettings.Tile.STATE_ACTIVE else android.service.quicksettings.Tile.STATE_INACTIVE
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                subtitle = if (running != 0L) "${Focus.activity(this@FocusTile)} · ${Focus.fmt(System.currentTimeMillis() - running)}" else getString(R.string.fo_ready)
            }
            updateTile()
        }
    }

    override fun onClick() {
        if (Focus.running(this) != 0L) Focus.stop(this) else Focus.start(this)
        onStartListening()
    }

    companion object {
        fun refresh(c: Context) = try {
            requestListeningState(c, android.content.ComponentName(c, FocusTile::class.java))
        } catch (_: Throwable) {}
    }
}

class FocusActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var col: LinearLayout
    private lateinit var timer: TextView
    private var ringView: FocusRingView? = null
    private var lenLeftLabel: TextView? = null
    private lateinit var goalBar: ProgressBar
    private lateinit var goalText: TextView
    private val tick = object : Runnable { override fun run() { update(); h.postDelayed(this, 1000) } }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        col = sahlScreen(getString(R.string.fo_t))
    }

    override fun onResume() { super.onResume(); draw(); h.post(tick) }
    override fun onPause() { h.removeCallbacks(tick); super.onPause() }

    private fun draw() {
        while (col.childCount > 1) col.removeViewAt(1)
        val running = Focus.running(this) != 0L
        if (running && Tools.prefs(this).getBoolean("focus_awake", false)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Timer card
        col.addSpaced(card().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(label(if (running) "● " + getString(R.string.fo_now, Focus.activity(this@FocusActivity)) else getString(R.string.fo_ready),
                15f, if (running) R.color.emerald else R.color.sub, true).apply { gravity = Gravity.CENTER })
            val ringBox = android.widget.FrameLayout(this@FocusActivity)
            ringView = FocusRingView(this@FocusActivity)
            ringBox.addView(ringView, android.widget.FrameLayout.LayoutParams(dp(190), dp(190), Gravity.CENTER))
            timer = label("00:00", 42f, R.color.text, true).apply {
                gravity = Gravity.CENTER
                textDirection = View.TEXT_DIRECTION_LTR
            }
            ringBox.addView(timer, android.widget.FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            addView(ringBox, LinearLayout.LayoutParams(dp(196), dp(196)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(8)
                bottomMargin = dp(10)
            })
            val big = label(getString(if (running) R.string.fo_stop else R.string.fo_start), 20f, R.color.card, true).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(14), 0, dp(14)); background = rounded(if (running) R.color.gold else R.color.emerald, 28)
                setOnClickListener {
                    if (running) Focus.stop(this@FocusActivity) else Focus.start(this@FocusActivity)
                    draw()
                }
            }
            addView(big, LinearLayout.LayoutParams(-1, -2))
            if (running) addView(sahlButton(getString(R.string.fo_discard)) { Focus.stop(this@FocusActivity, keep = false); draw() })
            val len = Focus.lengthMin(this@FocusActivity)
            addView(sahlButton("⏰  " + if (len == 0) getString(R.string.fo_len_none) else getString(R.string.fo_len, Focus.hm(len.toLong()))) {
                val next = when (len) { 0 -> 25; 25 -> 45; 45 -> 60; 60 -> 90; 90 -> 120; else -> 0 }
                Tools.prefs(this@FocusActivity).edit().putInt("focus_len", next).apply()
                Focus.cancelAlarms(this@FocusActivity); Focus.schedule(this@FocusActivity); draw()
            })
            if (len > 0) addView(android.widget.Switch(this@FocusActivity).apply {
                text = getString(R.string.fo_autostop); typeface = sahlFont(); setTextColor(getColor(R.color.text))
                isChecked = Tools.prefs(this@FocusActivity).getBoolean("focus_autostop", false)
                setOnCheckedChangeListener { _, on -> Tools.prefs(this@FocusActivity).edit().putBoolean("focus_autostop", on).apply() }
            })
            if (len > 0) addView(android.widget.Switch(this@FocusActivity).apply {
                text = getString(R.string.fo_break_opt); typeface = sahlFont(); setTextColor(getColor(R.color.text))
                isChecked = Tools.prefs(this@FocusActivity).getBoolean("focus_break", false)
                setOnCheckedChangeListener { _, on -> Tools.prefs(this@FocusActivity).edit().putBoolean("focus_break", on).apply() }
            })
            lenLeftLabel = if (running && len > 0) {
                val left = Focus.running(this@FocusActivity) + len * 60_000L - System.currentTimeMillis()
                label(if (left > 0) getString(R.string.fo_len_left, Focus.fmt(left)) else getString(R.string.fo_len_done_t), 13f, R.color.emerald, true).apply {
                    gravity = Gravity.CENTER
                }.also { addView(it) }
            } else null
            addView(label(getString(R.string.fo_hint), 12f, R.color.sub).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0) })
        })

        // Activity picker
        col.addView(label(getString(R.string.fo_activity), 16f, R.color.emerald, true).apply { setPadding(dp(4), dp(4), 0, dp(4)) })
        col.addSpaced(card().apply {
            val current = Focus.activity(this@FocusActivity)
            val wrap = LinearLayout(this@FocusActivity).apply { orientation = LinearLayout.VERTICAL }
            var line = LinearLayout(this@FocusActivity)
            for ((i, a) in Focus.acts(this@FocusActivity).withIndex()) {
                if (i % 3 == 0) { line = LinearLayout(this@FocusActivity); wrap.addView(line) }
                line.addView(label((if (a == current) "● " else "") + a, 14f, if (a == current) R.color.card else R.color.text, a == current).apply {
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = rounded(if (a == current) R.color.emerald else R.color.bg, 16)
                    setOnClickListener {
                        // switching activity while running: save what was done so far and continue without flushing quiet batch
                        if (Focus.running(this@FocusActivity) != 0L && a != current) {
                            Focus.stop(this@FocusActivity, keep = true, flushDigest = false)
                            Tools.prefs(this@FocusActivity).edit().putString("focus_act", a).apply()
                            Focus.start(this@FocusActivity)
                        } else {
                            Tools.prefs(this@FocusActivity).edit().putString("focus_act", a).apply()
                        }
                        draw()
                    }
                    setOnLongClickListener {
                        if (a != getString(R.string.fo_general)) {
                            val l = Focus.acts(this@FocusActivity).drop(1) - a
                            Tools.prefs(this@FocusActivity).edit().putString("focus_acts", l.joinToString("\n")).apply(); draw()
                        }
                        true
                    }
                }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6); bottomMargin = dp(6) })
            }
            addView(wrap)
            val input = EditText(this@FocusActivity).apply {
                hint = getString(R.string.fo_new_hint); typeface = sahlFont(); setTextColor(getColor(R.color.text)); setSingleLine()
            }
            addView(input, LinearLayout.LayoutParams(-1, -2))
            addView(sahlButton("＋ " + getString(R.string.fo_add)) {
                val t = input.text.toString().trim()
                if (t.isNotEmpty()) {
                    val l = Focus.acts(this@FocusActivity).drop(1) + t
                    Tools.prefs(this@FocusActivity).edit().putString("focus_acts", l.joinToString("\n")).putString("focus_act", t).apply(); draw()
                }
            })
        })

        // Daily goal
        val today = Focus.minutesOn(this, 0)
        val goal = Focus.goalMin(this)
        col.addView(label(getString(R.string.fo_goal_title), 16f, R.color.emerald, true).apply { setPadding(dp(4), dp(4), 0, dp(4)) })
        col.addSpaced(card().apply {
            goalText = label("", 18f, R.color.text, true)
            addView(goalText)
            goalBar = ProgressBar(this@FocusActivity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; scaleY = 2f }
            addView(goalBar, LinearLayout.LayoutParams(-1, dp(18)).apply { topMargin = dp(8); bottomMargin = dp(8) })
            addView(label("🔥 " + getString(R.string.fo_streak, Focus.streak(this@FocusActivity)), 15f))
            addView(sahlButton(getString(R.string.fo_change_goal, Focus.hm(goal.toLong()))) {
                val next = when (goal) { 30 -> 60; 60 -> 90; 90 -> 120; 120 -> 180; 180 -> 240; 240 -> 300; 300 -> 360; 360 -> 480; else -> 30 }
                Tools.prefs(this@FocusActivity).edit().putInt("focus_goal", next).putBoolean("focus_goal_told", Focus.minutesOn(this@FocusActivity, 0) >= next).apply()
                Focus.cancelAlarms(this@FocusActivity); Focus.schedule(this@FocusActivity); draw()
            })
            addView(android.widget.Switch(this@FocusActivity).apply {
                text = getString(R.string.fo_awake); typeface = sahlFont(); setTextColor(getColor(R.color.text))
                isChecked = Tools.prefs(this@FocusActivity).getBoolean("focus_awake", false)
                setOnCheckedChangeListener { _, on -> Tools.prefs(this@FocusActivity).edit().putBoolean("focus_awake", on).apply(); draw() }
            })
            addView(android.widget.Switch(this@FocusActivity).apply {
                text = getString(R.string.fo_deep_work); typeface = sahlFont(); setTextColor(getColor(R.color.text))
                isChecked = Focus.deepWork(this@FocusActivity)
                setOnCheckedChangeListener { _, on ->
                    Tools.prefs(this@FocusActivity).edit().putBoolean("focus_deep_work", on).apply()
                    if (on) DigestPrefs.setQuietDuringFocus(this@FocusActivity, true)
                }
            })
            addView(android.widget.Switch(this@FocusActivity).apply {
                text = getString(R.string.fo_dnd_opt); typeface = sahlFont(); setTextColor(getColor(R.color.text))
                isChecked = Tools.prefs(this@FocusActivity).getBoolean("focus_dnd", false)
                setOnCheckedChangeListener { _, on ->
                    val nm = getSystemService(NotificationManager::class.java)
                    if (on && !nm.isNotificationPolicyAccessGranted) {
                        isChecked = false
                        startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                    } else {
                        Tools.prefs(this@FocusActivity).edit().putBoolean("focus_dnd", on).apply()
                    }
                }
            })
        })

        // Last 7 days
        col.addView(label(getString(R.string.fo_week), 16f, R.color.emerald, true).apply { setPadding(dp(4), dp(4), 0, dp(4)) })
        val days = (6 downTo 0).map { it to Focus.minutesOn(this, it) }
        val max = maxOf(goal.toLong(), days.maxOf { it.second }, 1L)
        col.addSpaced(card().apply {
            val names = java.text.SimpleDateFormat("EEE", Locale.getDefault())
            for ((off, m) in days) {
                val r = LinearLayout(this@FocusActivity).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(3), 0, dp(3)) }
                r.addView(label(if (off == 0) getString(R.string.data_today) else names.format(Focus.dayStart(off)), 13f, R.color.sub),
                    LinearLayout.LayoutParams(dp(56), -2))
                r.addView(View(this@FocusActivity).apply { background = rounded(if (m >= goal) R.color.emerald else R.color.gold, 4) },
                    LinearLayout.LayoutParams(maxOf(dp(3), (dp(190) * m / max).toInt()), dp(12)))
                r.addView(label("  " + Focus.hm(m), 13f))
                addView(r)
            }
            val week = days.sumOf { it.second }
            addView(label(getString(R.string.fo_week_total, Focus.hm(week), Focus.hm(week / 7)), 14f, R.color.text, true).apply { setPadding(0, dp(8), 0, 0) })
        })

        // By activity (last 30 days)
        val from = Focus.dayStart(29)
        val byAct = Focus.sessions(this).filter { it.end > from }.groupBy { it.act }.mapValues { e -> e.value.sumOf { it.ms } / 60_000 }
            .entries.sortedByDescending { it.value }
        if (byAct.isNotEmpty()) {
            col.addView(label(getString(R.string.fo_by_act), 16f, R.color.emerald, true).apply { setPadding(dp(4), dp(4), 0, dp(4)) })
            col.addSpaced(card().apply {
                val top = byAct.first().value.coerceAtLeast(1)
                for ((a, m) in byAct) {
                    addView(label(a + "  ·  " + Focus.hm(m), 14f, bold = true))
                    addView(View(this@FocusActivity).apply { background = rounded(R.color.emerald, 4) },
                        LinearLayout.LayoutParams(maxOf(dp(3), (dp(260) * m / top).toInt()), dp(8)).apply { topMargin = dp(3); bottomMargin = dp(8) })
                }
            })
        }

        // Recent sessions
        val recent = Focus.sessions(this).takeLast(15).reversed()
        if (recent.isNotEmpty()) {
            col.addView(label(getString(R.string.fo_recent), 16f, R.color.emerald, true).apply { setPadding(dp(4), dp(4), 0, dp(4)) })
            val f = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
            col.addSpaced(card().apply {
                for (s in recent) {
                    val r = LinearLayout(this@FocusActivity).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(4)) }
                    val t = LinearLayout(this@FocusActivity).apply { orientation = LinearLayout.VERTICAL }
                    t.addView(label(s.act + "  ·  " + Focus.hm(s.ms / 60_000), 14f, bold = true))
                    t.addView(label(f.format(java.util.Date(s.start)), 12f, R.color.sub))
                    r.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
                    r.addView(sahlButton("✕") { Focus.delete(this@FocusActivity, s); draw() })
                    addView(r)
                }
                addView(sahlButton(getString(R.string.fo_export_csv)) { shareText(Focus.exportCsv(this@FocusActivity)) })
            })
        }
        update()
    }

    private fun update() {
        val r = Focus.running(this)
        val now = System.currentTimeMillis()
        val elapsed = if (r == 0L) 0L else now - r
        timer.text = Focus.fmt(elapsed)
        val len = Focus.lengthMin(this)
        val today = Focus.minutesOn(this, 0); val goal = Focus.goalMin(this)
        val ringFrac = when {
            r != 0L && len > 0 -> (elapsed / (len * 60_000f)).coerceIn(0f, 1f)
            goal > 0 -> (today.toFloat() / goal.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
        ringView?.setProgress(ringFrac, r != 0L)
        if (r != 0L && len > 0) {
            val left = r + len * 60_000L - now
            lenLeftLabel?.text = if (left > 0) getString(R.string.fo_len_left, Focus.fmt(left)) else getString(R.string.fo_len_done_t)
        }
        goalBar.progress = (today * 100 / goal.coerceAtLeast(1)).toInt().coerceAtMost(100)
        goalText.text = if (today >= goal) "✓ " + getString(R.string.fo_goal_done, Focus.hm(today))
                        else getString(R.string.fo_goal_left, Focus.hm(today), Focus.hm(goal.toLong()), Focus.hm(goal - today))
    }
}
