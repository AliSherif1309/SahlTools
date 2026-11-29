package com.sahl.tools

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.TileService
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast

/** Bilingual text utilities: AR↔EN keyboard layout fixer, digit normalizer, whitespace cleaner, clipboard wipe. */
object TextTools {
    private val enKeys = "`1234567890-=qwertyuiop[]\\asdfghjkl;'zxcvbnm,./QWERTYUIOP{}|ASDFGHJKL:\"ZXCVBNM<>?"
    private val arKeys = "ذ1234567890-=ضصثقفغعهخحجد\\شسيبلاتنمكطئءؤرىةوزظًٌَُلإإ‘÷×؛<>|ٍِ][لأأـ،/:\"~ْ}{لآآ’,.؟"

    private val enToArMap = HashMap<Char, Char>().apply {
        for (i in 0 until minOf(enKeys.length, arKeys.length)) put(enKeys[i], arKeys[i])
    }
    private val arToEnMap = HashMap<Char, Char>().apply {
        for (i in 0 until minOf(enKeys.length, arKeys.length)) putIfAbsent(arKeys[i], enKeys[i])
    }

    fun enToAr(s: String): String = buildString(s.length) {
        for (ch in s) append(enToArMap[ch] ?: ch)
    }

    fun arToEn(s: String): String = buildString(s.length) {
        for (ch in s) append(arToEnMap[ch] ?: ch)
    }

    fun toWesternDigits(s: String): String = buildString(s.length) {
        for (ch in s) append(
            when (ch) {
                in '٠'..'٩' -> ('0' + (ch - '٠'))
                in '۰'..'۹' -> ('0' + (ch - '۰'))
                else -> ch
            }
        )
    }

    fun toArabicDigits(s: String): String = buildString(s.length) {
        for (ch in s) append(if (ch in '0'..'9') ('٠' + (ch - '0')) else ch)
    }

    fun cleanWhitespace(s: String): String =
        s.replace(Regex("[\\u200B-\\u200D\\uFEFF]"), "")
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex(" *\\n *"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()

    fun clearClipboard(c: Context) {
        val cm = c.getSystemService(ClipboardManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 28) {
            try { cm.clearPrimaryClip() } catch (_: Throwable) { cm.setPrimaryClip(ClipData.newPlainText("", "")) }
        } else {
            cm.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }
}

class TextHelperActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val initial = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            ?: intent.getStringExtra(Intent.EXTRA_TEXT)
            ?: ""
        val readOnly = intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true) ||
            intent.action != Intent.ACTION_PROCESS_TEXT

        val col = sahlScreen(getString(R.string.th_t))
        val edit = EditText(this).apply {
            hint = getString(R.string.th_hint)
            typeface = sahlFont()
            minLines = 5
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setTextColor(getColor(R.color.text))
            setText(initial)
        }
        col.addSpaced(card().apply {
            addView(edit, LinearLayout.LayoutParams(-1, -2))
            addView(row(
                sahlButton(getString(R.string.paste_link)) {
                    val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
                    val t = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@TextHelperActivity)?.toString() ?: ""
                    edit.setText(t)
                },
                sahlButton(getString(R.string.copy)) { copy(edit.text.toString()) },
                sahlButton(getString(R.string.clear)) { edit.setText("") }
            ))
        })

        col.addSpaced(card().apply {
            addView(label(getString(R.string.th_tools), 16f, R.color.emerald, true).apply { setPadding(0, 0, 0, dp(4)) })
            addView(actions(
                sahlButton(getString(R.string.th_en_to_ar)) { edit.setText(TextTools.enToAr(edit.text.toString())) },
                sahlButton(getString(R.string.th_ar_to_en)) { edit.setText(TextTools.arToEn(edit.text.toString())) },
                sahlButton(getString(R.string.th_to_western)) { edit.setText(TextTools.toWesternDigits(edit.text.toString())) },
                sahlButton(getString(R.string.th_to_arabic)) { edit.setText(TextTools.toArabicDigits(edit.text.toString())) },
                sahlButton(getString(R.string.th_clean)) { edit.setText(TextTools.cleanWhitespace(edit.text.toString())) }
            ))
        })

        col.addSpaced(card().apply {
            addView(sahlButton("🧹  " + getString(R.string.th_clear_clip)) {
                TextTools.clearClipboard(this@TextHelperActivity)
                Toast.makeText(this@TextHelperActivity, R.string.th_clip_cleared, Toast.LENGTH_SHORT).show()
            })
            if (!readOnly) {
                addView(sahlButton("✓  " + getString(R.string.pr_replace)) {
                    setResult(RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, edit.text.toString()))
                    finish()
                })
            }
        })
    }
}

class ClipboardTile : TileService() {
    override fun onClick() {
        TextTools.clearClipboard(this)
        Toast.makeText(this, R.string.th_clip_cleared, Toast.LENGTH_SHORT).show()
    }
}
