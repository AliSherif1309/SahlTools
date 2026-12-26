package com.sahl.tools

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import kotlin.math.abs

const val NOTES_CHANGED = "com.sahl.tools.NOTES_CHANGED"

data class Note(
    val id: Long,
    val title: String,
    val body: String,
    val color: Int,
    val pinned: Boolean,
    val checklist: Boolean,
    val created: Long,
    val updated: Long,
    val remindAt: Long
)

object NoteColors {
    val bg = intArrayOf(
        0xFFFFF8E1.toInt(),
        0xFFE8F5E9.toInt(),
        0xFFFCE4EC.toInt(),
        0xFFE3F2FD.toInt(),
        0xFFEDE7F6.toInt(),
        0xFFF5F0E6.toInt()
    )
    val strip = intArrayOf(
        0xFFD4AF37.toInt(),
        0xFF0B5D4B.toInt(),
        0xFFD81B60.toInt(),
        0xFF1E88E5.toInt(),
        0xFF7E57C2.toInt(),
        0xFF8D6E63.toInt()
    )
    const val DARK_TEXT = 0xFF1B2A26.toInt()
    const val DARK_SUB = 0xFF4A5A55.toInt()
}

class NotesStore private constructor(ctx: Context) :
    SQLiteOpenHelper(ctx.applicationContext, "sahl_notes.db", null, 1) {

    private val appCtx = ctx.applicationContext

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE notes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                body TEXT NOT NULL,
                color INTEGER NOT NULL DEFAULT 0,
                pinned INTEGER NOT NULL DEFAULT 0,
                checklist INTEGER NOT NULL DEFAULT 0,
                created INTEGER NOT NULL,
                updated INTEGER NOT NULL,
                remind_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    @Synchronized
    fun all(query: String = ""): List<Note> {
        val out = ArrayList<Note>()
        val q = query.trim()
        val cur = if (q.isEmpty()) {
            readableDatabase.rawQuery(
                "SELECT id, title, body, color, pinned, checklist, created, updated, remind_at FROM notes ORDER BY pinned DESC, updated DESC",
                null
            )
        } else {
            val like = "%$q%"
            readableDatabase.rawQuery(
                "SELECT id, title, body, color, pinned, checklist, created, updated, remind_at FROM notes WHERE title LIKE ? COLLATE NOCASE OR body LIKE ? COLLATE NOCASE ORDER BY pinned DESC, updated DESC",
                arrayOf(like, like)
            )
        }
        cur.use { while (it.moveToNext()) out.add(readRow(it)) }
        return out
    }

    @Synchronized
    fun get(id: Long): Note? {
        readableDatabase.rawQuery(
            "SELECT id, title, body, color, pinned, checklist, created, updated, remind_at FROM notes WHERE id = ?",
            arrayOf(id.toString())
        ).use { cur ->
            return if (cur.moveToFirst()) readRow(cur) else null
        }
    }

    @Synchronized
    fun create(title: String = "", body: String = "", color: Int = 0, checklist: Boolean = false): Long {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("title", title)
            put("body", body)
            put("color", color.coerceIn(0, NoteColors.bg.lastIndex))
            put("pinned", 0)
            put("checklist", if (checklist) 1 else 0)
            put("created", now)
            put("updated", now)
            put("remind_at", 0L)
        }
        val id = writableDatabase.insert("notes", null, cv)
        notifyChanged()
        return id
    }

    @Synchronized
    fun update(note: Note) {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("title", note.title)
            put("body", note.body)
            put("color", note.color.coerceIn(0, NoteColors.bg.lastIndex))
            put("pinned", if (note.pinned) 1 else 0)
            put("checklist", if (note.checklist) 1 else 0)
            put("updated", now)
            put("remind_at", note.remindAt)
        }
        writableDatabase.update("notes", cv, "id = ?", arrayOf(note.id.toString()))
        notifyChanged()
    }

    @Synchronized
    fun delete(id: Long) {
        writableDatabase.delete("notes", "id = ?", arrayOf(id.toString()))
        NoteReminders.cancel(appCtx, id)
        if (Tools.prefs(appCtx).getLong("fn_sticky_id", 0L) == id) {
            Tools.prefs(appCtx).edit().remove("fn_sticky_id").apply()
        }
        notifyChanged()
    }

    @Synchronized
    fun count(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM notes", null).use { cur ->
            return if (cur.moveToFirst()) cur.getInt(0) else 0
        }
    }

    @Synchronized
    fun exportJson(): String {
        val arr = JSONArray()
        for (n in all()) {
            arr.put(
                JSONObject()
                    .put("title", n.title)
                    .put("body", n.body)
                    .put("color", n.color)
                    .put("pinned", n.pinned)
                    .put("checklist", n.checklist)
                    .put("created", n.created)
                    .put("updated", n.updated)
            )
        }
        return JSONObject().put("app", "Sahl Notes").put("version", 1).put("notes", arr).toString(2)
    }

    @Synchronized
    fun importJson(raw: String): Int = try {
        val arr = JSONObject(raw).getJSONArray("notes")
        var added = 0
        val now = System.currentTimeMillis()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val cv = ContentValues().apply {
                put("title", o.optString("title", ""))
                put("body", o.optString("body", ""))
                put("color", o.optInt("color", 0).coerceIn(0, NoteColors.bg.lastIndex))
                put("pinned", if (o.optBoolean("pinned", false)) 1 else 0)
                put("checklist", if (o.optBoolean("checklist", false)) 1 else 0)
                put("created", o.optLong("created", now))
                put("updated", o.optLong("updated", now))
                put("remind_at", 0L)
            }
            if (writableDatabase.insert("notes", null, cv) > 0) added++
        }
        if (added > 0) notifyChanged()
        added
    } catch (_: Throwable) {
        0
    }

    private fun readRow(cur: android.database.Cursor) = Note(
        id = cur.getLong(0),
        title = cur.getString(1),
        body = cur.getString(2),
        color = cur.getInt(3).coerceIn(0, NoteColors.bg.lastIndex),
        pinned = cur.getInt(4) == 1,
        checklist = cur.getInt(5) == 1,
        created = cur.getLong(6),
        updated = cur.getLong(7),
        remindAt = cur.getLong(8)
    )

    private fun notifyChanged() {
        appCtx.sendBroadcast(Intent(NOTES_CHANGED).setPackage(appCtx.packageName))
        try { TileService.requestListeningState(appCtx, ComponentName(appCtx, NotesTile::class.java)) } catch (_: Throwable) {}
    }

    companion object {
        @Volatile private var inst: NotesStore? = null
        fun get(c: Context): NotesStore =
            inst ?: synchronized(this) { inst ?: NotesStore(c).also { inst = it } }
    }
}

object NoteReminders {
    private fun pending(c: Context, noteId: Long): PendingIntent = PendingIntent.getBroadcast(
        c,
        4300 + (noteId % 1000).toInt(),
        Intent(c, NoteReminderReceiver::class.java).setAction("com.sahl.tools.NOTE_REMINDER").putExtra("note_id", noteId),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    fun schedule(c: Context, note: Note) {
        val am = c.getSystemService(AlarmManager::class.java) ?: return
        val pi = pending(c, note.id)
        if (note.remindAt <= System.currentTimeMillis()) {
            am.cancel(pi)
            return
        }
        val canExact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        if (canExact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, note.remindAt, pi)
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, note.remindAt, pi)
    }

    fun cancel(c: Context, noteId: Long) {
        c.getSystemService(AlarmManager::class.java)?.cancel(pending(c, noteId))
    }

    fun rescheduleAll(c: Context) {
        val now = System.currentTimeMillis()
        for (n in NotesStore.get(c).all()) {
            if (n.remindAt > now) schedule(c, n)
        }
    }
}

class NoteReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        if (act == Intent.ACTION_BOOT_COMPLETED || act == Intent.ACTION_MY_PACKAGE_REPLACED) {
            NoteReminders.rescheduleAll(context)
            return
        }
        val id = intent.getLongExtra("note_id", 0L)
        if (id <= 0L) return
        val store = NotesStore.get(context)
        val note = store.get(id) ?: return
        store.update(note.copy(remindAt = 0L))

        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel("notes_reminder", context.getString(R.string.fn_reminder_channel), NotificationManager.IMPORTANCE_HIGH)
        )
        val req = 5300 + (id % 1000).toInt()
        val openPi = PendingIntent.getActivity(
            context,
            req,
            Intent(context, NotesActivity::class.java).putExtra("note_id", id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = note.title.ifBlank { note.body.lineSequence().firstOrNull()?.take(60) ?: context.getString(R.string.fn_t) }
        val body = note.body.ifBlank { context.getString(R.string.fn_reminder) }.take(200)
        val builder = SahlNotif.apply(context, Notification.Builder(context, "notes_reminder"))
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openPi)
            .setAutoCancel(true)
        SahlNotifCard.applyNoteReminder(
            ctx = context,
            b = builder,
            collapsedTitle = title,
            collapsedSubtitle = body,
            expandedHeaderTitle = context.getString(R.string.fn_t),
            pill = context.getString(R.string.fn_reminder),
            panelTitle = title,
            panelBody = body
        )
        try {
            nm.notify(req, builder.build())
        } catch (_: SecurityException) {}
    }
}

class FloatingNotesService : Service() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var ui: Context
    private lateinit var store: NotesStore

    private var bubbleView: View? = null
    private var badgeView: TextView? = null
    private var closeZone: View? = null
    private var panelView: View? = null
    private var stickyView: View? = null

    private var activeNoteId: Long = 0L
    private var searchMode = false
    private var searchQuery = ""
    private var isLarge = false
    private var pendingDeleteAt = 0L
    private var editTitle: EditText? = null
    private var editBody: EditText? = null
    private var currentChecklistMode = false
    private var checklistDraft = mutableListOf<Pair<Boolean, String>>()
    private val autosaveRunnable = Runnable { saveEditorNow() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            updateBadge()
            refreshSticky()
            if (panelView != null && activeNoteId == 0L) renderPanelBody()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        ui = ContextThemeWrapper(this, R.style.SahlTheme)
        store = NotesStore.get(this)
        isLarge = Tools.prefs(this).getBoolean("fn_large", false)
        val f = IntentFilter(NOTES_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(receiver, f)
        isRunning = true
        Tools.prefs(this).edit().putBoolean("fn_on", true).apply()
        try { TileService.requestListeningState(this, ComponentName(this, NotesTile::class.java)) } catch (_: Throwable) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Tools.foreground(this, "notes", 16, title = getString(R.string.fn_running), icon = R.drawable.ic_sahl_notif_note)
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            "stop" -> {
                stopSelf()
                return START_NOT_STICKY
            }
            "open" -> {
                val id = intent.getLongExtra("note_id", 0L)
                if (id > 0L) activeNoteId = id
                showPanel()
            }
            "sticky" -> {
                val id = intent.getLongExtra("note_id", 0L)
                if (id > 0L) Tools.prefs(this).edit().putLong("fn_sticky_id", id).apply()
                if (bubbleView == null && panelView == null) showBubble()
                refreshSticky()
            }
            else -> {
                if (panelView == null && bubbleView == null) showBubble()
                refreshSticky()
            }
        }
        return START_STICKY
    }

    private fun screenMetrics(): IntArray {
        return if (Build.VERSION.SDK_INT >= 30) {
            val m = wm.currentWindowMetrics
            val b = m.bounds
            val ins = m.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            intArrayOf(b.width(), b.height(), ins.top, ins.bottom, ins.left, ins.right)
        } else {
            val dm = resources.displayMetrics
            intArrayOf(dm.widthPixels, dm.heightPixels, dp(24), dp(48), 0, 0)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        if (bubbleView != null) return
        val m = screenMetrics()
        val sw = m[0]; val sh = m[1]; val topIn = m[2]; val botIn = m[3]
        val bw = dp(58); val bh = dp(58)

        val root = FrameLayout(ui)
        val circle = TextView(ui).apply {
            text = "📝"
            textSize = 24f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(R.color.emerald))
                setStroke(dp(2), getColor(R.color.gold))
            }
            elevation = dp(6).toFloat()
        }
        root.addView(circle, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.START))

        val badge = TextView(ui).apply {
            textSize = 10.5f
            setTextColor(getColor(R.color.emerald_dark))
            typeface = Typeface.create(sahlFont(), Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(R.color.gold))
            }
            setPadding(dp(4), 0, dp(4), 0)
        }
        badgeView = badge
        root.addView(badge, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.TOP or Gravity.END))
        updateBadge()

        val savedX = Tools.prefs(this).getInt("fn_bx", sw - bw)
        val savedY = Tools.prefs(this).getInt("fn_by", (sh / 3).coerceIn(topIn, (sh - botIn - bh).coerceAtLeast(topIn)))
        val params = WindowManager.LayoutParams(
            bw, bh,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX.coerceIn(0, (sw - bw).coerceAtLeast(0))
            y = savedY.coerceIn(topIn, (sh - botIn - bh).coerceAtLeast(topIn))
        }

        var downX = 0f; var downY = 0f; var px = 0; var py = 0; var moved = false
        root.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; px = params.x; py = params.y; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (abs(dx) > dp(8) || abs(dy) > dp(8)) {
                        if (!moved) showCloseZone()
                        moved = true
                    }
                    if (moved) {
                        params.x = (px + dx.toInt()).coerceIn(0, (sw - bw).coerceAtLeast(0))
                        params.y = (py + dy.toInt()).coerceIn(topIn, (sh - botIn - bh).coerceAtLeast(topIn))
                        try { wm.updateViewLayout(root, params) } catch (_: Throwable) {}
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    hideCloseZone()
                    if (!moved) {
                        showPanel()
                    } else if (e.rawY > sh - botIn - dp(90)) {
                        stopSelf()
                    } else {
                        val center = params.x + bw / 2
                        params.x = if (center < sw / 2) 0 else (sw - bw).coerceAtLeast(0)
                        try { wm.updateViewLayout(root, params) } catch (_: Throwable) {}
                        Tools.prefs(this).edit().putInt("fn_bx", params.x).putInt("fn_by", params.y).apply()
                    }
                }
            }
            true
        }
        try {
            wm.addView(root, params)
            bubbleView = root
        } catch (_: Throwable) {}
    }

    private fun hideBubble() {
        bubbleView?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        bubbleView = null
        badgeView = null
    }

    private fun showCloseZone() {
        if (closeZone != null) return
        val m = screenMetrics()
        val zone = TextView(ui).apply {
            text = "✕  " + getString(R.string.fn_close_zone)
            textSize = 13.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.create(sahlFont(), Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0xDDC62828.toInt())
            }
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        val params = WindowManager.LayoutParams(
            -2, -2,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = m[3] + dp(18)
        }
        try {
            wm.addView(zone, params)
            closeZone = zone
        } catch (_: Throwable) {}
    }

    private fun hideCloseZone() {
        closeZone?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        closeZone = null
    }

    private fun updateBadge() {
        val c = store.count()
        badgeView?.apply {
            text = if (c > 99) "99+" else c.toString()
            visibility = if (c > 0) View.VISIBLE else View.GONE
        }
    }

    private lateinit var panelBody: LinearLayout
    private var searchBar: EditText? = null

    private fun showPanel() {
        hideBubble()
        if (panelView != null) {
            renderPanelBody()
            return
        }
        val m = screenMetrics()
        val sw = m[0]; val sh = m[1]; val topIn = m[2]; val botIn = m[3]
        val pw = (sw * if (isLarge) 0.94f else 0.88f).toInt()
        val ph = ((sh - topIn - botIn) * if (isLarge) 0.78f else 0.58f).toInt().coerceAtLeast(dp(280))

        val wrapper = object : FrameLayout(ui) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    if (activeNoteId > 0L) {
                        saveEditorNow()
                        activeNoteId = 0L
                        renderPanelBody()
                    } else {
                        minimizePanel()
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }

        val card = LinearLayout(ui).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(getColor(R.color.bg))
                setStroke(dp(2), getColor(R.color.gold))
            }
            elevation = dp(10).toFloat()
            setPadding(dp(14), dp(12), dp(14), dp(12))
            alpha = Tools.prefs(this@FloatingNotesService).getFloat("fn_alpha", 1f)
        }

        // Header bar
        val hdr = LinearLayout(ui).apply { gravity = Gravity.CENTER_VERTICAL }
        hdr.addView(ui.label("📝  " + getString(R.string.fn_t), 16f, R.color.emerald, true), LinearLayout.LayoutParams(0, -2, 1f))
        fun hdrBtn(txt: String, onTap: () -> Unit) = TextView(ui).apply {
            text = txt; textSize = 16f; setTextColor(getColor(R.color.emerald))
            typeface = Typeface.create(sahlFont(), Typeface.BOLD)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { onTap() }
        }
        hdr.addView(hdrBtn("🔍") {
            searchMode = !searchMode
            if (!searchMode) searchQuery = ""
            if (activeNoteId > 0L) { saveEditorNow(); activeNoteId = 0L }
            renderPanelBody()
        })
        hdr.addView(hdrBtn("◐") {
            val cur = Tools.prefs(this).getFloat("fn_alpha", 1f)
            val next = when {
                cur > 0.9f -> 0.85f
                cur > 0.75f -> 0.70f
                cur > 0.6f -> 0.55f
                else -> 1.0f
            }
            Tools.prefs(this).edit().putFloat("fn_alpha", next).apply()
            card.alpha = next
        })
        hdr.addView(hdrBtn("⤢") {
            isLarge = !isLarge
            Tools.prefs(this).edit().putBoolean("fn_large", isLarge).apply()
            saveEditorNow()
            minimizePanel()
            showPanel()
        })
        hdr.addView(hdrBtn("⧉") {
            saveEditorNow()
            val i = Intent(this, NotesActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (activeNoteId > 0L) i.putExtra("note_id", activeNoteId)
            minimizePanel()
            startActivity(i)
        })
        hdr.addView(hdrBtn("▁") { minimizePanel() })
        card.addView(hdr)

        panelBody = LinearLayout(ui).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(ui).apply { addView(panelBody); isFillViewport = true }
        card.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
        wrapper.addView(card, FrameLayout.LayoutParams(-1, -1))

        val params = WindowManager.LayoutParams(
            pw, ph,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topIn + dp(16)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        }

        try {
            wm.addView(wrapper, params)
            panelView = wrapper
            renderPanelBody()
        } catch (_: Throwable) {
            showBubble()
        }
    }

    private fun minimizePanel() {
        saveEditorNow()
        panelView?.let { v ->
            try {
                getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
            } catch (_: Throwable) {}
            try { wm.removeView(v) } catch (_: Throwable) {}
        }
        panelView = null
        editTitle = null
        editBody = null
        showBubble()
    }

    private fun renderPanelBody() {
        if (!this::panelBody.isInitialized) return
        panelBody.removeAllViews()
        if (activeNoteId > 0L) {
            val n = store.get(activeNoteId)
            if (n != null) {
                renderEditor(n)
                return
            } else {
                activeNoteId = 0L
            }
        }
        renderList()
    }

    private fun renderList() {
        editTitle = null
        editBody = null
        if (searchMode) {
            val sb = EditText(ui).apply {
                hint = getString(R.string.fn_search_hint)
                typeface = sahlFont(); textSize = 14f; setSingleLine()
                setTextColor(getColor(R.color.text)); setHintTextColor(getColor(R.color.sub))
                setText(searchQuery)
                addTextChangedListener(object : TextWatcher {
                    override fun afterTextChanged(s: Editable?) {
                        searchQuery = s?.toString() ?: ""
                        renderListItems(listContainer)
                    }
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                })
            }
            searchBar = sb
            panelBody.addView(sb, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }

        val btnRow = LinearLayout(ui).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(pillBtn("＋ " + getString(R.string.fn_new), true) {
            activeNoteId = store.create()
            renderPanelBody()
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        btnRow.addView(pillBtn("📋 " + getString(R.string.fn_from_clip), false) {
            val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
            val txt = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim() ?: ""
            if (txt.isEmpty()) {
                Toast.makeText(this, R.string.fn_empty, Toast.LENGTH_SHORT).show()
            } else {
                val firstLine = txt.lineSequence().firstOrNull()?.take(60) ?: ""
                activeNoteId = store.create(title = firstLine, body = txt)
                renderPanelBody()
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        panelBody.addView(btnRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        val listBox = LinearLayout(ui).apply { orientation = LinearLayout.VERTICAL }
        listContainer = listBox
        panelBody.addView(listBox)
        renderListItems(listBox)
    }

    private lateinit var listContainer: LinearLayout

    private fun renderListItems(box: LinearLayout) {
        box.removeAllViews()
        val notes = store.all(searchQuery)
        if (notes.isEmpty()) {
            box.addView(ui.label(getString(R.string.fn_empty), 14f, R.color.sub).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(24), 0, dp(24))
            })
            return
        }
        for (n in notes) {
            val row = LinearLayout(ui).apply {
                orientation = LinearLayout.HORIZONTAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(NoteColors.bg[n.color])
                }
                setPadding(0, dp(10), dp(12), dp(10))
                setOnClickListener { activeNoteId = n.id; renderPanelBody() }
            }
            val strip = View(ui).apply { setBackgroundColor(NoteColors.strip[n.color]) }
            row.addView(strip, LinearLayout.LayoutParams(dp(5), -1).apply { marginEnd = dp(10) })
            val col = LinearLayout(ui).apply { orientation = LinearLayout.VERTICAL }
            val titleTxt = (if (n.pinned) "📌 " else "") + n.title.ifBlank { n.body.lineSequence().firstOrNull()?.take(50) ?: getString(R.string.fn_new) }
            col.addView(TextView(ui).apply {
                text = titleTxt; textSize = 15f; typeface = Typeface.create(sahlFont(), Typeface.BOLD)
                setTextColor(NoteColors.DARK_TEXT); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            })
            if (n.body.isNotBlank()) {
                col.addView(TextView(ui).apply {
                    text = n.body; textSize = 13f; typeface = sahlFont()
                    setTextColor(NoteColors.DARK_SUB); maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                })
            }
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun renderEditor(note: Note) {
        pendingDeleteAt = 0L
        currentChecklistMode = note.checklist

        // Top editor nav
        val topNav = LinearLayout(ui).apply { gravity = Gravity.CENTER_VERTICAL }
        topNav.addView(ui.sahlButton("← " + getString(R.string.fn_back)) {
            saveEditorNow()
            activeNoteId = 0L
            renderPanelBody()
        })
        topNav.addView(View(ui), LinearLayout.LayoutParams(0, 1, 1f))
        val pinBtn = ui.sahlButton(getString(if (note.pinned) R.string.fn_unpin else R.string.fn_pin)) {
            saveEditorNow()
            store.get(note.id)?.let { cur -> store.update(cur.copy(pinned = !cur.pinned)) }
            renderPanelBody()
        }
        topNav.addView(pinBtn)
        panelBody.addView(topNav)

        // Colored note card
        val editorCard = LinearLayout(ui).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(NoteColors.bg[note.color])
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val titleEt = EditText(ui).apply {
            hint = getString(R.string.fn_title_hint)
            setText(note.title)
            typeface = Typeface.create(sahlFont(), Typeface.BOLD); textSize = 16.5f
            setTextColor(NoteColors.DARK_TEXT); setHintTextColor(NoteColors.DARK_SUB)
            background = null; setSingleLine()
        }
        editTitle = titleEt
        editorCard.addView(titleEt)

        val watcher = object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                h.removeCallbacks(autosaveRunnable)
                h.postDelayed(autosaveRunnable, 600L)
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        }
        titleEt.addTextChangedListener(watcher)

        if (!note.checklist) {
            val bodyEt = EditText(ui).apply {
                hint = getString(R.string.fn_body_hint)
                setText(note.body)
                typeface = sahlFont(); textSize = 14.5f
                setTextColor(NoteColors.DARK_TEXT); setHintTextColor(NoteColors.DARK_SUB)
                background = null; minLines = 5; gravity = Gravity.TOP or Gravity.START
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            }
            bodyEt.addTextChangedListener(watcher)
            editBody = bodyEt
            editorCard.addView(bodyEt, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        } else {
            editBody = null
            checklistDraft = parseChecklist(note.body)
            val clBox = LinearLayout(ui).apply { orientation = LinearLayout.VERTICAL }
            fun rebuildChecklist() {
                clBox.removeAllViews()
                for (idx in checklistDraft.indices) {
                    val (checked, textVal) = checklistDraft[idx]
                    val row = LinearLayout(ui).apply { gravity = Gravity.CENTER_VERTICAL }
                    val cb = CheckBox(ui).apply {
                        isChecked = checked
                        setOnCheckedChangeListener { _, isChk ->
                            checklistDraft[idx] = isChk to checklistDraft[idx].second
                            h.removeCallbacks(autosaveRunnable)
                            h.postDelayed(autosaveRunnable, 300L)
                        }
                    }
                    val itemEt = EditText(ui).apply {
                        setText(textVal); typeface = sahlFont(); textSize = 14.5f
                        setTextColor(NoteColors.DARK_TEXT); background = null; setSingleLine()
                        addTextChangedListener(object : TextWatcher {
                            override fun afterTextChanged(s: Editable?) {
                                checklistDraft[idx] = checklistDraft[idx].first to (s?.toString() ?: "")
                                h.removeCallbacks(autosaveRunnable)
                                h.postDelayed(autosaveRunnable, 600L)
                            }
                            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                        })
                    }
                    row.addView(cb)
                    row.addView(itemEt, LinearLayout.LayoutParams(0, -2, 1f))
                    clBox.addView(row)
                }
                clBox.addView(ui.sahlButton("＋ " + getString(R.string.fn_add_item)) {
                    checklistDraft.add(false to "")
                    rebuildChecklist()
                })
            }
            rebuildChecklist()
            editorCard.addView(clBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
        panelBody.addView(editorCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // Color chips
        val colorRow = LinearLayout(ui).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(2), 0, dp(6)) }
        for (i in NoteColors.bg.indices) {
            val dot = View(ui).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(NoteColors.bg[i])
                    setStroke(dp(if (i == note.color) 3 else 1), NoteColors.strip[i])
                }
                setOnClickListener {
                    saveEditorNow()
                    store.get(note.id)?.let { cur -> store.update(cur.copy(color = i)) }
                    renderPanelBody()
                }
            }
            colorRow.addView(dot, LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(8) })
        }
        panelBody.addView(colorRow)

        // Tools row
        val toolsRow = LinearLayout(ui).apply { orientation = LinearLayout.HORIZONTAL }
        toolsRow.addView(ui.sahlButton("☑ " + getString(R.string.fn_checklist)) {
            saveEditorNow()
            store.get(note.id)?.let { cur ->
                val newChecklist = !cur.checklist
                val newBody = if (newChecklist) formatChecklist(parseChecklist(cur.body))
                else cur.body.lines().joinToString("\n") { it.removePrefix("[ ] ").removePrefix("[x] ").removePrefix("[X] ") }
                store.update(cur.copy(checklist = newChecklist, body = newBody))
            }
            renderPanelBody()
        })
        toolsRow.addView(ui.sahlButton("📍 " + getString(R.string.fn_stick)) {
            saveEditorNow()
            Tools.prefs(this).edit().putLong("fn_sticky_id", note.id).apply()
            refreshSticky()
        })
        toolsRow.addView(ui.sahlButton("📋 " + getString(R.string.copy)) {
            saveEditorNow()
            store.get(note.id)?.let { cur -> copy(listOf(cur.title, cur.body).filter { it.isNotBlank() }.joinToString("\n")) }
        })
        panelBody.addView(HorizontalScrollView(ui).apply { isHorizontalScrollBarEnabled = false; addView(toolsRow) })

        // Inline Reminder Chips
        val remRow = LinearLayout(ui).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        remRow.addView(ui.label("⏰ ", 14f, R.color.emerald, true))
        val presets = listOf(
            R.string.fn_remind_15 to 15 * 60_000L,
            R.string.fn_remind_1h to 60 * 60_000L,
            R.string.fn_remind_3h to 3 * 60 * 60_000L
        )
        for ((lbl, delta) in presets) {
            remRow.addView(ui.sahlButton(getString(lbl)) {
                saveEditorNow()
                store.get(note.id)?.let { cur ->
                    val updated = cur.copy(remindAt = System.currentTimeMillis() + delta)
                    store.update(updated)
                    NoteReminders.schedule(this, updated)
                    Toast.makeText(this, getString(R.string.fn_remind_at, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(updated.remindAt))), Toast.LENGTH_SHORT).show()
                }
                renderPanelBody()
            })
        }
        remRow.addView(ui.sahlButton(getString(R.string.fn_remind_tomorrow)) {
            saveEditorNow()
            val cal = Calendar.getInstance().apply {
                add(Calendar.DAY_OF_YEAR, 1)
                set(Calendar.HOUR_OF_DAY, 9); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
            }
            store.get(note.id)?.let { cur ->
                val updated = cur.copy(remindAt = cal.timeInMillis)
                store.update(updated)
                NoteReminders.schedule(this, updated)
            }
            renderPanelBody()
        })
        if (note.remindAt > System.currentTimeMillis()) {
            remRow.addView(ui.sahlButton(getString(R.string.fn_remind_clear)) {
                saveEditorNow()
                store.get(note.id)?.let { cur -> store.update(cur.copy(remindAt = 0L)) }
                NoteReminders.cancel(this, note.id)
                renderPanelBody()
            })
        }
        panelBody.addView(HorizontalScrollView(ui).apply { isHorizontalScrollBarEnabled = false; addView(remRow) })

        // Share & Delete (inline double-tap confirm)
        val botRow = LinearLayout(ui).apply { orientation = LinearLayout.HORIZONTAL }
        botRow.addView(ui.sahlButton("📤 " + getString(R.string.share)) {
            saveEditorNow()
            store.get(note.id)?.let { cur ->
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, listOf(cur.title, cur.body).filter { it.isNotBlank() }.joinToString("\n")), null)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        })
        val delBtn = ui.sahlButton("🗑 " + getString(R.string.fn_delete)) {}
        delBtn.setTextColor(getColor(R.color.danger))
        delBtn.setOnClickListener {
            val now = SystemClock.uptimeMillis()
            if (now - pendingDeleteAt < 3000L) {
                h.removeCallbacks(autosaveRunnable)
                store.delete(note.id)
                activeNoteId = 0L
                renderPanelBody()
            } else {
                pendingDeleteAt = now
                delBtn.text = "🗑 " + getString(R.string.fn_delete_confirm)
            }
        }
        botRow.addView(delBtn)
        panelBody.addView(botRow)
    }

    private fun saveEditorNow() {
        h.removeCallbacks(autosaveRunnable)
        val id = activeNoteId
        if (id <= 0L) return
        val cur = store.get(id) ?: return
        val newTitle = editTitle?.text?.toString() ?: cur.title
        val newBody = if (currentChecklistMode) formatChecklist(checklistDraft) else (editBody?.text?.toString() ?: cur.body)
        if (newTitle != cur.title || newBody != cur.body) {
            store.update(cur.copy(title = newTitle, body = newBody))
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun refreshSticky() {
        stickyView?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        stickyView = null
        val id = Tools.prefs(this).getLong("fn_sticky_id", 0L)
        if (id <= 0L) return
        val note = store.get(id) ?: return

        val box = LinearLayout(ui).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor((NoteColors.bg[note.color] and 0x00FFFFFF) or 0xE6000000.toInt())
                setStroke(dp(2), NoteColors.strip[note.color])
            }
            setPadding(dp(10), dp(8), dp(10), dp(8))
            elevation = dp(6).toFloat()
        }

        val hdr = LinearLayout(ui).apply { gravity = Gravity.CENTER_VERTICAL }
        val titleLbl = TextView(ui).apply {
            text = note.title.ifBlank { note.body.lineSequence().firstOrNull()?.take(30) ?: getString(R.string.fn_t) }
            textSize = 13.5f; typeface = Typeface.create(sahlFont(), Typeface.BOLD)
            setTextColor(NoteColors.DARK_TEXT); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        val closeLbl = TextView(ui).apply {
            text = "✕"; textSize = 13f; setTextColor(NoteColors.DARK_SUB); setPadding(dp(8), 0, 0, 0)
            setOnClickListener {
                Tools.prefs(this@FloatingNotesService).edit().remove("fn_sticky_id").apply()
                refreshSticky()
            }
        }
        hdr.addView(titleLbl, LinearLayout.LayoutParams(0, -2, 1f))
        hdr.addView(closeLbl)
        box.addView(hdr)

        val lines = note.body.lines().filter { it.isNotBlank() }.take(6)
        if (note.checklist) {
            val items = parseChecklist(note.body)
            for (idx in 0 until minOf(6, items.size)) {
                val (chk, txt) = items[idx]
                val cb = CheckBox(ui).apply {
                    isChecked = chk; text = txt; textSize = 12f; typeface = sahlFont()
                    setTextColor(NoteColors.DARK_TEXT)
                    setOnCheckedChangeListener { _, isC ->
                        items[idx] = isC to items[idx].second
                        val latest = store.get(note.id) ?: note
                        store.update(latest.copy(body = formatChecklist(items)))
                    }
                }
                box.addView(cb)
            }
        } else if (lines.isNotEmpty()) {
            box.addView(TextView(ui).apply {
                text = lines.joinToString("\n"); textSize = 12f; typeface = sahlFont()
                setTextColor(NoteColors.DARK_SUB); maxLines = 6; ellipsize = TextUtils.TruncateAt.END
            })
        }

        val m = screenMetrics()
        val stickyW = dp(200)
        val maxX = (m[0] - stickyW).coerceAtLeast(0)
        val minY = m[2]
        val maxY = (m[1] - m[3] - dp(120)).coerceAtLeast(minY)
        val params = WindowManager.LayoutParams(
            stickyW, -2,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = Tools.prefs(this@FloatingNotesService).getInt("fn_sx", dp(16)).coerceIn(0, maxX)
            y = Tools.prefs(this@FloatingNotesService).getInt("fn_sy", minY + dp(80)).coerceIn(minY, maxY)
        }

        var downX = 0f; var downY = 0f; var px = 0; var py = 0; var moved = false
        titleLbl.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; px = params.x; py = params.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                    if (moved) {
                        params.x = (px + dx.toInt()).coerceIn(0, maxX)
                        params.y = (py + dy.toInt()).coerceIn(minY, maxY)
                        try { wm.updateViewLayout(box, params) } catch (_: Throwable) {}
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!moved && e.action == MotionEvent.ACTION_UP) {
                        activeNoteId = note.id
                        showPanel()
                    } else if (moved) {
                        Tools.prefs(this@FloatingNotesService).edit().putInt("fn_sx", params.x).putInt("fn_sy", params.y).apply()
                    }
                }
            }
            true
        }

        try {
            wm.addView(box, params)
            stickyView = box
        } catch (_: Throwable) {}
    }

    private fun pillBtn(text: String, primary: Boolean, onTap: () -> Unit) = TextView(ui).apply {
        this.text = text; textSize = 13.5f; gravity = Gravity.CENTER
        typeface = Typeface.create(sahlFont(), Typeface.BOLD)
        setTextColor(getColor(if (primary) R.color.card else R.color.emerald))
        background = ui.rounded(if (primary) R.color.emerald else R.color.tonal, 14)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        setOnClickListener { onTap() }
    }

    override fun onDestroy() {
        saveEditorNow()
        h.removeCallbacksAndMessages(null)
        hideBubble()
        hideCloseZone()
        panelView?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        panelView = null
        stickyView?.let { try { wm.removeView(it) } catch (_: Throwable) {} }
        stickyView = null
        try { unregisterReceiver(receiver) } catch (_: Throwable) {}
        isRunning = false
        Tools.prefs(this).edit().putBoolean("fn_on", false).apply()
        try { TileService.requestListeningState(this, ComponentName(this, NotesTile::class.java)) } catch (_: Throwable) {}
        super.onDestroy()
    }

    companion object {
        @Volatile var isRunning: Boolean = false

        fun isOn(@Suppress("UNUSED_PARAMETER") c: Context) = isRunning

        fun start(c: Context, action: String? = null, noteId: Long = 0L) {
            val i = Intent(c, FloatingNotesService::class.java)
            if (action != null) i.action = action
            if (noteId > 0L) i.putExtra("note_id", noteId)
            c.startForegroundService(i)
        }

        fun stop(c: Context) {
            c.stopService(Intent(c, FloatingNotesService::class.java))
        }

        fun parseChecklist(body: String): MutableList<Pair<Boolean, String>> {
            val lines = body.lines().filter { it.isNotBlank() }
            if (lines.isEmpty()) return mutableListOf(false to "")
            return lines.map { line ->
                when {
                    line.startsWith("[x] ", ignoreCase = true) -> true to line.substring(4)
                    line.startsWith("[ ] ") -> false to line.substring(4)
                    else -> false to line
                }
            }.toMutableList()
        }

        fun formatChecklist(items: List<Pair<Boolean, String>>): String =
            items.joinToString("\n") { (chk, txt) -> (if (chk) "[x] " else "[ ] ") + txt }
    }
}

class NoteCaptureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val txt = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim()
            ?: intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
            ?: ""
        if (txt.isNotEmpty()) {
            val title = txt.lineSequence().firstOrNull()?.take(60) ?: ""
            NotesStore.get(this).create(title = title, body = txt)
            Toast.makeText(this, R.string.fn_saved, Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}

class NotesTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (FloatingNotesService.isOn(this@NotesTile)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= 29) {
                subtitle = getString(R.string.fn_count, NotesStore.get(this@NotesTile).count())
            }
            updateTile()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        if (!Settings.canDrawOverlays(this)) {
            val i = Intent(this, NotesActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 4305, i, PendingIntent.FLAG_IMMUTABLE))
            } else {
                startActivityAndCollapse(i)
            }
            return
        }
        if (FloatingNotesService.isOn(this)) FloatingNotesService.stop(this)
        else FloatingNotesService.start(this)
        onStartListening()
    }
}
