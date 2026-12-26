package com.sahl.tools

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.Locale

enum class RiskLevel { TRUSTED, SAFE, CAUTION, HIGH_RISK }

data class RiskSignal(
    val code: String,
    val weight: Int,
    val titleEn: String,
    val titleAr: String
) {
    fun title(c: Context): String {
        val isAr = c.resources.configuration.locales[0].language == "ar"
        return if (isAr) titleAr else titleEn
    }
}

data class ProtectedEntity(
    val id: String,
    val displayName: String,
    val keywords: List<String>,
    val officialDomains: Set<String>,
    val expectedCountryCode: String? = "+974"
)

object EntityRegistry {
    val entities = listOf(
        ProtectedEntity(
            id = "qatar_post",
            displayName = "Qatar Post",
            keywords = listOf("qatarpost", "qpost", "قطر بوست", "بريد قطر"),
            officialDomains = setOf("qatarpost.qa")
        ),
        ProtectedEntity(
            id = "qatar_customs",
            displayName = "Qatar Customs",
            keywords = listOf("customs", "الجمارك", "الهيئة العامة للجمارك", "الحجز الجمركي"),
            officialDomains = setOf("customs.gov.qa")
        ),
        ProtectedEntity(
            id = "moi_metrash",
            displayName = "MOI / Metrash",
            keywords = listOf("metrash", "مطراش", "وزارة الداخلية", "moi-qa"),
            officialDomains = setOf("moi.gov.qa", "hukoomi.gov.qa")
        ),
        ProtectedEntity(
            id = "qatar_banks",
            displayName = "Qatar Bank",
            keywords = listOf("qnb", "cbq", "qib", "qibk", "dib", "adcb", "dukhanbank", "masraf", "بنك قطر", "التجاري", "المصرف"),
            officialDomains = setOf("qnb.com", "cbq.qa", "qib.com.qa", "dukhanbank.com", "alrayan.com", "dib.ae", "adcb.com")
        ),
        ProtectedEntity(
            id = "qatar_telecom",
            displayName = "Ooredoo / Vodafone QA",
            keywords = listOf("ooredoo", "vodafone", "أوريدو", "فودافون"),
            officialDomains = setOf("ooredoo.qa", "vodafone.qa")
        ),
        ProtectedEntity(
            id = "couriers",
            displayName = "Courier / Delivery",
            keywords = listOf("aramex", "dhl", "fedex", "ups", "أرامكس"),
            officialDomains = setOf("aramex.com", "dhl.com", "fedex.com", "ups.com"),
            expectedCountryCode = null
        )
    )

    val knownShorteners = setOf(
        "bit.ly", "tinyurl.com", "t.co", "goo.gl", "ow.ly", "is.gd",
        "buff.ly", "rb.gy", "cutt.ly", "rebrand.ly", "shorturl.at", "s.id"
    )

    val highAbuseTlds = setOf(
        "top", "xyz", "icu", "buzz", "click", "link", "cc",
        "gq", "tk", "ml", "cf", "ga", "cfd", "sbs", "vip", "shop", "online"
    )
}



enum class VirusTotalSeverity { CLEAN, LOW_CONFIDENCE, DANGEROUS }

object SafetyMessagePolicy {
    fun virusTotalSeverity(flagCount: Int, tier1Flagged: Boolean = false): VirusTotalSeverity = when {
        flagCount <= 0 -> VirusTotalSeverity.CLEAN
        flagCount >= 3 || (flagCount >= 2 && tier1Flagged) -> VirusTotalSeverity.DANGEROUS
        else -> VirusTotalSeverity.LOW_CONFIDENCE
    }

    /** A positive clean message requires a completed, zero-flag VT result as well as no other warnings. */
    fun canShowNoWarningSigns(
        urlWarningsPresent: Boolean,
        downloadWarningPresent: Boolean,
        virusTotalFlagCount: Int?,
        confirmedThreat: Boolean = false
    ): Boolean = !urlWarningsPresent && !downloadWarningPresent &&
        virusTotalFlagCount == 0 && !confirmedThreat
}

/**
 * Scans only meaningful URL text. Query values are allow-listed so opaque signed
 * download parameters (including GitHub/Azure/S3 signatures) are never inspected.
 */
object BrandImpersonationMatcher {
    private val readableQueryKeys = setOf("redirect", "next", "url", "brand")
    private val opaqueQueryKeys = setOf(
        "sig", "jwt", "token", "signature", "se", "sp", "sv", "sr", "skt", "ske",
        "sks", "skv", "sktid", "skoid", "x-amz-signature", "x-amz-credential",
        "x-amz-security-token"
    )
    private val filenameSuffix = Regex("""(?i)\.[a-z0-9]{2,8}$""")
    private val jwtShape = Regex("""^[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}$""")

    fun findMatch(
        host: String,
        path: String?,
        rawQuery: String?,
        entities: List<ProtectedEntity> = EntityRegistry.entities
    ): ProtectedEntity? {
        val normalizedHost = host.lowercase(Locale.US).trimEnd('.').removePrefix("www.")
        val hostText = normalizedHost
        val pathText = path.orEmpty().split('/').filter { it.isNotBlank() && !filenameSuffix.containsMatchIn(it) }
        val queryText = readableQueryValues(rawQuery)
        val candidates = listOf(hostText) + pathText + queryText
        return entities.firstOrNull { entity ->
            val official = entity.officialDomains.any { domain ->
                normalizedHost == domain || normalizedHost.endsWith(".$domain")
            }
            !official && entity.keywords.any { keyword ->
                candidates.any { candidate -> containsWholeKeyword(candidate, keyword) }
            }
        }
    }

    private fun readableQueryValues(rawQuery: String?): List<String> {
        if (rawQuery.isNullOrBlank()) return emptyList()
        return rawQuery.split('&').mapNotNull { pair ->
            val key = runCatching {
                java.net.URLDecoder.decode(pair.substringBefore('=').replace("+", "%2B"), "UTF-8")
            }.getOrDefault(pair.substringBefore('=')).lowercase(Locale.US)
            if (key in opaqueQueryKeys || key !in readableQueryKeys) return@mapNotNull null
            val rawValue = pair.substringAfter('=', "")
            val value = runCatching { java.net.URLDecoder.decode(rawValue, "UTF-8") }.getOrDefault(rawValue)
            value.takeIf { it.isNotBlank() && !looksOpaque(it) }
        }
    }

    private fun looksOpaque(value: String): Boolean {
        if (jwtShape.matches(value)) return true
        if (value.length < 32) return false
        val alphabet = value.toSet().size
        val alphanumeric = value.count { it.isLetterOrDigit() || it == '-' || it == '_' || it == '+' || it == '/' }
        return alphanumeric.toDouble() / value.length >= 0.9 && alphabet >= 18
    }

    private fun containsWholeKeyword(candidate: String, keyword: String): Boolean {
        val pattern = Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(keyword.lowercase(Locale.US)) +
            "(?![\\p{L}\\p{N}])")
        return pattern.containsMatchIn(candidate.lowercase(Locale.US))
    }
}

/**
 * Memory-mapped O(log n) 64-bit SHA-256 prefix lookup over `filesDir/security/blocklist.bin`.
 */
object HashBlocklistStore {
    private val seedDomains = setOf(
        "qpost-qa-delivery.top",
        "qatarpost-track.xyz",
        "metrash2-qa.top",
        "customs-qa-fee.xyz"
    )

    private fun blockFile(c: Context): File {
        val dir = File(c.filesDir, "security")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "blocklist.bin")
    }

    fun hash64(domain: String): Long {
        val norm = domain.trim().lowercase(Locale.US).removePrefix("www.").trimEnd('.')
        val digest = MessageDigest.getInstance("SHA-256").digest(norm.toByteArray(Charsets.UTF_8))
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (digest[i].toLong() and 0xFFL)
        }
        return v
    }

    private val lock = Any()
    @Volatile private var cachedHashes: LongArray? = null
    @Volatile private var cachedLastMod: Long = -1L

    private fun loadSortedHashes(c: Context): LongArray {
        val file = blockFile(c)
        if (!file.exists() || file.length() < 8L) return LongArray(0)
        val mod = file.lastModified()
        cachedHashes?.let { arr -> if (cachedLastMod == mod) return arr }
        return synchronized(lock) {
            cachedHashes?.let { arr -> if (cachedLastMod == mod) return@synchronized arr }
            val loaded = try {
                val n = (file.length() / 8L).toInt().coerceAtMost(2_000_000)
                val arr = LongArray(n)
                java.io.DataInputStream(file.inputStream().buffered()).use { inp ->
                    for (i in 0 until n) arr[i] = inp.readLong()
                }
                arr
            } catch (_: Throwable) {
                LongArray(0)
            }
            cachedHashes = loaded
            cachedLastMod = mod
            loaded
        }
    }

    fun contains(c: Context, domain: String): Boolean {
        val norm = domain.trim().lowercase(Locale.US).removePrefix("www.").trimEnd('.')
        if (norm.isEmpty()) return false
        if (norm in seedDomains) return true
        val arr = loadSortedHashes(c)
        if (arr.isEmpty()) return false
        val target = hash64(norm)
        var lo = 0
        var hi = arr.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = java.lang.Long.compareUnsigned(arr[mid], target)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid - 1
                else -> return true
            }
        }
        return false
    }

    fun writeSorted(c: Context, rawHashes: LongArray) {
        // Unsigned sort using signed-flip trick: xor Long.MIN_VALUE, sort, xor back
        val flipped = LongArray(rawHashes.size) { rawHashes[it] xor Long.MIN_VALUE }
        java.util.Arrays.sort(flipped)
        val tmp = File(blockFile(c).parentFile, "blocklist.tmp")
        var uniqueCount = 0
        DataOutputStream(tmp.outputStream().buffered()).use { out ->
            var prev = 0L
            var hasPrev = false
            for (f in flipped) {
                val orig = f xor Long.MIN_VALUE
                if (!hasPrev || orig != prev) {
                    out.writeLong(orig)
                    prev = orig
                    hasPrev = true
                    uniqueCount++
                }
            }
        }
        synchronized(lock) {
            val dest = blockFile(c)
            if (dest.exists()) dest.delete()
            tmp.renameTo(dest)
            cachedHashes = null
            cachedLastMod = -1L
        }
        Tools.prefs(c).edit()
            .putInt("sg_block_count", uniqueCount)
            .putLong("sg_block_sync", System.currentTimeMillis())
            .apply()
    }

    fun count(c: Context): Int = Tools.prefs(c).getInt("sg_block_count", seedDomains.size)
    fun lastSyncMs(c: Context): Long = Tools.prefs(c).getLong("sg_block_sync", 0L)
}

object ThreatFeedSync {
    private const val REQ_SYNC = 4201
    private val feeds = listOf(
        "https://raw.githubusercontent.com/mitchellkrogza/Phishing.Database/master/phishing-domains-ACTIVE.txt",
        "https://openphish.com/feed.txt",
        "https://urlhaus.abuse.ch/downloads/hostfile/"
    )

    fun ensureScheduled(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            c, REQ_SYNC,
            Intent(c, ThreatFeedReceiver::class.java).setAction("com.sahl.tools.ACTION_THREAT_SYNC"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
        )
        if (pi != null) return
        val next = PendingIntent.getBroadcast(
            c, REQ_SYNC,
            Intent(c, ThreatFeedReceiver::class.java).setAction("com.sahl.tools.ACTION_THREAT_SYNC"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        am.setInexactRepeating(
            AlarmManager.RTC_WAKEUP,
            System.currentTimeMillis() + 60_000L,
            AlarmManager.INTERVAL_DAY,
            next
        )
    }

    private fun isUnmeteredWifi(c: Context): Boolean = try {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    } catch (_: Throwable) {
        false
    }

    fun sync(c: Context, manual: Boolean = false): Int {
        if (!manual && !isUnmeteredWifi(c)) return HashBlocklistStore.count(c)
        val hashes = ArrayList<Long>(100_000)
        for (feedUrl in feeds) {
            try {
                val con = (URL(feedUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 15_000
                    setRequestProperty("User-Agent", "SahlTools/1.0")
                }
                if (con.responseCode != 200) {
                    con.disconnect()
                    continue
                }
                var bytesRead = 0L
                BufferedReader(InputStreamReader(con.inputStream, Charsets.UTF_8)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        bytesRead += line.length + 1
                        if (bytesRead > 15_000_000L) break
                        val domain = extractDomainFromFeedLine(line) ?: continue
                        hashes.add(HashBlocklistStore.hash64(domain))
                    }
                }
                con.disconnect()
            } catch (_: Throwable) {
                // Keep going with other feeds
            }
        }
        if (hashes.isNotEmpty()) {
            HashBlocklistStore.writeSorted(c, hashes.toLongArray())
        }
        return HashBlocklistStore.count(c)
    }

    private fun extractDomainFromFeedLine(raw: String): String? {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return null
        val token = when {
            line.startsWith("0.0.0.0 ") || line.startsWith("127.0.0.1 ") ->
                line.substringAfter(' ').trim().substringBefore('#').trim()
            line.startsWith("http://") || line.startsWith("https://") ->
                runCatching { Uri.parse(line).host }.getOrNull() ?: ""
            else -> line.substringBefore('/').substringBefore(' ')
        }.lowercase(Locale.US).removePrefix("www.").trimEnd('.')
        if (token.isEmpty() || !token.contains('.') || token == "localhost") return null
        if (Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(token)) return null
        return token
    }
}

/**
 * Privacy-first redirect unshortener: loop-capped HEAD (Range fallback on 405), no cookies, blocks private IPs.
 */
object SafeUnshortener {
    private const val MAX_HOPS = 5

    fun resolve(startUrl: String): List<String> {
        val hops = ArrayList<String>()
        var current = startUrl
        hops.add(current)
        for (i in 0 until MAX_HOPS) {
            val uri = runCatching { Uri.parse(current) }.getOrNull() ?: break
            val scheme = uri.scheme?.lowercase(Locale.US) ?: break
            if (scheme != "http" && scheme != "https") break
            val host = uri.host ?: break
            if (isPrivateOrLoopback(host)) break

            val next = fetchRedirectLocation(current) ?: break
            val resolvedNext = runCatching { URL(URL(current), next).toString() }.getOrNull() ?: break
            val nextParsed = LinkOptimizer.parseUrl(resolvedNext) ?: break
            if (nextParsed.scheme != "http" && nextParsed.scheme != "https") break
            if (LinkOptimizer.isPrivateOrLocalHost(nextParsed.host)) break
            if (resolvedNext in hops) break
            hops.add(resolvedNext)
            current = resolvedNext
        }
        return hops
    }

    private fun fetchRedirectLocation(url: String): String? {
        var con: HttpURLConnection? = null
        return try {
            con = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = false
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            var code = con.responseCode
            if (code == 405) {
                con.disconnect()
                con = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = 4000
                    readTimeout = 4000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                    setRequestProperty("Range", "bytes=0-0")
                }
                code = con.responseCode
            }
            val loc = if (code in 300..399) con.getHeaderField("Location") else null
            loc?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        } finally {
            try { con?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun isPrivateOrLoopback(host: String): Boolean = LinkOptimizer.isPrivateOrLocalAddress(host)
}

data class UrlRiskReport(
    val originalUrl: String,
    val resolvedUrl: String,
    val cleanedUrl: String,
    val registrableDomain: String,
    val score: Int,
    val level: RiskLevel,
    val signals: List<RiskSignal>,
    val matchedEntity: String? = null,
    val isShortener: Boolean = false
)

class UrlRiskAnalyzer(private val context: Context) {
    fun analyze(
        originalUrl: String,
        resolvedUrl: String = originalUrl,
        cleanedUrl: String = resolvedUrl
    ): UrlRiskReport {
        val uri = runCatching { Uri.parse(resolvedUrl) }.getOrNull()
        val rawHost = uri?.host?.lowercase(Locale.US)?.trimEnd('.') ?: ""
        val host = rawHost.removePrefix("www.")
        val registrableDomain = extractRegistrableDomain(host)
        val signals = mutableListOf<RiskSignal>()
        var matchedEntity: String? = null

        val trustedOwner = EntityRegistry.entities.firstOrNull { entity ->
            entity.officialDomains.any { registrableDomain == it }
        }
        if (trustedOwner != null && uri?.scheme == "https" && uri.userInfo.isNullOrEmpty()) {
            return UrlRiskReport(
                originalUrl, resolvedUrl, cleanedUrl, registrableDomain,
                score = 0, level = RiskLevel.TRUSTED, signals = emptyList(),
                matchedEntity = trustedOwner.displayName
            )
        }

        if (HashBlocklistStore.contains(context, host) || HashBlocklistStore.contains(context, registrableDomain)) {
            signals += RiskSignal("BLOCKLIST_HIT", 100, "Known phishing domain", "نطاق تصيّد معروف")
        }

        for (entity in EntityRegistry.entities) {
            val impersonated = BrandImpersonationMatcher.findMatch(
                host, uri?.path, uri?.encodedQuery, listOf(entity)
            ) != null
            if (impersonated && registrableDomain !in entity.officialDomains) {
                matchedEntity = entity.displayName
                signals += RiskSignal(
                    "BRAND_SPOOF", 65,
                    "Mentions ${entity.displayName} on unofficial domain ($registrableDomain)",
                    "ينتحل صفة ${entity.displayName} عبر نطاق غير رسمي ($registrableDomain)"
                )
                break
            }
        }

        if (uri?.scheme == "http") {
            signals += RiskSignal("INSECURE_HTTP", 20, "Unencrypted HTTP connection", "اتصال غير مشفّر (HTTP)")
        }
        if (!uri?.userInfo.isNullOrEmpty()) {
            signals += RiskSignal("AT_SYMBOL_SPOOF", 60, "Contains '@' credential redirect trick", "يحتوي على خدعة الرمز @")
        }
        if (host.startsWith("xn--") || host.contains(".xn--")) {
            signals += RiskSignal("PUNYCODE", 50, "Internationalized domain (possible homograph)", "نطاق مموّه بأحرف مشابهة (Punycode)")
        }
        if (isIpAddress(host)) {
            signals += RiskSignal("RAW_IP", 55, "Uses raw IP address instead of domain", "يستخدم عنوان IP مباشر بدلاً من نطاق")
        }
        val tld = registrableDomain.substringAfterLast('.', "")
        if (tld in EntityRegistry.highAbuseTlds) {
            signals += RiskSignal("RISKY_TLD", 20, "High-abuse TLD (.$tld)", "امتداد نطاق شائع في الاحتيال (.$tld)")
        }
        if (host.count { it == '.' } >= 4) {
            signals += RiskSignal("DEEP_SUBDOMAIN", 25, "Excessive nested subdomains", "نطاقات فرعية متعددة بشكل مريب")
        }
        val downloadExtension = uri?.lastPathSegment?.substringAfterLast('.', "")?.lowercase(Locale.US)
        if (downloadExtension in setOf("apk", "apks", "xapk", "aab", "exe", "msi", "bat", "scr", "jar", "dmg", "iso")) {
            // A download is a caution signal, not proof that the file is malicious.
            signals += RiskSignal("DIRECT_DOWNLOAD", 20, "Direct file download", "رابط تحميل ملف مباشر")
        }

        val isShortener = registrableDomain in EntityRegistry.knownShorteners
        if (isShortener && originalUrl == resolvedUrl) {
            signals += RiskSignal("UNEXPANDED_SHORTENER", 30, "Hidden destination (shortened link)", "رابط مختصر يخفي الوجهة الحقيقية")
        }

        val totalScore = signals.sumOf { it.weight }.coerceAtMost(100)
        val level = when {
            totalScore >= 60 -> RiskLevel.HIGH_RISK
            totalScore >= 25 -> RiskLevel.CAUTION
            else -> RiskLevel.SAFE
        }

        return UrlRiskReport(
            originalUrl, resolvedUrl, cleanedUrl, registrableDomain,
            totalScore, level, signals, matchedEntity, isShortener
        )
    }

    private fun extractRegistrableDomain(host: String): String {
        val parts = host.split('.')
        if (parts.size <= 2) return host
        val secondLevel = setOf("gov", "com", "org", "net", "edu", "co", "ac")
        return if (parts.last().length == 2 && parts[parts.size - 2] in secondLevel && parts.size >= 3) {
            parts.takeLast(3).joinToString(".")
        } else {
            parts.takeLast(2).joinToString(".")
        }
    }

    private fun isIpAddress(host: String): Boolean =
        Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(host) || host.startsWith("[")
}
