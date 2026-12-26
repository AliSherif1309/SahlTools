package com.sahl.tools

import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

const val DIGEST_CHANGED = "com.sahl.tools.DIGEST_CHANGED"
const val ACTION_DIGEST_FIRE = "com.sahl.tools.DIGEST_FIRE"
const val ACTION_DIGEST_MARK_ALL_SEEN = "com.sahl.tools.DIGEST_MARK_ALL_SEEN"

const val STATUS_UNSEEN = 0
const val STATUS_MISSED = 1
const val STATUS_DISMISSED = 2
const val STATUS_SEEN = 3

const val REASON_MANUAL_SEEN = -1
const val REASON_READ_IN_APP = -2

data class DigestItem(
    val id: Long,
    val sbnKey: String,
    val pkg: String,
    val appName: String,
    val title: String,
    val body: String,
    val category: String,
    val postedAt: Long,
    val dayKey: Int,
    val status: Int,
    val reason: Int,
    val removedAt: Long,
    val saved: Boolean
) {
    val isToCheck: Boolean get() = status == STATUS_UNSEEN || status == STATUS_MISSED
}

data class DayCounts(
    val toCheck: Int,
    val dismissed: Int,
    val seen: Int,
    val saved: Int,
    val total: Int
)

object DigestPrefs {
    fun enabled(c: Context) = Tools.prefs(c).getBoolean("dg_enabled", true)
    fun setEnabled(c: Context, on: Boolean) {
        Tools.prefs(c).edit().putBoolean("dg_enabled", on).apply()
        if (on) DigestScheduler.scheduleNext(c) else DigestScheduler.cancel(c)
    }

    fun hour(c: Context) = Tools.prefs(c).getInt("dg_hour", 21).coerceIn(0, 23)
    fun minute(c: Context) = Tools.prefs(c).getInt("dg_min", 0).coerceIn(0, 59)
    fun setTime(c: Context, h: Int, m: Int) {
        val ch = h.coerceIn(0, 23)
        val cm = m.coerceIn(0, 59)
        val existing = times(c)
        val updated = if (existing.size <= 1) listOf(ch to cm) else (listOf(ch to cm) + existing.drop(1)).distinct().sortedBy { it.first * 60 + it.second }
        Tools.prefs(c).edit()
            .putInt("dg_hour", ch)
            .putInt("dg_min", cm)
            .putString("dg_times", updated.joinToString(",") { "${it.first}:${it.second}" })
            .apply()
        if (enabled(c)) DigestScheduler.scheduleNext(c)
    }

    fun formattedTime(c: Context): String = times(c).joinToString(" · ") { (h, m) -> formatClock(c, h, m) }

    fun formatClock(c: Context, h: Int, m: Int): String {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
        }
        return android.text.format.DateFormat.getTimeFormat(c).format(cal.time)
    }

    fun times(c: Context): List<Pair<Int, Int>> {
        val raw = Tools.prefs(c).getString("dg_times", null)
        if (!raw.isNullOrBlank()) {
            val list = raw.split(',').mapNotNull { part ->
                val p = part.split(':')
                val h = p.getOrNull(0)?.toIntOrNull()
                val m = p.getOrNull(1)?.toIntOrNull()
                if (h != null && m != null) h.coerceIn(0, 23) to m.coerceIn(0, 59) else null
            }.distinct().sortedBy { it.first * 60 + it.second }
            if (list.isNotEmpty()) return list
        }
        return listOf(hour(c) to minute(c))
    }

    fun addTime(c: Context, h: Int, m: Int) {
        val list = (times(c) + (h.coerceIn(0, 23) to m.coerceIn(0, 59))).distinct().sortedBy { it.first * 60 + it.second }
        Tools.prefs(c).edit().putString("dg_times", list.joinToString(",") { "${it.first}:${it.second}" }).apply()
        if (enabled(c)) DigestScheduler.scheduleNext(c)
    }

    fun removeTime(c: Context, h: Int, m: Int) {
        val list = times(c).filterNot { it.first == h && it.second == m }
        if (list.isEmpty()) return
        Tools.prefs(c).edit().putString("dg_times", list.joinToString(",") { "${it.first}:${it.second}" }).apply()
        if (enabled(c)) DigestScheduler.scheduleNext(c)
    }

    fun quietDuringFocus(c: Context) = Tools.prefs(c).getBoolean("dg_quiet_focus", false)
    fun setQuietDuringFocus(c: Context, on: Boolean) =
        Tools.prefs(c).edit().putBoolean("dg_quiet_focus", on).apply()

    fun quietNight(c: Context) = Tools.prefs(c).getBoolean("dg_quiet_night", false)
    fun setQuietNight(c: Context, on: Boolean) {
        Tools.prefs(c).edit().putBoolean("dg_quiet_night", on).apply()
        DigestScheduler.scheduleQuietNightFlush(c)
    }

    fun quietNightStartMin(c: Context) = Tools.prefs(c).getInt("dg_quiet_start", 23 * 60).coerceIn(0, 1439)
    fun quietNightEndMin(c: Context) = Tools.prefs(c).getInt("dg_quiet_end", 7 * 60).coerceIn(0, 1439)
    fun setQuietNightTimes(c: Context, startMin: Int, endMin: Int) {
        Tools.prefs(c).edit().putInt("dg_quiet_start", startMin.coerceIn(0, 1439)).putInt("dg_quiet_end", endMin.coerceIn(0, 1439)).apply()
        DigestScheduler.scheduleQuietNightFlush(c)
    }

    fun isQuietBatchingActive(c: Context): Boolean {
        if (quietDuringFocus(c) && Focus.running(c) != 0L) return true
        if (quietNight(c)) {
            val cal = Calendar.getInstance()
            val now = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            val s = quietNightStartMin(c)
            val e = quietNightEndMin(c)
            if (if (s <= e) now in s until e else (now >= s || now < e)) return true
        }
        return false
    }

    fun retentionDays(c: Context) = Tools.prefs(c).getInt("dg_retention", 30).coerceIn(7, 90)
    fun setRetentionDays(c: Context, days: Int) =
        Tools.prefs(c).edit().putInt("dg_retention", days.coerceIn(7, 90)).apply()

    fun groupByApp(c: Context) = Tools.prefs(c).getBoolean("dg_group_app", true)
    fun setGroupByApp(c: Context, on: Boolean) =
        Tools.prefs(c).edit().putBoolean("dg_group_app", on).apply()

    fun usageHintDismissed(c: Context) = Tools.prefs(c).getBoolean("dg_usage_dismissed", false)
    fun dismissUsageHint(c: Context) =
        Tools.prefs(c).edit().putBoolean("dg_usage_dismissed", true).apply()

    fun mutedApps(c: Context): Set<String> =
        Tools.prefs(c).getStringSet("dg_muted", emptySet())?.toSet() ?: emptySet()

    fun toggleMuted(c: Context, pkg: String): Boolean {
        val set = mutedApps(c).toMutableSet()
        val added = if (set.contains(pkg)) { set.remove(pkg); false } else { set.add(pkg); true }
        Tools.prefs(c).edit().putStringSet("dg_muted", set).apply()
        return added
    }

    fun vipApps(c: Context): Set<String> =
        Tools.prefs(c).getStringSet("dg_vip", emptySet())?.toSet() ?: emptySet()

    fun toggleVip(c: Context, pkg: String): Boolean {
        val set = vipApps(c).toMutableSet()
        val added = if (set.contains(pkg)) { set.remove(pkg); false } else { set.add(pkg); true }
        Tools.prefs(c).edit().putStringSet("dg_vip", set).apply()
        return added
    }

    fun isListenerEnabled(c: Context): Boolean {
        val flat = ComponentName(c, SahlDigestListener::class.java).flattenToString()
        val enabled = Settings.Secure.getString(c.contentResolver, "enabled_notification_listeners") ?: return false
        return enabled.split(':').any { it.equals(flat, ignoreCase = true) }
    }

    @Suppress("DEPRECATION")
    fun hasUsageAccess(c: Context): Boolean = try {
        val appOps = c.getSystemService(AppOpsManager::class.java)
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName)
        } else {
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName)
        }
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Throwable) {
        false
    }
}

class DigestStore private constructor(ctx: Context) :
    SQLiteOpenHelper(ctx.applicationContext, "sahl_digest.db", null, 1) {

    private val appCtx = ctx.applicationContext

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE notifs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                sbn_key TEXT NOT NULL,
                pkg TEXT NOT NULL,
                app_name TEXT NOT NULL,
                title TEXT NOT NULL,
                body TEXT NOT NULL,
                category TEXT NOT NULL DEFAULT '',
                posted_at INTEGER NOT NULL,
                day_key INTEGER NOT NULL,
                status INTEGER NOT NULL,
                reason INTEGER NOT NULL DEFAULT 0,
                removed_at INTEGER NOT NULL DEFAULT 0,
                saved INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_notifs_day_status ON notifs(day_key, status)")
        db.execSQL("CREATE INDEX idx_notifs_key ON notifs(sbn_key)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    @Synchronized
    fun upsertPosted(
        sbnKey: String,
        pkg: String,
        appName: String,
        title: String,
        body: String,
        category: String,
        postedAt: Long
    ) {
        if (pkg == appCtx.packageName) return
        if (DigestPrefs.mutedApps(appCtx).contains(pkg)) return
        if (title.isBlank() && body.isBlank()) return

        val day = dayKeyFor(postedAt)
        val db = writableDatabase

        // Check if an active (same-day) row for this sbn_key already exists
        db.rawQuery(
            "SELECT id, title, body, status FROM notifs WHERE sbn_key = ? AND day_key = ? ORDER BY id DESC LIMIT 1",
            arrayOf(sbnKey, day.toString())
        ).use { cur ->
            if (cur.moveToFirst()) {
                val id = cur.getLong(0)
                val oldTitle = cur.getString(1)
                val oldBody = cur.getString(2)
                val oldStatus = cur.getInt(3)
                val changed = oldTitle != title || oldBody != body
                val cv = ContentValues().apply {
                    put("app_name", appName)
                    put("title", title)
                    put("body", body)
                    put("category", category)
                    put("posted_at", postedAt)
                    if (changed && oldStatus != STATUS_UNSEEN) {
                        put("status", STATUS_UNSEEN)
                        put("reason", 0)
                        put("removed_at", 0L)
                    }
                }
                db.update("notifs", cv, "id = ?", arrayOf(id.toString()))
                maybePrune(db)
                return
            }
        }

        val cv = ContentValues().apply {
            put("sbn_key", sbnKey)
            put("pkg", pkg)
            put("app_name", appName)
            put("title", title)
            put("body", body)
            put("category", category)
            put("posted_at", postedAt)
            put("day_key", day)
            put("status", STATUS_UNSEEN)
            put("reason", 0)
            put("removed_at", 0L)
            put("saved", 0)
        }
        db.insert("notifs", null, cv)
        maybePrune(db)
    }

    @Synchronized
    fun markRemoved(sbnKey: String, pkg: String, reason: Int, removedAt: Long = System.currentTimeMillis()) {
        val db = writableDatabase
        val row = db.rawQuery(
            "SELECT id, status, reason FROM notifs WHERE sbn_key = ? ORDER BY id DESC LIMIT 1",
            arrayOf(sbnKey)
        ).use { cur ->
            if (!cur.moveToFirst()) null
            else Triple(cur.getLong(0), cur.getInt(1), cur.getInt(2))
        } ?: return

        val (id, currentStatus, currentReason) = row
        // Never downgrade an explicit manual seen mark
        if (currentStatus == STATUS_SEEN && currentReason == REASON_MANUAL_SEEN) return
        // Quiet-batched notifications cancelled by our own listener stay unseen for end-of-session review
        if (reason == NotificationListenerService.REASON_LISTENER_CANCEL) return

        val (newStatus, newReason) = when (reason) {
            NotificationListenerService.REASON_CLICK -> STATUS_SEEN to reason
            NotificationListenerService.REASON_CANCEL -> STATUS_DISMISSED to reason
            NotificationListenerService.REASON_CANCEL_ALL -> STATUS_MISSED to reason
            NotificationListenerService.REASON_SNOOZED -> STATUS_UNSEEN to reason
            NotificationListenerService.REASON_APP_CANCEL,
            NotificationListenerService.REASON_APP_CANCEL_ALL -> {
                if (wasAppRecentlyInForeground(appCtx, pkg, 20_000L)) {
                    STATUS_SEEN to REASON_READ_IN_APP
                } else {
                    STATUS_MISSED to reason
                }
            }
            else -> STATUS_MISSED to reason
        }

        val cv = ContentValues().apply {
            put("status", newStatus)
            put("reason", newReason)
            put("removed_at", removedAt)
        }
        db.update("notifs", cv, "id = ?", arrayOf(id.toString()))
    }

    @Synchronized
    fun forDay(dayKey: Int): List<DigestItem> {
        val out = ArrayList<DigestItem>()
        readableDatabase.rawQuery(
            "SELECT id, sbn_key, pkg, app_name, title, body, category, posted_at, day_key, status, reason, removed_at, saved " +
                "FROM notifs WHERE day_key = ? ORDER BY posted_at DESC",
            arrayOf(dayKey.toString())
        ).use { cur ->
            while (cur.moveToNext()) out.add(readRow(cur))
        }
        return out
    }

    @Synchronized
    fun savedItems(): List<DigestItem> {
        val out = ArrayList<DigestItem>()
        readableDatabase.rawQuery(
            "SELECT id, sbn_key, pkg, app_name, title, body, category, posted_at, day_key, status, reason, removed_at, saved " +
                "FROM notifs WHERE saved = 1 ORDER BY posted_at DESC",
            null
        ).use { cur ->
            while (cur.moveToNext()) out.add(readRow(cur))
        }
        return out
    }

    @Synchronized
    fun searchAll(q: String, limit: Int = 50): List<DigestItem> {
        val words = q.trim().lowercase().split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        val out = ArrayList<DigestItem>()
        val escaped = words.first().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val like = "%$escaped%"
        readableDatabase.rawQuery(
            "SELECT id, sbn_key, pkg, app_name, title, body, category, posted_at, day_key, status, reason, removed_at, saved " +
                "FROM notifs WHERE LOWER(app_name) LIKE ? ESCAPE '\\' OR LOWER(title) LIKE ? ESCAPE '\\' OR LOWER(body) LIKE ? ESCAPE '\\' " +
                "ORDER BY posted_at DESC LIMIT ?",
            arrayOf(like, like, like, (limit * 3).toString())
        ).use { cur ->
            while (cur.moveToNext()) {
                val item = readRow(cur)
                val hay = "${item.appName} ${item.title} ${item.body}".lowercase()
                if (words.all { hay.contains(it) }) {
                    out.add(item)
                    if (out.size >= limit) break
                }
            }
        }
        return out
    }

    @Synchronized
    fun countsForDay(dayKey: Int): DayCounts {
        var toCheck = 0
        var dismissed = 0
        var seen = 0
        var saved = 0
        var total = 0
        readableDatabase.rawQuery(
            "SELECT status, saved FROM notifs WHERE day_key = ?",
            arrayOf(dayKey.toString())
        ).use { cur ->
            while (cur.moveToNext()) {
                val st = cur.getInt(0)
                val sv = cur.getInt(1) == 1
                total++
                if (sv) saved++
                when (st) {
                    STATUS_UNSEEN, STATUS_MISSED -> toCheck++
                    STATUS_DISMISSED -> dismissed++
                    STATUS_SEEN -> seen++
                }
            }
        }
        return DayCounts(toCheck, dismissed, seen, saved, total)
    }

    @Synchronized
    fun availableDays(): List<Int> {
        val out = ArrayList<Int>()
        readableDatabase.rawQuery(
            "SELECT DISTINCT day_key FROM notifs ORDER BY day_key DESC LIMIT 60",
            null
        ).use { cur ->
            while (cur.moveToNext()) out.add(cur.getInt(0))
        }
        val today = todayKey()
        if (!out.contains(today)) out.add(0, today)
        return out
    }

    @Synchronized
    fun markSeen(id: Long) {
        val cv = ContentValues().apply {
            put("status", STATUS_SEEN)
            put("reason", REASON_MANUAL_SEEN)
        }
        writableDatabase.update("notifs", cv, "id = ?", arrayOf(id.toString()))
    }

    @Synchronized
    fun markUnseen(id: Long) {
        val cv = ContentValues().apply {
            put("status", STATUS_UNSEEN)
            put("reason", 0)
        }
        writableDatabase.update("notifs", cv, "id = ?", arrayOf(id.toString()))
    }

    @Synchronized
    fun markAppSeen(dayKey: Int, pkg: String) {
        val cv = ContentValues().apply {
            put("status", STATUS_SEEN)
            put("reason", REASON_MANUAL_SEEN)
        }
        writableDatabase.update(
            "notifs",
            cv,
            "day_key = ? AND pkg = ? AND status != ?",
            arrayOf(dayKey.toString(), pkg, STATUS_SEEN.toString())
        )
    }

    @Synchronized
    fun markAllSeen(dayKey: Int) {
        val cv = ContentValues().apply {
            put("status", STATUS_SEEN)
            put("reason", REASON_MANUAL_SEEN)
        }
        writableDatabase.update(
            "notifs",
            cv,
            "day_key = ? AND status IN (?, ?)",
            arrayOf(dayKey.toString(), STATUS_UNSEEN.toString(), STATUS_MISSED.toString())
        )
    }

    @Synchronized
    fun toggleSaved(id: Long): Boolean {
        var nowSaved = false
        readableDatabase.rawQuery("SELECT saved FROM notifs WHERE id = ?", arrayOf(id.toString())).use { cur ->
            if (cur.moveToFirst()) nowSaved = cur.getInt(0) == 0
        }
        val cv = ContentValues().apply { put("saved", if (nowSaved) 1 else 0) }
        writableDatabase.update("notifs", cv, "id = ?", arrayOf(id.toString()))
        return nowSaved
    }

    @Synchronized
    fun clearDay(dayKey: Int) {
        writableDatabase.delete("notifs", "day_key = ? AND saved = 0", arrayOf(dayKey.toString()))
    }

    @Synchronized
    fun clearAll() {
        writableDatabase.delete("notifs", null, null)
    }

    private fun maybePrune(db: SQLiteDatabase) {
        val today = todayKey()
        val prefs = Tools.prefs(appCtx)
        if (prefs.getInt("dg_last_prune", 0) == today) return
        prefs.edit().putInt("dg_last_prune", today).apply()
        val cutoff = System.currentTimeMillis() - DigestPrefs.retentionDays(appCtx) * 86_400_000L
        db.delete("notifs", "posted_at < ? AND saved = 0", arrayOf(cutoff.toString()))
    }

    private fun readRow(cur: android.database.Cursor) = DigestItem(
        id = cur.getLong(0),
        sbnKey = cur.getString(1),
        pkg = cur.getString(2),
        appName = cur.getString(3),
        title = cur.getString(4),
        body = cur.getString(5),
        category = cur.getString(6),
        postedAt = cur.getLong(7),
        dayKey = cur.getInt(8),
        status = cur.getInt(9),
        reason = cur.getInt(10),
        removedAt = cur.getLong(11),
        saved = cur.getInt(12) == 1
    )

    companion object {
        @Volatile
        private var instance: DigestStore? = null

        fun get(c: Context): DigestStore =
            instance ?: synchronized(this) { instance ?: DigestStore(c).also { instance = it } }

        fun todayKey(): Int = dayKeyFor(System.currentTimeMillis())

        fun dayKeyFor(ms: Long): Int {
            val cal = Calendar.getInstance().apply { timeInMillis = ms }
            return cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH)
        }

        fun formatDayKey(c: Context, dayKey: Int): String {
            val today = todayKey()
            if (dayKey == today) return c.getString(R.string.dg_today)
            val calYesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
            if (dayKey == dayKeyFor(calYesterday.timeInMillis)) return c.getString(R.string.dg_yesterday)
            val y = dayKey / 10000
            val m = (dayKey / 100) % 100 - 1
            val d = dayKey % 100
            val cal = Calendar.getInstance().apply { set(y, m, d, 12, 0, 0) }
            return SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(Date(cal.timeInMillis))
        }

        private fun wasAppRecentlyInForeground(c: Context, pkg: String, windowMs: Long): Boolean {
            if (!DigestPrefs.hasUsageAccess(c)) return false
            return try {
                val usm = c.getSystemService(UsageStatsManager::class.java) ?: return false
                val end = System.currentTimeMillis()
                val start = end - windowMs
                val events = usm.queryEvents(start, end)
                val ev = UsageEvents.Event()
                var matched = false
                while (events.hasNextEvent()) {
                    events.getNextEvent(ev)
                    if (ev.packageName == pkg && (
                            ev.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND ||
                            (Build.VERSION.SDK_INT >= 29 && ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED)
                        )
                    ) {
                        matched = true
                    }
                }
                matched
            } catch (_: Throwable) {
                false
            }
        }
    }
}

class SahlDigestListener : NotificationListenerService() {
    private val io = Executors.newSingleThreadExecutor()

    override fun onListenerConnected() {
        super.onListenerConnected()
        val active = try { activeNotifications } catch (_: Throwable) { null } ?: return
        io.execute {
            for (sbn in active) recordPosted(sbn)
            notifyChanged()
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        io.execute {
            OtpAutoCopy.handleNotification(this, sbn)
            recordPosted(sbn)
            notifyChanged()
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?, rankingMap: RankingMap?, reason: Int) {
        if (sbn == null) return
        io.execute {
            DigestStore.get(this).markRemoved(sbn.key, sbn.packageName, reason)
            notifyChanged()
        }
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    private fun recordPosted(sbn: StatusBarNotification) {
        val n = sbn.notification ?: return
        val flags = n.flags
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if ((flags and Notification.FLAG_FOREGROUND_SERVICE) != 0) return
        if (sbn.packageName == packageName) return

        val (title, body) = extractText(n)
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0 && title.isBlank() && body.isBlank()) return
        if (title.isBlank() && body.isBlank()) return

        val appName = resolveAppName(sbn.packageName)
        val postMs = sbn.postTime.takeIf { it > 0 } ?: System.currentTimeMillis()
        ScamGuard.onNotification(this, sbn, title, body)
        DigestStore.get(this).upsertPosted(
            sbnKey = sbn.key,
            pkg = sbn.packageName,
            appName = appName,
            title = title,
            body = body,
            category = n.category ?: "",
            postedAt = postMs
        )
        if (sbn.isClearable &&
            DigestPrefs.isQuietBatchingActive(this) &&
            !DigestPrefs.vipApps(this).contains(sbn.packageName) &&
            !DigestPrefs.mutedApps(this).contains(sbn.packageName)
        ) {
            val prefs = Tools.prefs(this)
            prefs.edit().putInt("dg_batched_count", prefs.getInt("dg_batched_count", 0) + 1).apply()
            try { cancelNotification(sbn.key) } catch (_: Throwable) {}
        }
    }

    private fun extractText(n: Notification): Pair<String, String> {
        val ex = n.extras ?: return "" to ""
        val title = ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim()
            ?.ifEmpty { null }
            ?: ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
            ?: ""

        val big = ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        val text = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        val lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim() }
            ?.filter { it.isNotEmpty() }
            ?.takeLast(5)
            ?.joinToString("\n")

        @Suppress("DEPRECATION")
        val msgs = ex.getParcelableArray(Notification.EXTRA_MESSAGES)
            ?.mapNotNull { it as? Bundle }
            ?.mapNotNull { b ->
                val sender = b.getCharSequence("sender")?.toString()?.trim()
                val m = b.getCharSequence("text")?.toString()?.trim()
                when {
                    !sender.isNullOrEmpty() && !m.isNullOrEmpty() -> "$sender: $m"
                    !m.isNullOrEmpty() -> m
                    else -> null
                }
            }
            ?.takeLast(5)
            ?.joinToString("\n")

        val body = listOfNotNull(
            msgs?.ifBlank { null },
            big?.ifBlank { null },
            lines?.ifBlank { null },
            text?.ifBlank { null }
        ).firstOrNull() ?: ""

        return title.take(200) to body.take(1500)
    }

    private fun resolveAppName(pkg: String): String = try {
        val pm = packageManager
        val ai = if (android.os.Build.VERSION.SDK_INT >= 33) {
            pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(pkg, 0)
        }
        pm.getApplicationLabel(ai).toString()
    } catch (_: Throwable) {
        pkg
    }

    private fun notifyChanged() {
        sendBroadcast(Intent(DIGEST_CHANGED).setPackage(packageName))
    }
}

object DigestScheduler {
    private const val REQ_ALARM = 4101
    private const val REQ_OPEN = 4102
    private const val REQ_MARK_ALL = 4103
    private const val REQ_QUIET_FLUSH = 4105
    private const val NOTIF_ID = 4101
    private const val CHANNEL_ID = "daily_digest"
    const val ACTION_QUIET_NIGHT_FLUSH = "com.sahl.tools.DIGEST_QUIET_NIGHT_FLUSH"

    fun ensureScheduled(c: Context) {
        if (DigestPrefs.enabled(c)) {
            val pi = PendingIntent.getBroadcast(
                c, REQ_ALARM, Intent(c, DigestAlarmReceiver::class.java).setAction(ACTION_DIGEST_FIRE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
            )
            if (pi == null) scheduleNext(c)
        }
        if (DigestPrefs.quietNight(c)) {
            val qpi = PendingIntent.getBroadcast(
                c, REQ_QUIET_FLUSH, Intent(c, DigestAlarmReceiver::class.java).setAction(ACTION_QUIET_NIGHT_FLUSH),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
            )
            if (qpi == null) scheduleQuietNightFlush(c)
        }
    }

    fun scheduleQuietNightFlush(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            c, REQ_QUIET_FLUSH, Intent(c, DigestAlarmReceiver::class.java).setAction(ACTION_QUIET_NIGHT_FLUSH),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        if (!DigestPrefs.quietNight(c)) {
            am.cancel(pi)
            return
        }
        val endMin = DigestPrefs.quietNightEndMin(c)
        val now = System.currentTimeMillis()
        val target = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, endMin / 60)
            set(Calendar.MINUTE, endMin % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now + 5_000L) add(Calendar.DAY_OF_YEAR, 1)
        }.timeInMillis
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, target, pi)
    }

    fun scheduleNext(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            c, REQ_ALARM, Intent(c, DigestAlarmReceiver::class.java).setAction(ACTION_DIGEST_FIRE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        if (!DigestPrefs.enabled(c)) {
            am.cancel(pi)
            return
        }
        val now = System.currentTimeMillis()
        val nextAt = DigestPrefs.times(c).minOf { (h, m) ->
            Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, h)
                set(Calendar.MINUTE, m)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= now + 5_000L) add(Calendar.DAY_OF_YEAR, 1)
            }.timeInMillis
        }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAt, pi)
    }

    private fun formatPreviewLine(item: DigestItem): String {
        val preview = item.title.ifBlank { item.body }.ifBlank { item.appName }
        val line = if (item.title.isNotBlank() && item.body.isNotBlank()) {
            "${item.appName}: ${item.title} — ${item.body}"
        } else {
            "${item.appName}: $preview"
        }
        return line.take(140)
    }

    fun flushQuietBatch(c: Context) {
        val prefs = Tools.prefs(c)
        val count = prefs.getInt("dg_batched_count", 0)
        if (count <= 0) return
        prefs.edit().putInt("dg_batched_count", 0).apply()
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, c.getString(R.string.dg_channel_name), NotificationManager.IMPORTANCE_DEFAULT)
        )
        val openPi = PendingIntent.getActivity(
            c, REQ_OPEN, Intent(c, DigestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = c.getString(R.string.dg_batch_title, count)
        val body = c.getString(R.string.dg_batch_body)
        val previewLines = DigestStore.get(c)
            .forDay(DigestStore.todayKey())
            .filter { it.isToCheck }
            .take(3)
            .map { formatPreviewLine(it) }
        val overflow = if (count > previewLines.size && previewLines.isNotEmpty()) {
            c.getString(R.string.dg_notif_more, count - previewLines.size)
        } else {
            null
        }
        val b = SahlNotif.apply(c, Notification.Builder(c, CHANNEL_ID))
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openPi)
            .setAutoCancel(true)
        SahlNotifCard.applyDigest(
            ctx = c,
            b = b,
            title = title,
            subtitle = body,
            pill = c.getString(R.string.dg_notif_pill_count, count),
            previewLines = previewLines,
            overflowText = overflow
        )
        try {
            nm.notify(NOTIF_ID + 1, b.build())
        } catch (_: SecurityException) {}
    }

    fun cancel(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            c, REQ_ALARM, Intent(c, DigestAlarmReceiver::class.java).setAction(ACTION_DIGEST_FIRE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
        ) ?: return
        am.cancel(pi)
    }

    fun sendDigestNotification(c: Context, isTest: Boolean = false) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, c.getString(R.string.dg_channel_name), NotificationManager.IMPORTANCE_DEFAULT)
        )

        val today = DigestStore.todayKey()
        val store = DigestStore.get(c)
        val counts = store.countsForDay(today)
        if (!isTest && counts.total == 0 && !DigestPrefs.isListenerEnabled(c)) return

        val vips = DigestPrefs.vipApps(c)
        val items = store.forDay(today)
            .filter { it.isToCheck }
            .sortedWith(compareByDescending<DigestItem> { vips.contains(it.pkg) }.thenByDescending { it.postedAt })

        val title = when {
            counts.toCheck > 0 -> c.getString(R.string.dg_notif_title, counts.toCheck)
            else -> c.getString(R.string.dg_notif_title_clean)
        }
        val summary = when {
            counts.total == 0 -> c.getString(R.string.dg_notif_empty)
            counts.toCheck == 0 && counts.dismissed == 0 -> c.getString(R.string.dg_notif_all_seen, counts.total)
            else -> c.getString(R.string.dg_notif_summary, counts.total, counts.toCheck, counts.dismissed)
        }

        val openPi = PendingIntent.getActivity(
            c, REQ_OPEN, Intent(c, DigestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val previewLines = items.take(3).map { formatPreviewLine(it) }
        val overflow = if (items.size > 3) c.getString(R.string.dg_notif_more, items.size - 3) else null
        val pill = if (counts.toCheck > 0) {
            c.getString(R.string.dg_notif_pill_count, counts.toCheck)
        } else {
            c.getString(R.string.dg_notif_pill_clear)
        }

        val b = SahlNotif.apply(c, Notification.Builder(c, CHANNEL_ID))
            .setContentTitle(title)
            .setContentText(summary)
            .setContentIntent(openPi)
            .setAutoCancel(true)
        SahlNotifCard.applyDigest(
            ctx = c,
            b = b,
            title = title,
            subtitle = summary,
            pill = pill,
            previewLines = previewLines,
            overflowText = overflow
        )

        if (counts.toCheck > 0) {
            val markAllPi = PendingIntent.getBroadcast(
                c, REQ_MARK_ALL,
                Intent(c, DigestAlarmReceiver::class.java).setAction(ACTION_DIGEST_MARK_ALL_SEEN),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            b.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(c, R.drawable.ic_check),
                    c.getString(R.string.dg_mark_all_seen),
                    markAllPi
                ).build()
            )
        }

        try {
            nm.notify(NOTIF_ID, b.build())
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted on Android 13+
        }
    }

    fun cancelNotification(c: Context) {
        c.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
    }
}

class DigestAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            ACTION_DIGEST_FIRE -> {
                DigestScheduler.sendDigestNotification(context, isTest = false)
                DigestScheduler.scheduleNext(context)
            }
            DigestScheduler.ACTION_QUIET_NIGHT_FLUSH -> {
                DigestScheduler.flushQuietBatch(context)
                DigestScheduler.scheduleQuietNightFlush(context)
            }
            ACTION_DIGEST_MARK_ALL_SEEN -> {
                DigestStore.get(context).markAllSeen(DigestStore.todayKey())
                DigestScheduler.cancelNotification(context)
                context.sendBroadcast(Intent(DIGEST_CHANGED).setPackage(context.packageName))
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> {
                DigestScheduler.scheduleNext(context)
                DigestScheduler.scheduleQuietNightFlush(context)
            }
        }
    }
}

class DigestTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (DigestPrefs.isListenerEnabled(this@DigestTile)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= 29) {
                val count = DigestStore.get(this@DigestTile).countsForDay(DigestStore.todayKey()).toCheck
                subtitle = getString(R.string.dg_tile_sub, count)
            }
            updateTile()
        }
    }

    override fun onClick() {
        val i = Intent(this, DigestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 4104, i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(i)
        }
    }
}
