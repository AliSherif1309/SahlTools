package com.sahl.tools

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure JVM logic for BT Call Guard:
 * - Bounded VoIP communication-device auto-recovery state machine
 * - Automatic CompanionDevice presence auto-arm lifecycle transitions
 * - Fixed-capacity 50-event ring-buffer diagnostic log & formatting
 */
object BtCallGuardLogic {
    const val MODE_NORMAL = 0
    const val MODE_IN_COMMUNICATION = 3

    const val MAX_RETRIES = 2
    val RETRY_BACKOFF_MS = longArrayOf(700L, 2000L)
    const val RECOVERY_COOLDOWN_MS = 15_000L
    const val MAX_LOG_EVENTS = 50

    enum class SkipReason {
        NOT_IN_COMMUNICATION,
        ALREADY_ON_BLUETOOTH,
        NO_BT_HEADSET_AVAILABLE,
        HFP_DISCONNECTED,
        USER_SWITCHED_AWAY,
        MAX_RETRIES_EXHAUSTED,
        IN_COOLDOWN,
    }

    data class RecoveryDecision(
        val shouldRecover: Boolean,
        val delayMs: Long = 0L,
        val attemptNumber: Int = 0,
        val skipReason: SkipReason? = null,
    )

    /**
     * Evaluates whether a Bluetooth audio drop during a VoIP call should trigger
     * a bounded re-route back to Bluetooth.
     */
    class RecoveryController(
        private val maxRetries: Int = MAX_RETRIES,
        private val backoffMs: LongArray = RETRY_BACKOFF_MS,
        private val cooldownMs: Long = RECOVERY_COOLDOWN_MS,
    ) {
        private var attemptsInBurst: Int = 0
        private var cooldownUntilMs: Long = 0L

        val currentAttempts: Int get() = attemptsInBurst

        fun evaluateDrop(
            audioMode: Int,
            isCurrentDeviceBluetooth: Boolean,
            hasAvailableBtHeadset: Boolean,
            isHfpConnected: Boolean = true,
            userManuallySwitchedAway: Boolean = false,
            nowMs: Long = System.currentTimeMillis(),
        ): RecoveryDecision {
            if (audioMode != MODE_IN_COMMUNICATION) {
                onCallEnded()
                return RecoveryDecision(shouldRecover = false, skipReason = SkipReason.NOT_IN_COMMUNICATION)
            }
            if (isCurrentDeviceBluetooth) {
                onBluetoothRestored()
                return RecoveryDecision(shouldRecover = false, skipReason = SkipReason.ALREADY_ON_BLUETOOTH)
            }
            if (userManuallySwitchedAway) {
                return RecoveryDecision(shouldRecover = false, skipReason = SkipReason.USER_SWITCHED_AWAY)
            }
            if (!isHfpConnected) {
                return RecoveryDecision(shouldRecover = false, skipReason = SkipReason.HFP_DISCONNECTED)
            }
            if (!hasAvailableBtHeadset) {
                return RecoveryDecision(shouldRecover = false, skipReason = SkipReason.NO_BT_HEADSET_AVAILABLE)
            }

            if (cooldownUntilMs > 0L) {
                if (nowMs < cooldownUntilMs) {
                    return RecoveryDecision(shouldRecover = false, skipReason = SkipReason.IN_COOLDOWN)
                }
                attemptsInBurst = 0
                cooldownUntilMs = 0L
            }

            if (attemptsInBurst >= maxRetries) {
                cooldownUntilMs = nowMs + cooldownMs
                return RecoveryDecision(shouldRecover = false, skipReason = SkipReason.MAX_RETRIES_EXHAUSTED)
            }

            val delay = backoffMs[attemptsInBurst.coerceAtMost(backoffMs.lastIndex)]
            attemptsInBurst++
            return RecoveryDecision(
                shouldRecover = true,
                delayMs = delay,
                attemptNumber = attemptsInBurst,
            )
        }

        fun onBluetoothRestored() {
            attemptsInBurst = 0
            cooldownUntilMs = 0L
        }

        fun onCallEnded() {
            attemptsInBurst = 0
            cooldownUntilMs = 0L
        }
    }

    enum class AutoArmAction {
        START_SERVICE,
        STOP_SERVICE,
        NO_OP,
    }

    /**
     * Pure state machine governing automatic start/stop of BtCallGuardService
     * when the bound headset connects or disconnects, plus manual fallback overrides.
     */
    class AutoArmController(
        initialServiceRunning: Boolean = false,
        initialManualMode: Boolean = false,
        initialHeadsetPresent: Boolean = false,
    ) {
        var isServiceRunning: Boolean = initialServiceRunning
            private set
        var isManualMode: Boolean = initialManualMode
            private set
        var isHeadsetPresent: Boolean = initialHeadsetPresent
            private set

        fun onDeviceAppeared(macAddress: String?, boundMac: String?): AutoArmAction {
            val normalizedEvent = normalizeMac(macAddress) ?: return AutoArmAction.NO_OP
            val normalizedBound = normalizeMac(boundMac) ?: return AutoArmAction.NO_OP
            if (normalizedEvent != normalizedBound) return AutoArmAction.NO_OP

            isHeadsetPresent = true
            return if (!isServiceRunning) {
                isServiceRunning = true
                isManualMode = false
                AutoArmAction.START_SERVICE
            } else {
                AutoArmAction.NO_OP
            }
        }

        fun onDeviceDisappeared(macAddress: String?, boundMac: String?): AutoArmAction {
            val normalizedEvent = normalizeMac(macAddress) ?: return AutoArmAction.NO_OP
            val normalizedBound = normalizeMac(boundMac) ?: return AutoArmAction.NO_OP
            if (normalizedEvent != normalizedBound) return AutoArmAction.NO_OP

            isHeadsetPresent = false
            return if (isServiceRunning && !isManualMode) {
                isServiceRunning = false
                AutoArmAction.STOP_SERVICE
            } else {
                AutoArmAction.NO_OP
            }
        }

        fun onManualToggle(enable: Boolean): AutoArmAction {
            return if (enable) {
                isManualMode = true
                if (!isServiceRunning) {
                    isServiceRunning = true
                    AutoArmAction.START_SERVICE
                } else {
                    AutoArmAction.NO_OP
                }
            } else {
                isManualMode = false
                if (isServiceRunning) {
                    isServiceRunning = false
                    AutoArmAction.STOP_SERVICE
                } else {
                    AutoArmAction.NO_OP
                }
            }
        }

        fun onUnbindHeadset(): AutoArmAction {
            isHeadsetPresent = false
            return if (isServiceRunning && !isManualMode) {
                isServiceRunning = false
                AutoArmAction.STOP_SERVICE
            } else {
                AutoArmAction.NO_OP
            }
        }
    }

    fun normalizeMac(raw: String?): String? {
        val cleaned = raw?.trim()?.uppercase(Locale.US) ?: return null
        return if (cleaned.isEmpty()) null else cleaned
    }

    data class BondedDeviceCandidate(
        val macAddress: String,
        val alias: String? = null,
        val name: String? = null,
        val isAudioClass: Boolean = false,
        val isInAvailableCommDevices: Boolean = false,
        val isConnectedAudio: Boolean = false,
    ) {
        val isAudioHeadset: Boolean
            get() = isAudioClass || isInAvailableCommDevices || isConnectedAudio

        val isConnected: Boolean
            get() = isInAvailableCommDevices || isConnectedAudio
    }

    data class PickerDeviceItem(
        val macAddress: String,
        val displayName: String,
        val isAudioHeadset: Boolean,
        val isConnected: Boolean,
    )

    fun resolveDeviceDisplayName(
        alias: String?,
        name: String?,
        fallbackLabel: String,
    ): String {
        val cleanAlias = alias?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanAlias != null) return cleanAlias
        val cleanName = name?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanName != null) return cleanName
        return fallbackLabel.trim().ifEmpty { "Bluetooth Headset" }
    }

    fun resolvePersistedHeadsetName(
        preferredName: String?,
        callbackName: String?,
        macAddress: String,
        fallbackLabel: String,
    ): String {
        val normMac = normalizeMac(macAddress)
        val candidates = listOf(preferredName, callbackName)
        for (raw in candidates) {
            val cleaned = raw?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (normMac != null && cleaned.uppercase(Locale.US) == normMac) continue
            return cleaned
        }
        return fallbackLabel.trim().ifEmpty { "Bluetooth Headset" }
    }

    /**
     * Filters and sorts bonded Bluetooth devices for the headset picker:
     * 1. Connected audio headsets at the very top
     * 2. Audio-class / communication devices prioritized ahead of non-audio devices
     * 3. Alphabetical by human-readable display name, then MAC address
     */
    fun prepareBondedDevicesForPicker(
        candidates: List<BondedDeviceCandidate>,
        includeNonAudio: Boolean = false,
        fallbackLabel: String = "Bluetooth Headset",
    ): List<PickerDeviceItem> {
        val deduped = LinkedHashMap<String, BondedDeviceCandidate>()
        for (candidate in candidates) {
            val mac = normalizeMac(candidate.macAddress) ?: continue
            val existing = deduped[mac]
            if (existing == null) {
                deduped[mac] = candidate.copy(macAddress = mac)
            } else {
                deduped[mac] = BondedDeviceCandidate(
                    macAddress = mac,
                    alias = existing.alias?.takeIf { it.isNotBlank() } ?: candidate.alias,
                    name = existing.name?.takeIf { it.isNotBlank() } ?: candidate.name,
                    isAudioClass = existing.isAudioClass || candidate.isAudioClass,
                    isInAvailableCommDevices = existing.isInAvailableCommDevices || candidate.isInAvailableCommDevices,
                    isConnectedAudio = existing.isConnectedAudio || candidate.isConnectedAudio,
                )
            }
        }

        return deduped.values
            .asSequence()
            .filter { includeNonAudio || it.isAudioHeadset }
            .map { c ->
                PickerDeviceItem(
                    macAddress = c.macAddress,
                    displayName = resolveDeviceDisplayName(c.alias, c.name, fallbackLabel),
                    isAudioHeadset = c.isAudioHeadset,
                    isConnected = c.isConnected,
                )
            }
            .sortedWith(
                compareByDescending<PickerDeviceItem> { it.isConnected }
                    .thenByDescending { it.isAudioHeadset }
                    .thenBy { it.displayName.lowercase(Locale.US) }
                    .thenBy { it.macAddress }
            )
            .toList()
    }

    enum class EventType(val label: String) {
        SCO_DROPPED_HFP_CONNECTED("SCO dropped while HFP connected"),
        FULL_HFP_DISCONNECT("Full HFP disconnect"),
        A2DP_ACTIVE_HFP_DROPPED("A2DP active while HFP dropped"),
        AUTO_REROUTED_BT("Auto-re-routed to BT"),
        MANUAL_TILE_BOUNCE("Quick Tile audio bounce"),
        AUTO_ARM_STARTED("Headset connected - Guard started"),
        AUTO_ARM_STOPPED("Headset disconnected - Guard stopped"),
        SERVICE_STARTED("Guard started"),
        SERVICE_STOPPED("Guard stopped"),
        RECOVERY_SKIPPED("Recovery skipped"),
    }

    data class DiagnosticEvent(
        val timestampMs: Long,
        val type: EventType,
        val detail: String = "",
    )

    /**
     * Thread-safe ring buffer keeping the last [maxSize] timestamped diagnostic events.
     */
    class DiagnosticLogBuffer(val maxSize: Int = MAX_LOG_EVENTS) {
        private val events = ArrayDeque<DiagnosticEvent>(maxSize)

        @Synchronized
        fun record(
            type: EventType,
            detail: String = "",
            timestampMs: Long = System.currentTimeMillis(),
        ) {
            if (maxSize <= 0) return
            while (events.size >= maxSize) {
                events.removeFirst()
            }
            events.addLast(DiagnosticEvent(timestampMs, type, detail.trim()))
        }

        @Synchronized
        fun snapshot(): List<DiagnosticEvent> = events.toList()

        @Synchronized
        fun size(): Int = events.size

        @Synchronized
        fun clear() {
            events.clear()
        }

        fun formatLog(
            header: String? = null,
            timeZone: TimeZone = TimeZone.getDefault(),
        ): String {
            val items = snapshot()
            if (items.isEmpty()) return ""
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.US).apply {
                this.timeZone = timeZone
            }
            val sb = StringBuilder()
            if (!header.isNullOrBlank()) {
                sb.append(header).append('\n')
            }
            for ((idx, ev) in items.withIndex()) {
                if (idx > 0) sb.append('\n')
                sb.append('[').append(fmt.format(Date(ev.timestampMs))).append("] ")
                sb.append(ev.type.label)
                if (ev.detail.isNotEmpty()) {
                    sb.append(" — ").append(ev.detail)
                }
            }
            return sb.toString()
        }
    }
}
