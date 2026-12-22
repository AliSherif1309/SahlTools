package com.sahl.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilencedCallNotifTest {

    @Test
    fun formatPhoneNumberLtrWrapsDigitsWithLriAndPdi() {
        val formatted = SahlNotifCard.formatPhoneNumberLtr("+974 5512 3456", "Hidden number")
        assertEquals("\u2066+974 5512 3456\u2069", formatted)
    }

    @Test
    fun formatPhoneNumberLtrDoesNotDoubleWrap() {
        val once = SahlNotifCard.formatPhoneNumberLtr("+97455123456", "Hidden")
        val twice = SahlNotifCard.formatPhoneNumberLtr(once, "Hidden")
        assertEquals(once, twice)
    }

    @Test
    fun formatPhoneNumberLtrUsesFallbackWhenNullOrBlank() {
        assertEquals("Hidden number", SahlNotifCard.formatPhoneNumberLtr(null, "Hidden number"))
        assertEquals("Hidden number", SahlNotifCard.formatPhoneNumberLtr("   ", "Hidden number"))
        assertEquals("رقم مخفي", SahlNotifCard.formatPhoneNumberLtr("\u2066\u2069", "رقم مخفي"))
    }

    @Test
    fun isDialableNumberChecksForDigits() {
        assertTrue(SahlNotifCard.isDialableNumber("+974 5512 3456"))
        assertTrue(SahlNotifCard.isDialableNumber("44001122"))
        assertFalse(SahlNotifCard.isDialableNumber(null))
        assertFalse(SahlNotifCard.isDialableNumber(""))
        assertFalse(SahlNotifCard.isDialableNumber("   "))
        assertFalse(SahlNotifCard.isDialableNumber("unknown"))
    }

    @Test
    fun paletteMatchesSahlStandard() {
        assertEquals(0xFF0B5D4B.toInt(), SahlNotifCard.EMERALD)
        assertEquals(0xFFF5C84C.toInt(), SahlNotifCard.GOLD)
    }
}
