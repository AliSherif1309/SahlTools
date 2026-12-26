package com.sahl.tools

import android.app.Activity
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.DateFormat
import java.util.Calendar
import java.util.Date

class NotesActivity : Activity() {
    private lateinit var col: LinearLayout
    private lateinit var store: NotesStore
    private val h = Handler(Looper.getMainLooper())
    private var activeNoteId = 0L
    private var searchQuery = ""

    private var editTitle: EditText? = null
    private var editBody: EditText? = null
    private var currentChecklistMode = false
    private var checklistDraft = mutableListOf<Pair<Boolean, String>>()
    private val autosaveRunnable = Runnable { saveEditorNow() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (activeNoteId == 0L) draw()
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        store = NotesStore.get(this)
        col = sahlScreen(getString(R.string.fn_t))
        activeNoteId = intent.getLongExtra("note_id", 0L)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val id = intent.getLongExtra("note_id", 0L)
        if (id > 0L) {
            saveEditorNow()
            activeNoteId = id
            draw()
        }
    }

    override fun onResume() {
        super.onResume()
        val f = IntentFilter(NOTES_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(receiver, f)
        draw()
    }

    override fun onPause() {
        saveEditorNow()
        try { unregisterReceiver(receiver) } catch (_: Throwable) {}
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (activeNoteId > 0L) {
            saveEditorNow()
            activeNoteId = 0L
            draw()
        } else {
            super.onBackPressed()
        }
    }

    private fun draw() {
        while (col.childCount > 1) col.removeViewAt(1)
        if (activeNoteId > 0L) {
            val n = store.get(activeNoteId)
            if (n != null) {
                drawEditor(n)
                return
            } else {
                activeNoteId = 0L
            }
        }
        drawList()
    }

    private fun drawList() {
        editTitle = null
        editBody = null
        val canOverlay = Settings.canDrawOverlays(this)
        val isOn = FloatingNotesService.isOn(this)

        col.addSpaced(card().apply {
            if (!canOverlay) {
                addView(label(getString(R.string.fn_need_overlay), 13.5f, R.color.sub))
            }
            addView(actions(
                sahlButton(
                    if (!canOverlay) getString(R.string.fn_show_bubble)
                    else if (isOn) getString(R.string.fn_hide_bubble)
                    else getString(R.string.fn_show_bubble)
                ) {
                    if (!Settings.canDrawOverlays(this@NotesActivity)) {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    } else if (FloatingNotesService.isOn(this@NotesActivity)) {
                        FloatingNotesService.stop(this@NotesActivity)
                        h.postDelayed({ if (!isFinishing && !isDestroyed) draw() }, 200)
                    } else {
                        FloatingNotesService.start(this@NotesActivity)
                        h.postDelayed({ if (!isFinishing && !isDestroyed) draw() }, 200)
                    }
                },
                sahlButton(getString(R.string.fn_export)) { shareText(store.exportJson()) },
                sahlButton(getString(R.string.fn_import)) { askImport() }
            ))
        })

        // Search + New Note
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val searchEdit = EditText(this).apply {
            hint = getString(R.string.fn_search_hint)
            typeface = sahlFont(); textSize = 15f; setSingleLine()
            setTextColor(getColor(R.color.text)); setHintTextColor(getColor(R.color.sub))
            background = rounded(R.color.card, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setText(searchQuery)
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString() ?: ""
                    renderNotes(listBox)
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        col.addSpaced(searchEdit)

        val newBtn = label("＋  " + getString(R.string.fn_new), 16f, R.color.card, true).apply {
            gravity = Gravity.CENTER
            background = rounded(R.color.emerald, 16)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener {
                activeNoteId = store.create()
                draw()
            }
        }
        col.addSpaced(newBtn)
        col.addView(listBox)
        renderNotes(listBox)
    }

    private fun renderNotes(box: LinearLayout) {
        box.removeAllViews()
        val notes = store.all(searchQuery)
        if (notes.isEmpty()) {
            box.addView(label(getString(R.string.fn_empty), 15f, R.color.sub).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(32), 0, dp(32))
            })
            return
        }
        val fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        for (n in notes) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(NoteColors.bg[n.color])
                }
                elevation = dp(2).toFloat()
                setPadding(0, dp(12), dp(14), dp(12))
                setOnClickListener { activeNoteId = n.id; draw() }
            }
            row.addView(View(this).apply { setBackgroundColor(NoteColors.strip[n.color]) },
                LinearLayout.LayoutParams(dp(6), -1).apply { marginEnd = dp(12) })

            val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val titleTxt = (if (n.pinned) "📌 " else "") + n.title.ifBlank { n.body.lineSequence().firstOrNull()?.take(50) ?: getString(R.string.fn_new) }
            inner.addView(TextView(this).apply {
                text = titleTxt; textSize = 16.5f; typeface = Typeface.create(sahlFont(), Typeface.BOLD)
                setTextColor(NoteColors.DARK_TEXT); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            })
            if (n.body.isNotBlank()) {
                inner.addView(TextView(this).apply {
                    text = n.body; textSize = 14f; typeface = sahlFont()
                    setTextColor(NoteColors.DARK_SUB); maxLines = 3; ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                })
            }
            if (n.remindAt > System.currentTimeMillis()) {
                inner.addView(TextView(this).apply {
                    text = "⏰  " + fmt.format(Date(n.remindAt))
                    textSize = 12f; typeface = Typeface.create(sahlFont(), Typeface.BOLD)
                    setTextColor(NoteColors.strip[n.color]); setPadding(0, dp(4), 0, 0)
                })
            }
            row.addView(inner, LinearLayout.LayoutParams(0, -2, 1f))
            box.addSpaced(row)
        }
    }

    private fun drawEditor(note: Note) {
        currentChecklistMode = note.checklist

        col.addView(row(
            sahlButton("← " + getString(R.string.fn_back)) {
                saveEditorNow()
                activeNoteId = 0L
                draw()
            },
            View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) },
            sahlButton(getString(if (note.pinned) R.string.fn_unpin else R.string.fn_pin)) {
                saveEditorNow()
                store.get(note.id)?.let { store.update(it.copy(pinned = !it.pinned)) }
                draw()
            }
        ))

        val editorCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(NoteColors.bg[note.color])
            }
            elevation = dp(2).toFloat()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val watcher = object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                h.removeCallbacks(autosaveRunnable)
                h.postDelayed(autosaveRunnable, 600L)
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        }

        val titleEt = EditText(this).apply {
            hint = getString(R.string.fn_title_hint)
            setText(note.title)
            typeface = Typeface.create(sahlFont(), Typeface.BOLD); textSize = 18f
            setTextColor(NoteColors.DARK_TEXT); setHintTextColor(NoteColors.DARK_SUB)
            background = null; setSingleLine()
            addTextChangedListener(watcher)
        }
        editTitle = titleEt
        editorCard.addView(titleEt)

        if (!note.checklist) {
            val bodyEt = EditText(this).apply {
                hint = getString(R.string.fn_body_hint)
                setText(note.body)
                typeface = sahlFont(); textSize = 15.5f
                setTextColor(NoteColors.DARK_TEXT); setHintTextColor(NoteColors.DARK_SUB)
                background = null; minLines = 7; gravity = Gravity.TOP or Gravity.START
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                addTextChangedListener(watcher)
            }
            editBody = bodyEt
            editorCard.addView(bodyEt, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        } else {
            editBody = null
            checklistDraft = FloatingNotesService.parseChecklist(note.body)
            val clBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            fun rebuild() {
                clBox.removeAllViews()
                for (idx in checklistDraft.indices) {
                    val (chk, txt) = checklistDraft[idx]
                    val r = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                    r.addView(CheckBox(this).apply {
                        isChecked = chk
                        setOnCheckedChangeListener { _, isC ->
                            checklistDraft[idx] = isC to checklistDraft[idx].second
                            h.removeCallbacks(autosaveRunnable)
                            h.postDelayed(autosaveRunnable, 300L)
                        }
                    })
                    r.addView(EditText(this).apply {
                        setText(txt); typeface = sahlFont(); textSize = 15f
                        setTextColor(NoteColors.DARK_TEXT); background = null; setSingleLine()
                        addTextChangedListener(object : TextWatcher {
                            override fun afterTextChanged(s: Editable?) {
                                if (idx < checklistDraft.size) {
                                    checklistDraft[idx] = checklistDraft[idx].first to (s?.toString() ?: "")
                                    h.removeCallbacks(autosaveRunnable)
                                    h.postDelayed(autosaveRunnable, 600L)
                                }
                            }
                            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                        })
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    r.addView(label("✕", 16f, R.color.sub, true).apply {
                        setPadding(dp(8), dp(4), dp(4), dp(4))
                        setOnClickListener {
                            if (idx < checklistDraft.size) {
                                checklistDraft.removeAt(idx)
                                if (checklistDraft.isEmpty()) checklistDraft.add(false to "")
                                saveEditorNow()
                                rebuild()
                            }
                        }
                    })
                    clBox.addView(r)
                }
                clBox.addView(sahlButton("＋ " + getString(R.string.fn_add_item)) {
                    checklistDraft.add(false to "")
                    rebuild()
                })
            }
            rebuild()
            editorCard.addView(clBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        col.addSpaced(editorCard)

        // Color & Actions card
        col.addSpaced(card().apply {
            val colorRow = LinearLayout(this@NotesActivity).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(2), 0, dp(8)) }
            for (i in NoteColors.bg.indices) {
                val dot = View(this@NotesActivity).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(NoteColors.bg[i])
                        setStroke(dp(if (i == note.color) 3 else 1), NoteColors.strip[i])
                    }
                    setOnClickListener {
                        saveEditorNow()
                        store.get(note.id)?.let { store.update(it.copy(color = i)) }
                        draw()
                    }
                }
                colorRow.addView(dot, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(10) })
            }
            addView(colorRow)

            val tools = LinearLayout(this@NotesActivity).apply { orientation = LinearLayout.HORIZONTAL }
            tools.addView(sahlButton("☑ " + getString(R.string.fn_checklist)) {
                saveEditorNow()
                store.get(note.id)?.let { cur ->
                    val newCl = !cur.checklist
                    val newBody = if (newCl) FloatingNotesService.formatChecklist(FloatingNotesService.parseChecklist(cur.body))
                    else cur.body.lines().joinToString("\n") { it.removePrefix("[ ] ").removePrefix("[x] ").removePrefix("[X] ") }
                    store.update(cur.copy(checklist = newCl, body = newBody))
                }
                draw()
            })
            tools.addView(sahlButton("📍 " + getString(R.string.fn_stick)) {
                saveEditorNow()
                if (!Settings.canDrawOverlays(this@NotesActivity)) {
                    Toast.makeText(this@NotesActivity, R.string.fn_need_overlay, Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } else {
                    FloatingNotesService.start(this@NotesActivity, action = "sticky", noteId = note.id)
                }
            })
            tools.addView(sahlButton("⏰ " + getString(R.string.fn_reminder)) { pickReminder(note) })
            addView(HorizontalScrollView(this@NotesActivity).apply { isHorizontalScrollBarEnabled = false; addView(tools) })

            if (note.remindAt > System.currentTimeMillis()) {
                val fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                addView(row(
                    label("⏰  " + getString(R.string.fn_remind_at, fmt.format(Date(note.remindAt))), 13.5f, R.color.emerald, true),
                    sahlButton(getString(R.string.fn_remind_clear)) {
                        saveEditorNow()
                        store.get(note.id)?.let { store.update(it.copy(remindAt = 0L)) }
                        NoteReminders.cancel(this@NotesActivity, note.id)
                        draw()
                    }
                ))
            }

            addView(row(
                sahlButton("📋 " + getString(R.string.copy)) {
                    saveEditorNow()
                    store.get(note.id)?.let { copy(listOf(it.title, it.body).filter { s -> s.isNotBlank() }.joinToString("\n")) }
                },
                sahlButton("📤 " + getString(R.string.share)) {
                    saveEditorNow()
                    store.get(note.id)?.let { shareText(listOf(it.title, it.body).filter { s -> s.isNotBlank() }.joinToString("\n")) }
                },
                sahlButton("🗑 " + getString(R.string.fn_delete)) {
                    sahlDialog(
                        getString(R.string.fn_delete),
                        label(note.title.ifBlank { getString(R.string.fn_t) }, 14.5f, R.color.sub),
                        getString(R.string.fn_delete) to { d ->
                            d.dismiss()
                            h.removeCallbacks(autosaveRunnable)
                            store.delete(note.id)
                            activeNoteId = 0L
                            draw()
                        },
                        getString(android.R.string.cancel) to { d -> d.dismiss() }
                    )
                }.apply { setTextColor(getColor(R.color.danger)) }
            ))
        })
    }

    private fun pickReminder(note: Note) {
        val cal = Calendar.getInstance()
        DatePickerDialog(this, { _, y, m, d ->
            TimePickerDialog(this, { _, hr, min ->
                cal.set(y, m, d, hr, min, 0)
                if (cal.timeInMillis > System.currentTimeMillis()) {
                    saveEditorNow()
                    store.get(note.id)?.let { cur ->
                        val updated = cur.copy(remindAt = cal.timeInMillis)
                        store.update(updated)
                        NoteReminders.schedule(this, updated)
                    }
                    draw()
                }
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), android.text.format.DateFormat.is24HourFormat(this)).show()
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun saveEditorNow() {
        h.removeCallbacks(autosaveRunnable)
        val id = activeNoteId
        if (id <= 0L) return
        val cur = store.get(id) ?: return
        val newTitle = editTitle?.text?.toString() ?: cur.title
        val newBody = if (currentChecklistMode) FloatingNotesService.formatChecklist(checklistDraft)
        else (editBody?.text?.toString() ?: cur.body)
        if (newTitle != cur.title || newBody != cur.body) {
            store.update(cur.copy(title = newTitle, body = newBody))
        }
    }

    private fun askImport() {
        val input = EditText(this).apply {
            hint = getString(R.string.fn_import_hint)
            minLines = 4
            typeface = sahlFont()
            setTextColor(getColor(R.color.text))
        }
        sahlDialog(
            getString(R.string.fn_import),
            input,
            getString(android.R.string.ok) to { d ->
                val count = store.importJson(input.text.toString())
                Toast.makeText(this, getString(R.string.fn_import_done, count), Toast.LENGTH_SHORT).show()
                d.dismiss()
                draw()
            },
            getString(android.R.string.cancel) to { d -> d.dismiss() }
        )
    }
}
