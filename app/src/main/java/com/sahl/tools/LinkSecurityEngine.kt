package com.sahl.tools

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.IDN
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Locale

enum class LinkVerdictLevel { SAFE, CAUTION, DANGEROUS }

enum class CheckState { PENDING, DONE }

data class DeceptionReport(
    val host: String,
    val registrableDomain: String,
    val hasInvisibleChars: Boolean,
    val hasUserInfoSpoof: Boolean,
    val hasPunycodeOrHomograph: Boolean,
    val isRawIp: Boolean,
    val isPrivateOrLocalHost: Boolean,
    val isUnencryptedPublicHttp: Boolean,
    val isShortener: Boolean,
    val isRiskyTld: Boolean,
    val isExecutableDownload: Boolean,
    val downloadLabel: String?,
    val impersonatedBrand: ProtectedEntity?
)

enum class RdapStatus { PENDING, FOUND, UNAVAILABLE, SKIPPED }

data class RdapResult(
    val status: RdapStatus,
    val registrationEpochMs: Long? = null,
    val ageDays: Long? = null
) {
    val isNewDomain: Boolean get() = status == RdapStatus.FOUND && ageDays != null && ageDays < 30L
}

data class DohResponse(
    val status: Int,
    val aRecords: List<String>
) {
    val hasValidARecord: Boolean get() = status == 0 && aRecords.any { it.isNotBlank() && it != "0.0.0.0" }
}

data class DohThreatResult(
    val state: CheckState = CheckState.DONE,
    val cloudflareBlocked: Boolean = false,
    val quad9Blocked: Boolean = false,
    val cloudflareChecked: Boolean = false,
    val quad9Checked: Boolean = false
)

data class RedirectResult(
    val state: CheckState = CheckState.DONE,
    val hops: List<String>,
    val isCrossDomainShortlinkRedirect: Boolean = false
) {
    val finalUrl: String get() = hops.lastOrNull().orEmpty()
    val hopCount: Int get() = (hops.size - 1).coerceAtLeast(0)
}

enum class VtCheckState { IDLE, SCANNING, DONE, NO_KEY, ERROR }

data class VirusTotalResult(
    val state: VtCheckState = VtCheckState.IDLE,
    val malicious: Int = 0,
    val suspicious: Int = 0,
    val total: Int = 0,
    val errorResId: Int? = null,
    val tier1Flagged: Boolean = false
) {
    val flagged: Int get() = malicious + suspicious
}

enum class VerdictReason {
    CLOUDFLARE_BLOCKED,
    QUAD9_BLOCKED,
    OPENPHISH_LISTED,
    BLOCKLIST_HIT,
    VIRUSTOTAL_DANGEROUS,
    BRAND_SPOOF,
    HOMOGRAPH_PUNYCODE,
    USERINFO_SPOOF,
    INVISIBLE_CHARS,
    NEW_DOMAIN_UNDER_30D,
    EXECUTABLE_DOWNLOAD,
    VIRUSTOTAL_LOW_CONFIDENCE,
    UNENCRYPTED_HTTP,
    CROSS_DOMAIN_SHORTLINK,
    RAW_IP_PUBLIC,
    RISKY_TLD
}

data class UnifiedVerdict(
    val level: LinkVerdictLevel,
    val reasons: List<VerdictReason>,
    val primaryReason: VerdictReason? = reasons.firstOrNull()
)

/**
 * Pure Kotlin offline domain/URL helpers and deception detector.
 */
object OfflineDeceptionDetector {

    val commonShorteners = setOf(
        "bit.ly", "tinyurl.com", "t.co", "lnkd.in", "rb.gy", "cutt.ly",
        "is.gd", "ow.ly", "shorturl.at", "goo.gl", "amzn.to", "amzn.eu", "t.ly",
        "buff.ly", "rebrand.ly", "s.id", "dlvr.it", "tiny.cc", "v.gd",
        "bit.do", "clck.ru", "aka.ms", "g.co", "x.co", "vk.cc",
        "share.google", "maps.app.goo.gl"
    )

    private val executableExts = mapOf(
        "apk" to "APK File",
        "apks" to "APK File",
        "xapk" to "APK File",
        "aab" to "Android App",
        "exe" to "Windows EXE",
        "msi" to "Installer",
        "bat" to "Batch Script",
        "sh" to "Shell Script",
        "scr" to "Executable",
        "cmd" to "Script",
        "ps1" to "Script",
        "dmg" to "Mac Installer",
        "jar" to "Java App"
    )

    private val otherDownloadExts = mapOf(
        "zip" to "ZIP Archive",
        "rar" to "RAR Archive",
        "7z" to "7z Archive",
        "iso" to "Disk Image",
        "docm" to "Macro Document",
        "xlsm" to "Macro Spreadsheet"
    )

    private val ipv4Regex = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val secondLevelCc = setOf("co", "com", "org", "net", "gov", "edu", "ac", "mil")
    private val multiTenantSuffixes = setOf(
        "pages.dev", "workers.dev", "firebaseapp.com", "web.app", "github.io",
        "gitlab.io", "netlify.app", "vercel.app", "herokuapp.com", "appspot.com",
        "azurewebsites.net", "s3.amazonaws.com", "blogspot.com", "wordpress.com",
        "trycloudflare.com", "ngrok-free.app"
    )

    fun extractRegistrableDomain(rawHost: String): String {
        val host = rawHost.trim().lowercase(Locale.US).trimEnd('.').removePrefix("www.")
        if (host.isEmpty() || isRawIp(host)) return host
        val parts = host.split('.').filter { it.isNotEmpty() }
        if (parts.size <= 2) return host
        val lastTwo = parts.takeLast(2).joinToString(".")
        val lastThree = parts.takeLast(3).joinToString(".")
        return when {
            lastThree in multiTenantSuffixes && parts.size >= 4 -> parts.takeLast(4).joinToString(".")
            lastTwo in multiTenantSuffixes && parts.size >= 3 -> lastThree
            parts.last().length == 2 && parts[parts.size - 2] in secondLevelCc && parts.size >= 3 -> lastThree
            else -> lastTwo
        }
    }

    fun isRawIp(host: String): Boolean {
        val h = host.trim()
        return ipv4Regex.matches(h) || (h.startsWith("[") && h.endsWith("]")) || h.contains(':')
    }

    fun hasPunycodeOrHomograph(host: String): Boolean {
        val h = host.trim().lowercase(Locale.US)
        if (h.isEmpty()) return false
        if (h.startsWith("xn--") || h.contains(".xn--")) return true

        // Check for mixed scripts (e.g., Latin + Cyrillic/Greek) or non-ASCII IDN
        var hasLatin = false
        var hasNonLatinScript = false
        var hasNonAscii = false
        for (ch in h) {
            if (ch.code > 127) {
                hasNonAscii = true
                val script = Character.UnicodeScript.of(ch.code)
                if (script != Character.UnicodeScript.COMMON &&
                    script != Character.UnicodeScript.INHERITED &&
                    script != Character.UnicodeScript.LATIN
                ) {
                    hasNonLatinScript = true
                }
            } else if (ch in 'a'..'z') {
                hasLatin = true
            }
        }
        if (hasLatin && hasNonLatinScript) return true
        if (hasNonAscii) {
            val ascii = runCatching { IDN.toASCII(h) }.getOrNull() ?: return true
            if (ascii.startsWith("xn--") || ascii.contains(".xn--")) return true
        }
        return false
    }

    fun detectDownload(parsed: ParsedUrl): Pair<Boolean, String?> {
        // Check path segment extension
        val lastSeg = parsed.path.substringAfterLast('/', "").substringBefore(';').lowercase(Locale.US)
        val pathExt = lastSeg.substringAfterLast('.', "")
        if (pathExt.isNotEmpty() && lastSeg.contains('.')) {
            executableExts[pathExt]?.let { return true to it }
            otherDownloadExts[pathExt]?.let { return false to it }
        }
        // Also check response-content-disposition query parameter (e.g. GitHub signed releases)
        val params = LinkOptimizer.parseQueryParams(parsed.rebuild())
        val disp = params.firstOrNull {
            it.name.equals("response-content-disposition", ignoreCase = true)
        }?.value?.lowercase(Locale.US)
        if (!disp.isNullOrBlank()) {
            val fileMatch = Regex("filename\\*?=(?:utf-8''|\"?)([^\"\\s;]+)").find(disp)
            val filename = fileMatch?.groupValues?.getOrNull(1).orEmpty()
            val ext = filename.substringAfterLast('.', "")
            if (ext.isNotEmpty() && filename.contains('.')) {
                executableExts[ext]?.let { return true to it }
                otherDownloadExts[ext]?.let { return false to it }
            }
        }
        return false to null
    }

    fun analyze(rawUrl: String): DeceptionReport {
        val hasInvisible = LinkOptimizer.hasInvisibleChars(rawUrl)
        val cleaned = LinkOptimizer.stripInvisibleChars(rawUrl)
        val parsed = LinkOptimizer.parseUrl(cleaned)
        if (parsed == null) {
            return DeceptionReport(
                host = "",
                registrableDomain = "",
                hasInvisibleChars = hasInvisible,
                hasUserInfoSpoof = false,
                hasPunycodeOrHomograph = false,
                isRawIp = false,
                isPrivateOrLocalHost = false,
                isUnencryptedPublicHttp = false,
                isShortener = false,
                isRiskyTld = false,
                isExecutableDownload = false,
                downloadLabel = null,
                impersonatedBrand = null
            )
        }

        val host = parsed.host.lowercase(Locale.US).trimEnd('.')
        val normHost = host.removePrefix("www.")
        val registrable = extractRegistrableDomain(host)
        val rawIp = isRawIp(host)
        val privateOrLocal = LinkOptimizer.isPrivateOrLocalHost(host)
        val unencryptedPublicHttp = parsed.scheme == "http" && !privateOrLocal
        val userInfoSpoof = parsed.userInfo != null
        val punycodeOrHomograph = !rawIp && hasPunycodeOrHomograph(host)
        val shortener = normHost in commonShorteners || registrable in commonShorteners
        val tld = registrable.substringAfterLast('.', "")
        val riskyTld = !rawIp && !privateOrLocal && tld in EntityRegistry.highAbuseTlds
        val (isExec, dlLabel) = detectDownload(parsed)
        val brand = if (rawIp || privateOrLocal) null else BrandImpersonationMatcher.findMatch(
            host, parsed.path, parsed.rawQuery
        )

        return DeceptionReport(
            host = normHost,
            registrableDomain = registrable,
            hasInvisibleChars = hasInvisible,
            hasUserInfoSpoof = userInfoSpoof,
            hasPunycodeOrHomograph = punycodeOrHomograph,
            isRawIp = rawIp,
            isPrivateOrLocalHost = privateOrLocal,
            isUnencryptedPublicHttp = unencryptedPublicHttp,
            isShortener = shortener,
            isRiskyTld = riskyTld,
            isExecutableDownload = isExec,
            downloadLabel = dlLabel,
            impersonatedBrand = brand
        )
    }
}

/**
 * Layer 1: RDAP Domain Age (zero API key, 24h local cache).
 */
interface RdapCache {
    fun get(domain: String, nowMs: Long): RdapResult?
    fun put(domain: String, result: RdapResult, nowMs: Long)
}

class FileRdapCache(private val context: Context) : RdapCache {
    private val ttlMs = 24L * 3600L * 1000L

    private fun prefs() = context.getSharedPreferences("sahl_rdap_cache", Context.MODE_PRIVATE)

    override fun get(domain: String, nowMs: Long): RdapResult? {
        val raw = prefs().getString(domain, null) ?: return null
        val parts = raw.split('|')
        if (parts.size < 3) return null
        val fetchedAt = parts[0].toLongOrNull() ?: return null
        if (nowMs - fetchedAt > ttlMs) return null
        val status = runCatching { RdapStatus.valueOf(parts[1]) }.getOrNull() ?: return null
        val regEpoch = parts[2].toLongOrNull()
        val ageDays = regEpoch?.let {
            ChronoUnit.DAYS.between(Instant.ofEpochMilli(it), Instant.ofEpochMilli(nowMs)).coerceAtLeast(0L)
        }
        return RdapResult(status, regEpoch, ageDays)
    }

    override fun put(domain: String, result: RdapResult, nowMs: Long) {
        if (result.status != RdapStatus.FOUND && result.status != RdapStatus.UNAVAILABLE) return
        val value = "$nowMs|${result.status.name}|${result.registrationEpochMs ?: ""}"
        prefs().edit().putString(domain, value).apply()
    }
}

object RdapClient {
    private val eventObjectRegex = Regex("\\{[^{}]*\"eventAction\"[^{}]*\\}")
    private val actionRegex = Regex("\"eventAction\"\\s*:\\s*\"([^\"]+)\"")
    private val dateRegex = Regex("\"eventDate\"\\s*:\\s*\"([^\"]+)\"")

    /** Pure Kotlin parser for RDAP JSON events array (works on JVM without Android org.json stubs). */
    fun parseRegistrationEpochMs(rdapJson: String): Long? {
        for (match in eventObjectRegex.findAll(rdapJson)) {
            val block = match.value
            val action = actionRegex.find(block)?.groupValues?.getOrNull(1) ?: continue
            if (!action.equals("registration", ignoreCase = true)) continue
            val dateStr = dateRegex.find(block)?.groupValues?.getOrNull(1) ?: continue
            parseIsoDateToEpochMs(dateStr)?.let { return it }
        }
        return null
    }

    fun parseIsoDateToEpochMs(dateStr: String): Long? {
        val trimmed = dateStr.trim()
        runCatching { return Instant.parse(trimmed).toEpochMilli() }
        runCatching { return OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }
        runCatching { return LocalDate.parse(trimmed.take(10)).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
        return null
    }

    suspend fun lookup(
        registrableDomain: String,
        cache: RdapCache? = null,
        nowMs: Long = System.currentTimeMillis(),
        fetcher: (suspend (String) -> String?)? = null
    ): RdapResult {
        val domain = registrableDomain.trim().lowercase(Locale.US)
        if (domain.isEmpty() || OfflineDeceptionDetector.isRawIp(domain) || LinkOptimizer.isPrivateOrLocalHost(domain)) {
            return RdapResult(RdapStatus.SKIPPED)
        }
        cache?.get(domain, nowMs)?.let { return it }

        val url = "https://rdap.org/domain/" + URLEncoder.encode(domain, "UTF-8")
        val body = withTimeoutOrNull(2500L) {
            try { if (fetcher != null) fetcher(url) else defaultFetch(url) } catch (_: Throwable) { null }
        }
        val result = if (body != null) {
            val regEpoch = parseRegistrationEpochMs(body)
            if (regEpoch != null) {
                val ageDays = ChronoUnit.DAYS.between(
                    Instant.ofEpochMilli(regEpoch),
                    Instant.ofEpochMilli(nowMs)
                ).coerceAtLeast(0L)
                RdapResult(RdapStatus.FOUND, regEpoch, ageDays)
            } else {
                RdapResult(RdapStatus.UNAVAILABLE)
            }
        } else {
            RdapResult(RdapStatus.UNAVAILABLE)
        }
        if (body != null) {
            cache?.put(domain, result, nowMs)
        }
        return result
    }

    private suspend fun defaultFetch(url: String): String? = withContext(Dispatchers.IO) {
        var con: HttpURLConnection? = null
        try {
            con = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 2200
                readTimeout = 2200
                setRequestProperty("Accept", "application/rdap+json, application/json")
                setRequestProperty("User-Agent", "SahlLink/1.0")
            }
            if (con.responseCode != 200) return@withContext null
            con.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            try { con?.disconnect() } catch (_: Throwable) {}
        }
    }
}

/**
 * Layer 2: Dual DoH Threat Intel (Cloudflare Security + Quad9 differential check).
 */
object DualDohClient {
    private val statusRegex = Regex("\"Status\"\\s*:\\s*(\\d+)")
    private val answerObjRegex = Regex("\\{[^{}]*\"type\"\\s*:\\s*1[^{}]*\\}")
    private val dataRegex = Regex("\"data\"\\s*:\\s*\"([^\"]+)\"")

    /** Pure Kotlin parser for application/dns-json responses. */
    fun parseDnsJson(json: String): DohResponse? {
        val status = statusRegex.find(json)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return null
        val aRecords = mutableListOf<String>()
        val answerSection = json.substringAfter("\"Answer\"", "")
        if (answerSection.isNotEmpty()) {
            for (match in answerObjRegex.findAll(answerSection)) {
                val ip = dataRegex.find(match.value)?.groupValues?.getOrNull(1)
                if (!ip.isNullOrBlank()) aRecords += ip.trim()
            }
        }
        return DohResponse(status, aRecords)
    }

    fun evaluate(
        cloudflareSecurity: DohResponse?,
        quad9: DohResponse?,
        cloudflareStandard: DohResponse?
    ): DohThreatResult {
        val cfBlocked = cloudflareSecurity != null && cloudflareSecurity.aRecords.any { it == "0.0.0.0" }
        val q9Blocked = quad9 != null && quad9.status == 3 && (cloudflareStandard?.hasValidARecord == true)
        return DohThreatResult(
            state = CheckState.DONE,
            cloudflareBlocked = cfBlocked,
            quad9Blocked = q9Blocked,
            cloudflareChecked = cloudflareSecurity != null,
            quad9Checked = quad9 != null && cloudflareStandard != null
        )
    }

    suspend fun checkHost(
        rawHost: String,
        fetcher: (suspend (String) -> String?)? = null
    ): DohThreatResult {
        val host = rawHost.trim().lowercase(Locale.US).trimEnd('.')
        if (host.isEmpty() || OfflineDeceptionDetector.isRawIp(host) || LinkOptimizer.isPrivateOrLocalHost(host)) {
            return DohThreatResult(state = CheckState.DONE)
        }
        val asciiHost = runCatching { IDN.toASCII(host) }.getOrDefault(host)
        val encoded = URLEncoder.encode(asciiHost, "UTF-8")

        return coroutineScope {
            val cfSecDef = async {
                withTimeoutOrNull(2300L) {
                    val u = "https://security.cloudflare-dns.com/dns-query?name=$encoded&type=A"
                    (if (fetcher != null) fetcher(u) else defaultDohFetch(u))?.let(::parseDnsJson)
                }
            }
            val quad9Def = async {
                withTimeoutOrNull(2300L) {
                    val u = "https://dns.quad9.net/dns-query?name=$encoded&type=A"
                    (if (fetcher != null) fetcher(u) else defaultDohFetch(u))?.let(::parseDnsJson)
                }
            }
            val cfStdDef = async {
                withTimeoutOrNull(2300L) {
                    val u = "https://cloudflare-dns.com/dns-query?name=$encoded&type=A"
                    (if (fetcher != null) fetcher(u) else defaultDohFetch(u))?.let(::parseDnsJson)
                }
            }
            evaluate(cfSecDef.await(), quad9Def.await(), cfStdDef.await())
        }
    }

    private suspend fun defaultDohFetch(url: String): String? = withContext(Dispatchers.IO) {
        var con: HttpURLConnection? = null
        try {
            con = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 2000
                readTimeout = 2000
                setRequestProperty("Accept", "application/dns-json")
                setRequestProperty("User-Agent", "SahlLink/1.0")
            }
            if (con.responseCode != 200) return@withContext null
            con.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            try { con?.disconnect() } catch (_: Throwable) {}
        }
    }
}

/**
 * Layer 3: Cached OpenPhish Community Feed (<1 ms offline exact lookup, refreshed lazily at most once per 12h).
 */
object OpenPhishStore {
    const val PRIMARY_FEED = "https://openphish.com/feed.txt"
    const val FALLBACK_FEED = "https://raw.githubusercontent.com/openphish/public_feed/refs/heads/main/feed.txt"
    private const val REFRESH_INTERVAL_MS = 12L * 3600L * 1000L

    @Volatile
    private var cachedUrls: Set<String>? = null

    fun normalizeForLookup(url: String): String {
        val cleaned = LinkOptimizer.stripInvisibleChars(url.trim())
        val parsed = LinkOptimizer.parseUrl(cleaned) ?: return cleaned.lowercase(Locale.US).trimEnd('/')
        val normPath = parsed.path.trimEnd('/')
        return buildString {
            append(parsed.scheme.lowercase(Locale.US)).append("://")
            append(parsed.host.lowercase(Locale.US))
            if (!parsed.port.isNullOrEmpty()) append(':').append(parsed.port)
            append(normPath)
            if (!parsed.rawQuery.isNullOrEmpty()) append('?').append(parsed.rawQuery)
        }
    }

    fun parseFeedLines(text: String): Set<String> {
        val set = HashSet<String>(4096)
        text.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
                set.add(normalizeForLookup(trimmed))
            }
        }
        return set
    }

    fun containsInSet(url: String, feedSet: Set<String>): Boolean {
        if (feedSet.isEmpty()) return false
        return normalizeForLookup(url) in feedSet
    }

    private fun cacheFile(context: Context): File {
        val dir = File(context.filesDir, "security")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "openphish_feed.txt")
    }

    fun loadCached(context: Context): Set<String> {
        cachedUrls?.let { return it }
        val file = cacheFile(context)
        if (!file.exists()) {
            cachedUrls = emptySet()
            return emptySet()
        }
        val parsed = runCatching { parseFeedLines(file.readText(Charsets.UTF_8)) }.getOrDefault(emptySet())
        cachedUrls = parsed
        return parsed
    }

    fun isListedOffline(context: Context, url: String): Boolean {
        return containsInSet(url, loadCached(context))
    }

    fun cachedCount(context: Context): Int = loadCached(context).size

    fun lastSyncMs(context: Context): Long =
        Tools.prefs(context).getLong("openphish_last_sync", 0L)

    suspend fun ensureFreshAndCheck(
        context: Context,
        url: String,
        force: Boolean = false
    ): Boolean {
        val existing = loadCached(context)
        if (containsInSet(url, existing)) return true

        val now = System.currentTimeMillis()
        val last = lastSyncMs(context)
        if (force || existing.isEmpty() || now - last >= REFRESH_INTERVAL_MS) {
            withTimeoutOrNull(2500L) {
                refreshFeed(context)
            }
        }
        return containsInSet(url, loadCached(context))
    }

    suspend fun refreshFeed(context: Context): Int = withContext(Dispatchers.IO) {
        val raw = fetchFeedText(PRIMARY_FEED) ?: fetchFeedText(FALLBACK_FEED) ?: return@withContext cachedCount(context)
        val parsed = parseFeedLines(raw)
        if (parsed.isNotEmpty()) {
            runCatching {
                val file = cacheFile(context)
                val tmp = File(file.parentFile, "openphish_feed.tmp")
                tmp.writeText(raw, Charsets.UTF_8)
                if (file.exists()) file.delete()
                tmp.renameTo(file)
            }
            cachedUrls = parsed
            Tools.prefs(context).edit().putLong("openphish_last_sync", System.currentTimeMillis()).apply()
        }
        parsed.size
    }

    private fun fetchFeedText(feedUrl: String): String? {
        var con: HttpURLConnection? = null
        return try {
            con = (URL(feedUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 2200
                readTimeout = 2200
                setRequestProperty("User-Agent", "SahlLink/1.0")
            }
            if (con.responseCode != 200) return null
            val sb = StringBuilder()
            var bytes = 0
            BufferedReader(InputStreamReader(con.inputStream, Charsets.UTF_8)).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    bytes += line.length + 1
                    if (bytes > 5_000_000) break
                    sb.append(line).append('\n')
                }
            }
            sb.toString()
        } catch (_: Throwable) {
            null
        } finally {
            try { con?.disconnect() } catch (_: Throwable) {}
        }
    }
}

/**
 * Layer 4: Safe Redirect Chain Unwrapper (up to 5 hops via HEAD, no cookies, 2s timeout/hop, http(s) only).
 */
object RedirectUnwrapper {
    private const val MAX_HOPS = 5

    suspend fun unwrap(
        startUrl: String,
        onlyIfShortener: Boolean = false,
        hopFetcher: (suspend (String) -> String?)? = null
    ): RedirectResult {
        val cleaned = LinkOptimizer.stripInvisibleChars(startUrl)
        val startParsed = LinkOptimizer.parseUrl(cleaned) ?: return RedirectResult(CheckState.DONE, listOf(cleaned))
        val startDomain = OfflineDeceptionDetector.extractRegistrableDomain(startParsed.host)
        val isShortener = startParsed.host.lowercase(Locale.US).removePrefix("www.") in OfflineDeceptionDetector.commonShorteners ||
            startDomain in OfflineDeceptionDetector.commonShorteners

        if (onlyIfShortener && !isShortener) {
            return RedirectResult(CheckState.DONE, listOf(cleaned), isCrossDomainShortlinkRedirect = false)
        }

        val hops = mutableListOf(cleaned)
        var current = cleaned
        for (i in 0 until MAX_HOPS) {
            val parsed = LinkOptimizer.parseUrl(current) ?: break
            if (LinkOptimizer.isPrivateOrLocalHost(parsed.host)) break
            val loc = withTimeoutOrNull(2100L) {
                try { if (hopFetcher != null) hopFetcher(current) else defaultFetchLocation(current) } catch (_: Throwable) { null }
            } ?: break
            val nextUrl = runCatching { URL(URL(current), loc).toString() }.getOrNull() ?: break
            val nextParsed = LinkOptimizer.parseUrl(nextUrl) ?: break
            if (nextParsed.scheme != "http" && nextParsed.scheme != "https") break
            if (LinkOptimizer.isPrivateOrLocalHost(nextParsed.host)) break
            if (nextUrl in hops) break
            hops += nextUrl
            current = nextUrl
        }

        val finalParsed = LinkOptimizer.parseUrl(hops.last())
        val finalDomain = finalParsed?.let { OfflineDeceptionDetector.extractRegistrableDomain(it.host) }.orEmpty()
        val crossDomainShortlink = isShortener && (hops.size > 1 && finalDomain != startDomain)

        return RedirectResult(
            state = CheckState.DONE,
            hops = hops,
            isCrossDomainShortlinkRedirect = crossDomainShortlink
        )
    }

    private suspend fun defaultFetchLocation(url: String): String? = withContext(Dispatchers.IO) {
        val parsed = LinkOptimizer.parseUrl(url) ?: return@withContext null
        if (isPrivateAddress(parsed.host)) return@withContext null
        var con: HttpURLConnection? = null
        try {
            con = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = false
                connectTimeout = 2000
                readTimeout = 2000
                useCaches = false
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            var code = con.responseCode
            if (code == 405) {
                con.disconnect()
                con = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = 2000
                    readTimeout = 2000
                    useCaches = false
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                    setRequestProperty("Range", "bytes=0-0")
                }
                code = con.responseCode
            }
            if (code in 300..399) con.getHeaderField("Location")?.takeIf { it.isNotBlank() } else null
        } catch (_: Throwable) {
            null
        } finally {
            try { con?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun isPrivateAddress(host: String): Boolean = LinkOptimizer.isPrivateOrLocalAddress(host)
}

/**
 * Unified verdict precedence. VirusTotal consensus is evaluated with independent evidence.
 */
object UnifiedVerdictEngine {
    private val reputableDomains = setOf(
        "google.com", "youtube.com", "github.com", "githubusercontent.com", "microsoft.com",
        "live.com", "apple.com", "icloud.com", "amazon.com", "cloudflare.com",
        "wikipedia.org", "mozilla.org", "android.com", "whatsapp.com", "facebook.com",
        "instagram.com", "linkedin.com", "paypal.com", "netflix.com", "qatarairways.com"
    )

    fun isEstablishedDomain(domain: String, rdap: RdapResult, trustedDomain: Boolean = false): Boolean {
        val normalized = domain.trim().lowercase(Locale.US).removePrefix("www.")
        return trustedDomain || (rdap.status == RdapStatus.FOUND && (rdap.ageDays ?: 0L) >= 90L) ||
            reputableDomains.any { normalized == it || normalized.endsWith(".$it") }
    }

    fun evaluate(
        deception: DeceptionReport,
        redirect: RedirectResult,
        rdap: RdapResult,
        doh: DohThreatResult,
        openPhishHit: Boolean,
        hashBlocklistHit: Boolean = false,
        virusTotal: VirusTotalResult? = null,
        trustedDomain: Boolean = false,
        openPhishDone: Boolean = true
    ): UnifiedVerdict {
        val dangerousReasons = mutableListOf<VerdictReason>()
        if (doh.cloudflareBlocked) dangerousReasons += VerdictReason.CLOUDFLARE_BLOCKED
        if (doh.quad9Blocked) dangerousReasons += VerdictReason.QUAD9_BLOCKED
        if (openPhishHit) dangerousReasons += VerdictReason.OPENPHISH_LISTED
        if (hashBlocklistHit) dangerousReasons += VerdictReason.BLOCKLIST_HIT
        if (deception.impersonatedBrand != null) dangerousReasons += VerdictReason.BRAND_SPOOF
        if (deception.hasPunycodeOrHomograph) dangerousReasons += VerdictReason.HOMOGRAPH_PUNYCODE
        if (deception.hasUserInfoSpoof) dangerousReasons += VerdictReason.USERINFO_SPOOF
        if (deception.hasInvisibleChars) dangerousReasons += VerdictReason.INVISIBLE_CHARS

        val cautionReasons = mutableListOf<VerdictReason>()
        if (rdap.isNewDomain) cautionReasons += VerdictReason.NEW_DOMAIN_UNDER_30D
        if (deception.isExecutableDownload) cautionReasons += VerdictReason.EXECUTABLE_DOWNLOAD
        if (deception.isUnencryptedPublicHttp) cautionReasons += VerdictReason.UNENCRYPTED_HTTP
        if (redirect.isCrossDomainShortlinkRedirect || deception.isShortener) cautionReasons += VerdictReason.CROSS_DOMAIN_SHORTLINK
        if (deception.isRawIp && !deception.isPrivateOrLocalHost) cautionReasons += VerdictReason.RAW_IP_PUBLIC
        if (deception.isRiskyTld) cautionReasons += VerdictReason.RISKY_TLD

        val vt = virusTotal?.takeIf { it.state == VtCheckState.DONE }
        val trustedVtNoise = trustedDomain && vt != null && vt.flagged in 1..4
        val independentFeedsClean = doh.state == CheckState.DONE &&
            doh.cloudflareChecked && doh.quad9Checked && openPhishDone &&
            !doh.cloudflareBlocked && !doh.quad9Blocked && !openPhishHit && !hashBlocklistHit
        if (vt != null && !trustedVtNoise) {
            when {
                vt.flagged >= 3 -> dangerousReasons += VerdictReason.VIRUSTOTAL_DANGEROUS
                vt.flagged == 2 && vt.tier1Flagged -> dangerousReasons += VerdictReason.VIRUSTOTAL_DANGEROUS
                vt.flagged == 2 -> cautionReasons += VerdictReason.VIRUSTOTAL_LOW_CONFIDENCE
                vt.flagged == 1 && (rdap.isNewDomain || dangerousReasons.isNotEmpty() || cautionReasons.isNotEmpty() || !independentFeedsClean) ->
                    cautionReasons += VerdictReason.VIRUSTOTAL_LOW_CONFIDENCE
            }
        }
        return when {
            dangerousReasons.isNotEmpty() -> UnifiedVerdict(LinkVerdictLevel.DANGEROUS, dangerousReasons + cautionReasons)
            cautionReasons.isNotEmpty() -> UnifiedVerdict(LinkVerdictLevel.CAUTION, cautionReasons)
            else -> UnifiedVerdict(LinkVerdictLevel.SAFE, emptyList())
        }
    }

    fun urlScanPreviewUrl(host: String): String {
        val cleanHost = host.trim().lowercase(Locale.US).removePrefix("www.")
        return "https://urlscan.io/search/#domain:" + URLEncoder.encode(cleanHost, "UTF-8")
    }
}

/**
 * Lightweight link inspection history store (last 25 URLs).
 */
data class LinkHistoryEntry(
    val url: String,
    val domain: String,
    val level: LinkVerdictLevel,
    val timestampMs: Long
)

object LinkHistoryStore {
    private const val PREF_KEY = "sahl_link_history_v1"
    private const val MAX_ITEMS = 25

    fun list(context: Context): List<LinkHistoryEntry> {
        val raw = Tools.prefs(context).getString(PREF_KEY, "") ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 4) return@mapNotNull null
            val ts = parts[0].toLongOrNull() ?: return@mapNotNull null
            val level = runCatching { LinkVerdictLevel.valueOf(parts[1]) }.getOrDefault(LinkVerdictLevel.SAFE)
            LinkHistoryEntry(url = parts[3], domain = parts[2], level = level, timestampMs = ts)
        }.toList()
    }

    fun record(context: Context, url: String, domain: String, level: LinkVerdictLevel) {
        val cleanUrl = url.replace("\t", " ").replace("\n", "")
        val cleanDomain = domain.replace("\t", " ").replace("\n", "")
        val existing = list(context).filterNot { it.url == cleanUrl }
        val updated = (listOf(LinkHistoryEntry(cleanUrl, cleanDomain, level, System.currentTimeMillis())) + existing)
            .take(MAX_ITEMS)
        val serialized = updated.joinToString("\n") {
            "${it.timestampMs}\t${it.level.name}\t${it.domain}\t${it.url}"
        }
        Tools.prefs(context).edit().putString(PREF_KEY, serialized).apply()
    }

    fun clear(context: Context) {
        Tools.prefs(context).edit().remove(PREF_KEY).apply()
    }
}
