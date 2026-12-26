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
    // Standard Arabic 101 PC keyboard layout (exact 1:1 + 2-char ligature pairs for b/B/G/T).
    private val enToArPairs: List<Pair<Char, String>> = listOf(
        '`' to "ذ", '1' to "1", '2' to "2", '3' to "3", '4' to "4", '5' to "5",
        '6' to "6", '7' to "7", '8' to "8", '9' to "9", '0' to "0", '-' to "-", '=' to "=",
        'q' to "ض", 'w' to "ص", 'e' to "ث", 'r' to "ق", 't' to "ف", 'y' to "غ",
        'u' to "ع", 'i' to "ه", 'o' to "خ", 'p' to "ح", '[' to "ج", ']' to "د", '\\' to "\\",
        'a' to "ش", 's' to "س", 'd' to "ي", 'f' to "ب", 'g' to "ل", 'h' to "ا",
        'j' to "ت", 'k' to "ن", 'l' to "م", ';' to "ك", '\'' to "ط",
        'z' to "ئ", 'x' to "ء", 'c' to "ؤ", 'v' to "ر", 'b' to "لا", 'n' to "ى",
        'm' to "ة", ',' to "و", '.' to "ز", '/' to "ظ",
        'Q' to "َ", 'W' to "ً", 'E' to "ُ", 'R' to "ٌ", 'T' to "لإ", 'Y' to "إ",
        'U' to "‘", 'I' to "÷", 'O' to "×", 'P' to "؛", '{' to "<", '}' to ">", '|' to "|",
        'A' to "ِ", 'S' to "ٍ", 'D' to "]", 'F' to "[", 'G' to "لأ", 'H' to "أ",
        'J' to "ـ", 'K' to "،", 'L' to "/", ':' to ":", '"' to "\"",
        'Z' to "~", 'X' to "ْ", 'C' to "}", 'V' to "{", 'B' to "لآ", 'N' to "آ",
        'M' to "’", '<' to ",", '>' to ".", '?' to "؟"
    )

    private val enToArMap: Map<Char, String> = enToArPairs.toMap()

    private val arLigatureToEn: Map<String, Char> = mapOf(
        "لا" to 'b',
        "لآ" to 'B',
        "لأ" to 'G',
        "لإ" to 'T',
    )

    private val arSingleToEn: Map<Char, Char> = HashMap<Char, Char>().apply {
        for ((en, ar) in enToArPairs) {
            if (ar.length == 1) putIfAbsent(ar[0], en)
        }
    }

    fun enToAr(s: String): String = buildString(s.length) {
        for (ch in s) append(enToArMap[ch] ?: ch)
    }

    fun arToEn(s: String): String = buildString(s.length) {
        var i = 0
        while (i < s.length) {
            if (i + 1 < s.length) {
                val two = s.substring(i, i + 2)
                val lig = arLigatureToEn[two]
                if (lig != null) {
                    append(lig)
                    i += 2
                    continue
                }
            }
            val ch = s[i]
            append(arSingleToEn[ch] ?: ch)
            i++
        }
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

        val undoStack = ArrayDeque<String>()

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
        fun applyTransform(fn: (String) -> String) {
            val cur = edit.text.toString()
            val next = fn(cur)
            if (next != cur) {
                if (undoStack.size >= 20) undoStack.removeFirst()
                undoStack.addLast(cur)
                edit.setText(next)
                edit.setSelection(next.length)
            }
        }

        col.addSpaced(card().apply {
            addView(edit, LinearLayout.LayoutParams(-1, -2))
            addView(row(
                sahlButton(getString(R.string.paste_link)) {
                    val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
                    val t = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@TextHelperActivity)?.toString() ?: ""
                    applyTransform { t }
                },
                sahlButton(getString(R.string.copy)) { copy(edit.text.toString()) },
                sahlButton("↶") {
                    if (undoStack.isNotEmpty()) {
                        val prev = undoStack.removeLast()
                        edit.setText(prev)
                        edit.setSelection(prev.length)
                    }
                },
                sahlButton(getString(R.string.clear)) { applyTransform { "" } }
            ))
        })

        col.addSpaced(card().apply {
            addView(label(getString(R.string.th_tools), 16f, R.color.emerald, true).apply { setPadding(0, 0, 0, dp(4)) })
            addView(actions(
                sahlButton(getString(R.string.th_en_to_ar)) { applyTransform(TextTools::enToAr) },
                sahlButton(getString(R.string.th_ar_to_en)) { applyTransform(TextTools::arToEn) },
                sahlButton(getString(R.string.th_to_western)) { applyTransform(TextTools::toWesternDigits) },
                sahlButton(getString(R.string.th_to_arabic)) { applyTransform(TextTools::toArabicDigits) },
                sahlButton(getString(R.string.th_clean)) { applyTransform(TextTools::cleanWhitespace) }
            ))
        })

        col.addSpaced(card().apply {
            addView(sahlButton("📌  " + getString(R.string.snip_t)) {
                startActivity(Intent(this@TextHelperActivity, SnippetsActivity::class.java))
            })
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
