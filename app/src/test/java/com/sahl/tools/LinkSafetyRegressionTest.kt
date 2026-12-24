package com.sahl.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkSafetyRegressionTest {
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
                BrandImpersonationMatcher.findMatch("example.com", "/safe-$code-bankish/login", null))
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
        assertEquals(VirusTotalSeverity.DANGEROUS, SafetyMessagePolicy.virusTotalSeverity(2))
        assertEquals(VirusTotalSeverity.DANGEROUS, SafetyMessagePolicy.virusTotalSeverity(93))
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
