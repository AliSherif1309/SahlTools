package com.sahl.tools

import android.content.Context
import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.IDN
import java.net.URL
import java.net.URLEncoder

/**
 * Link safety: quick warning signs checked on the phone (no internet needed),
 * plus an optional VirusTotal scan (~90 antivirus engines) with the user's free API key.
 */
object LinkSafety {
    private val riskyTlds = setOf("zip", "mov", "xyz", "top", "click", "country", "gq", "tk", "ml", "cf", "ga", "work",
        "support", "rest", "fit", "loan", "men", "kim", "cam", "quest", "sbs", "cfd", "lol", "icu", "buzz", "monster")
    private val brands = listOf("paypal", "apple", "icloud", "google", "microsoft", "office365", "outlook", "amazon", "netflix",
        "whatsapp", "facebook", "instagram", "qnb", "qib", "ooredoo", "vodafone", "metrash", "hukoomi", "dhl", "aramex", "fedex", "qatarpost")
    private val shorteners = setOf("bit.ly", "t.co", "tinyurl.com", "goo.gl", "ow.ly", "is.gd", "cutt.ly", "rb.gy", "shorturl.at", "t.ly")

    /** Warning signs as string resource ids. Empty list = nothing suspicious found. */
    fun warnings(url: String): List<Int> {
        val w = ArrayList<Int>()
        val u = Uri.parse(url)
        val host = (u.host ?: return listOf(R.string.ws_bad)).lowercase()
        val parts = host.split('.')
        val tld = parts.last()
        val main = if (parts.size >= 2) parts[parts.size - 2] else host
        if (u.scheme == "http") w.add(R.string.ws_http)
        if (Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(host) || host.contains(':')) w.add(R.string.ws_ip)
        if (host.contains("xn--") || IDN.toUnicode(host) != host) w.add(R.string.ws_lookalike)
        if (tld in riskyTlds) w.add(R.string.ws_tld)
        if (url.substringBefore('?').contains('@')) w.add(R.string.ws_at)
        if (parts.size >= 5 || host.length > 45) w.add(R.string.ws_long)
        if (host in shorteners) w.add(R.string.ws_short)
        // Scan host labels and meaningful URL text with token boundaries; ignore opaque signed parameters.
        if (BrandImpersonationMatcher.findMatch(host, u.path, u.encodedQuery) != null) w.add(R.string.ws_brand)
        return w
    }

    data class Fix(val warningId: Int, val labelId: Int, val apply: (String) -> String)

    /** Available one-tap fix for a warning sign on this URL, or null if none applies. */
    fun fixFor(warningId: Int, url: String): Fix? = when (warningId) {
        R.string.ws_http -> if (url.startsWith("http://", ignoreCase = true))
            Fix(warningId, R.string.ws_fix_https) { "https://" + it.substring(7) } else null
        R.string.ws_at -> {
            val cleaned = url.replaceFirst(Regex("^(https?://)[^/?#]*@", RegexOption.IGNORE_CASE), "$1")
            if (cleaned != url) Fix(warningId, R.string.ws_fix_at) {
                it.replaceFirst(Regex("^(https?://)[^/?#]*@", RegexOption.IGNORE_CASE), "$1")
            } else null
        }
        R.string.ws_lookalike -> {
            val host = Uri.parse(url).host
            val ascii = host?.let { runCatching { IDN.toASCII(it) }.getOrNull() }
            if (host != null && ascii != null && ascii != host)
                Fix(warningId, R.string.ws_fix_ascii) { it.replaceFirst(host, ascii) } else null
        }
        else -> null
    }

    private val fileTypes = mapOf(
        "apk" to "Android app (APK)", "apks" to "Android app (APK)", "xapk" to "Android app (APK)", "aab" to "Android app",
        "exe" to "Windows program", "msi" to "Windows installer", "bat" to "Windows script", "scr" to "Windows program",
        "zip" to "ZIP archive", "rar" to "RAR archive", "7z" to "7z archive", "dmg" to "Mac installer",
        "pdf" to "PDF document", "doc" to "Word document", "docm" to "Word document with macros", "xls" to "Excel file",
        "xlsm" to "Excel file with macros", "js" to "Script", "vbs" to "Script", "jar" to "Java program", "iso" to "Disk image")

    /** Offline file-extension check (no network). */
    fun downloadExt(url: String): String? {
        val ext = Uri.parse(url).lastPathSegment?.substringAfterLast('.', "")?.lowercase()
        return fileTypes[ext]
    }

    /** Network HEAD check for file downloads. Blocking. */
    fun downloadHead(url: String): String? {
        val parsed = LinkOptimizer.parseUrl(url) ?: return null
        if (LinkOptimizer.isPrivateOrLocalAddress(parsed.host)) return null
        var con: HttpURLConnection? = null
        return try {
            con = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = false
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            val type = con.contentType?.lowercase(java.util.Locale.US) ?: ""
            val disp = con.getHeaderField("Content-Disposition")?.lowercase(java.util.Locale.US) ?: ""
            when {
                "android.package-archive" in type -> "Android app (APK)"
                "attachment" in disp -> fileTypes[disp.substringAfterLast('.').trim('"', ' ', ';')] ?: "File download"
                "octet-stream" in type || "x-msdownload" in type -> "File download"
                else -> null
            }
        } catch (_: Exception) {
            null
        } finally {
            try { con?.disconnect() } catch (_: Throwable) {}
        }
    }

    /** If the link downloads a file instead of opening a page, says what kind. Blocking (asks the server). */
    fun download(url: String): String? = downloadExt(url) ?: downloadHead(url)

    /** Canonical hostname key. Preserve www and every subdomain: trust is exact-host only. */
    fun normHost(host: String) = host.trim().lowercase(java.util.Locale.US).removeSuffix(".")

    fun trustedDomains(c: Context): Set<String> =
        Tools.prefs(c).getStringSet("trusted_domains", emptySet())?.toSet() ?: emptySet()

    /** Pure exact-host lookup, shared by persisted lookups and unit tests. */
    fun isTrustedHost(host: String, trusted: Set<String>): Boolean {
        val normalized = normHost(host)
        return normalized.isNotEmpty() && normalized in trusted.map(::normHost).toSet()
    }

    /** Add/remove one exact host without broadening trust to parent or child domains. */
    fun toggleTrustedHost(trusted: Set<String>, host: String): Set<String> {
        val normalized = normHost(host)
        if (normalized.isEmpty()) return trusted.toSet()
        val updated = trusted.map(::normHost).toMutableSet()
        if (!updated.add(normalized)) updated.remove(normalized)
        return updated
    }

    fun isTrusted(c: Context, url: String): Boolean {
        val host = Uri.parse(url).host ?: return false
        return isTrustedHost(host, trustedDomains(c))
    }

    fun trustDomain(c: Context, host: String) {
        val h = normHost(host)
        if (h.isEmpty()) return
        val s = trustedDomains(c).toMutableSet().apply { add(h) }
        Tools.prefs(c).edit().putStringSet("trusted_domains", s).apply()
    }

    fun untrustDomain(c: Context, host: String) {
        val h = normHost(host)
        val s = trustedDomains(c).toMutableSet()
        s.remove(h)
        Tools.prefs(c).edit().putStringSet("trusted_domains", s).apply()
    }

    fun key(c: Context) = Tools.prefs(c).getString("vtKey", "") ?: ""

    /** Website search — works without a key. */
    fun vtWebsite(url: String) = "https://www.virustotal.com/gui/search/" + URLEncoder.encode(url, "UTF-8")

    data class Verdict(val malicious: Int, val suspicious: Int, val total: Int, val tier1Flagged: Boolean = false)

    /** Blocking. Looks the link up on VirusTotal; if it is new, submits it and waits for the result. */
    /** Address of the full VirusTotal report page for a link. */
    fun vtReport(url: String) = "https://www.virustotal.com/gui/url/" +
        java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }

    fun virusTotal(key: String, url: String, progress: (Int) -> Unit = {}): Verdict? {
        val id = Base64.encodeToString(url.toByteArray(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        get(key, "urls/$id")?.let {
            val attrs = it.getJSONObject("data").getJSONObject("attributes")
            return stats(attrs.getJSONObject("last_analysis_stats"), attrs.optJSONObject("last_analysis_results"))
        }
        val con = (URL("https://www.virustotal.com/api/v3/urls").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 10000; readTimeout = 10000
            setRequestProperty("x-apikey", key); setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        }
        val analysis = try {
            con.outputStream.use { it.write(("url=" + URLEncoder.encode(url, "UTF-8")).toByteArray()) }
            if (con.responseCode != 200) throw IllegalStateException("VT ${con.responseCode}")
            JSONObject(con.inputStream.bufferedReader().use { it.readText() }).getJSONObject("data").getString("id")
        } finally {
            try { con.disconnect() } catch (_: Throwable) {}
        }
        repeat(8) { n ->
            progress(n + 1)
            Thread.sleep(5000)
            val a = get(key, "analyses/$analysis")?.getJSONObject("data")?.getJSONObject("attributes") ?: return@repeat
            if (a.optString("status") == "completed") return stats(a.getJSONObject("stats"), a.optJSONObject("results"))
        }
        return null
    }

    private fun get(key: String, path: String): JSONObject? {
        val con = (URL("https://www.virustotal.com/api/v3/$path").openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000; readTimeout = 10000; setRequestProperty("x-apikey", key)
        }
        return try {
            when (con.responseCode) {
                200 -> JSONObject(con.inputStream.bufferedReader().use { it.readText() })
                404 -> null
                401 -> throw SecurityException("bad key")
                else -> throw IllegalStateException("VT ${con.responseCode}")
            }
        } finally {
            try { con.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun stats(s: JSONObject, results: JSONObject?): Verdict {
        var total = 0
        for (k in s.keys()) total += s.optInt(k)
        val tier1Vendors = setOf("google safebrowsing", "kaspersky", "bitdefender", "eset", "fortinet", "sophos", "phishtank")
        val tier1Flagged = results?.keys()?.asSequence()?.any { engine ->
            val item = results.optJSONObject(engine) ?: return@any false
            item.optString("category").lowercase() in setOf("malicious", "suspicious") &&
                tier1Vendors.any { engine.lowercase().contains(it) }
        } == true
        return Verdict(s.optInt("malicious"), s.optInt("suspicious"), total, tier1Flagged)
    }

    private val keyShape = Regex("\\b[0-9a-f]{64}\\b")

    /** A VirusTotal key found on the clipboard, if any (64 letters/numbers 0-9 a-f). */
    fun keyFromClipboard(c: Context): String? = try {
        val clip = c.getSystemService(android.content.ClipboardManager::class.java).primaryClip
        clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(c)?.let { keyShape.find(it.toString().lowercase())?.value }
    } catch (_: Exception) { null }

    /** Blocking: true if VirusTotal accepts the key. */
    fun testKey(key: String) = try { get(key, "domains/google.com"); true } catch (_: Exception) { false }

    /** Step-by-step setup for the free VirusTotal key, with paste-and-test (zero AlertDialog). */
    fun askKey(c: Context, done: () -> Unit) {
        SahlLinkUi.showVirusTotalKeySheet(c, done)
    }
}
