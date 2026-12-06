package com.sahl.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class BtCallGuardLogicTest {

    @Test
    fun recoveryTriggersOnlyInCommunicationWithAvailableBtAndBoundedBackoff() {
        val ctrl = BtCallGuardLogic.RecoveryController()
        val t0 = 1_000_000L

        // Not in VoIP call (media playback / idle) -> skip
        val idle = ctrl.evaluateDrop(
            audioMode = BtCallGuardLogic.MODE_NORMAL,
            isCurrentDeviceBluetooth = false,
            hasAvailableBtHeadset = true,
            isHfpConnected = true,
            nowMs = t0,
        )
        assertFalse(idle.shouldRecover)
        assertEquals(BtCallGuardLogic.SkipReason.NOT_IN_COMMUNICATION, idle.skipReason)

        // Attempt 1 in MODE_IN_COMMUNICATION -> 700ms backoff
        val first = ctrl.evaluateDrop(
            audioMode = BtCallGuardLogic.MODE_IN_COMMUNICATION,
            isCurrentDeviceBluetooth = false,
            hasAvailableBtHeadset = true,
            isHfpConnected = true,
            nowMs = t0 + 100L,
        )
        assertTrue(first.shouldRecover)
        assertEquals(1, first.attemptNumber)
        assertEquals(700L, first.delayMs)
        assertNull(first.skipReason)

        // Attempt 2 -> 2000ms backoff
        val second = ctrl.evaluateDrop(
            audioMode = BtCallGuardLogic.MODE_IN_COMMUNICATION,
            isCurrentDeviceBluetooth = false,
            hasAvailableBtHeadset = true,
            isHfpConnected = true,
            nowMs = t0 + 1_000L,
        )
        assertTrue(second.shouldRecover)
        assertEquals(2, second.attemptNumber)
        assertEquals(2000L, second.delayMs)

        // Attempt 3 -> capped at 2 retries, enters cooldown
        val third = ctrl.evaluateDrop(
            audioMode = BtCallGuardLogic.MODE_IN_COMMUNICATION,
            isCurrentDeviceBluetooth = false,
            hasAvailableBtHeadset = true,
            isHfpConnected = true,
            nowMs = t0 + 3_500L,
        )
        assertFalse(third.shouldRecover)
        assertEquals(BtCallGuardLogic.SkipReason.MAX_RETRIES_EXHAUSTED, third.skipReason)

        // During cooldown -> skipped with IN_COOLDOWN
        val duringCooldown = ctrl.evaluateDrop(
            audioMode = BtCallGuardLogic.MODE_IN_COMMUNICATION,
            isCurrentDeviceBluetooth = false,
            hasAvailableBtHeadset = true,
            isHfpConnected = true,
            nowMs = t0 + 3_500L + BtCallGuardLogic.RECOVERY_COOLDOWN_MS - 1_000L,
        )
        assertFalse(duringCooldown.shouldRecover)
        assertEquals(BtCallGuardLogic.SkipReason.IN_COOLDOWN, duringCooldown.skipReason)

        // After cooldown expires -> retry counter resets and recovers at 700ms again
        val afterCooldown = ctrl.evaluateDrop(
            audioMode = BtCallGuardLogic.MODE_IN_COMMUNICATION,
            isCurrentDeviceBluetooth = false,
            hasAvailableBtHeadset = true,
            isHfpConnected = true,
            nowMs = t0 + 3_500L + BtCallGuardLogic.RECOVERY_COOLDOWN_MS,
        )
        assertTrue(afterCooldown.shouldRecover)
        assertEquals(1, afterCooldown.attemptNumber)
        assertEquals(700L, afterCooldown.delayMs)
    }

    @Test
    fun recoverySkipsWhenDisconnectedOrAlreadyOnBtOrManualSwitch() {
        val ctrl = BtCallGuardLogic.RecoveryController()
        val now = 2_000_000L

        // Headset fully disconnected (not in availableCommunicationDevices)
        val noHeadset = ctrl.evaluateDrop(
            audioMode = BtCallGuardLogic.MODE_IN_COMMUNICATION,
            isCurrentDeviceBluetooth = false,
            hasAvailableBtHeadset = false,
            isHfpConnected = true,
            nowMs = now,
        )
        assertFalse(noHeadset.shouldRecover)
        assertEquals(BtCallGuardLogic.SkipReason.NO_BT_HEADSET_AVAILABLE, noHeadset.skipReason)

        // HFP disconnected
        val hfpDown = ctrl.evaluateDrop(
            audioMode = BtCallGuardLogic.MODE_IN_COMMUNICATION,
            isCurrentDeviceBluetooth = false,
            hasAvailableBtHeadset = true,
            isHfpConnected = false,
            nowMs = now,
        )
        assertFalse(hfpDown.shouldRecover)
        assertEquals(BtCallGuardLogic.SkipReason.HFP_DISCONNECTED, hfpDown.skipReason)

        // User manually switched away
        val manualSwitch = ctrl.evaluateDrop(
            audioMode = BtCallGuardLogic.MODE_IN_COMMUNICATION,
            isCurrentDeviceBluetooth = false,
            hasAvailableBtHeadset = true,
            isHfpConnected = true,
            userManuallySwitchedAway = true,
            nowMs = now,
        )
        assertFalse(manualSwitch.shouldRecover)
        assertEquals(BtCallGuardLogic.SkipReason.USER_SWITCHED_AWAY, manualSwitch.skipReason)

        // Trigger 1 attempt, then BT is restored -> resets attempt counter
        val attempt1 = ctrl.evaluateDrop(
            audioMode = BtCallGuardLogic.MODE_IN_COMMUNICATION,
            isCurrentDeviceBluetooth = false,
            hasAvailableBtHeadset = true,
            isHfpConnected = true,
            nowMs = now,
        )
        assertTrue(attempt1.shouldRecover)
        assertEquals(1, ctrl.currentAttempts)

        val onBt = ctrl.evaluateDrop(
            audioMode = BtCallGuardLogic.MODE_IN_COMMUNICATION,
            isCurrentDeviceBluetooth = true,
            hasAvailableBtHeadset = true,
            isHfpConnected = true,
            nowMs = now + 500L,
        )
        assertFalse(onBt.shouldRecover)
        assertEquals(BtCallGuardLogic.SkipReason.ALREADY_ON_BLUETOOTH, onBt.skipReason)
        assertEquals(0, ctrl.currentAttempts)
    }

    @Test
    fun autoArmStateTransitionsStartOnConnectAndStopOnDisconnect() {
        val boundMac = "AA:BB:CC:DD:EE:FF"
        val arm = BtCallGuardLogic.AutoArmController()

        // Different headset -> no-op
        assertEquals(
            BtCallGuardLogic.AutoArmAction.NO_OP,
            arm.onDeviceAppeared("11:22:33:44:55:66", boundMac),
        )
        assertFalse(arm.isServiceRunning)

        // Paired headset connects (lowercase MAC normalized) -> START_SERVICE
        assertEquals(
            BtCallGuardLogic.AutoArmAction.START_SERVICE,
            arm.onDeviceAppeared("aa:bb:cc:dd:ee:ff", boundMac),
        )
        assertTrue(arm.isServiceRunning)
        assertTrue(arm.isHeadsetPresent)

        // Duplicate appeared callback -> NO_OP
        assertEquals(
            BtCallGuardLogic.AutoArmAction.NO_OP,
            arm.onDeviceAppeared(boundMac, boundMac),
        )

        // Paired headset disconnects -> STOP_SERVICE (zero battery)
        assertEquals(
            BtCallGuardLogic.AutoArmAction.STOP_SERVICE,
            arm.onDeviceDisappeared(boundMac, boundMac),
        )
        assertFalse(arm.isServiceRunning)
        assertFalse(arm.isHeadsetPresent)

        // Manual mode stays running even if bound headset disappears
        assertEquals(BtCallGuardLogic.AutoArmAction.START_SERVICE, arm.onManualToggle(true))
        assertTrue(arm.isServiceRunning)
        assertTrue(arm.isManualMode)
        assertEquals(
            BtCallGuardLogic.AutoArmAction.NO_OP,
            arm.onDeviceDisappeared(boundMac, boundMac),
        )
        assertTrue(arm.isServiceRunning)

        // Manual toggle OFF stops service
        assertEquals(BtCallGuardLogic.AutoArmAction.STOP_SERVICE, arm.onManualToggle(false))
        assertFalse(arm.isServiceRunning)

        // Unbinding while auto-armed stops service
        assertEquals(BtCallGuardLogic.AutoArmAction.START_SERVICE, arm.onDeviceAppeared(boundMac, boundMac))
        assertEquals(BtCallGuardLogic.AutoArmAction.STOP_SERVICE, arm.onUnbindHeadset())
        assertFalse(arm.isServiceRunning)
    }

    @Test
    fun diagnosticLogRingBufferCapsAtFiftyEventsAndFormatsTimestamps() {
        val buf = BtCallGuardLogic.DiagnosticLogBuffer(BtCallGuardLogic.MAX_LOG_EVENTS)
        assertEquals("", buf.formatLog())

        // Record 65 events; only the last 50 (15..64) should remain
        for (i in 0 until 65) {
            buf.record(
                type = if (i % 2 == 0) {
                    BtCallGuardLogic.EventType.SCO_DROPPED_HFP_CONNECTED
                } else {
                    BtCallGuardLogic.EventType.AUTO_REROUTED_BT
                },
                detail = "event-$i",
                timestampMs = i * 1_000L,
            )
        }

        assertEquals(50, buf.size())
        val snap = buf.snapshot()
        assertEquals("event-15", snap.first().detail)
        assertEquals("event-64", snap.last().detail)

        val formatted = buf.formatLog(header = "BT Guard Log", timeZone = TimeZone.getTimeZone("UTC"))
        val lines = formatted.lines()
        assertEquals(51, lines.size) // 1 header + 50 events
        assertEquals("BT Guard Log", lines[0])
        assertEquals("[00:00:15] Auto-re-routed to BT — event-15", lines[1])
        assertEquals("[00:01:04] SCO dropped while HFP connected — event-64", lines[50])

        buf.clear()
        assertEquals(0, buf.size())
        assertEquals("", buf.formatLog())
    }

    @Test
    fun bondedDevicePickerPrioritizesConnectedAudioAndFiltersNonAudioByDefault() {
        val candidates = listOf(
            BtCallGuardLogic.BondedDeviceCandidate(
                macAddress = "44:44:44:44:44:44",
                alias = "Car OBD Scanner",
                name = "OBDII",
                isAudioClass = false,
                isInAvailableCommDevices = false,
                isConnectedAudio = false,
            ),
            BtCallGuardLogic.BondedDeviceCandidate(
                macAddress = "33:33:33:33:33:33",
                alias = "Sony WH-1000XM5",
                name = "WH-1000XM5",
                isAudioClass = true,
                isInAvailableCommDevices = false,
                isConnectedAudio = false,
            ),
            BtCallGuardLogic.BondedDeviceCandidate(
                macAddress = "22:22:22:22:22:22",
                alias = null,
                name = "AirPods Pro",
                isAudioClass = true,
                isInAvailableCommDevices = false,
                isConnectedAudio = false,
            ),
            BtCallGuardLogic.BondedDeviceCandidate(
                macAddress = "11:11:11:11:11:11",
                alias = "Zebra Earbuds",
                name = "Zebra",
                isAudioClass = false,
                isInAvailableCommDevices = true,
                isConnectedAudio = true,
            ),
            BtCallGuardLogic.BondedDeviceCandidate(
                macAddress = "55:55:55:55:55:55",
                alias = "Galaxy Watch",
                name = "Watch",
                isAudioClass = false,
                isInAvailableCommDevices = false,
                isConnectedAudio = false,
            ),
        )

        // Default (audio headsets only): connected comm device first, then alphabetical audio-class headsets, non-audio excluded
        val audioOnly = BtCallGuardLogic.prepareBondedDevicesForPicker(
            candidates = candidates,
            includeNonAudio = false,
            fallbackLabel = "Bluetooth Headset",
        )
        assertEquals(3, audioOnly.size)
        assertEquals("Zebra Earbuds", audioOnly[0].displayName)
        assertTrue(audioOnly[0].isConnected)
        assertTrue(audioOnly[0].isAudioHeadset)

        assertEquals("AirPods Pro", audioOnly[1].displayName)
        assertFalse(audioOnly[1].isConnected)
        assertTrue(audioOnly[1].isAudioHeadset)

        assertEquals("Sony WH-1000XM5", audioOnly[2].displayName)
        assertFalse(audioOnly[2].isConnected)

        // Show all paired devices: connected audio first, then other audio headsets, then non-audio devices alphabetically
        val allDevices = BtCallGuardLogic.prepareBondedDevicesForPicker(
            candidates = candidates,
            includeNonAudio = true,
            fallbackLabel = "Bluetooth Headset",
        )
        assertEquals(5, allDevices.size)
        assertEquals(
            listOf("Zebra Earbuds", "AirPods Pro", "Sony WH-1000XM5", "Car OBD Scanner", "Galaxy Watch"),
            allDevices.map { it.displayName },
        )
        assertFalse(allDevices[3].isAudioHeadset)
        assertFalse(allDevices[4].isAudioHeadset)
    }

    @Test
    fun bondedDevicePickerUsesSafeFallbackWhenNamesBlankAndDeduplicatesMacs() {
        val candidates = listOf(
            BtCallGuardLogic.BondedDeviceCandidate(
                macAddress = "aa:bb:cc:dd:ee:ff",
                alias = "   ",
                name = "",
                isAudioClass = true,
            ),
            BtCallGuardLogic.BondedDeviceCandidate(
                macAddress = "AA:BB:CC:DD:EE:FF",
                alias = null,
                name = null,
                isAudioClass = false,
                isInAvailableCommDevices = true,
            ),
            BtCallGuardLogic.BondedDeviceCandidate(
                macAddress = "   ",
                alias = "Ignored Blank MAC",
                isAudioClass = true,
            ),
        )

        val result = BtCallGuardLogic.prepareBondedDevicesForPicker(
            candidates = candidates,
            includeNonAudio = true,
            fallbackLabel = "Bluetooth Headset",
        )
        assertEquals(1, result.size)
        assertEquals("AA:BB:CC:DD:EE:FF", result[0].macAddress)
        assertEquals("Bluetooth Headset", result[0].displayName)
        assertTrue(result[0].isConnected)
        assertTrue(result[0].isAudioHeadset)
    }

    @Test
    fun resolvePersistedHeadsetNamePrefersFriendlyNameOverRawMac() {
        val mac = "AA:BB:CC:DD:EE:FF"

        // Alias / selected friendly name wins over callback raw MAC
        assertEquals(
            "My Earbuds",
            BtCallGuardLogic.resolvePersistedHeadsetName(
                preferredName = "My Earbuds",
                callbackName = mac,
                macAddress = mac,
                fallbackLabel = "Bluetooth Headset",
            ),
        )

        // Callback friendly name used when preferredName is blank
        assertEquals(
            "Jabra Elite",
            BtCallGuardLogic.resolvePersistedHeadsetName(
                preferredName = "  ",
                callbackName = "Jabra Elite",
                macAddress = mac,
                fallbackLabel = "Bluetooth Headset",
            ),
        )

        // Never returns raw MAC when both are blank or equal to MAC
        assertEquals(
            "Bluetooth Headset",
            BtCallGuardLogic.resolvePersistedHeadsetName(
                preferredName = "aa:bb:cc:dd:ee:ff",
                callbackName = mac,
                macAddress = mac,
                fallbackLabel = "Bluetooth Headset",
            ),
        )
    }
}
