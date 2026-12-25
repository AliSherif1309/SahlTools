package com.sahl.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkSafetyRegressionTest {
    @Test fun trustedHostMatchingIsExactAndDoesNotTrustParentOrChildDomains() {
        val trusted = setOf("release-assets.githubusercontent.com")
        assertTrue(LinkSafety.isTrustedHost("release-assets.githubusercontent.com", trusted))
        assertFalse(LinkSafety.isTrustedHost("githubusercontent.com", trusted))
        assertFalse(LinkSafety.isTrustedHost("other.githubusercontent.com", trusted))
        assertFalse(LinkSafety.isTrustedHost("release-assets.githubusercontent.com.evil.test", trusted))
        assertFalse(LinkSafety.isTrustedHost("www.release-assets.githubusercontent.com", trusted))
    }

    @Test fun exactHostTrustToggleAddsThenRemovesOnlyThatHost() {
        val initiallyEmpty = emptySet<String>()
        val trusted = LinkSafety.toggleTrustedHost(initiallyEmpty, "release-assets.githubusercontent.com")
        assertTrue(LinkSafety.isTrustedHost("release-assets.githubusercontent.com", trusted))
        assertFalse(LinkSafety.isTrustedHost("githubusercontent.com", trusted))
        val untrusted = LinkSafety.toggleTrustedHost(trusted, "release-assets.githubusercontent.com")
        assertTrue(untrusted.isEmpty())
        assertFalse(LinkSafety.isTrustedHost("release-assets.githubusercontent.com", untrusted))
    }

    @Test fun hostNormalizationDoesNotCollapseWwwOrSubdomains() {
        assertEquals("www.example.com", LinkSafety.normHost(" WWW.Example.com. "))
    }

    @Test fun signedGithubApkDoesNotImpersonateQatarBank() {
        val url = "https://release-assets.githubusercontent.com/...?sig=qnb123&jwt=eyJ...&response-content-disposition=attachment; filename=SahlQibla-v2.50.apk"
        val uri = java.net.URI(url.replace(" ", "%20"))
        assertNull(BrandImpersonationMatcher.findMatch(uri.host, uri.path, uri.rawQuery))
    }

    @Test fun qibSpoofInHostnameIsDetected() {
        val uri = java.net.URI("https://qib-login-verify.example.com/auth")
        val match = BrandImpersonationMatcher.findMatch(uri.host, uri.path, uri.rawQuery)
        assertNotNull(match)
        assertEquals("qatar_banks", match?.id)
    }

    @Test fun qnbSpoofInPathIsDetected() {
        val uri = java.net.URI("https://evil.com/qnb/login")
        val match = BrandImpersonationMatcher.findMatch(uri.host, uri.path, uri.rawQuery)
        assertNotNull(match)
        assertEquals("qatar_banks", match?.id)
    }

    @Test fun shortCodesRequireTokenBoundaries() {
        assertNull(BrandImpersonationMatcher.findMatch("example.com", "/SahlQibla-v2.50.apk", null))
        assertNull(BrandImpersonationMatcher.findMatch("example.com", "/qibber/login", null))
    }

    @Test fun supportedBankAcronymsMatchOnlyAsWholeTokens() {
        for (code in listOf("qib", "qnb", "cbq", "qibk", "dib", "adcb")) {
            assertNotNull("$code should be detected as a delimited token",
                BrandImpersonationMatcher.findMatch("$code-login.example.com", "/auth", null))
            assertNull("$code must not match inside a longer token",
                BrandImpersonationMatcher.findMatch("example.com", "/safe${code}bankish/login", null))
        }
    }

    @Test fun signedAndHighEntropyQueryValuesAreNotScanned() {
        val query = "sig=qnb123&jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.signature&redirect=https%3A%2F%2Fsafe.example%2Fhome"
        assertNull(BrandImpersonationMatcher.findMatch("example.com", "/", query))
    }

    @Test fun humanReadableRedirectQueryIsScanned() {
        val query = "next=https%3A%2F%2Fqnb-login.example%2Fauth"
        assertNotNull(BrandImpersonationMatcher.findMatch("evil.com", "/", query))
    }

    @Test fun virusTotalSeverityThresholds() {
        assertEquals(VirusTotalSeverity.CLEAN, SafetyMessagePolicy.virusTotalSeverity(0))
        assertEquals(VirusTotalSeverity.LOW_CONFIDENCE, SafetyMessagePolicy.virusTotalSeverity(1))
        assertEquals(VirusTotalSeverity.LOW_CONFIDENCE, SafetyMessagePolicy.virusTotalSeverity(2))
        assertEquals(VirusTotalSeverity.DANGEROUS, SafetyMessagePolicy.virusTotalSeverity(2, tier1Flagged = true))
        assertEquals(VirusTotalSeverity.DANGEROUS, SafetyMessagePolicy.virusTotalSeverity(3))
        assertEquals(VirusTotalSeverity.DANGEROUS, SafetyMessagePolicy.virusTotalSeverity(93))
    }

    @Test fun trustedDomainSuppressesOneToFourVtFlagsButNotFiveOrIndependentBlocks() {
        val clean = OfflineDeceptionDetector.analyze("https://github.com/project")
        val redirect = RedirectResult(CheckState.DONE, listOf("https://github.com/project"))
        val mature = RdapResult(RdapStatus.FOUND, ageDays = 900L)
        val doh = DohThreatResult(CheckState.DONE, cloudflareChecked = true, quad9Checked = true)
        for (count in 1..4) {
            val result = UnifiedVerdictEngine.evaluate(clean, redirect, mature, doh, false,
                virusTotal = VirusTotalResult(VtCheckState.DONE, malicious = count, total = 93), trustedDomain = true)
            assertEquals("Trusted domain suppresses $count VT flags", LinkVerdictLevel.SAFE, result.level)
        }
        val five = UnifiedVerdictEngine.evaluate(clean, redirect, mature, doh, false,
            virusTotal = VirusTotalResult(VtCheckState.DONE, malicious = 5, total = 93), trustedDomain = true)
        assertEquals(LinkVerdictLevel.DANGEROUS, five.level)
        val blocked = UnifiedVerdictEngine.evaluate(clean, redirect, mature, doh.copy(quad9Blocked = true), false,
            virusTotal = VirusTotalResult(VtCheckState.DONE, malicious = 1, total = 93), trustedDomain = true)
        assertEquals(LinkVerdictLevel.DANGEROUS, blocked.level)
        val openPhishBlocked = UnifiedVerdictEngine.evaluate(clean, redirect, mature, doh, true,
            virusTotal = VirusTotalResult(VtCheckState.DONE, malicious = 1, total = 93), trustedDomain = true)
        assertEquals(LinkVerdictLevel.DANGEROUS, openPhishBlocked.level)
        val hashBlocked = UnifiedVerdictEngine.evaluate(clean, redirect, mature, doh, false, hashBlocklistHit = true,
            virusTotal = VirusTotalResult(VtCheckState.DONE, malicious = 1, total = 93), trustedDomain = true)
        assertEquals(LinkVerdictLevel.DANGEROUS, hashBlocked.level)
    }

    @Test fun cleanBannerRequiresZeroWarningsAndCompletedZeroFlagScan() {
        assertTrue(SafetyMessagePolicy.canShowNoWarningSigns(false, false, 0))
        assertFalse(SafetyMessagePolicy.canShowNoWarningSigns(true, false, 0))
        assertFalse(SafetyMessagePolicy.canShowNoWarningSigns(false, true, 0))
        assertFalse(SafetyMessagePolicy.canShowNoWarningSigns(false, false, 1))
        assertFalse(SafetyMessagePolicy.canShowNoWarningSigns(false, false, null))
        assertFalse(SafetyMessagePolicy.canShowNoWarningSigns(false, false, 0, confirmedThreat = true))
    }
}
