package com.sahl.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OtpParserTest {

    @Test
    fun englishSmsAndEmail() {
        assertEquals("482910", OtpParser.extract("Your verification code is 482910. Do not share it."))
        assertEquals("123456", OtpParser.extract("G-123456 is your Google verification code."))
        assertEquals("7391", OtpParser.extract("Your 4-digit PIN is 7391"))
        assertEquals("84920173", OtpParser.extract("Use one-time passcode 84920173 to sign in."))
        assertEquals("482910", OtpParser.extract("482910 is your verification code"))
        assertEquals("559012", OtpParser.extract("Security Alert\nYour 2FA OTP: 559012"))
    }

    @Test
    fun arabicSmsAndWhatsApp() {
        assertEquals("482910", OtpParser.extract("رمز التحقق الخاص بك هو 482910"))
        assertEquals("7391", OtpParser.extract("كود التفعيل: 7391"))
        assertEquals("592841", OtpParser.extract("كلمة المرور المؤقتة لتأكيد الدخول 592841"))
        assertEquals("192837", OtpParser.extract("رَمْزُ التَّحَقُّقِ: 192837"))
        assertEquals("314159", OtpParser.extract("WhatsApp\nلا تشارك رمز واتساب السري: 314159"))
    }

    @Test
    fun arabicIndicAndEasternArabicDigits() {
        assertEquals("482910", OtpParser.extract("رمز التحقق هو ٤٨٢٩١٠"))
        assertEquals("482910", OtpParser.extract("كود التحقق ۴۸۲۹۱۰"))
        assertEquals("123456", OtpParser.extract("رمز التأكيد ١٢٣-٤٥٦"))
    }

    @Test
    fun hyphenatedCodes() {
        assertEquals("123456", OtpParser.extract("Your login code is 123-456"))
        assertEquals("12345678", OtpParser.extract("Verification code: 1234-5678"))
    }

    @Test
    fun negativeCases() {
        // Phone numbers
        assertNull(OtpParser.extract("Call us at +966 55 123 4567 to confirm"))
        assertNull(OtpParser.extract("Verify via 800-555-1234"))
        assertNull(OtpParser.extract("Confirm with (800) 555-1234"))

        // Prices & currency
        assertNull(OtpParser.extract("Payment confirmed: $1,250.00"))
        assertNull(OtpParser.extract("تأكيد عملية شراء بمبلغ 1500 ريال"))
        assertNull(OtpParser.extract("Confirm transfer of SAR 2500"))

        // Dates & years
        assertNull(OtpParser.extract("Login detected on 2026-12-01"))
        assertNull(OtpParser.extract("Verification valid until 15 Jan 2026"))
        assertNull(OtpParser.extract("Confirm 2026 copyright © 2026"))

        // URLs
        assertNull(OtpParser.extract("Verify your email at https://example.com/verify/123456"))

        // Masked card numbers
        assertNull(OtpParser.extract("Confirm card ending in 4321"))
        assertNull(OtpParser.extract("تأكيد بطاقة تنتهي بـ 4321"))
        assertNull(OtpParser.extract("Confirm card ****4321"))

        // No OTP keyword
        assertNull(OtpParser.extract("Your package 482910 has been delivered"))
        assertNull(OtpParser.extract("رقم الطلب 482910 تم شحنه"))
    }

    @Test
    fun mixedMessagePrefersRealOtp() {
        val msg = "Your card ending in 4321 was charged 1500 ريال. Your verification code is 928374"
        assertEquals("928374", OtpParser.extract(msg))
    }

    @Test
    fun deduplicatorWindow() {
        val dedup = OtpDeduplicator(30_000L)
        assertTrue(dedup.shouldProcess("482910", 1_000L))
        assertFalse(dedup.shouldProcess("482910", 15_000L))
        assertFalse(dedup.shouldProcess("482910", 30_999L))
        assertTrue(dedup.shouldProcess("482910", 31_000L))
        assertTrue(dedup.shouldProcess("112233", 15_000L))
    }
}
