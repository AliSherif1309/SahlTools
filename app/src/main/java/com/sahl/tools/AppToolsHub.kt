package com.sahl.tools

import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.nio.charset.StandardCharsets

/**
 * Pure JSON backup/restore for SharedPreferences("sahl"), preserving exact preference types
 * (Boolean, Int, Long, Float, String, StringSet) with a schemaVersion header and strict validation.
 */
object SettingsBackup {
    const val SCHEMA_VERSION = 1
    const val DEFAULT_BACKUP_FILENAME = "sahl-tools-backup.json"
    private const val APP_TAG = "Sahl Tools"
    private const val KEY_APP = "app"
    private const val KEY_SCHEMA_VERSION = "schemaVersion"
    private const val KEY_EXPORTED_AT = "exportedAt"
    private const val KEY_PREFS = "prefs"
    private const val KEY_TYPE = "t"
    private const val KEY_VALUE = "v"

    private const val T_BOOL = "bool"
    private const val T_INT = "int"
    private const val T_LONG = "long"
    private const val T_FLOAT = "float"
    private const val T_STRING = "string"
    private const val T_STRING_SET = "stringset"

    private val hasOrgJson: Boolean by lazy {
        try {
            val s = JSONObject().put("ok", true).toString()
            !s.isNullOrBlank() && JSONObject(s).getBoolean("ok")
        } catch (_: Throwable) {
            false
        }
    }

    fun exportFromPrefs(prefs: SharedPreferences, exportedAtMs: Long = System.currentTimeMillis()): String =
        serialize(prefs.all, exportedAtMs)

    /**
     * Strictly validates [rawJson] BEFORE clearing or writing [prefs].
     * Throws [IllegalArgumentException] on invalid/corrupted input without mutating [prefs].
     */
    fun importIntoPrefs(prefs: SharedPreferences, rawJson: String): Int {
        val parsed = deserialize(rawJson)
        return applyToPrefs(prefs, parsed)
    }

    fun applyToPrefs(prefs: SharedPreferences, entries: Map<String, Any>): Int {
        val editor = prefs.edit()
        editor.clear()
        for ((key, value) in entries) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> {
                    val strSet = LinkedHashSet<String>(value.size)
                    for (item in value) {
                        require(item is String) { "Non-string element in StringSet for key '$key'" }
                        strSet.add(item)
                    }
                    editor.putStringSet(key, strSet)
                }
                else -> throw IllegalArgumentException("Unsupported preference type for key '$key': ${value::class.java.simpleName}")
            }
        }
        editor.commit()
        return entries.size
    }

    fun serialize(entries: Map<String, Any?>, exportedAtMs: Long = System.currentTimeMillis()): String {
        val encodedPrefs = LinkedHashMap<String, Map<String, Any>>()
        for (key in entries.keys.sorted()) {
            val value = entries[key] ?: continue
            val encoded: Map<String, Any> = when (value) {
                is Boolean -> linkedMapOf(KEY_TYPE to T_BOOL, KEY_VALUE to value)
                is Int -> linkedMapOf(KEY_TYPE to T_INT, KEY_VALUE to value)
                is Long -> linkedMapOf(KEY_TYPE to T_LONG, KEY_VALUE to value)
                is Float -> {
                    if (!value.isFinite()) continue
                    linkedMapOf(KEY_TYPE to T_FLOAT, KEY_VALUE to value.toDouble())
                }
                is String -> linkedMapOf(KEY_TYPE to T_STRING, KEY_VALUE to value)
                is Set<*> -> {
                    val items = ArrayList<String>(value.size)
                    var allStrings = true
                    for (el in value) {
                        if (el is String) items.add(el) else { allStrings = false; break }
                    }
                    if (!allStrings) continue
                    items.sort()
                    linkedMapOf(KEY_TYPE to T_STRING_SET, KEY_VALUE to items)
                }
                else -> continue
            }
            encodedPrefs[key] = encoded
        }
        val root = linkedMapOf<String, Any>(
            KEY_APP to APP_TAG,
            KEY_SCHEMA_VERSION to SCHEMA_VERSION,
            KEY_EXPORTED_AT to exportedAtMs,
            KEY_PREFS to encodedPrefs,
        )
        return if (hasOrgJson) toOrgJson(root).toString(2) else MiniJson.stringify(root, 0)
    }

    fun deserialize(rawJson: String): Map<String, Any> {
        if (rawJson.isBlank()) throw IllegalArgumentException("Backup JSON is empty")
        val root = try {
            if (hasOrgJson) fromOrgJsonObject(JSONObject(rawJson)) else MiniJson.parseObject(rawJson)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid JSON: ${e.message}", e)
        }

        val versionRaw = root[KEY_SCHEMA_VERSION]
            ?: throw IllegalArgumentException("Missing schemaVersion")
        val version = asExactInt(versionRaw, KEY_SCHEMA_VERSION)
        if (version != SCHEMA_VERSION) {
            throw IllegalArgumentException("Unsupported schemaVersion: $version")
        }

        val prefsAny = root[KEY_PREFS]
            ?: throw IllegalArgumentException("Missing prefs object")
        @Suppress("UNCHECKED_CAST")
        val prefsMap = prefsAny as? Map<String, Any?>
            ?: throw IllegalArgumentException("prefs must be a JSON object")

        val out = LinkedHashMap<String, Any>(prefsMap.size)
        for ((key, entryAny) in prefsMap) {
            @Suppress("UNCHECKED_CAST")
            val entry = entryAny as? Map<String, Any?>
                ?: throw IllegalArgumentException("Entry for '$key' must be an object")
            val type = entry[KEY_TYPE] as? String
                ?: throw IllegalArgumentException("Missing or non-string type for '$key'")
            if (!entry.containsKey(KEY_VALUE)) {
                throw IllegalArgumentException("Missing value for '$key'")
            }
            val rawVal = entry[KEY_VALUE]
                ?: throw IllegalArgumentException("Null value for '$key'")
            out[key] = when (type) {
                T_BOOL -> rawVal as? Boolean
                    ?: throw IllegalArgumentException("Expected boolean for '$key'")
                T_INT -> asExactInt(rawVal, key)
                T_LONG -> asExactLong(rawVal, key)
                T_FLOAT -> asFiniteFloat(rawVal, key)
                T_STRING -> rawVal as? String
                    ?: throw IllegalArgumentException("Expected string for '$key'")
                T_STRING_SET -> {
                    val list = rawVal as? List<*>
                        ?: throw IllegalArgumentException("Expected array for stringset '$key'")
                    val set = LinkedHashSet<String>(list.size)
                    for (item in list) {
                        val s = item as? String
                            ?: throw IllegalArgumentException("Non-string item in stringset '$key'")
                        set.add(s)
                    }
                    set
                }
                else -> throw IllegalArgumentException("Unknown pref type '$type' for '$key'")
            }
        }
        return out
    }

    private fun asExactInt(v: Any, key: String): Int {
        val l = asExactLong(v, key)
        if (l < Int.MIN_VALUE || l > Int.MAX_VALUE) {
            throw IllegalArgumentException("Integer overflow for '$key': $l")
        }
        return l.toInt()
    }

    private fun asExactLong(v: Any, key: String): Long = when (v) {
        is Int -> v.toLong()
        is Long -> v
        is Double -> {
            if (!v.isFinite() || v % 1.0 != 0.0 || v < Long.MIN_VALUE.toDouble() || v > Long.MAX_VALUE.toDouble()) {
                throw IllegalArgumentException("Expected integer for '$key', got $v")
            }
            v.toLong()
        }
        else -> throw IllegalArgumentException("Expected integer for '$key'")
    }

    private fun asFiniteFloat(v: Any, key: String): Float {
        val d = when (v) {
            is Number -> v.toDouble()
            else -> throw IllegalArgumentException("Expected number for float '$key'")
        }
        if (!d.isFinite()) throw IllegalArgumentException("Non-finite float for '$key'")
        val f = d.toFloat()
        if (!f.isFinite()) throw IllegalArgumentException("Float overflow for '$key'")
        return f
    }

    private fun toOrgJson(map: Map<String, Any>): JSONObject {
        val obj = JSONObject()
        for ((k, v) in map) {
            when (v) {
                is Map<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    obj.put(k, toOrgJson(v as Map<String, Any>))
                }
                is List<*> -> {
                    val arr = JSONArray()
                    for (item in v) arr.put(item)
                    obj.put(k, arr)
                }
                else -> obj.put(k, v)
            }
        }
        return obj
    }

    private fun fromOrgJsonObject(obj: JSONObject): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next()
            out[k] = fromOrgJsonValue(obj.get(k))
        }
        return out
    }

    private fun fromOrgJsonValue(v: Any?): Any? = when (v) {
        null, JSONObject.NULL -> null
        is JSONObject -> fromOrgJsonObject(v)
        is JSONArray -> {
            val list = ArrayList<Any?>(v.length())
            for (i in 0 until v.length()) list.add(fromOrgJsonValue(v.get(i)))
            list
        }
        else -> v
    }

    /**
     * Minimal strict RFC 8259 JSON codec used only when android.jar stubs org.json in JVM unit tests.
     */
    private object MiniJson {
        fun stringify(v: Any?, indent: Int): String = when (v) {
            null -> "null"
            is Boolean -> if (v) "true" else "false"
            is Int, is Long -> v.toString()
            is Double, is Float -> v.toString()
            is String -> quote(v)
            is List<*> -> {
                if (v.isEmpty()) "[]"
                else v.joinToString(prefix = "[", postfix = "]") { stringify(it, indent) }
            }
            is Map<*, *> -> {
                if (v.isEmpty()) "{}"
                else {
                    val pad = "  ".repeat(indent + 1)
                    val endPad = "  ".repeat(indent)
                    val body = v.entries.joinToString(",\n") { (k, valItem) ->
                        "$pad${quote(k.toString())}: ${stringify(valItem, indent + 1)}"
                    }
                    "{\n$body\n$endPad}"
                }
            }
            else -> throw IllegalArgumentException("Unsupported JSON value: $v")
        }

        private fun quote(s: String): String {
            val sb = StringBuilder(s.length + 2)
            sb.append('"')
            for (ch in s) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (ch < ' ') sb.append(String.format("\\u%04x", ch.code)) else sb.append(ch)
                }
            }
            sb.append('"')
            return sb.toString()
        }

        fun parseObject(src: String): Map<String, Any?> {
            val p = Parser(src)
            p.skipWs()
            val obj = p.readObject()
            p.skipWs()
            if (!p.eof()) throw IllegalArgumentException("Unexpected trailing characters at ${p.pos}")
            return obj
        }

        private class Parser(private val s: String) {
            var pos = 0
            fun eof() = pos >= s.length
            fun skipWs() {
                while (pos < s.length && (s[pos] == ' ' || s[pos] == '\n' || s[pos] == '\r' || s[pos] == '\t')) pos++
            }
            private fun expect(c: Char) {
                if (eof() || s[pos] != c) throw IllegalArgumentException("Expected '$c' at $pos")
                pos++
            }
            fun readValue(): Any? {
                skipWs()
                if (eof()) throw IllegalArgumentException("Unexpected end of JSON")
                return when (s[pos]) {
                    '{' -> readObject()
                    '[' -> readArray()
                    '"' -> readString()
                    't' -> { match("true"); true }
                    'f' -> { match("false"); false }
                    'n' -> { match("null"); null }
                    '-', in '0'..'9' -> readNumber()
                    else -> throw IllegalArgumentException("Unexpected char '${s[pos]}' at $pos")
                }
            }
            private fun match(lit: String) {
                if (!s.startsWith(lit, pos)) throw IllegalArgumentException("Expected '$lit' at $pos")
                pos += lit.length
            }
            fun readObject(): Map<String, Any?> {
                expect('{')
                skipWs()
                val map = LinkedHashMap<String, Any?>()
                if (!eof() && s[pos] == '}') { pos++; return map }
                while (true) {
                    skipWs()
                    val key = readString()
                    skipWs()
                    expect(':')
                    map[key] = readValue()
                    skipWs()
                    if (eof()) throw IllegalArgumentException("Unterminated object")
                    when (s[pos]) {
                        ',' -> pos++
                        '}' -> { pos++; return map }
                        else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                    }
                }
            }
            private fun readArray(): List<Any?> {
                expect('[')
                skipWs()
                val list = ArrayList<Any?>()
                if (!eof() && s[pos] == ']') { pos++; return list }
                while (true) {
                    list.add(readValue())
                    skipWs()
                    if (eof()) throw IllegalArgumentException("Unterminated array")
                    when (s[pos]) {
                        ',' -> pos++
                        ']' -> { pos++; return list }
                        else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                    }
                }
            }
            private fun readString(): String {
                expect('"')
                val sb = StringBuilder()
                while (!eof()) {
                    val ch = s[pos++]
                    when (ch) {
                        '"' -> return sb.toString()
                        '\\' -> {
                            if (eof()) throw IllegalArgumentException("Unterminated escape")
                            when (val esc = s[pos++]) {
                                '"', '\\', '/' -> sb.append(esc)
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                'u' -> {
                                    if (pos + 4 > s.length) throw IllegalArgumentException("Invalid unicode escape")
                                    val hex = s.substring(pos, pos + 4)
                                    sb.append(hex.toInt(16).toChar())
                                    pos += 4
                                }
                                else -> throw IllegalArgumentException("Invalid escape '\\$esc'")
                            }
                        }
                        else -> {
                            if (ch < ' ') throw IllegalArgumentException("Unescaped control char in string")
                            sb.append(ch)
                        }
                    }
                }
                throw IllegalArgumentException("Unterminated string")
            }
            private fun readNumber(): Number {
                val start = pos
                if (s[pos] == '-') pos++
                if (eof() || s[pos] !in '0'..'9') throw IllegalArgumentException("Invalid number at $start")
                if (s[pos] == '0') pos++ else while (!eof() && s[pos] in '0'..'9') pos++
                var isFloat = false
                if (!eof() && s[pos] == '.') {
                    isFloat = true
                    pos++
                    if (eof() || s[pos] !in '0'..'9') throw IllegalArgumentException("Invalid fraction at $start")
                    while (!eof() && s[pos] in '0'..'9') pos++
                }
                if (!eof() && (s[pos] == 'e' || s[pos] == 'E')) {
                    isFloat = true
                    pos++
                    if (!eof() && (s[pos] == '+' || s[pos] == '-')) pos++
                    if (eof() || s[pos] !in '0'..'9') throw IllegalArgumentException("Invalid exponent at $start")
                    while (!eof() && s[pos] in '0'..'9') pos++
                }
                val raw = s.substring(start, pos)
                return if (isFloat) {
                    raw.toDouble()
                } else {
                    raw.toLongOrNull() ?: raw.toDouble()
                }
            }
        }
    }
}

/**
 * Hub dialogs for MainActivity: Settings Backup/Restore (SAF) and Setup & Permissions Health Check.
 */
object AppToolsHub {
    const val REQ_EXPORT_BACKUP = 4301
    const val REQ_IMPORT_BACKUP = 4302
    const val REQ_ROLE_CALL_SCREENING = 4303
    const val REQ_ROLE_BROWSER = 4304

    private const val COLOR_AMBER = 0xFFD49B1A.toInt()

    data class HealthItem(
        val titleRes: Int,
        val descRes: Int,
        val ready: Boolean,
        val onFix: () -> Unit,
    )

    fun showSettingsBackupMenu(activity: Activity, onGentleRemembranceChanged: (() -> Unit)? = null) {
        val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var localRemembranceOn = SahlPrayerStateClient.isLocalEnabled(activity)
        val toggleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = activity.dp(14).toFloat()
                setColor(activity.getColor(R.color.bg))
                setStroke(activity.dp(1), activity.getColor(R.color.line))
            }
            setPadding(activity.dp(12), activity.dp(10), activity.dp(10), activity.dp(10))
            isClickable = true
            isFocusable = true
        }
        toggleRow.addView(
            activity.label(activity.getString(R.string.gentle_remembrance_title), 14.5f, R.color.text, true),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = activity.dp(8) }
        )
        val pillToggle = activity.label("", 12f, R.color.emerald, true).apply {
            gravity = Gravity.CENTER
            minWidth = activity.dp(56)
            setPadding(activity.dp(12), activity.dp(5), activity.dp(12), activity.dp(5))
        }
        fun renderToggle() {
            pillToggle.text = activity.getString(
                if (localRemembranceOn) R.string.gentle_remembrance_on else R.string.gentle_remembrance_off
            )
            pillToggle.setTextColor(
                activity.getColor(if (localRemembranceOn) R.color.card else R.color.sub)
            )
            pillToggle.background = GradientDrawable().apply {
                cornerRadius = activity.dp(999).toFloat()
                if (localRemembranceOn) {
                    setColor(activity.getColor(R.color.emerald))
                } else {
                    setColor(activity.getColor(R.color.tonal))
                    setStroke(activity.dp(1), activity.getColor(R.color.line))
                }
            }
        }
        renderToggle()
        toggleRow.addView(pillToggle, LinearLayout.LayoutParams(-2, -2))
        toggleRow.setOnClickListener {
            localRemembranceOn = !localRemembranceOn
            SahlPrayerStateClient.setLocalEnabled(activity, localRemembranceOn)
            renderToggle()
            onGentleRemembranceChanged?.invoke()
        }
        box.addView(toggleRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.dp(12) })

        box.addView(activity.label(activity.getString(R.string.hub_backup_desc), 14f, R.color.sub).apply {
            setPadding(0, 0, 0, activity.dp(12))
        })
        var dlg: android.app.AlertDialog? = null
        box.addView(
            activity.sahlButton(activity.getString(R.string.hub_export_backup), SahlButtonStyle.PRIMARY) {
                dlg?.dismiss()
                launchExport(activity)
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.dp(8) }
        )
        box.addView(
            activity.sahlButton(activity.getString(R.string.hub_import_backup), SahlButtonStyle.TONAL) {
                dlg?.dismiss()
                launchImport(activity)
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.dp(8) }
        )
        box.addView(
            activity.sahlButton(activity.getString(R.string.hub_setup_title), SahlButtonStyle.OUTLINED) {
                dlg?.dismiss()
                showSetupHealthDialog(activity)
            },
            LinearLayout.LayoutParams(-1, -2)
        )
        dlg = activity.sahlDialog(
            activity.getString(R.string.hub_menu_title),
            box,
            activity.getString(R.string.hub_close) to { it.dismiss() }
        )
    }

    fun launchExport(activity: Activity) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, SettingsBackup.DEFAULT_BACKUP_FILENAME)
        }
        try {
            activity.startActivityForResult(intent, REQ_EXPORT_BACKUP)
        } catch (_: Exception) {
            Toast.makeText(activity, R.string.hub_export_fail, Toast.LENGTH_SHORT).show()
        }
    }

    fun launchImport(activity: Activity) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "application/octet-stream"))
        }
        try {
            activity.startActivityForResult(intent, REQ_IMPORT_BACKUP)
        } catch (_: Exception) {
            Toast.makeText(activity, R.string.hub_import_invalid, Toast.LENGTH_SHORT).show()
        }
    }

    fun handleActivityResult(
        activity: Activity,
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
        onStateChanged: () -> Unit,
    ): Boolean {
        when (requestCode) {
            REQ_EXPORT_BACKUP -> {
                val uri = if (resultCode == Activity.RESULT_OK) data?.data else null
                if (uri != null) exportToUri(activity, uri)
                return true
            }
            REQ_IMPORT_BACKUP -> {
                val uri = if (resultCode == Activity.RESULT_OK) data?.data else null
                if (uri != null) importFromUriWithConfirm(activity, uri, onStateChanged)
                return true
            }
            REQ_ROLE_CALL_SCREENING, REQ_ROLE_BROWSER -> {
                onStateChanged()
                return true
            }
        }
        return false
    }

    private fun exportToUri(activity: Activity, uri: Uri) {
        try {
            val prefs = Tools.prefs(activity)
            val json = SettingsBackup.exportFromPrefs(prefs)
            val count = prefs.all.size
            activity.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(StandardCharsets.UTF_8))
                out.flush()
            } ?: throw IllegalStateException("Unable to open output stream")
            Toast.makeText(activity, activity.getString(R.string.hub_export_ok, count), Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(activity, R.string.hub_export_fail, Toast.LENGTH_LONG).show()
        }
    }

    private fun importFromUriWithConfirm(activity: Activity, uri: Uri, onRestored: () -> Unit) {
        val parsed = try {
            val raw = activity.contentResolver.openInputStream(uri)?.use { inp ->
                inp.bufferedReader(StandardCharsets.UTF_8).readText()
            } ?: throw IllegalArgumentException("Empty stream")
            SettingsBackup.deserialize(raw)
        } catch (_: Exception) {
            Toast.makeText(activity, R.string.hub_import_invalid, Toast.LENGTH_LONG).show()
            return
        }
        val body = activity.label(
            activity.getString(R.string.hub_import_confirm_body, parsed.size),
            14.5f,
            R.color.sub
        )
        activity.sahlDialog(
            activity.getString(R.string.hub_import_confirm_title),
            body,
            activity.getString(R.string.hub_cancel) to { it.dismiss() },
            activity.getString(R.string.hub_import_restore) to { d ->
                d.dismiss()
                try {
                    val restored = SettingsBackup.applyToPrefs(Tools.prefs(activity), parsed)
                    Toast.makeText(activity, activity.getString(R.string.hub_import_ok, restored), Toast.LENGTH_LONG).show()
                    onRestored()
                } catch (_: Exception) {
                    Toast.makeText(activity, R.string.hub_import_invalid, Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    fun collectHealthItems(activity: Activity): List<HealthItem> {
        val shizukuState = WifiPasswords.state()
        val pm = activity.getSystemService(PowerManager::class.java)
        val batteryExempt = try {
            pm?.isIgnoringBatteryOptimizations(activity.packageName) == true
        } catch (_: Throwable) {
            false
        }
        val notifAccess = DigestPrefs.isListenerEnabled(activity)
        val overlayAccess = try {
            Settings.canDrawOverlays(activity)
        } catch (_: Throwable) {
            false
        }
        val usageAccess = DigestPrefs.hasUsageAccess(activity)
        val roleManager = if (Build.VERSION.SDK_INT >= 29) {
            activity.getSystemService(RoleManager::class.java)
        } else null
        val callScreeningHeld = Build.VERSION.SDK_INT >= 29 &&
            (roleManager?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true)
        val browserHeld = Build.VERSION.SDK_INT >= 29 &&
            (roleManager?.isRoleHeld(RoleManager.ROLE_BROWSER) == true)

        val items = ArrayList<HealthItem>(7)
        items.add(HealthItem(R.string.hub_chk_shizuku, R.string.hub_chk_shizuku_d, shizukuState == 2) {
            if (shizukuState == 1) {
                try {
                    Shizuku.requestPermission(8)
                } catch (_: Throwable) {
                    openShizukuApp(activity)
                }
            } else {
                openShizukuApp(activity)
            }
        })
        items.add(HealthItem(R.string.hub_chk_battery, R.string.hub_chk_battery_d, batteryExempt) {
            openSafe(
                activity,
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}"))
            )
        })
        items.add(HealthItem(R.string.hub_chk_notif, R.string.hub_chk_notif_d, notifAccess) {
            openSafe(activity, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        items.add(HealthItem(R.string.hub_chk_overlay, R.string.hub_chk_overlay_d, overlayAccess) {
            openSafe(
                activity,
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${activity.packageName}")),
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
            )
        })
        items.add(HealthItem(R.string.hub_chk_usage, R.string.hub_chk_usage_d, usageAccess) {
            openSafe(activity, Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        })
        if (Build.VERSION.SDK_INT >= 29) {
            items.add(HealthItem(R.string.hub_chk_call_role, R.string.hub_chk_call_role_d, callScreeningHeld) {
                requestRole(activity, roleManager, RoleManager.ROLE_CALL_SCREENING, REQ_ROLE_CALL_SCREENING)
            })
            items.add(HealthItem(R.string.hub_chk_browser_role, R.string.hub_chk_browser_role_d, browserHeld) {
                Tools.prefs(activity).edit().putBoolean("wantLinks", true).apply()
                requestRole(activity, roleManager, RoleManager.ROLE_BROWSER, REQ_ROLE_BROWSER)
            })
        }
        return items
    }

    fun showSetupHealthDialog(activity: Activity) {
        val items = collectHealthItems(activity)
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        col.addView(activity.label(activity.getString(R.string.hub_setup_desc), 13.5f, R.color.sub).apply {
            setPadding(0, 0, 0, activity.dp(10))
        })
        var dlg: android.app.AlertDialog? = null
        for ((idx, item) in items.withIndex()) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = activity.dp(14).toFloat()
                    setColor(activity.getColor(R.color.bg))
                    setStroke(activity.dp(1), activity.getColor(R.color.line))
                }
                setPadding(activity.dp(12), activity.dp(10), activity.dp(10), activity.dp(10))
            }
            val textCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(activity.label(activity.getString(item.titleRes), 14f, R.color.text, true))
            textCol.addView(activity.label(activity.getString(item.descRes), 12f, R.color.sub).apply {
                setPadding(0, activity.dp(2), 0, activity.dp(4))
            })
            val badge = activity.label(
                activity.getString(if (item.ready) R.string.hub_status_ready else R.string.hub_status_needs_setup),
                11.5f,
                R.color.card,
                true
            ).apply {
                setTextColor(Color.WHITE)
                setPadding(activity.dp(8), activity.dp(3), activity.dp(8), activity.dp(3))
                background = GradientDrawable().apply {
                    cornerRadius = activity.dp(10).toFloat()
                    setColor(if (item.ready) activity.getColor(R.color.ok) else COLOR_AMBER)
                }
            }
            textCol.addView(badge, LinearLayout.LayoutParams(-2, -2))
            row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = activity.dp(8) })
            if (!item.ready) {
                row.addView(
                    activity.sahlButton(activity.getString(R.string.hub_action_fix), SahlButtonStyle.TONAL) {
                        dlg?.dismiss()
                        item.onFix()
                    },
                    LinearLayout.LayoutParams(-2, -2)
                )
            }
            col.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                if (idx < items.lastIndex) bottomMargin = activity.dp(8)
            })
        }
        dlg = activity.sahlDialog(
            activity.getString(R.string.hub_setup_title),
            col,
            activity.getString(R.string.hub_close) to { it.dismiss() }
        )
    }

    private fun openShizukuApp(activity: Activity) {
        val launch = activity.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launch != null) {
            try { activity.startActivity(launch) } catch (_: Exception) {}
        } else {
            activity.openLink("https://shizuku.rikka.app/download/")
        }
    }

    private fun requestRole(activity: Activity, rm: RoleManager?, role: String, reqCode: Int) {
        if (Build.VERSION.SDK_INT >= 29 && rm != null && rm.isRoleAvailable(role)) {
            try {
                activity.startActivityForResult(rm.createRequestRoleIntent(role), reqCode)
                return
            } catch (_: Exception) {
            }
        }
        openSafe(activity, Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
    }

    private fun openSafe(activity: Activity, vararg intents: Intent) {
        for (i in intents) {
            try {
                activity.startActivity(i)
                return
            } catch (_: Exception) {
            }
        }
    }
}
