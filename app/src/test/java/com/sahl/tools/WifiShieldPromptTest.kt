package com.sahl.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiShieldPromptTest {

    @Test
    fun normalizeSsidStripsQuotesAndRejectsUnknownPlaceholders() {
        assertEquals("CafeWifi", WifiShieldPromptPolicy.normalizeSsid("\"CafeWifi\""))
        assertEquals("Hotel Guest", WifiShieldPromptPolicy.normalizeSsid("  \"Hotel Guest\"  "))
        assertEquals("Airport", WifiShieldPromptPolicy.normalizeSsid("Airport"))
        assertNull(WifiShieldPromptPolicy.normalizeSsid(null))
        assertNull(WifiShieldPromptPolicy.normalizeSsid(""))
        assertNull(WifiShieldPromptPolicy.normalizeSsid("   "))
        assertNull(WifiShieldPromptPolicy.normalizeSsid("\"\""))
        assertNull(WifiShieldPromptPolicy.normalizeSsid("<unknown ssid>"))
        assertNull(WifiShieldPromptPolicy.normalizeSsid("\"<unknown ssid>\""))
        assertNull(WifiShieldPromptPolicy.normalizeSsid("0x"))
    }

    @Test
    fun evaluateSkipsWhenDisabledOrShieldActive() {
        val now = 1_000_000L

        val disabled = WifiShieldPromptPolicy.evaluate(
            enabled = false,
            bypassState = BypassState.IDLE,
            rawSsid = "\"HotelWifi\"",
            networkHandle = 42L,
            trustedSsids = emptySet(),
            lastPromptByNetwork = emptyMap(),
            snoozeUntilMs = 0L,
            nowMs = now,
        )
        assertFalse(disabled.shouldPrompt)
        assertEquals(WifiShieldPromptPolicy.SkipReason.DISABLED, disabled.skipReason)

        for (activeState in listOf(BypassState.RUNNING, BypassState.STARTING)) {
            val active = WifiShieldPromptPolicy.evaluate(
                enabled = true,
                bypassState = activeState,
                rawSsid = "\"HotelWifi\"",
                networkHandle = 42L,
                trustedSsids = emptySet(),
                lastPromptByNetwork = emptyMap(),
                snoozeUntilMs = 0L,
                nowMs = now,
            )
            assertFalse(active.shouldPrompt)
            assertEquals(WifiShieldPromptPolicy.SkipReason.SHIELD_ACTIVE, active.skipReason)
        }

        val idle = WifiShieldPromptPolicy.evaluate(
            enabled = true,
            bypassState = BypassState.IDLE,
            rawSsid = "\"HotelWifi\"",
            networkHandle = 42L,
            trustedSsids = emptySet(),
            lastPromptByNetwork = emptyMap(),
            snoozeUntilMs = 0L,
            nowMs = now,
        )
        assertTrue(idle.shouldPrompt)
        assertEquals("HotelWifi", idle.ssid)
        assertEquals("ssid:HotelWifi", idle.networkKey)
        assertNull(idle.skipReason)
    }

    @Test
    fun trustedSsidFilteringBlocksTrustedAndAllowsUntrusted() {
        val now = 2_000_000L
        val trusted = setOf("HomeWiFi", "Office-5G")

        val homeDecision = WifiShieldPromptPolicy.evaluate(
            enabled = true,
            bypassState = BypassState.IDLE,
            rawSsid = "\"HomeWiFi\"",
            networkHandle = 101L,
            trustedSsids = trusted,
            lastPromptByNetwork = emptyMap(),
            snoozeUntilMs = 0L,
            nowMs = now,
        )
        assertFalse(homeDecision.shouldPrompt)
        assertEquals(WifiShieldPromptPolicy.SkipReason.TRUSTED_WIFI, homeDecision.skipReason)

        val cafeDecision = WifiShieldPromptPolicy.evaluate(
            enabled = true,
            bypassState = BypassState.IDLE,
            rawSsid = "\"CoffeeShop\"",
            networkHandle = 102L,
            trustedSsids = trusted,
            lastPromptByNetwork = emptyMap(),
            snoozeUntilMs = 0L,
            nowMs = now,
        )
        assertTrue(cafeDecision.shouldPrompt)
        assertEquals("CoffeeShop", cafeDecision.ssid)
    }

    @Test
    fun fifteenMinuteCooldownAppliesPerNetwork() {
        val t0 = 10_000_000L
        var history = emptyMap<String, Long>()

        // First prompt on HotelA succeeds
        val d1 = WifiShieldPromptPolicy.evaluate(
            enabled = true,
            bypassState = BypassState.IDLE,
            rawSsid = "\"HotelA\"",
            networkHandle = 1L,
            trustedSsids = emptySet(),
            lastPromptByNetwork = history,
            snoozeUntilMs = 0L,
            nowMs = t0,
        )
        assertTrue(d1.shouldPrompt)
        history = WifiShieldPromptPolicy.recordPrompt(history, d1.networkKey!!, t0)

        // 14m59s later on HotelA -> blocked by cooldown
        val d2 = WifiShieldPromptPolicy.evaluate(
            enabled = true,
            bypassState = BypassState.IDLE,
            rawSsid = "\"HotelA\"",
            networkHandle = 1L,
            trustedSsids = emptySet(),
            lastPromptByNetwork = history,
            snoozeUntilMs = 0L,
            nowMs = t0 + WifiShieldPromptPolicy.COOLDOWN_MS - 1_000L,
        )
        assertFalse(d2.shouldPrompt)
        assertEquals(WifiShieldPromptPolicy.SkipReason.COOLDOWN, d2.skipReason)

        // Switching to a different Wi-Fi (HotelB) 5m later -> allowed
        val d3 = WifiShieldPromptPolicy.evaluate(
            enabled = true,
            bypassState = BypassState.IDLE,
            rawSsid = "\"HotelB\"",
            networkHandle = 2L,
            trustedSsids = emptySet(),
            lastPromptByNetwork = history,
            snoozeUntilMs = 0L,
            nowMs = t0 + 5L * 60L * 1000L,
        )
        assertTrue(d3.shouldPrompt)
        history = WifiShieldPromptPolicy.recordPrompt(history, d3.networkKey!!, t0 + 5L * 60L * 1000L)

        // Returning to HotelA at 10m -> still in cooldown
        val d4 = WifiShieldPromptPolicy.evaluate(
            enabled = true,
            bypassState = BypassState.IDLE,
            rawSsid = "\"HotelA\"",
            networkHandle = 1L,
            trustedSsids = emptySet(),
            lastPromptByNetwork = history,
            snoozeUntilMs = 0L,
            nowMs = t0 + 10L * 60L * 1000L,
        )
        assertFalse(d4.shouldPrompt)
        assertEquals(WifiShieldPromptPolicy.SkipReason.COOLDOWN, d4.skipReason)

        // At exactly 15m -> HotelA allowed again
        val d5 = WifiShieldPromptPolicy.evaluate(
            enabled = true,
            bypassState = BypassState.IDLE,
            rawSsid = "\"HotelA\"",
            networkHandle = 1L,
            trustedSsids = emptySet(),
            lastPromptByNetwork = history,
            snoozeUntilMs = 0L,
            nowMs = t0 + WifiShieldPromptPolicy.COOLDOWN_MS,
        )
        assertTrue(d5.shouldPrompt)
    }

    @Test
    fun networkHandleFallbackAnd24hSnoozeWhenSsidUnavailable() {
        val t0 = 50_000_000L

        // Without SSID or handle -> skipped
        val noId = WifiShieldPromptPolicy.evaluate(
            enabled = true,
            bypassState = BypassState.IDLE,
            rawSsid = "<unknown ssid>",
            networkHandle = 0L,
            trustedSsids = emptySet(),
            lastPromptByNetwork = emptyMap(),
            snoozeUntilMs = 0L,
            nowMs = t0,
        )
        assertFalse(noId.shouldPrompt)
        assertEquals(WifiShieldPromptPolicy.SkipReason.NO_NETWORK_ID, noId.skipReason)

        // Unknown SSID with valid networkHandle -> uses handle key and prompts
        val byHandle = WifiShieldPromptPolicy.evaluate(
            enabled = true,
            bypassState = BypassState.IDLE,
            rawSsid = "<unknown ssid>",
            networkHandle = 987654L,
            trustedSsids = emptySet(),
            lastPromptByNetwork = emptyMap(),
            snoozeUntilMs = 0L,
            nowMs = t0,
        )
        assertTrue(byHandle.shouldPrompt)
        assertNull(byHandle.ssid)
        assertEquals("handle:987654", byHandle.networkKey)

        // 24h snooze suppresses unknown-SSID prompts until snooze expires
        val snoozeUntil = t0 + WifiShieldPromptPolicy.SNOOZE_MS
        val snoozed = WifiShieldPromptPolicy.evaluate(
            enabled = true,
            bypassState = BypassState.IDLE,
            rawSsid = null,
            networkHandle = 111222L,
            trustedSsids = emptySet(),
            lastPromptByNetwork = emptyMap(),
            snoozeUntilMs = snoozeUntil,
            nowMs = snoozeUntil - 1_000L,
        )
        assertFalse(snoozed.shouldPrompt)
        assertEquals(WifiShieldPromptPolicy.SkipReason.SNOOZED, snoozed.skipReason)

        val afterSnooze = WifiShieldPromptPolicy.evaluate(
            enabled = true,
            bypassState = BypassState.IDLE,
            rawSsid = null,
            networkHandle = 111222L,
            trustedSsids = emptySet(),
            lastPromptByNetwork = emptyMap(),
            snoozeUntilMs = snoozeUntil,
            nowMs = snoozeUntil,
        )
        assertTrue(afterSnooze.shouldPrompt)
    }

    @Test
    fun historySerializationRoundTripsAndHandlesSpecialCharacters() {
        val original = mapOf(
            "ssid:Cafe|Guest=1" to 1_700_000_000_000L,
            "handle:43210" to 1_700_000_500_000L,
        )
        val serialized = WifiShieldPromptPolicy.serializeHistory(original)
        val parsed = WifiShieldPromptPolicy.parseHistory(serialized)
        assertEquals(original, parsed)
    }
}
