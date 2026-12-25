package com.sahl.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class SahlPrayerStateClientTest {
    @Test fun standaloneFallbackDefaultsToEnabled() {
        val fridayState = SahlPrayerStateClient.standaloneFallback(dayOfWeek = Calendar.FRIDAY, hourOfDay = 10)
        assertTrue(fridayState.gentleRemembranceEnabled)
        assertTrue(fridayState.isFriday)
        assertEquals("morning", fridayState.timeOfDayPeriod)
        assertFalse(fridayState.connected)

        val mondayState = SahlPrayerStateClient.standaloneFallback(dayOfWeek = Calendar.MONDAY, hourOfDay = 21)
        assertTrue(mondayState.gentleRemembranceEnabled)
        assertFalse(mondayState.isFriday)
        assertEquals("night", mondayState.timeOfDayPeriod)
        assertFalse(mondayState.connected)
    }

    @Test fun toggleGatingHidesWhenEitherLocalOrRemoteIsOff() {
        val remoteOn = SahlPrayerStateClient.PrayerState(gentleRemembranceEnabled = true)
        val remoteOff = SahlPrayerStateClient.PrayerState(gentleRemembranceEnabled = false)

        assertTrue(SahlPrayerStateClient.shouldShowGentleRemembrance(localEnabled = true, state = remoteOn))
        assertFalse(SahlPrayerStateClient.shouldShowGentleRemembrance(localEnabled = false, state = remoteOn))
        assertFalse(SahlPrayerStateClient.shouldShowGentleRemembrance(localEnabled = true, state = remoteOff))
        assertFalse(SahlPrayerStateClient.shouldShowGentleRemembrance(localEnabled = false, state = remoteOff))
    }

    @Test fun remembranceStringsMatchArabicAndEnglishForFridayAndDefault() {
        assertEquals(
            "اللهم صلِّ وسلّم على نبينا محمد",
            SahlPrayerStateClient.resolveRemembranceText(isFriday = true, isArabic = true)
        )
        assertEquals(
            "اللهم إني أسألك علماً نافعاً ورزقاً طيباً وعملاً متقبلاً",
            SahlPrayerStateClient.resolveRemembranceText(isFriday = false, isArabic = true)
        )
        assertEquals(
            "O Allah, send peace and blessings upon Prophet Muhammad",
            SahlPrayerStateClient.resolveRemembranceText(isFriday = true, isArabic = false)
        )
        assertEquals(
            "O Allah, I ask You for beneficial knowledge, pure provision, and accepted deeds",
            SahlPrayerStateClient.resolveRemembranceText(isFriday = false, isArabic = false)
        )
    }

    @Test fun booleanColumnParsingPreservesFallbackOnNull() {
        assertTrue(SahlPrayerStateClient.parseBooleanValue(null, fallback = true))
        assertFalse(SahlPrayerStateClient.parseBooleanValue(null, fallback = false))
        assertFalse(SahlPrayerStateClient.parseBooleanValue(0, fallback = true))
        assertTrue(SahlPrayerStateClient.parseBooleanValue(1, fallback = false))
    }
}
