package com.sahl.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale

enum class FixType {
    CLEAN_DECEPTION,
    UNWRAP_REDIRECT,
    UPGRADE_HTTPS,
    STRIP_TRACKERS
}

data class RecommendedFix(
    val type: FixType,
    val detailCount: Int = 1
)

data class RecommendedActionsPlan(
    val originalUrl: String,
    val hardenedUrl: String,
    val fixes: List<RecommendedFix>,
    val removedTrackingParams: List<String>,
    val httpsUnsupported: Boolean = false
) {
    val hasActions: Boolean get() = fixes.isNotEmpty() && hardenedUrl != originalUrl
}

data class QueryParamItem(
    val rawPair: String,
    val name: String,
    val value: String,
    val isTracking: Boolean,
    val isProtected: Boolean
)

data class ParsedUrl(
    val scheme: String,
    val userInfo: String?,
    val host: String,
    val port: String?,
    val path: String,
    val rawQuery: String?,
    val fragment: String?
) {
    val authorityWithoutUserInfo: String
        get() = if (port.isNullOrEmpty()) host else "$host:$port"

    fun rebuild(
        newScheme: String = scheme,
        includeUserInfo: Boolean = true,
        newRawQuery: String? = rawQuery
    ): String {
        val sb = StringBuilder()
        sb.append(newScheme).append("://")
        if (includeUserInfo && !userInfo.isNullOrEmpty()) {
            sb.append(userInfo).append('@')
        }
        sb.append(authorityWithoutUserInfo)
        sb.append(path)
        if (!newRawQuery.isNullOrEmpty()) {
            sb.append('?').append(newRawQuery)
        }
        if (fragment != null) {
            sb.append('#').append(fragment)
        }
        return sb.toString()
    }
}

/**
 * Safe, non-breaking "Recommended Actions" engine.
 * Pure Kotlin (no android.net.Uri dependency) so every rule is 100% JVM unit-testable.
 */
object LinkOptimizer {

    // Zero-width, BiDi overrides/isolates, BOM, soft hyphen
    private val invisibleCharsRegex = Regex("[\u200B-\u200F\u202A-\u202E\u2066-\u2069\uFEFF\u00AD]")

    /**
     * Strictly preserved functional, auth, and signed parameters.
     * Checked BEFORE any tracking rule so signed downloads (GitHub/Azure/S3) and OAuth links NEVER break.
     */
    private val protectedExactParams = setOf(
        "sig", "jwt", "token", "signature",
        "se", "sp", "sv", "sr", "st", "spr",
        "skt", "ske", "sks", "skv", "sktid", "skoid",
        "rsct", "rscd",
        "response-content-disposition", "response-content-type",
        "v", "id", "q", "page", "code", "state",
        "auth", "key", "expires", "policy", "key-pair-id",
        "access_token", "refresh_token", "session", "nonce",
        "redirect_uri", "client_id", "scope", "list", "index"
    )

    private val protectedPrefixes = listOf(
        "x-amz-",
        "x-goog-",
        "response-"
    )

    private val trackingExactParams = setOf(
        "fbclid", "gclid", "dclid", "gbraid", "wbraid", "msclkid", "yclid", "twclid", "ttclid",
        "mc_eid", "mc_cid", "igshid", "igsh", "si", "spm", "scm",
        "tt_medium", "tt_content", "ref_src", "ref_url", "ref",
        "feature", "s", "t", "share_id", "sharer", "smid", "mibextid", "xmt",
        "_ga", "_gl", "_hsenc", "_hsmi", "oly_enc_id", "oly_anon_id", "vero_id",
        "rb_clickid", "wickedid", "irclickid", "cmpid", "ncid", "ocid",
        "soc_src", "soc_trk", "at_medium", "at_campaign",
        "s_cid", "trk", "trkcampaign", "campaign_id", "ad_id",
        "ascsubtag", "linkcode", "linkid", "tag", "psc", "qid", "crid",
        "sprefix", "dib", "dib_tag", "content-id", "_encoding", "pp"
    )

    private val trackingPrefixes = listOf(
        "utm_", "ref_", "pd_rd_", "pf_rd_"
    )

    private val youtubeTimestampRegex = Regex("^(\\d+[smh]?|\\d+m\\d+s)$", RegexOption.IGNORE_CASE)
    private val ipv4Regex = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

    fun hasInvisibleChars(url: String): Boolean = invisibleCharsRegex.containsMatchIn(url)

    fun stripInvisibleChars(url: String): String = invisibleCharsRegex.replace(url, "")

    fun parseUrl(raw: String): ParsedUrl? {
        val trimmed = raw.trim()
        val schemeIdx = trimmed.indexOf("://")
        if (schemeIdx <= 0) return null
        val scheme = trimmed.substring(0, schemeIdx).lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") return null

        val rest = trimmed.substring(schemeIdx + 3)
        val fragIdx = rest.indexOf('#')
        val beforeFrag = if (fragIdx >= 0) rest.substring(0, fragIdx) else rest
        val fragment = if (fragIdx >= 0) rest.substring(fragIdx + 1) else null

        val queryIdx = beforeFrag.indexOf('?')
        val beforeQuery = if (queryIdx >= 0) beforeFrag.substring(0, queryIdx) else beforeFrag
        val rawQuery = if (queryIdx >= 0) beforeFrag.substring(queryIdx + 1) else null

        // WHATWG URL standard treats both '/' and '\\' as authority terminators in http(s);
        // splitting on the earliest of either prevents backslash host-confusion phishing bypasses.
        val fSlashIdx = beforeQuery.indexOf('/')
        val bSlashIdx = beforeQuery.indexOf('\\')
        val slashIdx = when {
            fSlashIdx >= 0 && bSlashIdx >= 0 -> minOf(fSlashIdx, bSlashIdx)
            fSlashIdx >= 0 -> fSlashIdx
            else -> bSlashIdx
        }
        val authority = if (slashIdx >= 0) beforeQuery.substring(0, slashIdx) else beforeQuery
        val path = if (slashIdx >= 0) beforeQuery.substring(slashIdx).replace('\\', '/') else ""
        if (authority.isEmpty()) return null

        val atIdx = authority.lastIndexOf('@')
        val userInfo = if (atIdx >= 0) authority.substring(0, atIdx) else null
        val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority
        if (hostPort.isEmpty()) return null

        val host: String
        val port: String?
        if (hostPort.startsWith("[")) {
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket < 0) return null
            host = hostPort.substring(0, closeBracket + 1)
            val afterBracket = hostPort.substring(closeBracket + 1)
            port = if (afterBracket.startsWith(":")) afterBracket.substring(1) else null
        } else {
            val colonIdx = hostPort.lastIndexOf(':')
            if (colonIdx > 0 && hostPort.substring(colonIdx + 1).all { it.isDigit() }) {
                host = hostPort.substring(0, colonIdx)
                port = hostPort.substring(colonIdx + 1)
            } else {
                host = hostPort
                port = null
            }
        }
        if (host.isBlank()) return null

        return ParsedUrl(scheme, userInfo, host, port, path, rawQuery, fragment)
    }

    fun isProtectedParam(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        if (lower in protectedExactParams) return true
        return protectedPrefixes.any { lower.startsWith(it) }
    }

    fun isTrackingParam(name: String, host: String = "", value: String = ""): Boolean {
        if (isProtectedParam(name)) return false
        val lower = name.lowercase(Locale.US)
        // Preserve YouTube video timestamp t=120 / t=1m30s so shared timestamps don't break
        if (lower == "t") {
            val h = host.lowercase(Locale.US).removePrefix("www.")
            if ((h == "youtube.com" || h == "m.youtube.com" || h == "youtu.be") &&
                youtubeTimestampRegex.matches(value.trim())
            ) {
                return false
            }
        }
        if (lower in trackingExactParams) return true
        return trackingPrefixes.any { lower.startsWith(it) }
    }

    fun parseQueryParams(url: String): List<QueryParamItem> {
        val parsed = parseUrl(url) ?: return emptyList()
        val rawQuery = parsed.rawQuery ?: return emptyList()
        if (rawQuery.isEmpty()) return emptyList()
        return rawQuery.split('&').filter { it.isNotEmpty() }.map { pair ->
            val eqIdx = pair.indexOf('=')
            val rawName = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            val rawVal = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
            val name = decodeSafe(rawName)
            val value = decodeSafe(rawVal)
            val protected = isProtectedParam(name)
            val tracking = !protected && isTrackingParam(name, parsed.host, value)
            QueryParamItem(pair, name, value, tracking, protected)
        }
    }

    /** Rebuilds the URL keeping only pairs where `keepPredicate(item)` returns true, preserving raw encoding verbatim. */
    fun rebuildWithParams(url: String, keepPredicate: (QueryParamItem) -> Boolean): String {
        val parsed = parseUrl(url) ?: return url
        val items = parseQueryParams(url)
        if (items.isEmpty()) return url
        val kept = items.filter(keepPredicate).map { it.rawPair }
        val newQuery = if (kept.isEmpty()) null else kept.joinToString("&")
        return parsed.rebuild(newRawQuery = newQuery)
    }

    fun stripTrackingParams(url: String): Pair<String, List<String>> {
        val items = parseQueryParams(url)
        if (items.isEmpty()) return url to emptyList()
        val removed = items.filter { it.isTracking }.map { it.name }
        if (removed.isEmpty()) return url to emptyList()
        val cleaned = rebuildWithParams(url) { !it.isTracking }
        return cleaned to removed
    }

    fun stripUserInfo(url: String): Pair<String, Boolean> {
        val parsed = parseUrl(url) ?: return url to false
        if (parsed.userInfo == null) return url to false
        return parsed.rebuild(includeUserInfo = false) to true
    }

    /**
     * Unwraps known link redirectors/wrappers (Facebook, Google, Outlook SafeLinks, Proofpoint, etc.)
     * up to 3 nested layers when the extracted destination is a valid http(s) URL.
     */
    fun unwrapKnownWrappers(url: String): Pair<String, Int> {
        var current = url
        var unwrappedCount = 0
        repeat(3) {
            val next = unwrapSingleWrapper(current) ?: return current to unwrappedCount
            if (next == current) return current to unwrappedCount
            current = next
            unwrappedCount++
        }
        return current to unwrappedCount
    }

    private fun unwrapSingleWrapper(url: String): String? {
        val parsed = parseUrl(url) ?: return null
        val host = parsed.host.lowercase(Locale.US).removePrefix("www.")
        val path = parsed.path.lowercase(Locale.US)
        val params = parseQueryParams(url)

        val candidate: String? = when {
            (host == "l.facebook.com" || host == "lm.facebook.com" || host == "m.facebook.com") && path.startsWith("/l.php") ->
                params.firstOrNull { it.name.equals("u", ignoreCase = true) }?.value

            host == "l.instagram.com" ->
                params.firstOrNull { it.name.equals("u", ignoreCase = true) }?.value

            (host == "google.com" || host.matches(Regex("^google\\.[a-z]{2,3}(\\.[a-z]{2})?$"))) && path == "/url" ->
                params.firstOrNull {
                    it.name.equals("q", ignoreCase = true) || it.name.equals("url", ignoreCase = true)
                }?.value

            host == "safelinks.protection.outlook.com" || host.endsWith(".safelinks.protection.outlook.com") ->
                params.firstOrNull { it.name.equals("url", ignoreCase = true) }?.value

            host == "urldefense.proofpoint.com" && path.startsWith("/v2/url") -> {
                val raw = params.firstOrNull { it.name.equals("u", ignoreCase = true) }?.value
                raw?.let { decodeProofpointV2(it) }
            }

            host == "urldefense.com" && parsed.path.contains("/v3/__") -> {
                val afterStart = parsed.path.substringAfter("/v3/__", "")
                val extracted = afterStart.substringBefore("__;", "")
                extracted.takeIf { it.isNotBlank() }
            }

            (host == "youtube.com" || host == "m.youtube.com") && path == "/redirect" ->
                params.firstOrNull { it.name.equals("q", ignoreCase = true) }?.value

            host == "t.umblr.com" && path.startsWith("/redirect") ->
                params.firstOrNull { it.name.equals("z", ignoreCase = true) }?.value

            else -> null
        }

        val cleanedCandidate = candidate?.trim()?.let { stripInvisibleChars(it) } ?: return null
        val parsedCandidate = parseUrl(cleanedCandidate) ?: return null
        return if (parsedCandidate.scheme == "http" || parsedCandidate.scheme == "https") cleanedCandidate else null
    }

    private fun decodeProofpointV2(encoded: String): String {
        val replaced = encoded.replace('-', '%').replace('_', '/')
        return decodeSafe(replaced)
    }

    fun hasSensitiveQueryParams(url: String): Boolean {
        val params = parseQueryParams(url)
        if (params.isEmpty()) return false
        return params.any { p ->
            val n = p.name.lowercase(Locale.US)
            n.contains("token") || n.contains("secret") || n.contains("password") ||
                n.contains("passwd") || n.contains("session") || n.contains("apikey") ||
                n.contains("api_key") || n.contains("signature") || n.contains("credential") ||
                n == "key" || n == "code" || n == "sig" ||
                n == "auth" || n == "state" || n == "jwt"
        }
    }

    fun isPrivateOrLocalHost(host: String): Boolean {
        val h = host.trim().lowercase(Locale.US).trimEnd('.')
        if (h.isEmpty()) return true
        if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") ||
            h.endsWith(".lan") || h.endsWith(".home") || h.endsWith(".internal")
        ) return true
        val inner = h.removePrefix("[").removeSuffix("]")
        if (inner == "::1" || inner == "::" || inner.startsWith("fe80:") || inner.startsWith("fc") || inner.startsWith("fd")) return true
        // IPv4-mapped IPv6 e.g. ::ffff:127.0.0.1
        if (inner.startsWith("::ffff:")) {
            return isPrivateOrLocalHost(inner.removePrefix("::ffff:"))
        }
        // Decimal/octal/hex integer IP literal (e.g. 2130706433 or 0x7f000001)
        if (inner.all { it.isDigit() } || (inner.startsWith("0x") && inner.drop(2).all { it in '0'..'9' || it in 'a'..'f' })) {
            return true
        }
        val m = ipv4Regex.matchEntire(inner) ?: return false
        val a = m.groupValues[1].toIntOrNull() ?: return false
        val b = m.groupValues[2].toIntOrNull() ?: return false
        val c = m.groupValues[3].toIntOrNull() ?: return false
        val d = m.groupValues[4].toIntOrNull() ?: return false
        if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return true
        return a == 127 ||
            a == 10 ||
            a == 0 ||
            (a == 100 && b in 64..127) || // CGNAT 100.64.0.0/10
            (a == 192 && b == 168) ||
            (a == 172 && b in 16..31) ||
            (a == 169 && b == 254)
    }

    /** Resolves ALL DNS addresses for [host] and returns true (fail-closed) if ANY is private/local/CGNAT/ULA. */
    fun isPrivateOrLocalAddress(host: String): Boolean {
        if (isPrivateOrLocalHost(host)) return true
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        return try {
            val addrs = java.net.InetAddress.getAllByName(clean)
            if (addrs.isEmpty()) return true
            addrs.any { addr ->
                if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                    addr.isSiteLocalAddress || addr.isMulticastAddress
                ) return@any true
                val b = addr.address
                if (b.size == 4) {
                    val b0 = b[0].toInt() and 0xFF
                    val b1 = b[1].toInt() and 0xFF
                    b0 == 0 || b0 == 10 || b0 == 127 ||
                        (b0 == 100 && b1 in 64..127) ||
                        (b0 == 169 && b1 == 254) ||
                        (b0 == 172 && b1 in 16..31) ||
                        (b0 == 192 && b1 == 168) ||
                        b0 >= 224
                } else if (b.size == 16) {
                    val b0 = b[0].toInt() and 0xFF
                    (b0 and 0xFE) == 0xFC // IPv6 ULA fc00::/7
                } else {
                    false
                }
            }
        } catch (_: Throwable) {
            true
        }
    }

    /** Default 1.5s HEAD HTTPS prober. Returns true only when HTTPS responds with a valid HTTP status (100..499). */
    suspend fun defaultHttpsProbe(httpsUrl: String): Boolean = withContext(Dispatchers.IO) {
        val parsed = parseUrl(httpsUrl) ?: return@withContext false
        if (isPrivateOrLocalAddress(parsed.host)) return@withContext false
        withTimeoutOrNull(1500L) {
            var con: HttpURLConnection? = null
            try {
                con = (URL(httpsUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    instanceFollowRedirects = false
                    connectTimeout = 1500
                    readTimeout = 1500
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
                con.responseCode in 100..499
            } catch (_: Throwable) {
                false
            } finally {
                try { con?.disconnect() } catch (_: Throwable) {}
            }
        } ?: false
    }

    /**
     * Computes an atomic, guaranteed non-breaking "Recommended Actions" plan for [url].
     * [resolvedRedirectUrl] is an optional unwrapped destination from the shortlink RedirectUnwrapper.
     */
    suspend fun buildPlan(
        url: String,
        resolvedRedirectUrl: String? = null,
        redirectHopCount: Int = 0,
        httpsProber: (suspend (String) -> Boolean)? = null
    ): RecommendedActionsPlan {
        val fixes = mutableListOf<RecommendedFix>()
        var current = url

        // 1. Clean invisible Unicode / BiDi / spoofed userinfo@
        var deceptionFixes = 0
        val noInvis = stripInvisibleChars(current)
        if (noInvis != current) {
            current = noInvis
            deceptionFixes++
        }
        val (noUserInfo, strippedUserInfo) = stripUserInfo(current)
        if (strippedUserInfo) {
            current = noUserInfo
            deceptionFixes++
        }
        if (deceptionFixes > 0) {
            fixes += RecommendedFix(FixType.CLEAN_DECEPTION, deceptionFixes)
        }

        // 2. Unwrap known link wrappers and/or shortlink redirect chain
        var unwrapSteps = 0
        val (unwrapped, wrapperCount) = unwrapKnownWrappers(current)
        if (wrapperCount > 0) {
            current = unwrapped
            unwrapSteps += wrapperCount
        }
        if (!resolvedRedirectUrl.isNullOrBlank() && resolvedRedirectUrl != url) {
            val cleanedResolved = stripInvisibleChars(resolvedRedirectUrl)
            val parsedResolved = parseUrl(cleanedResolved)
            if (parsedResolved != null && cleanedResolved != current) {
                val (furtherUnwrapped, extra) = unwrapKnownWrappers(cleanedResolved)
                current = furtherUnwrapped
                unwrapSteps += redirectHopCount.coerceAtLeast(1) + extra
            }
        }
        // Re-check deception on unwrapped destination
        val (noUserInfo2, strippedUserInfo2) = stripUserInfo(current)
        if (strippedUserInfo2) {
            current = noUserInfo2
            if (fixes.none { it.type == FixType.CLEAN_DECEPTION }) {
                fixes += RecommendedFix(FixType.CLEAN_DECEPTION, 1)
            }
        }
        if (unwrapSteps > 0) {
            fixes += RecommendedFix(FixType.UNWRAP_REDIRECT, unwrapSteps)
        }

        // 3. Verified Smart HTTPS Upgrade (skip local/private IPs)
        var httpsUnsupported = false
        val parsedBeforeHttps = parseUrl(current)
        if (parsedBeforeHttps != null && parsedBeforeHttps.scheme == "http" && !isPrivateOrLocalHost(parsedBeforeHttps.host)) {
            val httpsCandidate = parsedBeforeHttps.rebuild(newScheme = "https")
            val supported = try {
                if (httpsProber != null) httpsProber(httpsCandidate) else defaultHttpsProbe(httpsCandidate)
            } catch (_: Throwable) {
                false
            }
            if (supported) {
                current = httpsCandidate
                fixes += RecommendedFix(FixType.UPGRADE_HTTPS, 1)
            } else {
                httpsUnsupported = true
            }
        }

        // 4. Safe Tracking-Only Parameter Stripper
        val (strippedUrl, removedParams) = stripTrackingParams(current)
        if (removedParams.isNotEmpty() && strippedUrl != current) {
            current = strippedUrl
            fixes += RecommendedFix(FixType.STRIP_TRACKERS, removedParams.size)
        }

        return RecommendedActionsPlan(
            originalUrl = url,
            hardenedUrl = current,
            fixes = fixes,
            removedTrackingParams = removedParams,
            httpsUnsupported = httpsUnsupported
        )
    }

    private fun decodeSafe(raw: String): String = try {
        URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8").replace("%2B", "+")
    } catch (_: Throwable) {
        raw
    }
}
