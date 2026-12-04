package com.sahl.tools

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class NetworkDiagnosticTest {

    @Test
    fun sanitizeDomainDefaultsAndStripsSchemes() {
        assertEquals("youtube.com", NetworkDiagnosticEngine.sanitizeDomain(null))
        assertEquals("youtube.com", NetworkDiagnosticEngine.sanitizeDomain("   "))
        assertEquals("youtube.com", NetworkDiagnosticEngine.sanitizeDomain("https://youtube.com/watch?v=123"))
        assertEquals("example.org", NetworkDiagnosticEngine.sanitizeDomain("  HTTP://Example.ORG:443/path "))
        assertEquals("youtube.com", NetworkDiagnosticEngine.sanitizeDomain("bad domain with spaces"))
    }

    @Test
    fun bogonAndPrivateIpsAreDetected() {
        assertTrue(NetworkDiagnosticEngine.isBogonOrPrivateIp("0.0.0.0"))
        assertTrue(NetworkDiagnosticEngine.isBogonOrPrivateIp("127.0.0.1"))
        assertTrue(NetworkDiagnosticEngine.isBogonOrPrivateIp("10.0.0.1"))
        assertTrue(NetworkDiagnosticEngine.isBogonOrPrivateIp("172.16.5.4"))
        assertTrue(NetworkDiagnosticEngine.isBogonOrPrivateIp("192.168.1.1"))
        assertTrue(NetworkDiagnosticEngine.isBogonOrPrivateIp("169.254.10.2"))
        assertTrue(NetworkDiagnosticEngine.isBogonOrPrivateIp("100.64.0.1"))
        assertTrue(NetworkDiagnosticEngine.isBogonOrPrivateIp("::1"))
        assertTrue(NetworkDiagnosticEngine.isBogonOrPrivateIp("fc00::1"))

        assertFalse(NetworkDiagnosticEngine.isBogonOrPrivateIp("142.250.190.46"))
        assertFalse(NetworkDiagnosticEngine.isBogonOrPrivateIp("1.1.1.1"))
        assertFalse(NetworkDiagnosticEngine.isBogonOrPrivateIp("8.8.8.8"))
    }

    @Test
    fun parseDohARecordsExtractsType1Answers() {
        val json = """
            {
              "Status": 0,
              "Answer": [
                {"name": "youtube.com", "type": 5, "data": "alias.example.com"},
                {"name": "youtube.com", "type": 1, "data": "142.250.190.46"},
                {"name": "youtube.com", "type": 1, "data": "142.250.190.78"}
              ]
            }
        """.trimIndent()
        assertEquals(listOf("142.250.190.46", "142.250.190.78"), NetworkDiagnosticEngine.parseDohARecords(json))
        assertEquals(emptyList<String>(), NetworkDiagnosticEngine.parseDohARecords("{}"))
        assertEquals(emptyList<String>(), NetworkDiagnosticEngine.parseDohARecords("not-json"))
    }

    @Test
    fun prefixOverlapDetectsSameCdnSubnet() {
        assertTrue(
            NetworkDiagnosticEngine.hasPrefixOverlap(
                listOf("142.250.190.14"),
                listOf("142.250.72.206")
            )
        )
        assertFalse(
            NetworkDiagnosticEngine.hasPrefixOverlap(
                listOf("198.51.100.1"),
                listOf("142.250.72.206")
            )
        )
    }

    @Test
    fun verdictAllPassReturnsNoBlockDetected() {
        val results = listOf(
            pass(CheckKind.CAPTIVE_PORTAL),
            pass(CheckKind.DNS_INTEGRITY),
            pass(CheckKind.TLS_SNI_DPI),
            pass(CheckKind.UDP_QUIC),
        )
        val verdict = NetworkDiagnosticEngine.generateVerdict(results)
        assertEquals(VerdictLevel.OK, verdict.level)
        assertTrue(verdict.title.contains("No Block", ignoreCase = true))
        assertTrue(verdict.advice.contains("throttling", ignoreCase = true))
    }

    @Test
    fun verdictCaptivePortalTakesPrecedence() {
        val results = listOf(
            DiagnosticCheckResult(
                CheckKind.CAPTIVE_PORTAL,
                CheckStatus.WARNING,
                120,
                "Captive portal redirect",
                tags = setOf(NetworkDiagnosticEngine.TAG_CAPTIVE_PORTAL),
            ),
            DiagnosticCheckResult(
                CheckKind.DNS_INTEGRITY,
                CheckStatus.BLOCKED,
                50,
                "DNS failed",
                tags = setOf(NetworkDiagnosticEngine.TAG_DNS_BLOCKED),
            ),
        )
        val verdict = NetworkDiagnosticEngine.generateVerdict(results)
        assertEquals(VerdictLevel.BLOCKED, verdict.level)
        assertTrue(verdict.title.contains("Captive Portal", ignoreCase = true))
    }

    @Test
    fun verdictDnsBlockSuggestsDohOrPrivateDns() {
        val results = listOf(
            pass(CheckKind.CAPTIVE_PORTAL),
            DiagnosticCheckResult(
                CheckKind.DNS_INTEGRITY,
                CheckStatus.BLOCKED,
                40,
                "Bogon IP 127.0.0.1",
                tags = setOf(NetworkDiagnosticEngine.TAG_DNS_BLOCKED, NetworkDiagnosticEngine.TAG_DNS_BOGON),
            ),
            pass(CheckKind.TLS_SNI_DPI),
            pass(CheckKind.UDP_QUIC),
        )
        val verdict = NetworkDiagnosticEngine.generateVerdict(results)
        assertEquals(VerdictLevel.BLOCKED, verdict.level)
        assertTrue(verdict.title.contains("DNS Block", ignoreCase = true))
        assertTrue(verdict.advice.contains("DoH", ignoreCase = true) || verdict.advice.contains("Private DNS", ignoreCase = true))
    }

    @Test
    fun verdictDpiResetSuggestsBypassOrTcpVpn() {
        val results = listOf(
            pass(CheckKind.CAPTIVE_PORTAL),
            pass(CheckKind.DNS_INTEGRITY),
            DiagnosticCheckResult(
                CheckKind.TLS_SNI_DPI,
                CheckStatus.BLOCKED,
                85,
                "Connection Reset",
                tags = setOf(NetworkDiagnosticEngine.TAG_DPI_RESET),
            ),
            pass(CheckKind.UDP_QUIC),
        )
        val verdict = NetworkDiagnosticEngine.generateVerdict(results)
        assertEquals(VerdictLevel.BLOCKED, verdict.level)
        assertTrue(verdict.title.contains("DPI", ignoreCase = true))
        assertTrue(verdict.advice.contains("Bypass", ignoreCase = true) || verdict.advice.contains("VPN", ignoreCase = true))
    }

    @Test
    fun verdictDnsAndDpiCombined() {
        val results = listOf(
            pass(CheckKind.CAPTIVE_PORTAL),
            DiagnosticCheckResult(
                CheckKind.DNS_INTEGRITY,
                CheckStatus.BLOCKED,
                30,
                "DNS blocked",
                tags = setOf(NetworkDiagnosticEngine.TAG_DNS_BLOCKED),
            ),
            DiagnosticCheckResult(
                CheckKind.TLS_SNI_DPI,
                CheckStatus.BLOCKED,
                90,
                "Connection reset",
                tags = setOf(NetworkDiagnosticEngine.TAG_DPI_RESET),
            ),
            pass(CheckKind.UDP_QUIC),
        )
        val verdict = NetworkDiagnosticEngine.generateVerdict(results)
        assertEquals(VerdictLevel.BLOCKED, verdict.level)
        assertTrue(verdict.title.contains("DNS", ignoreCase = true))
        assertTrue(verdict.title.contains("DPI", ignoreCase = true))
    }

    @Test
    fun verdictUdpBlockedSuggestsTcpFallback() {
        val results = listOf(
            pass(CheckKind.CAPTIVE_PORTAL),
            pass(CheckKind.DNS_INTEGRITY),
            pass(CheckKind.TLS_SNI_DPI),
            DiagnosticCheckResult(
                CheckKind.UDP_QUIC,
                CheckStatus.BLOCKED,
                2000,
                "Strict UDP blocking",
                tags = setOf(NetworkDiagnosticEngine.TAG_UDP_BLOCKED),
            ),
        )
        val verdict = NetworkDiagnosticEngine.generateVerdict(results)
        assertEquals(VerdictLevel.BLOCKED, verdict.level)
        assertTrue(verdict.title.contains("UDP", ignoreCase = true))
    }

    @Test
    fun verdictWarningReturnsWarningLevel() {
        val results = listOf(
            pass(CheckKind.CAPTIVE_PORTAL),
            pass(CheckKind.DNS_INTEGRITY),
            pass(CheckKind.TLS_SNI_DPI),
            DiagnosticCheckResult(
                CheckKind.UDP_QUIC,
                CheckStatus.WARNING,
                2000,
                "QUIC timed out",
                tags = setOf(NetworkDiagnosticEngine.TAG_QUIC_TIMEOUT),
            ),
        )
        val verdict = NetworkDiagnosticEngine.generateVerdict(results)
        assertEquals(VerdictLevel.WARNING, verdict.level)
    }

    @Test
    fun formatReportIncludesDomainVerdictAndChecks() {
        val results = listOf(pass(CheckKind.CAPTIVE_PORTAL))
        val verdict = DiagnosticVerdict(VerdictLevel.OK, "No Block Detected", "All clear")
        val report = NetworkDiagnosticEngine.formatReport("youtube.com", results, verdict)
        assertTrue(report.contains("Target: youtube.com"))
        assertTrue(report.contains("No Block Detected"))
        assertTrue(report.contains("CAPTIVE_PORTAL: PASS"))
    }

    @Test
    fun phase2FlagAndStubState() = runTest {
        assertTrue(NetworkDiagnosticFlags.ENABLE_LOCAL_DPI_BYPASS)
        val stub: LocalBypassController = StubLocalBypassController()
        assertEquals(BypassState.IDLE, stub.status.value)
        assertTrue(stub.start().isFailure)
        assertTrue(stub.stop().isSuccess)
        assertEquals(BypassState.IDLE, stub.status.value)
    }

    @Test
    fun dnsHostAssessmentAllowsValidCdnDivergenceWhenTlsIsClean() {
        val res = NetworkDiagnosticEngine.assessDnsHost(
            sysIps = listOf("142.250.190.46"),
            dohIps = listOf("192.178.50.78"),
            tlsOnSysIp = DnsTlsProbeStatus.CLEAN,
        )
        assertEquals(CheckStatus.PASS, res.status)
        assertTrue(res.summary.contains("CDN", ignoreCase = true))
    }

    @Test
    fun dnsHostAssessmentAllowsPublicIpWhenDohUnreachable() {
        val res = NetworkDiagnosticEngine.assessDnsHost(
            sysIps = listOf("142.250.190.46"),
            dohIps = null,
            tlsOnSysIp = DnsTlsProbeStatus.CLEAN,
        )
        assertEquals(CheckStatus.PASS, res.status)
    }

    @Test
    fun dnsHostAssessmentBlocksOnCertMismatchOrBogonOrEmpty() {
        val certFail = NetworkDiagnosticEngine.assessDnsHost(
            sysIps = listOf("203.0.113.10"),
            dohIps = listOf("142.250.190.46"),
            tlsOnSysIp = DnsTlsProbeStatus.CERT_OR_MITM,
        )
        assertEquals(CheckStatus.BLOCKED, certFail.status)

        val bogon = NetworkDiagnosticEngine.assessDnsHost(
            sysIps = listOf("127.0.0.1"),
            dohIps = listOf("142.250.190.46"),
            tlsOnSysIp = DnsTlsProbeStatus.NOT_CHECKED,
        )
        assertEquals(CheckStatus.BLOCKED, bogon.status)

        val emptySys = NetworkDiagnosticEngine.assessDnsHost(
            sysIps = emptyList(),
            dohIps = listOf("142.250.190.46"),
            tlsOnSysIp = DnsTlsProbeStatus.NOT_CHECKED,
        )
        assertEquals(CheckStatus.BLOCKED, emptySys.status)
    }

    @Test
    fun recommendWifiFixMapsEachFailureCorrectly() {
        val allPass = listOf(
            pass(CheckKind.CAPTIVE_PORTAL),
            pass(CheckKind.DNS_INTEGRITY),
            pass(CheckKind.TLS_SNI_DPI),
            pass(CheckKind.UDP_QUIC),
        )
        assertEquals(null, NetworkDiagnosticEngine.recommendWifiFix(allPass))

        val base = WifiFixConfig(
            blockQuic = false,
            cleanDns = false,
            safeMtu = false,
            dpiBypass = false,
            dpiPreset = DpiPreset.AGGRESSIVE,
            splitTunnelMode = SplitTunnelMode.SELECTED_APPS,
            selectedPackages = setOf("com.google.android.youtube"),
        )

        val udpOnly = NetworkDiagnosticEngine.recommendWifiFix(
            listOf(
                pass(CheckKind.CAPTIVE_PORTAL),
                pass(CheckKind.DNS_INTEGRITY),
                pass(CheckKind.TLS_SNI_DPI),
                DiagnosticCheckResult(CheckKind.UDP_QUIC, CheckStatus.WARNING, 2000, "QUIC timeout"),
            ),
            base,
        )!!
        assertTrue(udpOnly.blockQuic)
        assertTrue(udpOnly.safeMtu)
        assertFalse(udpOnly.cleanDns)
        assertFalse(udpOnly.dpiBypass)
        assertEquals(DpiPreset.AGGRESSIVE, udpOnly.dpiPreset)
        assertEquals(setOf("com.google.android.youtube"), udpOnly.selectedPackages)

        val dnsAndTls = NetworkDiagnosticEngine.recommendWifiFix(
            listOf(
                pass(CheckKind.CAPTIVE_PORTAL),
                DiagnosticCheckResult(CheckKind.DNS_INTEGRITY, CheckStatus.BLOCKED, 30, "DNS blocked"),
                DiagnosticCheckResult(CheckKind.TLS_SNI_DPI, CheckStatus.BLOCKED, 80, "Reset"),
                pass(CheckKind.UDP_QUIC),
            ),
            base,
        )!!
        assertTrue(dnsAndTls.cleanDns)
        assertTrue(dnsAndTls.dpiBypass)
        assertFalse(dnsAndTls.blockQuic)
    }

    @Test
    fun netShieldTunnelYamlIncludesIpv4AndIpv6() {
        val yaml = NetShieldTunnelConfig.buildTunnelYaml(mtu = 1280)
        assertTrue(yaml.contains("mtu: 1280"))
        assertTrue(yaml.contains("ipv4: 198.18.0.1"))
        assertTrue(yaml.contains("ipv6: fd00:1:fd00::1"))
        assertTrue(yaml.contains("port: 10808"))
        assertTrue(yaml.contains("address: 127.0.0.1"))
    }

    @Test
    fun netShieldRoutesAndDnsCoverDualStack() {
        val routes = NetShieldTunnelConfig.defaultRoutes()
        assertTrue(routes.contains("0.0.0.0" to 0))
        assertTrue(routes.contains("::" to 0))

        val dnsEnabled = NetShieldTunnelConfig.dnsServers(cleanDns = true)
        assertEquals(
            listOf("1.1.1.1", "8.8.8.8", "2606:4700:4700::1111", "2001:4860:4860::8888"),
            dnsEnabled,
        )
        assertEquals(emptyList<String>(), NetShieldTunnelConfig.dnsServers(cleanDns = false))
    }

    @Test
    fun netShieldLanExclusionsProtectLocalSubnetsWithoutExcludingTun() {
        val excluded = NetShieldTunnelConfig.excludedLanPrefixes()
        assertEquals(
            listOf(
                "192.168.0.0" to 16,
                "172.16.0.0" to 12,
                "169.254.0.0" to 16,
                "fe80::" to 10,
            ),
            excluded,
        )
        val excludedAddrs = excluded.map { it.first }.toSet()
        assertFalse(excludedAddrs.contains(NetShieldTunnelConfig.TUN_IPV4))
        assertFalse(excludedAddrs.contains(NetShieldTunnelConfig.TUN_IPV6))
        assertFalse(excludedAddrs.any { it.startsWith("10.") })
    }

    @Test
    fun hasGlobalIpv6RejectsLoopbackLinkLocalUlaAndMissingDefaultRoute() {
        val loopback = InetAddress.getByName("::1") as Inet6Address
        val linkLocal = InetAddress.getByName("fe80::1") as Inet6Address
        val ulaFc = InetAddress.getByName("fc00::1") as Inet6Address
        val ulaFd = InetAddress.getByName("fd12:3456:789a::1") as Inet6Address
        val globalV6 = InetAddress.getByName("2001:4860:4860::8888") as Inet6Address
        val ipv4 = InetAddress.getByName("192.168.1.10")

        assertFalse(NetShieldTunnelConfig.isGlobalRoutableIpv6(loopback))
        assertFalse(NetShieldTunnelConfig.isGlobalRoutableIpv6(linkLocal))
        assertFalse(NetShieldTunnelConfig.isGlobalRoutableIpv6(ulaFc))
        assertFalse(NetShieldTunnelConfig.isGlobalRoutableIpv6(ulaFd))
        assertTrue(NetShieldTunnelConfig.isGlobalRoutableIpv6(globalV6))

        assertFalse(NetShieldTunnelConfig.hasGlobalIpv6(null))
        assertFalse(NetShieldTunnelConfig.hasGlobalIpv6(listOf(ipv4), hasDefaultIpv6Route = true))
        assertFalse(NetShieldTunnelConfig.hasGlobalIpv6(listOf(linkLocal, ulaFd), hasDefaultIpv6Route = true))
        assertFalse(NetShieldTunnelConfig.hasGlobalIpv6(listOf(globalV6), hasDefaultIpv6Route = false))
        assertTrue(NetShieldTunnelConfig.hasGlobalIpv6(listOf(ipv4, linkLocal, globalV6), hasDefaultIpv6Route = true))
    }

    @Test
    fun netShieldIpv4OnlyConfigOmitsIpv6RoutesDnsAndYaml() {
        assertEquals(listOf("0.0.0.0" to 0), NetShieldTunnelConfig.defaultRoutes(enableIpv6 = false))
        assertEquals(listOf("1.1.1.1", "8.8.8.8"), NetShieldTunnelConfig.dnsServers(cleanDns = true, enableIpv6 = false))
        assertFalse(NetShieldTunnelConfig.excludedLanPrefixes(enableIpv6 = false).any { it.first == "fe80::" })

        val yamlV4 = NetShieldTunnelConfig.buildTunnelYaml(mtu = 1280, enableIpv6 = false)
        assertTrue(yamlV4.contains("ipv4: 198.18.0.1"))
        assertFalse(yamlV4.contains("ipv6:"))
    }

    @Test
    fun isRecommendedFixSatisfiedChecksActiveStateAndRequiredToggles() {
        val quicWarnReport = listOf(
            pass(CheckKind.CAPTIVE_PORTAL),
            pass(CheckKind.DNS_INTEGRITY),
            pass(CheckKind.TLS_SNI_DPI),
            DiagnosticCheckResult(CheckKind.UDP_QUIC, CheckStatus.WARNING, 2000, "QUIC timed out"),
        )
        val quicOnlyConfig = WifiFixConfig(
            blockQuic = true,
            safeMtu = true,
            cleanDns = false,
            dpiBypass = false,
        )

        assertFalse(NetworkDiagnosticEngine.isRecommendedFixSatisfied(quicWarnReport, BypassState.IDLE, quicOnlyConfig))
        assertFalse(NetworkDiagnosticEngine.isRecommendedFixSatisfied(quicWarnReport, BypassState.STARTING, quicOnlyConfig))
        assertFalse(NetworkDiagnosticEngine.isRecommendedFixSatisfied(quicWarnReport, BypassState.ERROR, quicOnlyConfig))
        assertTrue(NetworkDiagnosticEngine.isRecommendedFixSatisfied(quicWarnReport, BypassState.RUNNING, quicOnlyConfig))

        // Disabling a required toggle (blockQuic or safeMtu) invalidates satisfaction immediately
        assertFalse(
            NetworkDiagnosticEngine.isRecommendedFixSatisfied(
                quicWarnReport,
                BypassState.RUNNING,
                quicOnlyConfig.copy(blockQuic = false),
            )
        )
        assertFalse(
            NetworkDiagnosticEngine.isRecommendedFixSatisfied(
                quicWarnReport,
                BypassState.RUNNING,
                quicOnlyConfig.copy(safeMtu = false),
            )
        )

        // Multi-issue report requires all corresponding toggles
        val dnsAndTlsReport = listOf(
            pass(CheckKind.CAPTIVE_PORTAL),
            DiagnosticCheckResult(CheckKind.DNS_INTEGRITY, CheckStatus.BLOCKED, 30, "DNS blocked"),
            DiagnosticCheckResult(CheckKind.TLS_SNI_DPI, CheckStatus.BLOCKED, 80, "Reset"),
            pass(CheckKind.UDP_QUIC),
        )
        assertFalse(
            NetworkDiagnosticEngine.isRecommendedFixSatisfied(
                dnsAndTlsReport,
                BypassState.RUNNING,
                WifiFixConfig(cleanDns = true, dpiBypass = false),
            )
        )
        assertTrue(
            NetworkDiagnosticEngine.isRecommendedFixSatisfied(
                dnsAndTlsReport,
                BypassState.RUNNING,
                WifiFixConfig(cleanDns = true, dpiBypass = true),
            )
        )

        // All-PASS report has no recommended fix to mitigate
        val allPassReport = listOf(
            pass(CheckKind.CAPTIVE_PORTAL),
            pass(CheckKind.DNS_INTEGRITY),
            pass(CheckKind.TLS_SNI_DPI),
            pass(CheckKind.UDP_QUIC),
        )
        assertFalse(NetworkDiagnosticEngine.isRecommendedFixSatisfied(allPassReport, BypassState.RUNNING, WifiFixConfig()))
    }

    @Test
    fun defaultTimeoutIs8000Ms() {
        assertEquals(8_000L, NetworkDiagnosticEngine.DEFAULT_TIMEOUT_MS)
    }

    @Test
    fun timeoutDuringCheckClassifiesAsWarningWithStalledHostAndStepDetails() = runTest {
        val engine = NetworkDiagnosticEngine(perCheckTimeoutMs = 100L)
        val result = engine.executeCheckWithTimeout(CheckKind.DNS_INTEGRITY) { tracker ->
            tracker.record("youtube.com [System DNS]: 142.250.190.46")
            tracker.enter("dns_doh_manifest", "manifest.googlevideo.com [DoH 1.1.1.1]")
            delay(500L)
            pass(CheckKind.DNS_INTEGRITY)
        }
        assertEquals(CheckStatus.WARNING, result.status)
        assertTrue(result.summary.contains("Timed out / slow network"))
        assertTrue(result.summary.contains("manifest.googlevideo.com"))
        assertTrue(result.rawDetails.contains("manifest.googlevideo.com [DoH 1.1.1.1]"))
        assertTrue(result.rawDetails.contains("youtube.com [System DNS]"))
    }

    @Test
    fun probeTlsSniLogsHostAndStepOnTimeoutAndDetectsReset() {
        val engine = NetworkDiagnosticEngine(perCheckTimeoutMs = 8_000L)

        // 1. Stalled TLS handshake -> TIMEOUT with host:port and step in detail
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val acceptThread = thread(start = true) {
                try {
                    val client = server.accept()
                    Thread.sleep(600L)
                    client.close()
                } catch (_: Exception) {
                }
            }
            val probe = engine.probeTlsSni("127.0.0.1", timeoutMs = 150, port = server.localPort)
            assertEquals(NetworkDiagnosticEngine.TlsOutcome.TIMEOUT, probe.outcome)
            assertTrue(probe.detail.contains("TLS handshake"))
            assertTrue(probe.detail.contains("127.0.0.1:${server.localPort}"))
            acceptThread.join(1_000L)
        }

        // 2. Immediate TCP RST -> RESET (confirmed block)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val acceptThread = thread(start = true) {
                try {
                    val client = server.accept()
                    client.setSoLinger(true, 0)
                    client.close()
                } catch (_: Exception) {
                }
            }
            val probe = engine.probeTlsSni("127.0.0.1", timeoutMs = 1_000, port = server.localPort)
            assertEquals(NetworkDiagnosticEngine.TlsOutcome.RESET, probe.outcome)
            acceptThread.join(1_000L)
        }
    }

    private fun pass(kind: CheckKind) = DiagnosticCheckResult(
        kind = kind,
        status = CheckStatus.PASS,
        latencyMs = 25,
        summary = "OK",
    )
}

class DnsPresetTest {
    @Test
    fun presetsExposeExpectedServers() {
        assertEquals(listOf("94.140.14.14", "94.140.15.15"), DnsPreset.ADGUARD_ADBLOCK.v4)
        assertEquals(listOf("2620:fe::fe", "2620:fe::9"), DnsPreset.QUAD9.v6)
        assertEquals(listOf("8.8.8.8", "8.8.4.4"), DnsPreset.GOOGLE.v4)
        assertEquals(DnsPreset.AUTO_FASTEST, WifiFixConfig().dnsPreset)
        assertEquals(DnsPreset.AUTO_FASTEST, DnsPreset.fromId("bogus"))
        assertEquals(DnsPreset.GOOGLE, DnsPreset.fromId(DnsPreset.GOOGLE.id))
    }

    @Test
    fun resolveHandlesAutoAndFixed() {
        assertEquals(DnsPreset.QUAD9, DnsPreset.resolve(DnsPreset.AUTO_FASTEST, DnsPreset.QUAD9))
        assertEquals(DnsPreset.CLOUDFLARE, DnsPreset.resolve(DnsPreset.AUTO_FASTEST, null))
        assertEquals(DnsPreset.CLOUDFLARE, DnsPreset.resolve(DnsPreset.AUTO_FASTEST, DnsPreset.ADGUARD_ADBLOCK))
        assertEquals(DnsPreset.ADGUARD_ADBLOCK, DnsPreset.resolve(DnsPreset.ADGUARD_ADBLOCK, DnsPreset.GOOGLE))
    }

    @Test
    fun dnsServersUsesPresetAndIpv6OnlyWhenAvailable() {
        val p = DnsPreset.CLOUDFLARE
        assertEquals(p.v4 + p.v6, NetShieldTunnelConfig.dnsServers(true, true, p))
        assertEquals(p.v4, NetShieldTunnelConfig.dnsServers(true, false, p))
        assertEquals(emptyList<String>(), NetShieldTunnelConfig.dnsServers(false, true, p))
        assertEquals(DnsPreset.CLOUDFLARE.v4, NetShieldTunnelConfig.dnsServers(true, false, DnsPreset.AUTO_FASTEST))
    }

    @Test
    fun pickFastestDnsChoosesLowestReachable() {
        val r = NetworkDiagnosticEngine.pickFastestDns(
            mapOf(DnsPreset.CLOUDFLARE to 40L, DnsPreset.GOOGLE to 12L, DnsPreset.QUAD9 to null),
        )
        assertEquals(DnsBenchmarkResult(DnsPreset.GOOGLE, 12L), r)
    }

    @Test
    fun pickFastestDnsFallsBackToCloudflare() {
        val r = NetworkDiagnosticEngine.pickFastestDns(mapOf(DnsPreset.GOOGLE to null, DnsPreset.QUAD9 to null))
        assertEquals(DnsPreset.CLOUDFLARE, r.preset)
    }

    @Test
    fun benchmarkFastestDnsUsesProbeLatencies() = kotlinx.coroutines.runBlocking {
        val r = NetworkDiagnosticEngine().benchmarkFastestDns(probe = { ip, _ ->
            when (ip) {
                "9.9.9.9" -> Thread.sleep(10)
                "8.8.8.8" -> Thread.sleep(300)
                else -> throw java.io.IOException("unreachable")
            }
        })
        assertEquals(DnsPreset.QUAD9, r.preset)
        assertTrue(r.latencyMs in 0..250)
        val none = NetworkDiagnosticEngine().benchmarkFastestDns(probe = { _, _ -> throw java.io.IOException("x") })
        assertEquals(DnsPreset.CLOUDFLARE, none.preset)
    }
}

class NetShieldUpgradeTest {
    @Test
    fun oneTapPresetsApplyAndMatchWhilePreservingAppFilterAndPushSafe() {
        val base = WifiFixConfig(
            dpiPreset = DpiPreset.AGGRESSIVE,
            splitTunnelMode = SplitTunnelMode.SELECTED_APPS,
            selectedPackages = setOf("com.example.app"),
            excludePushApps = false,
        )

        val hotel = NetShieldPreset.HOTEL_TRAVEL.applyTo(base)
        assertTrue(hotel.blockQuic)
        assertTrue(hotel.safeMtu)
        assertTrue(hotel.cleanDns)
        assertEquals(DnsPreset.AUTO_FASTEST, hotel.dnsPreset)
        assertFalse(hotel.dpiBypass)
        assertTrue(NetShieldPreset.HOTEL_TRAVEL.matches(hotel))
        assertEquals(DpiPreset.AGGRESSIVE, hotel.dpiPreset)
        assertEquals(SplitTunnelMode.SELECTED_APPS, hotel.splitTunnelMode)
        assertEquals(setOf("com.example.app"), hotel.selectedPackages)
        assertFalse(hotel.excludePushApps)

        val adblock = NetShieldPreset.ADBLOCK_DAILY.applyTo(base)
        assertFalse(adblock.blockQuic)
        assertFalse(adblock.safeMtu)
        assertTrue(adblock.cleanDns)
        assertEquals(DnsPreset.ADGUARD_ADBLOCK, adblock.dnsPreset)
        assertFalse(adblock.dpiBypass)
        assertTrue(NetShieldPreset.ADBLOCK_DAILY.matches(adblock))

        val unblock = NetShieldPreset.UNBLOCK_DPI.applyTo(base)
        assertTrue(unblock.blockQuic)
        assertTrue(unblock.safeMtu)
        assertTrue(unblock.cleanDns)
        assertEquals(DnsPreset.AUTO_FASTEST, unblock.dnsPreset)
        assertTrue(unblock.dpiBypass)
        assertTrue(NetShieldPreset.UNBLOCK_DPI.matches(unblock))

        // Manual override unmatches the preset
        assertFalse(NetShieldPreset.UNBLOCK_DPI.matches(unblock.copy(blockQuic = false)))
    }

    @Test
    fun statusSummaryFormatsOneLineNotificationText() {
        val cfg = NetShieldPreset.ADBLOCK_DAILY.applyTo(WifiFixConfig()).copy(blockQuic = true)
        assertEquals(
            "Wi-Fi · AdGuard · Block QUIC",
            NetShieldTunnelConfig.buildStatusSummary("Wi-Fi", cfg, DnsPreset.ADGUARD_ADBLOCK),
        )
        val dpiCfg = NetShieldPreset.UNBLOCK_DPI.applyTo(WifiFixConfig())
        assertEquals(
            "4G/5G · Cloudflare · Block QUIC · DPI Bypass",
            NetShieldTunnelConfig.buildStatusSummary("4G/5G", dpiCfg, DnsPreset.CLOUDFLARE),
        )
    }

    @Test
    fun pushSafeDefaultsAndPackageList() {
        assertTrue(WifiFixConfig().excludePushApps)
        assertEquals(
            listOf(
                "com.google.android.gms",
                "com.whatsapp",
                "org.thoughtcrime.securesms",
                "com.microsoft.teams",
                "com.microsoft.office.outlook",
                "com.google.android.gm",
                "eu.faircode.email",
            ),
            NetShieldTunnelConfig.PUSH_SAFE_PACKAGES,
        )
    }

    @Test
    fun stubControllerExposesQuicBlockedCountAndReload() = runTest {
        val stub = StubLocalBypassController()
        assertEquals(0L, stub.getQuicBlockedCount())
        assertTrue(stub.reload().isFailure)
    }

    @Test
    fun isAdBlockDnsResponseDetectsNxdomainZeroIpAndAllowsPublicIp() {
        // NXDOMAIN (rcode = 3)
        val nxdomain = byteArrayOf(
            0x12, 0x34, 0x81.toByte(), 0x83.toByte(),
            0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )
        assertTrue(NetShieldTunnelConfig.isAdBlockDnsResponse(nxdomain))

        // Helper to build minimal 1-question, 1-A-record response
        fun aRecordResponse(ipBytes: ByteArray): ByteArray = byteArrayOf(
            0x12, 0x34, 0x81.toByte(), 0x80.toByte(),
            0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00,
            // Question: a.b
            0x01, 'a'.code.toByte(), 0x01, 'b'.code.toByte(), 0x00,
            0x00, 0x01, 0x00, 0x01,
            // Answer: pointer 0xC00C, TYPE A, CLASS IN, TTL 60, RDLEN 4
            0xC0.toByte(), 0x0C,
            0x00, 0x01, 0x00, 0x01,
            0x00, 0x00, 0x00, 0x3C,
            0x00, 0x04,
            ipBytes[0], ipBytes[1], ipBytes[2], ipBytes[3],
        )

        assertTrue(NetShieldTunnelConfig.isAdBlockDnsResponse(aRecordResponse(byteArrayOf(0, 0, 0, 0))))
        assertFalse(NetShieldTunnelConfig.isAdBlockDnsResponse(aRecordResponse(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))))
    }
}
