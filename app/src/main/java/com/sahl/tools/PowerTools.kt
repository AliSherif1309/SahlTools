package com.sahl.tools

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs

// ───────────────────────── Battery & Storage Inspector ─────────────────────────
class BatteryInspectorActivity : Activity() {
    private lateinit var heroPct: TextView
    private lateinit var heroState: TextView
    private lateinit var wattVal: TextView
    private lateinit var currentVal: TextView
    private lateinit var voltVal: TextView
    private lateinit var tempVal: TextView
    private lateinit var healthVal: TextView
    private lateinit var cycleVal: TextView
    private lateinit var cycleRow: View
    private lateinit var storageLabel: TextView
    private lateinit var storageBar: StackedBarView
    private lateinit var ramLabel: TextView
    private lateinit var ramBar: StackedBarView
    private var receiverRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            renderBattery(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = sahlScreen(getString(R.string.bat_t))

        // Hero card
        col.addSpaced(card().apply {
            background = rounded(R.color.emerald, 22)
            heroPct = label("—%", 42f, R.color.card, true).apply {
                textDirection = View.TEXT_DIRECTION_LTR
            }
            heroState = label("", 14.5f, R.color.card)
            addView(heroPct)
            addView(heroState)
        })

        // Live metrics 2x2 grid
        fun metricCard(titleRes: Int): Pair<LinearLayout, TextView> {
            val v = label("—", 20f, R.color.emerald, true).apply {
                textDirection = View.TEXT_DIRECTION_LTR
                setPadding(0, dp(2), 0, 0)
            }
            val c = card().apply {
                addView(label(getString(titleRes), 12.5f, R.color.sub, true))
                addView(v)
            }
            return c to v
        }

        val (wCard, wV) = metricCard(R.string.bat_watt)
        val (cCard, cV) = metricCard(R.string.bat_current)
        val (vCard, vV) = metricCard(R.string.bat_voltage)
        val (tCard, tV) = metricCard(R.string.bat_temp)
        wattVal = wV; currentVal = cV; voltVal = vV; tempVal = tV

        col.addSpaced(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(wCard, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(cCard, LinearLayout.LayoutParams(0, -2, 1f))
        })
        col.addSpaced(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(vCard, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(tCard, LinearLayout.LayoutParams(0, -2, 1f))
        })

        // Health & cycles card
        col.addSpaced(card().apply {
            addView(label(getString(R.string.bat_health_title), 13f, R.color.sub, true))
            healthVal = label("—", 17f, R.color.text, true).apply { setPadding(0, dp(2), 0, dp(6)) }
            addView(healthVal)
            cycleRow = LinearLayout(this@BatteryInspectorActivity).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                addView(label(getString(R.string.bat_cycles), 13f, R.color.sub, true))
                cycleVal = label("—", 17f, R.color.text, true)
                addView(cycleVal)
            }
            addView(cycleRow)
        })

        // Storage & RAM card
        col.addSpaced(card().apply {
            addView(label(getString(R.string.bat_storage), 16f, R.color.emerald, true).apply { setPadding(0, 0, 0, dp(4)) })
            storageLabel = label("—", 13.5f, R.color.sub).apply {
                textDirection = View.TEXT_DIRECTION_LTR
                setPadding(0, 0, 0, dp(6))
            }
            storageBar = StackedBarView(this@BatteryInspectorActivity)
            addView(storageLabel)
            addView(storageBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

            addView(label(getString(R.string.bat_ram), 16f, R.color.emerald, true).apply { setPadding(0, 0, 0, dp(4)) })
            ramLabel = label("—", 13.5f, R.color.sub).apply {
                textDirection = View.TEXT_DIRECTION_LTR
                setPadding(0, 0, 0, dp(6))
            }
            ramBar = StackedBarView(this@BatteryInspectorActivity)
            addView(ramLabel)
            addView(ramBar, LinearLayout.LayoutParams(-1, -2))
        })

        renderStorageAndRam()
    }

    override fun onResume() {
        super.onResume()
        val f = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val sticky = if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(batteryReceiver, f, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(batteryReceiver, f)
        }
        receiverRegistered = true
        sticky?.let { renderBattery(it) }
        renderStorageAndRam()
    }

    override fun onPause() {
        if (receiverRegistered) {
            receiverRegistered = false
            try { unregisterReceiver(batteryReceiver) } catch (_: Throwable) {}
        }
        super.onPause()
    }

    private fun renderBattery(i: Intent) {
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val pct = if (level >= 0) (level * 100 / scale) else -1
        heroPct.text = if (pct >= 0) "$pct%" else "—%"

        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val statusText = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> getString(R.string.bat_charging)
            BatteryManager.BATTERY_STATUS_FULL -> getString(R.string.bat_full)
            BatteryManager.BATTERY_STATUS_DISCHARGING -> getString(R.string.bat_discharging)
            else -> getString(R.string.bat_unknown)
        }
        val plugText = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> getString(R.string.bat_plug_ac)
            BatteryManager.BATTERY_PLUGGED_USB -> getString(R.string.bat_plug_usb)
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> getString(R.string.bat_plug_wireless)
            else -> ""
        }
        heroState.text = if (plugText.isNotEmpty()) "$statusText · $plugText" else statusText

        val bm = getSystemService(BatteryManager::class.java)
        val rawUa = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0
        // Some OEMs report mA instead of uA; normalize cleanly
        val ma = if (abs(rawUa) > 15_000) rawUa / 1000.0 else rawUa.toDouble()
        val mv = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        val watts = abs(ma * mv / 1_000_000.0)
        wattVal.text = if (mv > 0 && abs(ma) > 0.1) String.format(Locale.US, "%.1f W", watts) else "—"
        currentVal.text = if (rawUa != 0 && rawUa != Int.MIN_VALUE) String.format(Locale.US, "%.0f mA", abs(ma)) else "—"
        voltVal.text = if (mv > 0) String.format(Locale.US, "%.2f V", mv / 1000.0) else "—"

        val tempTenths = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
        tempVal.text = if (tempTenths > 0) String.format(Locale.US, "%.1f °C", tempTenths / 10.0) else "—"

        val health = i.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
        healthVal.text = when (health) {
            BatteryManager.BATTERY_HEALTH_GOOD -> getString(R.string.bat_health_good)
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> getString(R.string.bat_health_hot)
            BatteryManager.BATTERY_HEALTH_DEAD -> getString(R.string.bat_health_poor)
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> getString(R.string.bat_health_hot)
            else -> getString(R.string.bat_unknown)
        }

        if (Build.VERSION.SDK_INT >= 34) {
            val cycles = i.getIntExtra("android.os.extra.CYCLE_COUNT", -1)
            if (cycles >= 0) {
                cycleRow.visibility = View.VISIBLE
                cycleVal.text = cycles.toString()
            }
        }
    }

    private fun renderStorageAndRam() {
        try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val total = stat.totalBytes
            val free = stat.availableBytes
            val used = (total - free).coerceAtLeast(0L)
            storageLabel.text = String.format(Locale.US, "%.1f GB / %.1f GB (%.1f GB free)", used / 1e9, total / 1e9, free / 1e9)
            storageBar.setValues(used, free)
        } catch (_: Throwable) {}

        try {
            val am = getSystemService(android.app.ActivityManager::class.java)
            val mi = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val used = (mi.totalMem - mi.availMem).coerceAtLeast(0L)
            ramLabel.text = String.format(Locale.US, "%.1f GB / %.1f GB (%.1f GB free)", used / 1e9, mi.totalMem / 1e9, mi.availMem / 1e9)
            ramBar.setValues(used, mi.availMem)
        } catch (_: Throwable) {}
    }
}

// ───────────────────────── SHA-256 Checksum Verifier ─────────────────────────
object ChecksumUtil {
    /** Strips trailing filenames from `sha256sum` output (e.g. `abc123  file.apk` -> `abc123`). */
    fun normalizeExpectedHash(raw: String): String =
        raw.trim().lineSequence().firstOrNull().orEmpty().trim()
            .substringBefore(' ')
            .substringBefore('\t')
            .lowercase(Locale.US)
            .filter { it in '0'..'9' || it in 'a'..'f' }

    fun algorithmForLength(hex: String): String? = when (hex.length) {
        64 -> "SHA-256"
        40 -> "SHA-1"
        32 -> "MD5"
        else -> null
    }
}

class ChecksumActivity : Activity() {
    private lateinit var fileLabel: TextView
    private lateinit var hashOut: TextView
    private lateinit var expectedInput: EditText
    private lateinit var matchBadge: TextView
    private var lastHash = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = sahlScreen(getString(R.string.chk_t))

        col.addSpaced(card().apply {
            addView(label(getString(R.string.chk_desc), 14f, R.color.sub).apply { setPadding(0, 0, 0, dp(10)) })
            addView(sahlButton(getString(R.string.chk_pick), SahlButtonStyle.PRIMARY) {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                try { startActivityForResult(i, 7101) } catch (_: Throwable) {}
            })
            fileLabel = label("", 13.5f, R.color.sub).apply { setPadding(0, dp(8), 0, dp(2)) }
            hashOut = label("", 12.5f, R.color.text, true).apply {
                textDirection = View.TEXT_DIRECTION_LTR
                setTextIsSelectable(true)
                setPadding(0, dp(2), 0, dp(6))
            }
            addView(fileLabel)
            addView(hashOut)
            addView(sahlButton(getString(R.string.copy)) {
                if (lastHash.isNotEmpty()) copy(lastHash)
            })
        })

        col.addSpaced(card().apply {
            addView(label(getString(R.string.chk_expected_title), 15f, R.color.emerald, true))
            expectedInput = EditText(this@ChecksumActivity).apply {
                hint = getString(R.string.chk_expected_hint)
                typeface = sahlFont()
                setTextColor(getColor(R.color.text))
                setHintTextColor(getColor(R.color.sub))
                textDirection = View.TEXT_DIRECTION_LTR
                minLines = 2
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) = evaluateMatch()
                })
            }
            addView(expectedInput, LinearLayout.LayoutParams(-1, -2))
            addView(sahlButton(getString(R.string.paste_link)) {
                val clip = getSystemService(android.content.ClipboardManager::class.java)?.primaryClip
                val txt = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@ChecksumActivity)?.toString().orEmpty()
                expectedInput.setText(ChecksumUtil.normalizeExpectedHash(txt))
            })
            matchBadge = label("", 15f, R.color.text, true).apply {
                gravity = Gravity.CENTER
                visibility = View.GONE
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            addView(matchBadge, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        })
    }

    private fun evaluateMatch() {
        val expected = ChecksumUtil.normalizeExpectedHash(expectedInput.text?.toString().orEmpty())
        if (lastHash.isEmpty() || expected.isEmpty()) {
            matchBadge.visibility = View.GONE
            return
        }
        matchBadge.visibility = View.VISIBLE
        if (expected.equals(lastHash, ignoreCase = true)) {
            matchBadge.text = "✓  " + getString(R.string.chk_match)
            matchBadge.setTextColor(getColor(R.color.card))
            matchBadge.background = rounded(R.color.ok, 14)
        } else {
            matchBadge.text = "✕  " + getString(R.string.chk_mismatch)
            matchBadge.setTextColor(getColor(R.color.card))
            matchBadge.background = rounded(R.color.danger, 14)
        }
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != 7101 || res != RESULT_OK) return
        val uri = data?.data ?: return
        fileLabel.text = getString(R.string.working)
        hashOut.text = ""
        lastHash = ""
        matchBadge.visibility = View.GONE
        val name = try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (_: Throwable) { null } ?: uri.lastPathSegment.orEmpty()

        Thread {
            val digestHex = try {
                val md = MessageDigest.getInstance("SHA-256")
                contentResolver.openInputStream(uri)?.use { inp ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                    }
                }
                md.digest().joinToString("") { "%02x".format(it) }
            } catch (_: Throwable) { "" }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                fileLabel.text = name
                if (digestHex.isEmpty()) {
                    hashOut.text = getString(R.string.chk_error)
                } else {
                    lastHash = digestHex
                    hashOut.text = "SHA-256: $digestHex"
                    evaluateMatch()
                }
            }
        }.start()
    }
}

// ───────────────────────── APK Extractor & App Info ─────────────────────────
class ApkExtractorActivity : Activity() {
    private data class ApkItem(
        val label: String,
        val pkg: String,
        val versionName: String,
        val targetSdk: Int,
        val sourceDir: String,
        val sizeBytes: Long,
        val icon: android.graphics.drawable.Drawable?
    )

    private lateinit var list: LinearLayout
    private var all: List<ApkItem> = emptyList()
    private var pendingExportPath: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = sahlScreen(getString(R.string.apk_t))
        val search = EditText(this).apply {
            hint = getString(R.string.launcher_search)
            typeface = sahlFont()
            setTextColor(getColor(R.color.text))
            setHintTextColor(getColor(R.color.sub))
            setSingleLine()
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = render(s?.toString().orEmpty())
            })
        }
        col.addView(search, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(label(getString(R.string.working), 14f, R.color.sub))
        col.addView(list)

        Thread {
            val pm = packageManager
            val apps = pm.getInstalledApplications(0)
                .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 && !it.sourceDir.isNullOrBlank() }
                .map { ai ->
                    val pi = try { pm.getPackageInfo(ai.packageName, 0) } catch (_: Throwable) { null }
                    ApkItem(
                        label = try { pm.getApplicationLabel(ai).toString() } catch (_: Throwable) { ai.packageName },
                        pkg = ai.packageName,
                        versionName = pi?.versionName ?: "?",
                        targetSdk = ai.targetSdkVersion,
                        sourceDir = ai.sourceDir,
                        sizeBytes = try { File(ai.sourceDir).length() } catch (_: Throwable) { 0L },
                        icon = try { pm.getApplicationIcon(ai) } catch (_: Throwable) { null }
                    )
                }
                .sortedBy { it.label.lowercase(Locale.US) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                all = apps
                render(search.text?.toString().orEmpty())
            }
        }.start()
    }

    private fun render(q: String) {
        list.removeAllViews()
        val query = q.trim().lowercase(Locale.US)
        val shown = all.filter { query.isEmpty() || it.label.lowercase(Locale.US).contains(query) || it.pkg.lowercase(Locale.US).contains(query) }
        for (a in shown.take(150)) {
            val c = card()
            val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            top.addView(ImageView(this).apply { setImageDrawable(a.icon) }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) })
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(label(a.label, 15.5f, R.color.text, true))
            val mb = String.format(Locale.US, "%.1f MB", a.sizeBytes / 1048576.0)
            info.addView(label("v${a.versionName} · API ${a.targetSdk} · $mb", 12f, R.color.sub).apply {
                textDirection = View.TEXT_DIRECTION_LTR
            })
            info.addView(label(a.pkg, 11f, R.color.sub).apply { textDirection = View.TEXT_DIRECTION_LTR })
            top.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            c.addView(top)
            c.addView(row(
                sahlButton(getString(R.string.apk_export), SahlButtonStyle.TONAL) {
                    pendingExportPath = a.sourceDir
                    val safeName = a.label.replace(Regex("[^a-zA-Z0-9._-]"), "_") + "-v${a.versionName}.apk"
                    val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/vnd.android.package-archive"
                        putExtra(Intent.EXTRA_TITLE, safeName)
                    }
                    try { startActivityForResult(i, 7102) } catch (_: Throwable) {}
                },
                sahlButton(getString(R.string.copy), SahlButtonStyle.OUTLINED) { copy(a.pkg) }
            ).apply { setPadding(0, dp(8), 0, 0) })
            list.addSpaced(c)
        }
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        val srcPath = pendingExportPath
        pendingExportPath = null
        if (req != 7102 || res != RESULT_OK || srcPath == null) return
        val dst = data?.data ?: return
        val app = applicationContext
        Toast.makeText(app, R.string.working, Toast.LENGTH_SHORT).show()
        Thread {
            val ok = try {
                File(srcPath).inputStream().use { inp ->
                    app.contentResolver.openOutputStream(dst)?.use { out -> inp.copyTo(out) } != null
                }
            } catch (_: Throwable) { false }
            runOnUiThread {
                Toast.makeText(app, if (ok) R.string.apk_saved else R.string.hub_export_fail, Toast.LENGTH_SHORT).show()
            }
        }.start()
    }
}

// ───────────────────────── Pinned Quick Snippets ─────────────────────────
data class SnippetItem(val id: Long, val title: String, val text: String, val sensitive: Boolean)

object SnippetsStore {
    private const val PREF_KEY = "sahl_snippets_v1"

    fun list(c: Context): MutableList<SnippetItem> {
        val raw = Tools.prefs(c).getString(PREF_KEY, "[]") ?: "[]"
        val out = ArrayList<SnippetItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(SnippetItem(o.getLong("id"), o.getString("t"), o.getString("v"), o.optBoolean("s", false)))
            }
        } catch (_: Throwable) {}
        return out
    }

    fun save(c: Context, items: List<SnippetItem>) {
        val arr = JSONArray()
        for (it in items) {
            arr.put(JSONObject().put("id", it.id).put("t", it.title).put("v", it.text).put("s", it.sensitive))
        }
        Tools.prefs(c).edit().putString(PREF_KEY, arr.toString()).apply()
    }

    fun add(c: Context, title: String, text: String, sensitive: Boolean): List<SnippetItem> {
        val items = list(c)
        items.add(0, SnippetItem(System.currentTimeMillis(), title.trim(), text, sensitive))
        save(c, items)
        return items
    }

    fun delete(c: Context, id: Long): List<SnippetItem> {
        val items = list(c).filterNot { it.id == id }
        save(c, items)
        return items
    }
}

class SnippetsActivity : Activity() {
    private lateinit var col: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        col = sahlScreen(getString(R.string.snip_t))
        render()
    }

    private fun render() {
        while (col.childCount > 1) col.removeViewAt(1)
        col.addSpaced(sahlButton("＋  " + getString(R.string.snip_add), SahlButtonStyle.PRIMARY) {
            showAddDialog()
        })
        val items = SnippetsStore.list(this)
        if (items.isEmpty()) {
            col.addView(label(getString(R.string.snip_empty), 14.5f, R.color.sub).apply { setPadding(dp(4), dp(12), 0, 0) })
            return
        }
        for (s in items) {
            val c = card()
            c.addView(label((if (s.sensitive) "🔒 " else "") + s.title, 15.5f, R.color.emerald, true))
            val preview = if (s.sensitive) "••••••••••••" else s.text
            c.addView(label(preview, 14f, R.color.text).apply {
                maxLines = 3
                setPadding(0, dp(4), 0, dp(8))
            })
            c.addView(row(
                sahlButton(getString(R.string.copy), SahlButtonStyle.TONAL) {
                    if (s.sensitive) copySensitive(s.text) else copy(s.text)
                },
                sahlButton(getString(R.string.share), SahlButtonStyle.OUTLINED) {
                    shareText(s.text)
                },
                sahlButton("✕", SahlButtonStyle.TEXT) {
                    SnippetsStore.delete(this, s.id)
                    render()
                }
            ))
            col.addSpaced(c)
        }
    }

    private fun showAddDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tIn = EditText(this).apply {
            hint = getString(R.string.snip_title_hint)
            typeface = sahlFont(); setSingleLine()
            setTextColor(getColor(R.color.text)); setHintTextColor(getColor(R.color.sub))
        }
        val vIn = EditText(this).apply {
            hint = getString(R.string.snip_body_hint)
            typeface = sahlFont(); minLines = 3
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setTextColor(getColor(R.color.text)); setHintTextColor(getColor(R.color.sub))
        }
        val sensSw = android.widget.CheckBox(this).apply {
            text = getString(R.string.snip_sensitive)
            typeface = sahlFont()
            setTextColor(getColor(R.color.text))
        }
        box.addView(tIn)
        box.addView(vIn)
        box.addView(sensSw)
        sahlDialog(
            getString(R.string.snip_add),
            box,
            getString(R.string.hub_cancel) to { it.dismiss() },
            getString(R.string.wf_save) to { d ->
                val title = tIn.text.toString().trim()
                val body = vIn.text.toString()
                if (title.isNotEmpty() && body.isNotEmpty()) {
                    SnippetsStore.add(this, title, body, sensSw.isChecked)
                    d.dismiss()
                    render()
                }
            }
        )
    }
}
