package com.sahl.tools

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.temporal.ChronoUnit

class SahlLinkUpgradeTest {

    // ───── 1. Recommended Actions: Non-Breaking Rules ─────

    @Test
    fun githubSignedApkPreservesAllAuthAndSignedParameters() = runTest {
        val signedUrl =
            "https://release-assets.githubusercontent.com/github-production-release-asset/12345/app.apk" +
                "?sp=r&sv=2018-11-09&sr=b&spr=https&se=2026-12-30T00%3A00%3A00Z" +
                "&skt=2026-12-24T00%3A00%3A00Z&ske=2026-12-25T00%3A00%3A00Z&sks=b&skv=2018-11-09" +
                "&sktid=abc&skoid=def&sig=qnb123%2Bxyz%3D&jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig" +
                "&response-content-disposition=attachment%3B%20filename%3DSahlQibla-v2.50.apk" +
                "&response-content-type=application%2Foctet-stream" +
                "&X-Amz-Signature=deadbeef&X-Amz-Credential=cred"

        val plan = LinkOptimizer.buildPlan(signedUrl)
        assertFalse("Signed GitHub URL must not strip any signed/auth parameters", plan.hasActions)
        assertEquals(signedUrl, plan.hardenedUrl)
        assertTrue(plan.removedTrackingParams.isEmpty())
        assertTrue(plan.hardenedUrl.contains("sig=qnb123%2Bxyz%3D"))
        assertTrue(plan.hardenedUrl.contains("sr=b"))
        assertTrue(plan.hardenedUrl.contains("jwt="))
        assertTrue(plan.hardenedUrl.contains("response-content-disposition="))
        assertTrue(plan.hardenedUrl.contains("X-Amz-Signature=deadbeef"))
    }

    @Test
    fun youtubeAndFacebookStripOnlyTrackersAndKeepFunctionalParams() = runTest {
        val ytUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&si=AbCdEf123&feature=shared&t=42&utm_source=share"
        val ytPlan = LinkOptimizer.buildPlan(ytUrl)
        assertTrue(ytPlan.hasActions)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42", ytPlan.hardenedUrl)
        assertEquals(listOf("si", "feature", "utm_source"), ytPlan.removedTrackingParams)

        val fbUrl = "https://example.com/article?id=99&page=2&fbclid=IwAR12345&utm_medium=social&utm_campaign=launch"
        val fbPlan = LinkOptimizer.buildPlan(fbUrl)
        assertTrue(fbPlan.hasActions)
        assertEquals("https://example.com/article?id=99&page=2", fbPlan.hardenedUrl)
        assertEquals(listOf("fbclid", "utm_medium", "utm_campaign"), fbPlan.removedTrackingParams)
    }

    @Test
    fun twitterShareParamsStrippedWhileOAuthParamsPreserved() = runTest {
        val xUrl = "https://x.com/sahlapps/status/123456?s=20&t=AbCdEfGhIj"
        val xPlan = LinkOptimizer.buildPlan(xUrl)
        assertTrue(xPlan.hasActions)
        assertEquals("https://x.com/sahlapps/status/123456", xPlan.hardenedUrl)

        val oauthUrl = "https://accounts.example.com/callback?code=abc123&state=xyz789&utm_source=email"
        val oauthPlan = LinkOptimizer.buildPlan(oauthUrl)
        assertEquals("https://accounts.example.com/callback?code=abc123&state=xyz789", oauthPlan.hardenedUrl)
    }

    @Test
    fun httpsUpgradeVerifiedForPublicHostsAndSkippedForLocalLanIps() = runTest {
        var probedHosts = 0
        val prober: suspend (String) -> Boolean = { probedHosts++; true }

        // Local/private hosts MUST skip HTTPS probe & upgrade
        val localUrls = listOf(
            "http://localhost:8080/dashboard",
            "http://127.0.0.1/status",
            "http://10.0.0.1/router",
            "http://192.168.1.1/login",
            "http://172.16.0.5/panel",
            "http://172.31.255.10/app",
            "http://printer.local/config"
        )
        for (localUrl in localUrls) {
            val plan = LinkOptimizer.buildPlan(localUrl, httpsProber = prober)
            assertFalse("Local host must not be upgraded: $localUrl", plan.hasActions)
            assertEquals(localUrl, plan.hardenedUrl)
            assertFalse(plan.httpsUnsupported)
        }
        assertEquals("HTTPS prober must never run for local/private hosts", 0, probedHosts)

        // Public host with working HTTPS -> upgraded
        val publicOk = LinkOptimizer.buildPlan("http://example.com/docs?utm_source=news", httpsProber = { true })
        assertTrue(publicOk.hasActions)
        assertEquals("https://example.com/docs", publicOk.hardenedUrl)
        assertTrue(publicOk.fixes.any { it.type == FixType.UPGRADE_HTTPS })
        assertTrue(publicOk.fixes.any { it.type == FixType.STRIP_TRACKERS })
        assertFalse(publicOk.httpsUnsupported)

        // Public host WITHOUT working HTTPS -> NOT upgraded, sets httpsUnsupported
        val publicFail = LinkOptimizer.buildPlan("http://legacy.example.com/page", httpsProber = { false })
        assertFalse(publicFail.hasActions)
        assertEquals("http://legacy.example.com/page", publicFail.hardenedUrl)
        assertTrue(publicFail.httpsUnsupported)
    }

    @Test
    fun wrapperUnwrapperExtractsFacebookGoogleOutlookAndProofpointTargets() = runTest {
        val fbWrap = "https://l.facebook.com/l.php?u=https%3A%2F%2Fexample.com%2Fnews%3Ffbclid%3D999&h=AT0"
        val fbPlan = LinkOptimizer.buildPlan(fbWrap)
        assertEquals("https://example.com/news", fbPlan.hardenedUrl)
        assertTrue(fbPlan.fixes.any { it.type == FixType.UNWRAP_REDIRECT })

        val googleWrap = "https://www.google.com/url?q=https%3A%2F%2Fgithub.com%2FAliSherif1309&sa=D"
        assertEquals("https://github.com/AliSherif1309", LinkOptimizer.buildPlan(googleWrap).hardenedUrl)

        val outlookWrap = "https://eur01.safelinks.protection.outlook.com/?url=https%3A%2F%2Fdocs.example.org%2Fguide&data=05"
        assertEquals("https://docs.example.org/guide", LinkOptimizer.buildPlan(outlookWrap).hardenedUrl)

        val ppV2 = "https://urldefense.proofpoint.com/v2/url?u=https-3A__example.org_safe_path&d=Dw"
        assertEquals("https://example.org/safe/path", LinkOptimizer.buildPlan(ppV2).hardenedUrl)

        val ppV3 = "https://urldefense.com/v3/__https://example.org/report__;!!AbCdEf!"
        assertEquals("https://example.org/report", LinkOptimizer.buildPlan(ppV3).hardenedUrl)
    }

    @Test
    fun invisibleCharsAndUserInfoSpoofingAreCleanedAtomically() = runTest {
        val deceptive = "https://paypal.com@evil.example/\u202Elogin\u200B?utm_source=sms"
        val plan = LinkOptimizer.buildPlan(deceptive)
        assertTrue(plan.hasActions)
        assertEquals("https://evil.example/login", plan.hardenedUrl)
        assertTrue(plan.fixes.any { it.type == FixType.CLEAN_DECEPTION })
        assertTrue(plan.fixes.any { it.type == FixType.STRIP_TRACKERS })
    }

    // ───── 2. Layer 1: RDAP Domain Age Parsing & <30d Flagging ─────

    @Test
    fun rdapParsesRegistrationDateAndFlagsDomainsUnder30Days() = runTest {
        val now = Instant.parse("2026-12-24T12:00:00Z")
        val oldDate = now.minus(365L * 18, ChronoUnit.DAYS).toString()
        val newDate = now.minus(5L, ChronoUnit.DAYS).toString()

        val oldJson = """{"ldhName":"github.com","events":[{"eventAction":"last changed","eventDate":"2026-01-01T00:00:00Z"},{"eventAction":"registration","eventDate":"$oldDate"}]}"""
        val newJson = """{"ldhName":"fresh-shop.example","events":[{"eventAction":"registration","eventDate":"$newDate"}]}"""

        val oldRes = RdapClient.lookup("github.com", nowMs = now.toEpochMilli(), fetcher = { oldJson })
        assertEquals(RdapStatus.FOUND, oldRes.status)
        assertFalse(oldRes.isNewDomain)
        assertTrue((oldRes.ageDays ?: 0L) >= 365L * 18)

        val newRes = RdapClient.lookup("fresh-shop.example", nowMs = now.toEpochMilli(), fetcher = { newJson })
        assertEquals(RdapStatus.FOUND, newRes.status)
        assertTrue(newRes.isNewDomain)
        assertEquals(5L, newRes.ageDays)

        val unsupported = RdapClient.lookup("unsupported.tld", nowMs = now.toEpochMilli(), fetcher = { null })
        assertEquals(RdapStatus.UNAVAILABLE, unsupported.status)
        assertFalse(unsupported.isNewDomain)
    }

    // ───── 3. Layer 2: Dual DoH (Cloudflare Security + Quad9 Differential) ─────

    @Test
    fun cloudflareZeroIpIsFlaggedAsBlocked() = runTest {
        val cfBlockedJson = """{"Status":0,"Answer":[{"name":"malware.test.","type":1,"TTL":60,"data":"0.0.0.0"}]}"""
        val cleanJson = """{"Status":0,"Answer":[{"name":"malware.test.","type":1,"TTL":60,"data":"93.184.216.34"}]}"""

        val res = DualDohClient.checkHost("malware.test") { url ->
            when {
                url.contains("security.cloudflare-dns.com") -> cfBlockedJson
                else -> cleanJson
            }
        }
        assertTrue(res.cloudflareBlocked)
        assertFalse(res.quad9Blocked)
    }

    @Test
    fun quad9NxdomainIsFlaggedOnlyWhenStandardDnsResolves() = runTest {
        val nxdomainJson = """{"Status":3}"""
        val resolvedJson = """{"Status":0,"Answer":[{"name":"phish.test.","type":1,"TTL":60,"data":"203.0.113.10"}]}"""

        // Case A: Quad9 NXDOMAIN + Standard DNS resolves -> Quad9 BLOCKED
        val blocked = DualDohClient.checkHost("phish.test") { url ->
            when {
                url.contains("dns.quad9.net") -> nxdomainJson
                else -> resolvedJson
            }
        }
        assertTrue("Quad9 NXDOMAIN while standard DNS resolves must be flagged", blocked.quad9Blocked)
        assertFalse(blocked.cloudflareBlocked)

        // Case B: BOTH Quad9 and Standard DNS return NXDOMAIN -> domain simply doesn't exist (NOT blocked)
        val nonExistent = DualDohClient.checkHost("does-not-exist-xyz.test") { _ -> nxdomainJson }
        assertFalse("NXDOMAIN on both Quad9 and standard DNS must NOT be flagged as Quad9 block", nonExistent.quad9Blocked)
        assertFalse(nonExistent.cloudflareBlocked)
    }

    // ───── 4. Layer 3: OpenPhish Lookup ─────

    @Test
    fun openPhishExactLookupMatchesNormalizedUrls() {
        val feed = OpenPhishStore.parseFeedLines(
            """
            https://evil-phish.example/login/
            http://steal.example/verify?step=1
            not-a-url
            """.trimIndent()
        )
        assertTrue(OpenPhishStore.containsInSet("https://EVIL-PHISH.example/login", feed))
        assertTrue(OpenPhishStore.containsInSet("http://steal.example/verify?step=1", feed))
        assertFalse(OpenPhishStore.containsInSet("https://evil-phish.example/other", feed))
    }

    // ───── 5. Layer 4: Safe Redirect Chain Unwrapper ─────

    @Test
    fun redirectUnwrapperFollowsShortlinkHopsAndFlagsCrossDomainRedirect() = runTest {
        val hopsMap = mapOf(
            "https://bit.ly/3xyz" to "https://t.co/hop2",
            "https://t.co/hop2" to "https://final-dest.example/offer"
        )
        val res = RedirectUnwrapper.unwrap("https://bit.ly/3xyz", onlyIfShortener = true) { url ->
            hopsMap[url]
        }
        assertEquals(2, res.hopCount)
        assertEquals("https://final-dest.example/offer", res.finalUrl)
        assertTrue(res.isCrossDomainShortlinkRedirect)
    }

    // ───── 6. Layer 5: Offline Punycode / Homograph / BiDi / Userinfo Detection ─────

    @Test
    fun deceptionDetectorFlagsPunycodeHomographBidiAndUserInfo() {
        val puny = OfflineDeceptionDetector.analyze("https://xn--pple-43d.com/login")
        assertTrue(puny.hasPunycodeOrHomograph)

        // Mixed Cyrillic 'а' (\u0430) + Latin 'pple.com'
        val mixedScript = OfflineDeceptionDetector.analyze("https://\u0430pple.com/signin")
        assertTrue(mixedScript.hasPunycodeOrHomograph)

        val bidi = OfflineDeceptionDetector.analyze("https://example.com/\u202Efdp.exe")
        assertTrue(bidi.hasInvisibleChars)

        val userInfo = OfflineDeceptionDetector.analyze("https://qnb.com@evil.example/login")
        assertTrue(userInfo.hasUserInfoSpoof)

        val apkSigned = OfflineDeceptionDetector.analyze(
            "https://release-assets.githubusercontent.com/dl?response-content-disposition=attachment%3B%20filename%3DApp.apk"
        )
        assertTrue(apkSigned.isExecutableDownload)
        assertEquals("APK File", apkSigned.downloadLabel)
        assertNull(apkSigned.impersonatedBrand)
    }

    // ───── 7. Unified Verdict Precedence & Non-Contradiction ─────

    @Test
    fun unifiedVerdictPrecedenceIsDeterministicAndNeverContradictory() {
        val cleanDec = OfflineDeceptionDetector.analyze("https://github.com/AliSherif1309/SahlTools")
        val directRedir = RedirectResult(CheckState.DONE, listOf("https://github.com/AliSherif1309/SahlTools"))
        val matureRdap = RdapResult(RdapStatus.FOUND, 0L, ageDays = 6500L)
        val cleanDoh = DohThreatResult(CheckState.DONE, cloudflareBlocked = false, quad9Blocked = false, cloudflareChecked = true, quad9Checked = true)
        val cleanVt = VirusTotalResult(VtCheckState.DONE, malicious = 0, suspicious = 0, total = 93)

        // All clean -> SAFE
        val safe = UnifiedVerdictEngine.evaluate(cleanDec, directRedir, matureRdap, cleanDoh, openPhishHit = false, virusTotal = cleanVt)
        assertEquals(LinkVerdictLevel.SAFE, safe.level)
        assertTrue(safe.reasons.isEmpty())

        // Domain age < 30 days -> CAUTION
        val newDomain = UnifiedVerdictEngine.evaluate(cleanDec, directRedir, RdapResult(RdapStatus.FOUND, 0L, ageDays = 5L), cleanDoh, openPhishHit = false, virusTotal = cleanVt)
        assertEquals(LinkVerdictLevel.CAUTION, newDomain.level)
        assertEquals(VerdictReason.NEW_DOMAIN_UNDER_30D, newDomain.primaryReason)

        // One engine on an established, otherwise clean domain remains SAFE.
        val lowVt = UnifiedVerdictEngine.evaluate(cleanDec, directRedir, matureRdap, cleanDoh, openPhishHit = false,
            virusTotal = VirusTotalResult(VtCheckState.DONE, malicious = 1, suspicious = 0, total = 93))
        assertEquals(LinkVerdictLevel.SAFE, lowVt.level)
        assertTrue(lowVt.reasons.isEmpty())

        // One engine on a new domain is Caution.
        val newDomainOneFlag = UnifiedVerdictEngine.evaluate(cleanDec, directRedir,
            RdapResult(RdapStatus.FOUND, 0L, ageDays = 5L), cleanDoh, openPhishHit = false,
            virusTotal = VirusTotalResult(VtCheckState.DONE, malicious = 1, suspicious = 0, total = 93))
        assertEquals(LinkVerdictLevel.CAUTION, newDomainOneFlag.level)

        // Two minor flags are Caution; three or more are Dangerous.
        val twoMinor = UnifiedVerdictEngine.evaluate(cleanDec, directRedir, matureRdap, cleanDoh, false,
            virusTotal = VirusTotalResult(VtCheckState.DONE, malicious = 2, total = 93))
        assertEquals(LinkVerdictLevel.CAUTION, twoMinor.level)
        val threeFlags = UnifiedVerdictEngine.evaluate(cleanDec, directRedir, matureRdap, cleanDoh, false,
            virusTotal = VirusTotalResult(VtCheckState.DONE, malicious = 3, total = 93))
        assertEquals(LinkVerdictLevel.DANGEROUS, threeFlags.level)

        val tierOne = UnifiedVerdictEngine.evaluate(cleanDec, directRedir, matureRdap, cleanDoh, false,
            virusTotal = VirusTotalResult(VtCheckState.DONE, malicious = 2, total = 93, tier1Flagged = true))
        assertEquals(LinkVerdictLevel.DANGEROUS, tierOne.level)

        // Trust suppresses 1-4 VT-only flags, but never independent feed blocks or >=5 flags.
        val trustedTwo = UnifiedVerdictEngine.evaluate(cleanDec, directRedir, matureRdap, cleanDoh, false,
            virusTotal = VirusTotalResult(VtCheckState.DONE, malicious = 2, total = 93, tier1Flagged = true), trustedDomain = true)
        assertEquals(LinkVerdictLevel.SAFE, trustedTwo.level)
        val trustedFive = UnifiedVerdictEngine.evaluate(cleanDec, directRedir, matureRdap, cleanDoh, false,
            virusTotal = VirusTotalResult(VtCheckState.DONE, malicious = 5, total = 93), trustedDomain = true)
        assertEquals(LinkVerdictLevel.DANGEROUS, trustedFive.level)

        // Unencrypted HTTP on public host -> CAUTION
        val httpDec = OfflineDeceptionDetector.analyze("http://example.com/page")
        val httpVerdict = UnifiedVerdictEngine.evaluate(httpDec, directRedir, matureRdap, cleanDoh, openPhishHit = false)
        assertEquals(LinkVerdictLevel.CAUTION, httpVerdict.level)
        assertEquals(VerdictReason.UNENCRYPTED_HTTP, httpVerdict.primaryReason)

        // Local LAN HTTP -> SAFE (not flagged as public unencrypted HTTP)
        val lanDec = OfflineDeceptionDetector.analyze("http://192.168.1.1/status")
        val lanVerdict = UnifiedVerdictEngine.evaluate(lanDec, directRedir, RdapResult(RdapStatus.SKIPPED), cleanDoh, openPhishHit = false)
        assertEquals(LinkVerdictLevel.SAFE, lanVerdict.level)

        // Quad9 block overrides everything -> DANGEROUS
        val q9Blocked = UnifiedVerdictEngine.evaluate(cleanDec, directRedir, matureRdap, cleanDoh.copy(quad9Blocked = true), openPhishHit = false, virusTotal = cleanVt)
        assertEquals(LinkVerdictLevel.DANGEROUS, q9Blocked.level)
        assertEquals(VerdictReason.QUAD9_BLOCKED, q9Blocked.primaryReason)

        // VirusTotal >= 3 engines -> DANGEROUS.
        val vtDanger = UnifiedVerdictEngine.evaluate(cleanDec, directRedir, matureRdap, cleanDoh, openPhishHit = false, virusTotal = VirusTotalResult(VtCheckState.DONE, malicious = 3, suspicious = 0, total = 93))
        assertEquals(LinkVerdictLevel.DANGEROUS, vtDanger.level)
        assertEquals(VerdictReason.VIRUSTOTAL_DANGEROUS, vtDanger.primaryReason)

        // OpenPhish hit -> DANGEROUS
        val opDanger = UnifiedVerdictEngine.evaluate(cleanDec, directRedir, matureRdap, cleanDoh, openPhishHit = true, virusTotal = cleanVt)
        assertEquals(LinkVerdictLevel.DANGEROUS, opDanger.level)
        assertEquals(VerdictReason.OPENPHISH_LISTED, opDanger.primaryReason)

        // Homograph -> DANGEROUS
        val homoDanger = UnifiedVerdictEngine.evaluate(OfflineDeceptionDetector.analyze("https://xn--pple-43d.com/"), directRedir, matureRdap, cleanDoh, openPhishHit = false)
        assertEquals(LinkVerdictLevel.DANGEROUS, homoDanger.level)
        assertEquals(VerdictReason.HOMOGRAPH_PUNYCODE, homoDanger.primaryReason)
    }
}
