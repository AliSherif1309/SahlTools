package com.sahl.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the SahlTools 10x audit fixes:
 * - Backslash phishing URL parser differential
 * - Multi-tenant hosting domain extraction & private/CGNAT/ULA SSRF blocks
 * - Exact AR<->EN keyboard layout mapping (including 'b' -> 'لا' and shifted ligatures)
 * - CallGuard pattern validation (rejecting degenerate "+" / "*")
 * - ScamGuard BiDi RTL phone parsing & embedded phishing URL fusion
 * - QuickAnswer Arabic-Indic digit math/units & balanced parentheses
 * - Proof UTF-16 code-point offset mapping & overlapping fixAll safety
 * - OTP space-separated code extraction
 * - NetShield LAN exclusion (including 10.0.0.0/8 & fc00::/7)
 */
class AuditUpgradesRegressionTest {

    @Test
    fun parseUrlSplitsBackslashAuthorityToPreventPhishingBypass() {
        val parsed = LinkOptimizer.parseUrl("https://evil.com\\.google.com/login")
        assertNotNull(parsed)
        assertEquals("evil.com", parsed!!.host)
        assertEquals("/.google.com/login", parsed.path)
        assertEquals("evil.com", OfflineDeceptionDetector.extractRegistrableDomain(parsed.host))
    }

    @Test
    fun multiTenantHostingIsolatesPhishingSubdomains() {
        assertEquals("fake-bank.pages.dev", OfflineDeceptionDetector.extractRegistrableDomain("fake-bank.pages.dev"))
        assertEquals("phish.firebaseapp.com", OfflineDeceptionDetector.extractRegistrableDomain("sub.phish.firebaseapp.com"))
        assertEquals("evil.github.io", OfflineDeceptionDetector.extractRegistrableDomain("evil.github.io"))
        assertEquals("qnb.com.qa", OfflineDeceptionDetector.extractRegistrableDomain("www.qnb.com.qa"))
    }

    @Test
    fun privateHostBlocksCgnatIpv6UlaMappedAndNumericLiterals() {
        assertTrue(LinkOptimizer.isPrivateOrLocalHost("100.64.0.1"))
        assertTrue(LinkOptimizer.isPrivateOrLocalHost("100.127.255.254"))
        assertTrue(LinkOptimizer.isPrivateOrLocalHost("fe80::1"))
        assertTrue(LinkOptimizer.isPrivateOrLocalHost("fd00::1"))
        assertTrue(LinkOptimizer.isPrivateOrLocalHost("::ffff:127.0.0.1"))
        assertTrue(LinkOptimizer.isPrivateOrLocalHost("2130706433"))
        assertTrue(LinkOptimizer.isPrivateOrLocalHost("0x7f000001"))
        assertFalse(LinkOptimizer.isPrivateOrLocalHost("1.1.1.1"))
        assertFalse(LinkOptimizer.isPrivateOrLocalHost("example.com"))
    }

    @Test
    fun sensitiveQueryParamDetectionProtectsTokensFromAutoVirusTotal() {
        assertTrue(LinkOptimizer.hasSensitiveQueryParams("https://example.com/reset?token=abc123"))
        assertTrue(LinkOptimizer.hasSensitiveQueryParams("https://example.com/cb?code=xyz&state=123"))
        assertFalse(LinkOptimizer.hasSensitiveQueryParams("https://example.com/article?utm_source=x&page=2"))
    }

    @Test
    fun textToolsArEnKeyboardLayoutHandlesLigaturesAndFullAlphabet() {
        assertEquals("مرحبا", TextTools.enToAr("lvpfh"))
        assertEquals("لا", TextTools.enToAr("b"))
        assertEquals("لآ", TextTools.enToAr("B"))
        assertEquals("لأ", TextTools.enToAr("G"))
        assertEquals("لإ", TextTools.enToAr("T"))
        assertEquals("؟", TextTools.enToAr("?"))
        assertEquals("b", TextTools.arToEn("لا"))
        assertEquals("B", TextTools.arToEn("لآ"))
        assertEquals("G", TextTools.arToEn("لأ"))
        assertEquals("T", TextTools.arToEn("لإ"))
        assertEquals("hello", TextTools.arToEn(TextTools.enToAr("hello")))
        assertEquals("browser", TextTools.arToEn(TextTools.enToAr("browser")))
    }

    @Test
    fun callGuardRejectsDegeneratePatternsThatWouldBlockAllCalls() {
        assertFalse(CallGuard.isValidPattern("+"))
        assertFalse(CallGuard.isValidPattern("*"))
        assertFalse(CallGuard.isValidPattern("+*"))
        assertFalse(CallGuard.isValidPattern("12"))
        assertFalse(CallGuard.matches("+97455551234", "+"))
        assertFalse(CallGuard.matches("+97455551234", "*"))
        assertTrue(CallGuard.isValidPattern("+234"))
        assertTrue(CallGuard.isValidPattern("0800*"))
        assertTrue(CallGuard.matches("+234801234567", "+234"))
        assertTrue(CallGuard.matches("+97408001234", "0800*"))
    }

    @Test
    fun scamGuardHandlesRtlBidiPhonesAndEmbeddedPhishingLinks() {
        val scorer = MessageScamScorer()
        val rtlForeign = scorer.evaluate(
            MessageInput(
                senderTitle = "\u202A+44 7911 123456\u202C",
                senderPhone = "\u202A+44 7911 123456\u202C",
                isKnownContact = false,
                body = "بريد قطر: شحنتك معلقة يرجى تحديث البيانات خلال 24 ساعة"
            )
        )
        assertEquals(RiskLevel.HIGH_RISK, rtlForeign.level)
        assertTrue(rtlForeign.reasons.any { it.code == "FOREIGN_NUMBER_LOCAL_ENTITY" })

        val phishLink = scorer.evaluate(
            MessageInput(
                senderTitle = "+97450000000",
                senderPhone = "+97450000000",
                isKnownContact = false,
                body = "Check your statement at https://qnb-verify.xyz/login"
            )
        )
        assertTrue(phishLink.reasons.any { it.code == "DECEPTIVE_LINK" })
        assertTrue(phishLink.score >= 55)
    }

    @Test
    fun quickAnswerEvaluatesArabicDigitsMathAndRejectsUnclosedParens() {
        assertEquals("100", QuickAnswer.eval("٢٥ * ٤")?.first)
        assertEquals("62.1371 mi", QuickAnswer.eval("١٠٠ km to mi")?.first)
        assertEquals("12345", QuickAnswer.eval("١٢٣٤٥")?.first)
        assertNull(QuickAnswer.eval("(2+3"))
    }

    @Test
    fun proofCodePointOffsetAndOverlappingFixAllAreSafe() {
        val text = "😀 teh cat"
        // 😀 is 1 code point (2 UTF-16 chars), space is cp 1 (utf16 2), "teh" is cp 2..5 (utf16 3..6)
        val range = Proof.codePointRangeToUtf16(text, 2, 3)
        assertEquals(3 to 3, range)
        assertEquals("teh", text.substring(range!!.first, range.first + range.second))

        // Overlapping spans must not corrupt the output
        val fixed = Proof.fixAll(
            "the the cat",
            listOf(
                Proof.Issue(0, 7, Proof.GRAMMAR, "dup", listOf("the")),
                Proof.Issue(4, 3, Proof.SPELL, "overlap", listOf("THE"))
            )
        )
        assertEquals("the THE cat", fixed)
    }

    @Test
    fun otpParserExtractsSpaceSeparatedSixDigitCode() {
        assertEquals("482910", OtpParser.extract("Your verification code is 482 910"))
        assertEquals("482910", OtpParser.extract("رمز التحقق الخاص بك هو ٤٨٢ ٩١٠"))
    }

    @Test
    fun freezerSafePackageNameRejectsShellMetacharactersAndAllowsValidPackages() {
        assertTrue(Freezer.isSafePackageName("com.tiktok.android"))
        assertTrue(Freezer.isSafePackageName("com.hihonor.tips"))
        assertFalse(Freezer.isSafePackageName("com.foo; rm -rf /"))
        assertFalse(Freezer.isSafePackageName("com.foo$(id)"))
        assertFalse(Freezer.isSafePackageName(""))
    }

    @Test
    fun sanitizeDomainRejectsInjectionCharsAndAllowsCleanHosts() {
        assertEquals("youtube.com", NetworkDiagnosticEngine.sanitizeDomain("https://YouTube.com/watch?v=1"))
        assertEquals(NetworkDiagnosticEngine.DEFAULT_DOMAIN, NetworkDiagnosticEngine.sanitizeDomain("evil.com&type=TXT"))
        assertEquals(NetworkDiagnosticEngine.DEFAULT_DOMAIN, NetworkDiagnosticEngine.sanitizeDomain("bad host.com"))
    }
}
