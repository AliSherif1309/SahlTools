package com.sahl.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class CheckKind {
    CAPTIVE_PORTAL,
    DNS_INTEGRITY,
    TLS_SNI_DPI,
    UDP_QUIC,
}

enum class CheckStatus {
    PENDING,
    RUNNING,
    PASS,
    WARNING,
    BLOCKED,
}

enum class VerdictLevel {
    OK,
    WARNING,
    BLOCKED,
}

enum class DnsTlsProbeStatus {
    NOT_CHECKED,
    CLEAN,
    CERT_OR_MITM,
    DPI_RESET,
    TIMEOUT_OR_ERROR,
}

data class DnsHostAssessment(
    val status: CheckStatus,
    val summary: String,
    val tags: Set<String>,
)

data class DiagnosticCheckResult(
    val kind: CheckKind,
    val status: CheckStatus,
    val latencyMs: Long? = null,
    val summary: String,
    val rawDetails: String = "",
    val tags: Set<String> = emptySet(),
)

data class DiagnosticVerdict(
    val level: VerdictLevel,
    val title: String,
    val advice: String,
)

data class DiagnosticProgress(
    val targetDomain: String,
    val currentStep: CheckKind?,
    val results: Map<CheckKind, DiagnosticCheckResult>,
    val verdict: DiagnosticVerdict? = null,
    val isRunning: Boolean = false,
)

/**
 * Pure-Kotlin, zero-bloat network diagnostic engine for detecting hotel/public Wi-Fi
 * restrictions (captive portals, DNS tampering, TLS/SNI DPI resets, and UDP/QUIC blocking).
 *
 * All network I/O runs on [Dispatchers.IO] with strict per-check timeouts (max 8s each).
 */
class NetworkDiagnosticEngine(
    private val perCheckTimeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 8_000L
        const val DEFAULT_DOMAIN = "youtube.com"
        private const val CAPTIVE_HTTPS_URL = "https://connectivitycheck.gstatic.com/generate_204"
        private const val CAPTIVE_HTTP_URL = "http://connectivitycheck.gstatic.com/generate_204"
        private const val DOH_ENDPOINT = "https://1.1.1.1/dns-query"

        const val TAG_CAPTIVE_PORTAL = "captive_portal"
        const val TAG_NO_INTERNET = "no_internet"
        const val TAG_DNS_BLOCKED = "dns_blocked"
        const val TAG_DNS_BOGON = "dns_bogon"
        const val TAG_DNS_DIVERGE = "dns_diverge"
        const val TAG_DPI_RESET = "dpi_reset"
        const val TAG_TLS_TIMEOUT = "tls_timeout"
        const val TAG_TLS_MITM = "tls_mitm"
        const val TAG_UDP_BLOCKED = "udp_blocked"
        const val TAG_QUIC_TIMEOUT = "quic_timeout"

        const val DNS_BENCHMARK_TIMEOUT_MS = 1500
        val BENCHMARK_CANDIDATES = listOf(DnsPreset.CLOUDFLARE, DnsPreset.GOOGLE, DnsPreset.QUAD9)

        /** Picks the lowest-latency reachable preset (null latency = unreachable); falls back to Cloudflare. */
        fun pickFastestDns(latencies: Map<DnsPreset, Long?>): DnsBenchmarkResult {
            val best = latencies.entries
                .filter { it.key in BENCHMARK_CANDIDATES && it.value != null }
                .minByOrNull { it.value!! }
            return if (best != null) DnsBenchmarkResult(best.key, best.value!!) else DnsBenchmarkResult(DnsPreset.CLOUDFLARE, -1L)
        }

        fun sanitizeDomain(raw: String?): String {
            val cleaned = raw.orEmpty()
                .trim()
                .lowercase()
                .removePrefix("https://")
                .removePrefix("http://")
                .substringBefore('/')
                .substringBefore('\\')
                .substringBefore('?')
                .substringBefore('#')
                .substringBefore('@')
                .substringBefore(':')
                .trim('.')
            if (cleaned.isBlank() || cleaned.length > 253 || !cleaned.contains('.')) return DEFAULT_DOMAIN
            val labels = cleaned.split('.')
            for (lbl in labels) {
                if (lbl.isEmpty() || lbl.length > 63) return DEFAULT_DOMAIN
                if (lbl.startsWith('-') || lbl.endsWith('-')) return DEFAULT_DOMAIN
                if (!lbl.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) return DEFAULT_DOMAIN
            }
            return cleaned
        }

        /**
         * Returns true if [ip] is a bogon, loopback, unspecified, link-local, CGNAT, or RFC1918 private address.
         */
        fun isBogonOrPrivateIp(ip: String): Boolean {
            val trimmed = ip.trim()
            if (trimmed.isEmpty()) return true
            if (trimmed == "0.0.0.0" || trimmed == "::" || trimmed == "::1") return true
            return try {
                val addr = InetAddress.getByName(trimmed)
                if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                    addr.isSiteLocalAddress || addr.isMulticastAddress
                ) {
                    return true
                }
                when (addr) {
                    is Inet4Address -> {
                        val b = addr.address
                        val b0 = b[0].toInt() and 0xFF
                        val b1 = b[1].toInt() and 0xFF
                        // 10.0.0.0/8, 127.0.0.0/8, 0.0.0.0/8
                        if (b0 == 10 || b0 == 127 || b0 == 0) return true
                        // 172.16.0.0/12
                        if (b0 == 172 && b1 in 16..31) return true
                        // 192.168.0.0/16
                        if (b0 == 192 && b1 == 168) return true
                        // 169.254.0.0/16
                        if (b0 == 169 && b1 == 254) return true
                        // 100.64.0.0/10 (CGNAT, often used as DNS sinkhole)
                        if (b0 == 100 && b1 in 64..127) return true
                        false
                    }
                    is Inet6Address -> {
                        val b0 = addr.address[0].toInt() and 0xFF
                        // fc00::/7 (Unique Local Address) or fe80::/10 (Link-local)
                        (b0 and 0xFE) == 0xFC || (b0 == 0xFE && (addr.address[1].toInt() and 0xC0) == 0x80)
                    }
                    else -> false
                }
            } catch (_: Exception) {
                true
            }
        }

        /**
         * Parses Cloudflare DoH JSON (`application/dns-json`) A-record answers.
         * Uses pure Kotlin so it runs identically on Android and in JVM unit tests.
         */
        fun parseDohARecords(jsonBody: String): List<String> {
            val answerIdx = jsonBody.indexOf("\"Answer\"")
            if (answerIdx < 0) return emptyList()
            val arrStart = jsonBody.indexOf('[', answerIdx)
            val arrEnd = jsonBody.indexOf(']', arrStart.coerceAtLeast(0))
            if (arrStart < 0 || arrEnd <= arrStart) return emptyList()

            val arraySlice = jsonBody.substring(arrStart + 1, arrEnd)
            val objRegex = Regex("\\{[^}]*\\}")
            val typeRegex = Regex("\"type\"\\s*:\\s*(\\d+)")
            val dataRegex = Regex("\"data\"\\s*:\\s*\"([^\"]+)\"")

            val ips = ArrayList<String>()
            for (objMatch in objRegex.findAll(arraySlice)) {
                val obj = objMatch.value
                val type = typeRegex.find(obj)?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (type == 1) {
                    val data = dataRegex.find(obj)?.groupValues?.getOrNull(1)?.trim()
                    if (!data.isNullOrEmpty()) ips.add(data)
                }
            }
            return ips
        }

        /**
         * Checks whether two IPv4 sets share at least one exact IP or /16 prefix.
         */
        fun hasPrefixOverlap(systemIps: List<String>, dohIps: List<String>): Boolean {
            if (systemIps.isEmpty() || dohIps.isEmpty()) return false
            if (systemIps.any { it in dohIps }) return true
            val sysPrefixes = systemIps.mapNotNull { ipv4Prefix16(it) }.toSet()
            val dohPrefixes = dohIps.mapNotNull { ipv4Prefix16(it) }.toSet()
            return sysPrefixes.intersect(dohPrefixes).isNotEmpty()
        }

        private fun ipv4Prefix16(ip: String): String? {
            val parts = ip.split('.')
            return if (parts.size == 4) "${parts[0]}.${parts[1]}" else null
        }

        /**
         * Evaluates DNS integrity for a single host without false-positiving on CDN geo-DNS differences.
         * Only flags WARNING/BLOCKED if System DNS fails while DoH succeeds, returns bogon/private IPs,
         * or if TLS to the System DNS IP fails with a certificate mismatch or connection reset.
         */
        fun assessDnsHost(
            sysIps: List<String>,
            dohIps: List<String>?,
            tlsOnSysIp: DnsTlsProbeStatus,
        ): DnsHostAssessment {
            val bogonIps = sysIps.filter { isBogonOrPrivateIp(it) }
            if (bogonIps.isNotEmpty()) {
                return DnsHostAssessment(
                    status = CheckStatus.BLOCKED,
                    summary = "DNS poisoning: bogon/private IP returned",
                    tags = setOf(TAG_DNS_BLOCKED, TAG_DNS_BOGON),
                )
            }
            if (sysIps.isEmpty() && !dohIps.isNullOrEmpty()) {
                return DnsHostAssessment(
                    status = CheckStatus.BLOCKED,
                    summary = "System DNS failed while DoH resolved",
                    tags = setOf(TAG_DNS_BLOCKED),
                )
            }
            if (sysIps.isEmpty()) {
                return DnsHostAssessment(
                    status = CheckStatus.BLOCKED,
                    summary = "System DNS resolution failed",
                    tags = setOf(TAG_DNS_BLOCKED),
                )
            }

            // System DNS returned valid public IPs
            if (tlsOnSysIp == DnsTlsProbeStatus.CERT_OR_MITM) {
                return DnsHostAssessment(
                    status = CheckStatus.BLOCKED,
                    summary = "System DNS IP failed TLS cert check (possible hijack)",
                    tags = setOf(TAG_DNS_BLOCKED, TAG_TLS_MITM),
                )
            }
            if (tlsOnSysIp == DnsTlsProbeStatus.DPI_RESET) {
                return DnsHostAssessment(
                    status = CheckStatus.WARNING,
                    summary = "Valid public IPs, but TLS to System DNS IP was reset",
                    tags = setOf(TAG_DPI_RESET),
                )
            }

            if (dohIps != null && dohIps.isNotEmpty() && !hasPrefixOverlap(sysIps, dohIps)) {
                return DnsHostAssessment(
                    status = CheckStatus.PASS,
                    summary = "Valid CDN IPs (System DNS & DoH differ)",
                    tags = emptySet(),
                )
            }
            if (dohIps == null) {
                return DnsHostAssessment(
                    status = CheckStatus.PASS,
                    summary = "Valid public IPs (DoH unreachable)",
                    tags = emptySet(),
                )
            }
            return DnsHostAssessment(
                status = CheckStatus.PASS,
                summary = "System DNS matches DoH",
                tags = emptySet(),
            )
        }

        /**
         * Maps diagnostic results to a recommended [WifiFixConfig], or returns null if no restriction was found.
         */
        fun recommendWifiFix(
            results: List<DiagnosticCheckResult>,
            base: WifiFixConfig = WifiFixConfig(),
        ): WifiFixConfig? {
            val byKind = results.associateBy { it.kind }
            val udpBad = byKind[CheckKind.UDP_QUIC]?.status in setOf(CheckStatus.WARNING, CheckStatus.BLOCKED)
            val dnsBad = byKind[CheckKind.DNS_INTEGRITY]?.status in setOf(CheckStatus.WARNING, CheckStatus.BLOCKED)
            val tlsBad = byKind[CheckKind.TLS_SNI_DPI]?.status in setOf(CheckStatus.WARNING, CheckStatus.BLOCKED)

            if (!udpBad && !dnsBad && !tlsBad) return null

            return base.copy(
                blockQuic = if (udpBad) true else base.blockQuic,
                safeMtu = if (udpBad) true else base.safeMtu,
                cleanDns = if (dnsBad) true else base.cleanDns,
                dpiBypass = if (tlsBad) true else base.dpiBypass,
            )
        }

        /**
         * Returns true when Net Shield is actively running AND every fix recommended
         * by [report] is enabled in [currentConfig].
         */
        fun isRecommendedFixSatisfied(
            report: List<DiagnosticCheckResult>,
            bypassState: BypassState,
            currentConfig: WifiFixConfig,
        ): Boolean {
            if (bypassState != BypassState.RUNNING) return false
            val byKind = report.associateBy { it.kind }
            val udpBad = byKind[CheckKind.UDP_QUIC]?.status in setOf(CheckStatus.WARNING, CheckStatus.BLOCKED)
            val dnsBad = byKind[CheckKind.DNS_INTEGRITY]?.status in setOf(CheckStatus.WARNING, CheckStatus.BLOCKED)
            val tlsBad = byKind[CheckKind.TLS_SNI_DPI]?.status in setOf(CheckStatus.WARNING, CheckStatus.BLOCKED)

            if (!udpBad && !dnsBad && !tlsBad) return false
            if (udpBad && (!currentConfig.blockQuic || !currentConfig.safeMtu)) return false
            if (dnsBad && !currentConfig.cleanDns) return false
            if (tlsBad && !currentConfig.dpiBypass) return false
            return true
        }

        /**
         * Maps the 4 diagnostic check results into a concise, actionable verdict.
         */
        fun generateVerdict(results: List<DiagnosticCheckResult>): DiagnosticVerdict {
            val byKind = results.associateBy { it.kind }
            val captive = byKind[CheckKind.CAPTIVE_PORTAL]
            val dns = byKind[CheckKind.DNS_INTEGRITY]
            val tls = byKind[CheckKind.TLS_SNI_DPI]
            val udp = byKind[CheckKind.UDP_QUIC]

            if (captive != null && captive.tags.contains(TAG_CAPTIVE_PORTAL)) {
                return DiagnosticVerdict(
                    level = VerdictLevel.BLOCKED,
                    title = "Captive Portal Detected",
                    advice = "Open your browser to complete Wi-Fi login/terms, then re-run this check.",
                )
            }

            if (captive != null && captive.status == CheckStatus.BLOCKED &&
                dns?.status == CheckStatus.BLOCKED && tls?.status == CheckStatus.BLOCKED
            ) {
                return DiagnosticVerdict(
                    level = VerdictLevel.BLOCKED,
                    title = "No Internet Reachability",
                    advice = "Basic HTTP/HTTPS and DNS probes failed. Check Wi-Fi connection or captive portal login.",
                )
            }

            val dnsBlocked = dns?.status == CheckStatus.BLOCKED
            val dpiReset = tls?.status == CheckStatus.BLOCKED && tls.tags.contains(TAG_DPI_RESET)
            val tlsBlocked = tls?.status == CheckStatus.BLOCKED
            val udpBlocked = udp?.status == CheckStatus.BLOCKED

            if (dnsBlocked && (dpiReset || tlsBlocked)) {
                return DiagnosticVerdict(
                    level = VerdictLevel.BLOCKED,
                    title = "DNS + TLS/SNI DPI Blocking Detected",
                    advice = "Enable Private DNS (DoH: 1.1.1.1) AND use Local DPI Bypass or a VPN with TCP obfuscation.",
                )
            }

            if (dnsBlocked) {
                return DiagnosticVerdict(
                    level = VerdictLevel.BLOCKED,
                    title = "DNS Block Detected",
                    advice = "Enable DoH / Private DNS (e.g., 1.1.1.1 or dns.google) in Android Network settings.",
                )
            }

            if (dpiReset || tlsBlocked) {
                val detail = if (tls?.tags?.contains(TAG_TLS_MITM) == true) {
                    "TLS Interception / DPI Detected"
                } else {
                    "DPI / Connection Reset Detected"
                }
                return DiagnosticVerdict(
                    level = VerdictLevel.BLOCKED,
                    title = detail,
                    advice = "Use Local DPI Bypass or a VPN with TCP/Obfuscation to bypass SNI filtering.",
                )
            }

            if (udpBlocked) {
                return DiagnosticVerdict(
                    level = VerdictLevel.BLOCKED,
                    title = "UDP / QUIC Blocking Detected",
                    advice = "Strict UDP filtering is active. Disable QUIC/HTTP3 or use a TCP-based VPN.",
                )
            }

            val warnings = results.filter { it.status == CheckStatus.WARNING }
            if (warnings.isNotEmpty()) {
                val advice = when {
                    dns?.status == CheckStatus.WARNING ->
                        "DNS diverged or DoH unreachable. Consider enabling Private DNS (dns.google / 1dot1dot1dot1.cloudflare-dns.com)."
                    tls?.status == CheckStatus.WARNING ->
                        "TLS handshake timed out. Possible silent packet-drop DPI or high packet loss; try a TCP VPN."
                    udp?.status == CheckStatus.WARNING ->
                        "QUIC (UDP/443) timed out while UDP/53 worked. Streaming will fall back to TCP."
                    else ->
                        "Minor network anomaly detected. Try re-running or switching to Private DNS."
                }
                return DiagnosticVerdict(
                    level = VerdictLevel.WARNING,
                    title = "Partial Restriction or Timeout",
                    advice = advice,
                )
            }

            return DiagnosticVerdict(
                level = VerdictLevel.OK,
                title = "No Block Detected",
                advice = "DNS, TLS/SNI, and UDP paths look clear. Any slowness is likely bandwidth throttling or an app-level issue.",
            )
        }

        fun formatReport(
            targetDomain: String,
            results: List<DiagnosticCheckResult>,
            verdict: DiagnosticVerdict,
        ): String = buildString {
            appendLine("Sahl Tools · Network Diagnostic Report")
            appendLine("Target: $targetDomain")
            appendLine("Verdict: [${verdict.level}] ${verdict.title}")
            appendLine("Advice: ${verdict.advice}")
            appendLine()
            for (r in results) {
                val lat = r.latencyMs?.let { "${it} ms" } ?: "—"
                appendLine("- ${r.kind.name}: ${r.status.name} ($lat)")
                appendLine("  ${r.summary}")
                if (r.rawDetails.isNotBlank()) {
                    appendLine("  Details: ${r.rawDetails.replace('\n', ' ')}")
                }
            }
        }.trim()
    }

    internal class TimeoutTracker {
        private val active = ConcurrentHashMap<String, String>()
        private val logs = ConcurrentLinkedQueue<String>()

        fun enter(key: String, description: String) {
            active[key] = description
        }

        fun exit(key: String) {
            active.remove(key)
        }

        fun record(line: String) {
            logs.add(line)
        }

        fun stalledSteps(): List<String> = active.values.toList()

        fun formatTimeoutDetails(timeoutMs: Long): String = buildString {
            val stalled = active.values.toList()
            if (stalled.isNotEmpty()) {
                appendLine("Stalled at: ${stalled.joinToString("; ")} (after ${timeoutMs} ms)")
            } else {
                appendLine("Timed out after ${timeoutMs} ms")
            }
            for (line in logs) {
                appendLine(line)
            }
        }.trim()
    }

    private fun isTimeoutException(t: Throwable?): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is SocketTimeoutException || cur is TimeoutCancellationException) return true
            cur = cur.cause
        }
        return false
    }

    internal suspend fun executeCheckWithTimeout(
        kind: CheckKind,
        tracker: TimeoutTracker = TimeoutTracker(),
        runner: suspend (TimeoutTracker) -> DiagnosticCheckResult,
    ): DiagnosticCheckResult {
        return try {
            withTimeout(perCheckTimeoutMs) {
                runner(tracker)
            }
        } catch (ce: CancellationException) {
            if (ce is TimeoutCancellationException) {
                val stalled = tracker.stalledSteps()
                val summary = if (stalled.isNotEmpty()) {
                    "Timed out / slow network (${stalled.joinToString(", ")})"
                } else {
                    "Timed out / slow network"
                }
                val tags = when (kind) {
                    CheckKind.TLS_SNI_DPI -> setOf(TAG_TLS_TIMEOUT)
                    CheckKind.UDP_QUIC -> setOf(TAG_QUIC_TIMEOUT)
                    else -> emptySet()
                }
                DiagnosticCheckResult(
                    kind = kind,
                    status = CheckStatus.WARNING,
                    latencyMs = perCheckTimeoutMs,
                    summary = summary,
                    rawDetails = tracker.formatTimeoutDetails(perCheckTimeoutMs),
                    tags = tags,
                )
            } else {
                throw ce
            }
        } catch (t: Throwable) {
            if (isTimeoutException(t)) {
                val stalled = tracker.stalledSteps()
                val summary = if (stalled.isNotEmpty()) {
                    "Timed out / slow network (${stalled.joinToString(", ")})"
                } else {
                    "Timed out / slow network"
                }
                DiagnosticCheckResult(
                    kind = kind,
                    status = CheckStatus.WARNING,
                    latencyMs = perCheckTimeoutMs,
                    summary = summary,
                    rawDetails = tracker.formatTimeoutDetails(perCheckTimeoutMs),
                )
            } else {
                DiagnosticCheckResult(
                    kind = kind,
                    status = CheckStatus.BLOCKED,
                    summary = "Failed: ${t.javaClass.simpleName}",
                    rawDetails = t.message ?: t.toString(),
                )
            }
        }
    }

    fun runDiagnostics(rawDomain: String? = null): Flow<DiagnosticProgress> = flow {
        val domain = sanitizeDomain(rawDomain)
        val stateMap = LinkedHashMap<CheckKind, DiagnosticCheckResult>()
        for (k in CheckKind.entries) {
            stateMap[k] = DiagnosticCheckResult(
                kind = k,
                status = CheckStatus.PENDING,
                summary = "Waiting…",
            )
        }

        emit(DiagnosticProgress(domain, CheckKind.CAPTIVE_PORTAL, stateMap.toMap(), null, isRunning = true))

        val steps: List<Pair<CheckKind, suspend (TimeoutTracker) -> DiagnosticCheckResult>> = listOf(
            CheckKind.CAPTIVE_PORTAL to { tracker -> runCaptivePortalCheck(tracker) },
            CheckKind.DNS_INTEGRITY to { tracker -> runDnsIntegrityCheck(domain, tracker) },
            CheckKind.TLS_SNI_DPI to { tracker -> runTlsSniCheck(domain, tracker) },
            CheckKind.UDP_QUIC to { tracker -> runUdpQuicCheck(domain, tracker) },
        )

        for ((kind, runner) in steps) {
            stateMap[kind] = DiagnosticCheckResult(
                kind = kind,
                status = CheckStatus.RUNNING,
                summary = "Testing…",
            )
            emit(DiagnosticProgress(domain, kind, stateMap.toMap(), null, isRunning = true))

            val result = executeCheckWithTimeout(kind, TimeoutTracker(), runner)
            stateMap[kind] = result
            emit(DiagnosticProgress(domain, kind, stateMap.toMap(), null, isRunning = true))
        }

        val finalResults = CheckKind.entries.mapNotNull { stateMap[it] }
        val verdict = generateVerdict(finalResults)
        emit(DiagnosticProgress(domain, null, stateMap.toMap(), verdict, isRunning = false))
    }.flowOn(Dispatchers.IO)

    internal suspend fun runCaptivePortalCheck(
        tracker: TimeoutTracker = TimeoutTracker(),
    ): DiagnosticCheckResult = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val timeout = minOf(perCheckTimeoutMs.toInt(), 4_000)
        try {
            tracker.enter("captive_https", "$CAPTIVE_HTTPS_URL (HTTPS probe)")
            val httpsCode = try {
                probeHttpStatus(CAPTIVE_HTTPS_URL, timeout, followRedirects = false)
            } finally {
                tracker.exit("captive_https")
            }
            val elapsed = (System.nanoTime() - t0) / 1_000_000
            if (httpsCode == 204) {
                return@withContext DiagnosticCheckResult(
                    kind = CheckKind.CAPTIVE_PORTAL,
                    status = CheckStatus.PASS,
                    latencyMs = elapsed,
                    summary = "HTTPS 204 OK (no captive portal)",
                    rawDetails = "GET $CAPTIVE_HTTPS_URL -> HTTP $httpsCode (${elapsed} ms)",
                )
            }
            // Non-204 on HTTPS (e.g. 302/200) indicates interception or portal
            return@withContext DiagnosticCheckResult(
                kind = CheckKind.CAPTIVE_PORTAL,
                status = CheckStatus.WARNING,
                latencyMs = elapsed,
                summary = "Unexpected HTTP $httpsCode (possible captive portal)",
                rawDetails = "GET $CAPTIVE_HTTPS_URL -> HTTP $httpsCode",
                tags = setOf(TAG_CAPTIVE_PORTAL),
            )
        } catch (httpsErr: Exception) {
            tracker.record("GET $CAPTIVE_HTTPS_URL -> ${httpsErr.javaClass.simpleName}: ${httpsErr.message}")
            var httpFallbackDetail = "not attempted"
            var httpTimedOut = false
            // Check plain HTTP to distinguish captive portal redirect from complete offline state
            try {
                tracker.enter("captive_http", "$CAPTIVE_HTTP_URL (HTTP fallback)")
                val httpConn = (URL(CAPTIVE_HTTP_URL).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = timeout
                    readTimeout = timeout
                    useCaches = false
                }
                val code = try {
                    httpConn.responseCode
                } finally {
                    tracker.exit("captive_http")
                }
                val location = httpConn.getHeaderField("Location")
                httpConn.disconnect()
                val elapsed = (System.nanoTime() - t0) / 1_000_000
                if (code in 300..399 || code == 200) {
                    return@withContext DiagnosticCheckResult(
                        kind = CheckKind.CAPTIVE_PORTAL,
                        status = CheckStatus.WARNING,
                        latencyMs = elapsed,
                        summary = "Captive portal redirect (HTTP $code)",
                        rawDetails = "HTTPS failed (${httpsErr.javaClass.simpleName}); HTTP -> $code" +
                            (location?.let { " Location: $it" } ?: ""),
                        tags = setOf(TAG_CAPTIVE_PORTAL),
                    )
                }
                httpFallbackDetail = "HTTP $code"
            } catch (httpErr: Exception) {
                httpTimedOut = isTimeoutException(httpErr)
                httpFallbackDetail = "${httpErr.javaClass.simpleName}: ${httpErr.message}"
                tracker.record("GET $CAPTIVE_HTTP_URL -> $httpFallbackDetail")
            }
            val elapsed = (System.nanoTime() - t0) / 1_000_000
            if (isTimeoutException(httpsErr) || httpTimedOut) {
                return@withContext DiagnosticCheckResult(
                    kind = CheckKind.CAPTIVE_PORTAL,
                    status = CheckStatus.WARNING,
                    latencyMs = elapsed,
                    summary = "Timed out / slow network",
                    rawDetails = "Stalled on captive portal probe ($CAPTIVE_HTTPS_URL -> ${httpsErr.javaClass.simpleName}: ${httpsErr.message}; $CAPTIVE_HTTP_URL -> $httpFallbackDetail)",
                )
            }
            DiagnosticCheckResult(
                kind = CheckKind.CAPTIVE_PORTAL,
                status = CheckStatus.BLOCKED,
                latencyMs = elapsed,
                summary = "Unreachable (${httpsErr.javaClass.simpleName})",
                rawDetails = "GET $CAPTIVE_HTTPS_URL failed: ${httpsErr.message ?: httpsErr}",
                tags = setOf(TAG_NO_INTERNET),
            )
        }
    }

    private fun probeHttpStatus(urlStr: String, timeoutMs: Int, followRedirects: Boolean): Int {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = followRedirects
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            useCaches = false
            setRequestProperty("User-Agent", "SahlTools-NetDiag/1.0")
        }
        return try {
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    private data class HostDnsProbe(
        val assessment: DnsHostAssessment,
        val details: List<String>,
    )

    internal suspend fun runDnsIntegrityCheck(
        domain: String,
        tracker: TimeoutTracker = TimeoutTracker(),
    ): DiagnosticCheckResult = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val domains = if (domain == DEFAULT_DOMAIN) {
            listOf("youtube.com", "manifest.googlevideo.com")
        } else {
            listOf(domain)
        }

        val timeout = minOf(perCheckTimeoutMs.toInt(), 3_500)

        val hostResults = coroutineScope {
            domains.map { host ->
                async {
                    val hostLines = ArrayList<String>()
                    var sysDnsTimedOut = false
                    var dohTimedOut = false

                    tracker.enter("dns_sys_$host", "$host [System DNS]")
                    val sysIps = try {
                        InetAddress.getAllByName(host).mapNotNull { it.hostAddress }.distinct()
                    } catch (e: Exception) {
                        sysDnsTimedOut = isTimeoutException(e)
                        val label = if (sysDnsTimedOut) "TIMED OUT" else "FAILED"
                        val line = "$host [System DNS]: $label (${e.javaClass.simpleName}: ${e.message})"
                        hostLines.add(line)
                        tracker.record(line)
                        emptyList()
                    } finally {
                        tracker.exit("dns_sys_$host")
                    }
                    if (sysIps.isNotEmpty()) {
                        val line = "$host [System DNS]: ${sysIps.joinToString(", ")}"
                        hostLines.add(line)
                        tracker.record(line)
                    }

                    tracker.enter("dns_doh_$host", "$host [DoH 1.1.1.1]")
                    val dohIps = try {
                        queryDohARecords(host, timeout)
                    } catch (e: Exception) {
                        dohTimedOut = isTimeoutException(e)
                        val label = if (dohTimedOut) "TIMED OUT after ${timeout} ms" else "FAILED"
                        val line = "$host [DoH 1.1.1.1]: $label (${e.javaClass.simpleName}: ${e.message})"
                        hostLines.add(line)
                        tracker.record(line)
                        null
                    } finally {
                        tracker.exit("dns_doh_$host")
                    }
                    if (dohIps != null) {
                        val line = "$host [DoH 1.1.1.1]: ${if (dohIps.isEmpty()) "(empty)" else dohIps.joinToString(", ")}"
                        hostLines.add(line)
                        tracker.record(line)
                    }

                    val hasNonBogonSys = sysIps.isNotEmpty() && sysIps.none { isBogonOrPrivateIp(it) }
                    val needsTlsVerify = hasNonBogonSys && (dohIps == null || (dohIps.isNotEmpty() && !hasPrefixOverlap(sysIps, dohIps)))
                    val tlsStatus = if (needsTlsVerify) {
                        val probe = probeTlsSni(host, timeout, connectIp = sysIps.first(), tracker = tracker)
                        val line = "$host [TLS @ ${sysIps.first()}]: ${probe.detail}"
                        hostLines.add(line)
                        tracker.record(line)
                        when (probe.outcome) {
                            TlsOutcome.CLEAN -> DnsTlsProbeStatus.CLEAN
                            TlsOutcome.SSL_ERROR -> DnsTlsProbeStatus.CERT_OR_MITM
                            TlsOutcome.RESET -> DnsTlsProbeStatus.DPI_RESET
                            TlsOutcome.TIMEOUT, TlsOutcome.OTHER_ERROR -> DnsTlsProbeStatus.TIMEOUT_OR_ERROR
                        }
                    } else {
                        DnsTlsProbeStatus.NOT_CHECKED
                    }

                    val baseAssessment = assessDnsHost(sysIps, dohIps, tlsStatus)
                    val assessment = if (sysIps.isEmpty() && dohIps == null && (sysDnsTimedOut || dohTimedOut)) {
                        DnsHostAssessment(
                            status = CheckStatus.WARNING,
                            summary = "Timed out / slow network",
                            tags = emptySet(),
                        )
                    } else {
                        baseAssessment
                    }
                    HostDnsProbe(assessment, hostLines)
                }
            }.awaitAll()
        }

        val details = StringBuilder()
        var worstStatus = CheckStatus.PASS
        var chosenSummary = "Valid CDN IPs (${domains.joinToString(", ")})"
        val tags = HashSet<String>()

        for (hr in hostResults) {
            for (line in hr.details) {
                details.appendLine(line)
            }
            tags.addAll(hr.assessment.tags)
            if (hr.assessment.status.ordinal > worstStatus.ordinal) {
                worstStatus = hr.assessment.status
                chosenSummary = hr.assessment.summary
            } else if (worstStatus == CheckStatus.PASS && hr.assessment.summary.contains("CDN")) {
                chosenSummary = hr.assessment.summary
            }
        }

        val elapsed = (System.nanoTime() - t0) / 1_000_000
        DiagnosticCheckResult(
            kind = CheckKind.DNS_INTEGRITY,
            status = worstStatus,
            latencyMs = elapsed,
            summary = chosenSummary,
            rawDetails = details.toString().trim(),
            tags = tags,
        )
    }

    private fun queryDohARecords(host: String, timeoutMs: Int): List<String> {
        val conn = (URL("$DOH_ENDPOINT?name=$host&type=A").openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            useCaches = false
            setRequestProperty("Accept", "application/dns-json")
        }
        return try {
            val code = conn.responseCode
            if (code != 200) throw IOException("DoH HTTP $code")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            parseDohARecords(body)
        } finally {
            conn.disconnect()
        }
    }

    internal suspend fun runTlsSniCheck(
        domain: String,
        tracker: TimeoutTracker = TimeoutTracker(),
    ): DiagnosticCheckResult = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val hosts = if (domain == DEFAULT_DOMAIN) {
            listOf("youtube.com", "www.googlevideo.com")
        } else {
            listOf(domain)
        }

        val timeout = minOf(perCheckTimeoutMs.toInt(), 6_000)

        val probeResults = coroutineScope {
            hosts.map { host ->
                async {
                    host to probeTlsSni(host, timeout, tracker = tracker)
                }
            }.awaitAll()
        }

        val details = StringBuilder()
        var anyReset = false
        var anyMitm = false
        var anyTimeout = false
        var anyError = false
        val tags = HashSet<String>()

        for ((host, probe) in probeResults) {
            details.appendLine("$host:443 -> ${probe.detail}")
            when (probe.outcome) {
                TlsOutcome.CLEAN -> Unit
                TlsOutcome.RESET -> {
                    anyReset = true
                    tags.add(TAG_DPI_RESET)
                }
                TlsOutcome.SSL_ERROR -> {
                    anyMitm = true
                    tags.add(TAG_TLS_MITM)
                }
                TlsOutcome.TIMEOUT -> {
                    anyTimeout = true
                    tags.add(TAG_TLS_TIMEOUT)
                }
                TlsOutcome.OTHER_ERROR -> {
                    anyError = true
                }
            }
        }

        val elapsed = (System.nanoTime() - t0) / 1_000_000
        val status = when {
            anyReset || anyMitm -> CheckStatus.BLOCKED
            anyTimeout || anyError -> CheckStatus.WARNING
            else -> CheckStatus.PASS
        }
        val summary = when {
            anyReset -> "Connection Reset during TLS/SNI handshake (DPI)"
            anyMitm -> "TLS handshake/certificate rejected (possible MITM)"
            anyTimeout -> "Timed out / slow network"
            anyError -> "TCP/TLS connection failed"
            else -> "Clean TLS 1.2/1.3 SNI handshake (${hosts.joinToString(", ")})"
        }
        DiagnosticCheckResult(
            kind = CheckKind.TLS_SNI_DPI,
            status = status,
            latencyMs = elapsed,
            summary = summary,
            rawDetails = details.toString().trim(),
            tags = tags,
        )
    }

    internal enum class TlsOutcome { CLEAN, RESET, TIMEOUT, SSL_ERROR, OTHER_ERROR }
    internal data class TlsProbeResult(val outcome: TlsOutcome, val detail: String)

    internal fun probeTlsSni(
        host: String,
        timeoutMs: Int,
        connectIp: String? = null,
        port: Int = 443,
        tracker: TimeoutTracker? = null,
    ): TlsProbeResult {
        val rawSocket = Socket()
        var sslSocket: SSLSocket? = null
        var step = "TCP connect"
        val targetIp = connectIp ?: host
        val trackerKey = "tls_${host}_$port"
        return try {
            tracker?.enter(trackerKey, "$host:$port [$step]")
            rawSocket.connect(InetSocketAddress(targetIp, port), timeoutMs)
            rawSocket.soTimeout = timeoutMs
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket(rawSocket, host, port, true) as SSLSocket
            sslSocket = ssl
            val params = ssl.sslParameters
            params.serverNames = listOf(SNIHostName(host))
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
            step = "TLS handshake"
            tracker?.enter(trackerKey, "$host:$port [$step]")
            ssl.startHandshake()
            val session = ssl.session
            TlsProbeResult(TlsOutcome.CLEAN, "OK (${session.protocol}, ${session.cipherSuite})")
        } catch (e: SocketTimeoutException) {
            TlsProbeResult(
                TlsOutcome.TIMEOUT,
                "Timed out during $step to $host:$port (${e.message ?: "${timeoutMs} ms"})",
            )
        } catch (e: SSLException) {
            val msg = (e.message ?: "").lowercase()
            if (msg.contains("reset") || msg.contains("broken pipe") || msg.contains("eof") || msg.contains("closed")) {
                TlsProbeResult(TlsOutcome.RESET, "Connection Reset (SSLException: ${e.message})")
            } else {
                TlsProbeResult(TlsOutcome.SSL_ERROR, "SSLException: ${e.message}")
            }
        } catch (e: SocketException) {
            val msg = (e.message ?: "").lowercase()
            if (msg.contains("reset") || msg.contains("econnreset") || msg.contains("broken pipe")) {
                TlsProbeResult(TlsOutcome.RESET, "Connection Reset (${e.message})")
            } else {
                TlsProbeResult(TlsOutcome.OTHER_ERROR, "SocketException: ${e.message}")
            }
        } catch (e: Exception) {
            TlsProbeResult(TlsOutcome.OTHER_ERROR, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            tracker?.exit(trackerKey)
            try { sslSocket?.close() } catch (_: Exception) {}
            try { rawSocket.close() } catch (_: Exception) {}
        }
    }

    internal suspend fun runUdpQuicCheck(
        domain: String,
        tracker: TimeoutTracker = TimeoutTracker(),
    ): DiagnosticCheckResult = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val timeout = minOf(perCheckTimeoutMs.toInt(), 3_500)
        val details = StringBuilder()

        var udpDnsTimedOut = false
        tracker.enter("udp_dns", "UDP 1.1.1.1:53 [DNS]")
        val udpDnsOk = try {
            probeUdpDns("1.1.1.1", 53, domain, timeout)
            val line = "UDP 1.1.1.1:53 (DNS) -> Response received"
            details.appendLine(line)
            tracker.record(line)
            true
        } catch (e: Exception) {
            udpDnsTimedOut = isTimeoutException(e)
            val line = if (udpDnsTimedOut) {
                "UDP 1.1.1.1:53 (DNS) -> TIMED OUT after ${timeout} ms (${e.message})"
            } else {
                "UDP 1.1.1.1:53 (DNS) -> ${e.javaClass.simpleName}: ${e.message}"
            }
            details.appendLine(line)
            tracker.record(line)
            false
        } finally {
            tracker.exit("udp_dns")
        }

        val quicHost = if (domain == DEFAULT_DOMAIN) "youtube.com" else domain
        var quicTimedOut = false
        tracker.enter("udp_quic", "UDP $quicHost:443 [QUIC]")
        val quicOk = try {
            probeQuicInitial(quicHost, 443, timeout)
            val line = "UDP $quicHost:443 (QUIC) -> Response received"
            details.appendLine(line)
            tracker.record(line)
            true
        } catch (e: Exception) {
            quicTimedOut = isTimeoutException(e)
            val line = if (quicTimedOut) {
                "UDP $quicHost:443 (QUIC) -> TIMED OUT after ${timeout} ms (${e.message})"
            } else {
                "UDP $quicHost:443 (QUIC) -> ${e.javaClass.simpleName}: ${e.message}"
            }
            details.appendLine(line)
            tracker.record(line)
            false
        } finally {
            tracker.exit("udp_quic")
        }

        val elapsed = (System.nanoTime() - t0) / 1_000_000
        val tags = HashSet<String>()
        val (status, summary) = when {
            udpDnsOk && quicOk -> CheckStatus.PASS to "UDP/53 and QUIC (UDP/443) reachable"
            udpDnsOk && !quicOk -> {
                tags.add(TAG_QUIC_TIMEOUT)
                val msg = if (quicTimedOut) {
                    "UDP/53 open, QUIC (UDP/443) timed out / slow network"
                } else {
                    "UDP/53 open, QUIC (UDP/443) blocked"
                }
                CheckStatus.WARNING to msg
            }
            !udpDnsOk && quicOk -> {
                val msg = if (udpDnsTimedOut) {
                    "QUIC (UDP/443) open, UDP/53 timed out / slow network"
                } else {
                    "QUIC (UDP/443) open, UDP/53 blocked"
                }
                CheckStatus.WARNING to msg
            }
            udpDnsTimedOut || quicTimedOut -> {
                tags.add(TAG_QUIC_TIMEOUT)
                CheckStatus.WARNING to "Timed out / slow network"
            }
            else -> {
                tags.add(TAG_UDP_BLOCKED)
                CheckStatus.BLOCKED to "Strict UDP blocking (UDP/53 & QUIC/443 failed)"
            }
        }

        DiagnosticCheckResult(
            kind = CheckKind.UDP_QUIC,
            status = status,
            latencyMs = elapsed,
            summary = summary,
            rawDetails = details.toString().trim(),
            tags = tags,
        )
    }

    /**
     * Lightweight concurrent UDP/53 probe of Cloudflare, Google and Quad9 (1500 ms timeout each).
     * Returns the fastest reachable preset and its latency; falls back to [DnsPreset.CLOUDFLARE].
     */
    suspend fun benchmarkFastestDns(
        domain: String = DEFAULT_DOMAIN,
        probe: (serverIp: String, timeoutMs: Int) -> Unit = { ip, t -> probeUdpDns(ip, 53, domain, t) },
    ): DnsBenchmarkResult = withContext(Dispatchers.IO) {
        val results = BENCHMARK_CANDIDATES.map { preset ->
            async {
                val start = System.nanoTime()
                val ok = try {
                    probe(preset.v4.first(), DNS_BENCHMARK_TIMEOUT_MS)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                preset to (if (ok) (System.nanoTime() - start) / 1_000_000L else null)
            }
        }.awaitAll().toMap()
        pickFastestDns(results)
    }

    private fun probeUdpDns(serverIp: String, port: Int, domain: String, timeoutMs: Int) {
        val query = buildDnsQueryPacket(domain)
        DatagramSocket().use { socket ->
            socket.soTimeout = timeoutMs
            val addr = InetAddress.getByName(serverIp)
            socket.send(DatagramPacket(query, query.size, addr, port))
            val buf = ByteArray(512)
            val resp = DatagramPacket(buf, buf.size)
            socket.receive(resp)
            if (resp.length < 12) throw IOException("Short DNS UDP response (${resp.length}B)")
        }
    }

    private fun buildDnsQueryPacket(domain: String): ByteArray {
        val labels = domain.split('.').filter { it.isNotEmpty() }
        val qnameLen = labels.sumOf { 1 + it.length } + 1
        val buf = ByteBuffer.allocate(12 + qnameLen + 4)
        // Header: random ID, standard query (RD=1), QDCOUNT=1
        buf.putShort((SecureRandom().nextInt() and 0xFFFF).toShort())
        buf.putShort(0x0100.toShort())
        buf.putShort(1)
        buf.putShort(0)
        buf.putShort(0)
        buf.putShort(0)
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            buf.put(bytes.size.toByte())
            buf.put(bytes)
        }
        buf.put(0) // root label
        buf.putShort(1) // QTYPE = A
        buf.putShort(1) // QCLASS = IN
        return buf.array()
    }

    /**
     * Sends an RFC 9000 greased-version QUIC Initial long-header UDP datagram (padded to 1200 bytes)
     * to port 443 so compliant QUIC servers immediately respond with a Version Negotiation packet
     * instead of silently dropping an undecryptable v1 payload.
     */
    private fun probeQuicInitial(host: String, port: Int, timeoutMs: Int) {
        val packet = ByteArray(1200)
        val rng = SecureRandom()
        packet[0] = 0xC0.toByte() // Long header, Fixed bit, Initial (0x00)
        // RFC 9000 reserved/greased version (0x?a?a?a?a) triggers Version Negotiation
        packet[1] = 0x0A; packet[2] = 0x0A; packet[3] = 0x0A; packet[4] = 0x0A
        packet[5] = 8 // DCID len
        val dcid = ByteArray(8).also { rng.nextBytes(it) }
        System.arraycopy(dcid, 0, packet, 6, 8)
        packet[14] = 8 // SCID len
        val scid = ByteArray(8).also { rng.nextBytes(it) }
        System.arraycopy(scid, 0, packet, 15, 8)

        DatagramSocket().use { socket ->
            socket.soTimeout = timeoutMs
            val addr = InetAddress.getByName(host)
            socket.send(DatagramPacket(packet, packet.size, addr, port))
            val buf = ByteArray(1500)
            val resp = DatagramPacket(buf, buf.size)
            socket.receive(resp)
            if (resp.length <= 0) throw IOException("Empty QUIC response")
        }
    }
}
