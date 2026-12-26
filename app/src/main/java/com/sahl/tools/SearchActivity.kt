package com.sahl.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.pow

/**
 * Sahl Search — Spotlight/Raycast for Android:
 * Instant math/units/digit answers, Installed Apps, Sahl Digest notifications,
 * and parallel Sahl Union search (Contacts, Messages, Phone, Files).
 */
class SearchActivity : SahlActivity() {
    private data class Hit(
        val kind: String,
        val title: String,
        val sub: String,
        val date: Long,
        val action: String,
        val key: String,
        val value: String,
        val pkg: String,
        val appIcon: Drawable? = null
    )
    private data class Source(val id: String, val authority: String?, val label: Int, val icon: Int)
    private data class AppEntry(val label: String, val pkg: String, val icon: Drawable?)

    private val sources = listOf(
        Source("tools", null, R.string.s_tools, R.drawable.ic_settings),
        Source("apps", null, R.string.s_apps, R.drawable.ic_apps),
        Source("freezer", null, R.string.fr_t, R.drawable.ic_freeze),
        Source("notes", null, R.string.fn_t, R.drawable.ic_note),
        Source("people", "com.sahl.contacts.union", R.string.s_people, R.drawable.ic_people),
        Source("messages", "com.sahl.messages.union", R.string.s_messages, R.drawable.ic_chat),
        Source("calls", "com.sahl.phone.union", R.string.s_calls, R.drawable.ic_call),
        Source("files", "com.sahl.files.union", R.string.s_files, R.drawable.ic_note),
        Source("digest", null, R.string.dg_t, R.drawable.ic_digest)
    )

    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(6)
    private val activeFutures = ArrayList<java.util.concurrent.Future<*>>()
    private lateinit var results: LinearLayout
    private lateinit var hint: TextView
    private var generation = 0
    @Volatile private var cachedApps: List<AppEntry>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(col(R.color.bg)) }
        root.addView(header(getString(R.string.s_title), false))
        val (box, et) = searchBox(getString(R.string.s_hint)) { q ->
            main.removeCallbacksAndMessages(null)
            main.postDelayed({ run(q) }, 180)
        }
        root.addView(box, LinearLayout.LayoutParams(-1, -2).apply { setMargins(px(16), px(4), px(16), px(8)) })
        hint = text(getString(R.string.s_intro), 14f, col(R.color.sub)).apply { gravity = Gravity.CENTER; setPadding(px(24), px(40), px(24), 0) }
        root.addView(hint)
        results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(14), 0, px(14), px(30)) }
        root.addView(ScrollView(this).apply { addView(results) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        et.requestFocus()
        et.postDelayed({ getSystemService(InputMethodManager::class.java)?.showSoftInput(et, 0) }, 150)
        intent.getStringExtra("q")?.let { et.setText(it) }
        pool.execute { loadInstalledApps() }
    }

    override fun onResume() {
        super.onResume()
        cachedApps = null
        if (!pool.isShutdown) {
            try { pool.execute { loadInstalledApps() } } catch (_: Throwable) {}
        }
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        synchronized(activeFutures) {
            activeFutures.forEach { it.cancel(true) }
            activeFutures.clear()
        }
        pool.shutdownNow()
        super.onDestroy()
    }

    private fun run(q: String) {
        if (isFinishing || isDestroyed || pool.isShutdown) return
        val gen = ++generation
        synchronized(activeFutures) {
            activeFutures.forEach { it.cancel(true) }
            activeFutures.clear()
        }
        results.removeAllViews()
        val trimmed = q.trim()
        if (trimmed.length < 2) { hint.visibility = View.VISIBLE; return }
        hint.visibility = View.GONE
        val quick = QuickAnswer.eval(trimmed)

        try {
            val coordinator = pool.submit {
                val tasks = sources.mapNotNull { src ->
                    if (pool.isShutdown || Thread.currentThread().isInterrupted) return@mapNotNull null
                    val fut = try {
                        pool.submit(Callable {
                            when (src.id) {
                                "tools" -> queryTools(trimmed)
                                "apps" -> queryApps(trimmed)
                                "freezer" -> queryFrozenApps(trimmed)
                                "notes" -> queryNotes(trimmed)
                                "digest" -> queryDigest(trimmed)
                                else -> queryProvider(src.authority!!, trimmed)
                            }
                        })
                    } catch (_: Throwable) {
                        null
                    }
                    fut?.let { src to it }
                }
                synchronized(activeFutures) { tasks.forEach { activeFutures.add(it.second) } }
                val groups = tasks.mapNotNull { (src, fut) ->
                    val hits = try { fut.get(2500, TimeUnit.MILLISECONDS) } catch (_: Throwable) { emptyList() }
                    if (hits.isNotEmpty()) src to hits else null
                }
                main.post {
                    if (!isFinishing && !isDestroyed && gen == generation) show(quick, groups)
                }
            }
            synchronized(activeFutures) { activeFutures.add(coordinator) }
        } catch (_: Throwable) {
        }
    }

    private fun loadInstalledApps(): List<AppEntry> {
        cachedApps?.let { return it }
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        } catch (_: Throwable) { emptyList() }
        val list = resolved
            .distinctBy { it.activityInfo.packageName }
            .filter { it.activityInfo.packageName != packageName }
            .map {
                AppEntry(
                    label = it.loadLabel(pm).toString(),
                    pkg = it.activityInfo.packageName,
                    icon = try { it.loadIcon(pm) } catch (_: Throwable) { null }
                )
            }
            .sortedBy { it.label.lowercase() }
        cachedApps = list
        return list
    }

    private fun queryTools(q: String): List<Hit> {
        val normQ = Norm.text(q)
        val words = normQ.split(' ').filter { it.isNotBlank() }
        val builtIn = listOf(
            Triple(R.string.speed_t, SpeedActivity::class.java, "speed mbps internet سرعه انترنت"),
            Triple(R.string.net_diag_t, NetworkDiagnosticActivity::class.java, "vpn shield dns dpi wifi شبكه درع"),
            Triple(R.string.bat_t, BatteryInspectorActivity::class.java, "battery charge watt temp storage ram بطاريه شحن تخزين"),
            Triple(R.string.chk_t, ChecksumActivity::class.java, "sha256 checksum hash verify apk بصمه تحقق"),
            Triple(R.string.apk_t, ApkExtractorActivity::class.java, "apk extract backup export تطبيقات"),
            Triple(R.string.snip_t, SnippetsActivity::class.java, "snippets templates clipboard قصاصات قوالب"),
            Triple(R.string.scan_t, ScanActivity::class.java, "qr barcode scan generate رمز"),
            Triple(R.string.fr_t, FreezerActivity::class.java, "freeze suspend تجميد"),
            Triple(R.string.db_t, DebloatActivity::class.java, "debloat uninstall remove ازاله"),
            Triple(R.string.fo_t, FocusActivity::class.java, "focus deep work timer تركيز"),
            Triple(R.string.dg_t, DigestActivity::class.java, "digest notifications ملخص اشعارات"),
            Triple(R.string.fn_t, NotesActivity::class.java, "notes floating bubble ملاحظات"),
            Triple(R.string.link_t, LinkActivity::class.java, "link inspect safety روابط فحص"),
            Triple(R.string.cg_t, CallGuardActivity::class.java, "call guard spam block مكالمات حظر"),
            Triple(R.string.bt_t, BtCallGuardActivity::class.java, "bluetooth headset call بلوتوث سماعه"),
            Triple(R.string.sg_t, ScamGuardActivity::class.java, "scam fraud phishing احتيال"),
            Triple(R.string.data_t, DataActivity::class.java, "data usage mobile wifi بيانات"),
            Triple(R.string.wifi_t, WifiActivity::class.java, "wifi info signal شبكه واي فاي"),
            Triple(R.string.wpass_t, WifiPassActivity::class.java, "wifi password qr كلمه مرور"),
            Triple(R.string.pr_t, ProofActivity::class.java, "proofread spell grammar تدقيق"),
            Triple(R.string.th_t, TextHelperActivity::class.java, "text keyboard arabic layout نص لوحه"),
            Triple(R.string.otp_t, OtpAutoCopyActivity::class.java, "otp code copy تحقق"),
            Triple(R.string.light_t, ScreenLightActivity::class.java, "screen light torch اضاءه"),
            Triple(R.string.launcher_t, LauncherActivity::class.java, "activity launcher شاشات"),
            Triple(R.string.deeplink_t, DeepLinkActivity::class.java, "deep link intent روابط"),
            Triple(R.string.map_t, MapLinkActivity::class.java, "map location coords خرائط")
        )
        return builtIn.mapNotNull { (titleRes, cls, kw) ->
            val title = getString(titleRes)
            val hay = Norm.text("$title $kw")
            if (words.all { hay.contains(it) }) {
                Hit("tool", title, getString(R.string.s_open_tool), 0L, "OPEN_TOOL", "cls", cls.name, packageName)
            } else null
        }.take(6)
    }

    private fun queryApps(q: String): List<Hit> {
        val words = q.lowercase().split(' ').filter { it.isNotBlank() }
        return loadInstalledApps()
            .filter { app ->
                val hay = "${app.label} ${app.pkg}".lowercase()
                words.all { hay.contains(it) }
            }
            .take(8)
            .map { Hit("app", it.label, it.pkg, 0L, "LAUNCH_APP", "", "", it.pkg, it.icon) }
    }

    private fun queryFrozenApps(q: String): List<Hit> = try {
        val words = q.lowercase().split(' ').filter { it.isNotBlank() }
        val pm = packageManager
        Freezer.list(this).mapNotNull { pkg ->
            if (!Freezer.isDisabledOrSuspended(this, pkg)) return@mapNotNull null
            val ai = try { pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS) } catch (_: Throwable) { return@mapNotNull null }
            val label = pm.getApplicationLabel(ai).toString()
            val hay = "$label $pkg".lowercase()
            if (!words.all { hay.contains(it) }) return@mapNotNull null
            val icon = try { pm.getApplicationIcon(ai) } catch (_: Throwable) { null }
            Hit("frozen", label, getString(R.string.fr_t), 0L, "UNFREEZE_APP", "pkg", pkg, pkg, icon)
        }.take(6)
    } catch (_: Throwable) { emptyList() }

    private fun queryNotes(q: String): List<Hit> = try {
        val normQ = Norm.text(q)
        val words = normQ.split(' ').filter { it.isNotBlank() }
        NotesStore.get(this).all().filter { note ->
            val hay = Norm.text("${note.title} ${note.body}")
            words.all { hay.contains(it) }
        }.take(8).map { note ->
            Hit(
                "note",
                note.title.ifBlank { note.body.lineSequence().firstOrNull().orEmpty().take(48) },
                note.body.replace('\n', ' ').take(100),
                note.updated,
                "OPEN_NOTE",
                "note_id",
                note.id.toString(),
                packageName
            )
        }
    } catch (_: Throwable) { emptyList() }

    private fun queryDigest(q: String): List<Hit> = try {
        DigestStore.get(this).searchAll(q, 12).map { item ->
            val sub = listOf(item.appName, item.body).filter { it.isNotBlank() }.joinToString(" · ")
            Hit("digest", item.title.ifBlank { item.appName }, sub, item.postedAt, "OPEN_DIGEST", item.dayKey.toString(), q, item.pkg)
        }
    } catch (_: Throwable) { emptyList() }

    private fun queryProvider(authority: String, q: String): List<Hit> {
        val out = ArrayList<Hit>()
        try {
            contentResolver.query(Uri.parse("content://$authority/search?q=" + Uri.encode(q)), null, null, null, null)?.use { c: Cursor ->
                while (c.moveToNext()) out.add(
                    Hit(
                        c.getString(0) ?: "", c.getString(1) ?: "", c.getString(2) ?: "", c.getLong(3),
                        c.getString(4) ?: "", c.getString(5) ?: "", c.getString(6) ?: "", c.getString(7) ?: ""
                    )
                )
            }
        } catch (_: Exception) { }
        return out
    }

    private fun show(quick: Pair<String, String>?, groups: List<Pair<Source, List<Hit>>>) {
        results.removeAllViews()
        if (quick != null) {
            results.addView(label(getString(R.string.s_quick_answer)).apply { setPaddingRelative(px(6), px(10), 0, px(4)) })
            val c = card()
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(4), px(6), px(4), px(6))
                setOnClickListener {
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Sahl", quick.first))
                    Toast.makeText(this@SearchActivity, R.string.copied, Toast.LENGTH_SHORT).show()
                }
            }.press(12f)
            row.addView(text(quick.first, 22f, col(R.color.emerald), true))
            row.addView(text(quick.second + "  ·  " + getString(R.string.s_tap_copy), 12.5f, col(R.color.sub)))
            c.addView(row)
            results.addView(c, LinearLayout.LayoutParams(-1, -2))
        }
        if (quick == null && groups.isEmpty()) {
            results.addView(text(getString(R.string.s_none), 15f, col(R.color.sub)).apply { gravity = Gravity.CENTER; setPadding(0, px(40), 0, 0) },
                LinearLayout.LayoutParams(-1, -2))
            return
        }
        for ((src, hits) in groups) {
            results.addView(label(getString(src.label) + "  ·  " + hits.size).apply { setPaddingRelative(px(6), px(14), 0, px(4)) })
            val c = card()
            for ((i, h) in hits.withIndex()) {
                if (i > 0) c.addView(View(this).apply { setBackgroundColor(col(R.color.line)) }, LinearLayout.LayoutParams(-1, 1).apply { marginStart = px(36) })
                val row = LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL; setPadding(px(2), px(10), px(2), px(10))
                    setOnClickListener { open(h) }
                }.press(12f)
                if (h.appIcon != null) {
                    row.addView(ImageView(this).apply { setImageDrawable(h.appIcon) }, LinearLayout.LayoutParams(px(28), px(28)))
                } else {
                    row.addView(icon(src.icon, col(R.color.emerald), 20))
                }
                val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(px(14), 0, px(8), 0) }
                t.addView(text(h.title, 16f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                if (h.sub.isNotBlank()) t.addView(text(h.sub, 13f, col(R.color.sub)).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
                row.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
                if (h.date > 0) row.addView(text(stamp(h.date), 12f, col(R.color.sub)))
                c.addView(row)
            }
            results.addView(c, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun stamp(t: Long): String {
        val d = Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).toLocalDate()
        val loc = resources.configuration.locales[0]
        return if (d == LocalDate.now()) Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm", loc))
        else d.format(DateTimeFormatter.ofPattern(if (d.year == LocalDate.now().year) "d MMM" else "d MMM yyyy", loc))
    }

    private fun open(h: Hit) {
        when (h.action) {
            "OPEN_TOOL" -> try { startActivity(Intent().setClassName(packageName, h.value)) } catch (_: Exception) {}
            "LAUNCH_APP" -> try { packageManager.getLaunchIntentForPackage(h.pkg)?.let { startActivity(it) } } catch (_: Exception) {}
            "UNFREEZE_APP" -> Freezer.launch(this, h.pkg)
            "OPEN_NOTE" -> startActivity(Intent(this, NotesActivity::class.java).putExtra("note_id", h.value.toLongOrNull() ?: -1L))
            "OPEN_DIGEST" -> startActivity(
                Intent(this, DigestActivity::class.java)
                    .putExtra("extra_day", h.key)
                    .putExtra("extra_query", h.value)
            )
            else -> try {
                startActivity(Intent(h.action).setPackage(h.pkg).putExtra(h.key, h.value)
                    .apply { if (h.key == "id") h.value.toLongOrNull()?.let { putExtra("id", it) } })
            } catch (_: Exception) {
                try { packageManager.getLaunchIntentForPackage(h.pkg)?.let { startActivity(it) } } catch (_: Exception) { }
            }
        }
    }
}

/** Offline Quick Answer engine: math expressions, unit conversions, and Arabic↔English digits. */
object QuickAnswer {
    private val unitRx = Regex("""^(-?\d+(?:\.\d+)?)\s*([a-zA-Z\u0600-\u06FF]+)\s+(?:to|in|إلى|الي|لـ|ل)\s+([a-zA-Z\u0600-\u06FF]+)$""")
    private val percentOfRx = Regex("""^(-?\d+(?:\.\d+)?)\s*%\s*(?:of|من)\s*(-?\d+(?:\.\d+)?)$""")

    private val unitAliases = mapOf(
        "كم" to "km", "ميل" to "mi", "م" to "m", "متر" to "m", "قدم" to "ft",
        "سم" to "cm", "بوصة" to "in", "انش" to "in", "كجم" to "kg", "كيلو" to "kg",
        "رطل" to "lb", "باوند" to "lb", "جم" to "g", "غرام" to "g", "أوقية" to "oz",
        "مئوية" to "c", "فهرنهايت" to "f", "جيجا" to "gb", "ميجا" to "mb", "تيرا" to "tb"
    )

    private fun normalizeDigits(s: String): String = buildString(s.length) {
        for (ch in s) append(
            when (ch) {
                in '٠'..'٩' -> '0' + (ch - '٠')
                in '۰'..'۹' -> '0' + (ch - '۰')
                '×' -> '*'
                '÷' -> '/'
                '−' -> '-'
                else -> ch
            }
        )
    }

    fun eval(raw: String): Pair<String, String>? {
        val q = raw.trim()
        val hasArabicDigits = q.any { it in '٠'..'٩' || it in '۰'..'۹' }
        val norm = normalizeDigits(q)
        // 0. Percentage math: "15% of 240" or "٢٠% من ٥٠٠"
        percentOfRx.matchEntire(norm.lowercase(Locale.US))?.let { m ->
            val pct = m.groupValues[1].toDoubleOrNull() ?: return null
            val base = m.groupValues[2].toDoubleOrNull() ?: return null
            val res = (pct / 100.0) * base
            return fmtNum(res) to "$pct% × $base"
        }
        // 1. Unit conversion (works with Arabic or Western digits & Arabic unit names)
        unitRx.matchEntire(norm.lowercase(Locale.US))?.let { m ->
            val v = m.groupValues[1].toDoubleOrNull() ?: return null
            val rawFrom = m.groupValues[2]
            val rawTo = m.groupValues[3]
            val from = unitAliases[rawFrom] ?: rawFrom
            val to = unitAliases[rawTo] ?: rawTo
            convertUnit(v, from, to)?.let { res ->
                return fmtNum(res) + " $to" to "$v $from → $to"
            }
        }
        // 2. Math expression (works with Arabic or Western digits; must contain at least one operator)
        if (norm.any { it in "+-*/%^" } && norm.all { it in "0123456789.+-*/%^() " }) {
            evalMath(norm)?.let { res ->
                if (!res.isNaN() && !res.isInfinite()) return fmtNum(res) to norm
            }
        }
        // 3. Plain Arabic -> Western digit conversion
        if (hasArabicDigits) {
            return norm to "0–9"
        }
        return null
    }

    private fun fmtNum(v: Double): String {
        if (kotlin.math.abs(v) < 1e15) {
            val rounded = kotlin.math.round(v).toLong()
            if (kotlin.math.abs(v - rounded) < 1e-9) return rounded.toString()
        }
        return String.format(Locale.US, "%.4f", v).trimEnd('0').trimEnd('.')
    }

    private fun convertUnit(v: Double, from: String, to: String): Double? = when (from to to) {
        "km" to "mi" -> v * 0.621371
        "mi" to "km" -> v / 0.621371
        "m" to "ft" -> v * 3.28084
        "ft" to "m" -> v / 3.28084
        "cm" to "in" -> v / 2.54
        "in" to "cm" -> v * 2.54
        "kg" to "lb" -> v * 2.20462
        "lb" to "kg" -> v / 2.20462
        "g" to "oz" -> v / 28.3495
        "oz" to "g" -> v * 28.3495
        "c" to "f" -> v * 9.0 / 5.0 + 32.0
        "f" to "c" -> (v - 32.0) * 5.0 / 9.0
        "gb" to "mb" -> v * 1024.0
        "mb" to "gb" -> v / 1024.0
        "tb" to "gb" -> v * 1024.0
        "gb" to "tb" -> v / 1024.0
        else -> null
    }

    private class MathParser(private val s: String) {
        var pos = 0

        fun parseExpr(): Double {
            var x = parseTerm()
            while (pos < s.length) {
                when (s[pos]) {
                    '+' -> { pos++; x += parseTerm() }
                    '-' -> { pos++; x -= parseTerm() }
                    else -> return x
                }
            }
            return x
        }

        private fun parseTerm(): Double {
            var x = parseFactor()
            while (pos < s.length) {
                when (s[pos]) {
                    '*' -> { pos++; x *= parseFactor() }
                    '/' -> { pos++; x /= parseFactor() }
                    '%' -> { pos++; x %= parseFactor() }
                    else -> return x
                }
            }
            return x
        }

        private fun parseFactor(): Double {
            if (pos < s.length && s[pos] == '-') { pos++; return -parseFactor() }
            if (pos < s.length && s[pos] == '+') { pos++; return parseFactor() }
            var x: Double
            if (pos < s.length && s[pos] == '(') {
                pos++
                x = parseExpr()
                if (pos >= s.length || s[pos] != ')') throw IllegalArgumentException("Unclosed parenthesis")
                pos++
            } else {
                val start = pos
                while (pos < s.length && (s[pos].isDigit() || s[pos] == '.')) pos++
                if (start == pos) throw IllegalArgumentException()
                x = s.substring(start, pos).toDouble()
            }
            if (pos < s.length && s[pos] == '^') { pos++; x = x.pow(parseFactor()) }
            return x
        }
    }

    private fun evalMath(expr: String): Double? = try {
        val s = expr.replace(" ", "")
        val p = MathParser(s)
        val res = p.parseExpr()
        if (p.pos == s.length) res else null
    } catch (_: Throwable) { null }
}

/** Quick Settings tile: open Sahl Search from anywhere. */
class SearchTile : TileService() {
    @Suppress("DEPRECATION")
    override fun onClick() {
        val i = Intent(this, SearchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (android.os.Build.VERSION.SDK_INT >= 34)
            startActivityAndCollapse(android.app.PendingIntent.getActivity(this, 0, i, android.app.PendingIntent.FLAG_IMMUTABLE))
        else startActivityAndCollapse(i)
    }
}
