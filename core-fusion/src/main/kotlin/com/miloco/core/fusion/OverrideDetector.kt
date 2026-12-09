package com.miloco.core.fusion

import com.miloco.core.domain.CooldownSummary
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.OverrideRecord
import java.util.UUID
import kotlin.math.abs
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

data class ButlerActionRecord(
    val actionId: String,
    val episodeId: String,
    val deviceId: String,
    val roomId: String,
    val property: String,
    var expectedValue: JsonElement,
    val issuedAtMs: Long,
    val houseMode: HouseMode,
    var echoConfirmed: Boolean = false,
)

sealed interface UpdateClassification {
    data object SelfEcho : UpdateClassification
    data class HumanOverride(val record: OverrideRecord) : UpdateClassification
    data object NormalChange : UpdateClassification
}

/**
 * Kernel-only safety grant (never deserialized from untrusted LLM tool arguments or public JSON).
 */
data class KernelSafetyGrant(
    val verifiedSafetyAlertSeq: Long,
    val protectiveReason: String,
)

/**
 * Distinguishes MQTT/LAN self-echoes from resident manual overrides:
 * - Supports pre-flight registration BEFORE `HomeDriver.executeRaw` so sub-millisecond device echoes never race;
 * - Snaps quantized percentage echoes (`70 -> 69`) to steady-state values so post-5s heartbeats never false-fire;
 * - Keeps `0.05` precision on temperature setpoints so `1°C` physical wall-panel adjustments trigger override;
 * - Yields to native Mi Home Central Hub automations without polluting human-override training samples.
 */
class OverrideDetector(
    private val echoWindowMs: Long = 5_000L,
    private val overrideWindowMs: Long = 120_000L,
    private val cooldownDurationMs: Long = 30 * 60 * 1_000L,
    private val hubYieldDurationMs: Long = 10 * 60 * 1_000L,
    private val percentageEchoTolerance: Double = 1.0,
) {
    private val recentButlerActions = HashMap<Pair<String, String>, ButlerActionRecord>()
    private val cooldowns = HashMap<Triple<String, String, HouseMode>, CooldownSummary>()

    fun preRegisterInFlightButlerAction(record: ButlerActionRecord) {
        recentButlerActions[record.deviceId to record.property] = record
    }

    fun rollbackFailedInFlightButlerAction(deviceId: String, property: String, actionId: String) {
        val key = deviceId to property
        if (recentButlerActions[key]?.actionId == actionId) {
            recentButlerActions.remove(key)
        }
    }

    fun noteExternalHubActuation(
        deviceId: String,
        property: String,
        currentMode: HouseMode,
        nowMs: Long,
    ) {
        pruneExpired(nowMs)
        recentButlerActions.remove(deviceId to property)
        val until = nowMs + hubYieldDurationMs
        cooldowns[Triple(deviceId, property, currentMode)] = CooldownSummary(
            deviceId = deviceId,
            property = property,
            houseMode = currentMode,
            untilMs = until,
            reason = "避让底层米家中枢原生自动化 ($deviceId.$property)",
        )
    }

    fun classifyUpdate(
        deviceId: String,
        property: String,
        newValue: JsonElement,
        currentMode: HouseMode,
        explicitResidentActor: Boolean,
        nowMs: Long,
    ): UpdateClassification {
        pruneExpired(nowMs)
        val key = deviceId to property
        val action = recentButlerActions[key] ?: return UpdateClassification.NormalChange

        val elapsed = nowMs - action.issuedAtMs
        if (elapsed < 0L) {
            // Late out-of-order device report predating the latest Butler command: ignore without erasing tracking!
            return UpdateClassification.NormalChange
        }
        if (elapsed > overrideWindowMs) {
            recentButlerActions.remove(key)
            return UpdateClassification.NormalChange
        }

        val tol = echoToleranceForProperty(property)
        val effectiveEchoWindowMs = if (!action.echoConfirmed) maxOf(echoWindowMs, 25_000L) else echoWindowMs
        if (!explicitResidentActor && elapsed <= effectiveEchoWindowMs && valuesMatchWithTolerance(action.expectedValue, newValue, tol)) {
            // Snap steady-state quantized value (e.g. 70 -> 69) on first MQTT or polled echo so subsequent heartbeats match exactly.
            action.expectedValue = newValue
            action.echoConfirmed = true
            return UpdateClassification.SelfEcho
        }

        if (action.expectedValue != newValue) {
            val cooldownUntil = nowMs + cooldownDurationMs
            val record = OverrideRecord(
                id = UUID.randomUUID().toString(),
                deviceId = deviceId,
                roomId = action.roomId,
                property = property,
                butlerValue = action.expectedValue,
                residentValue = newValue,
                originatingEpisodeId = action.episodeId,
                houseMode = currentMode,
                detectedAtMs = nowMs,
                cooldownUntilMs = cooldownUntil,
            )
            cooldowns[Triple(deviceId, property, currentMode)] = CooldownSummary(
                deviceId = deviceId,
                property = property,
                houseMode = currentMode,
                untilMs = cooldownUntil,
                reason = "住户在 ${elapsed / 1000}s 内将 $deviceId.$property 从 ${action.expectedValue} 改回 $newValue",
            )
            recentButlerActions.remove(key)
            return UpdateClassification.HumanOverride(record)
        }

        return UpdateClassification.NormalChange
    }

    fun activeCooldown(
        deviceId: String,
        property: String,
        houseMode: HouseMode,
        nowMs: Long,
    ): CooldownSummary? =
        cooldowns[Triple(deviceId, property, houseMode)]?.takeIf { it.untilMs > nowMs }

    fun listActiveCooldowns(nowMs: Long): List<CooldownSummary> =
        cooldowns.values.filter { it.untilMs > nowMs }.sortedBy { it.untilMs }

    fun restoreCooldowns(entries: List<CooldownSummary>) {
        cooldowns.clear()
        for (e in entries) {
            cooldowns[Triple(e.deviceId, e.property, e.houseMode)] = e
        }
    }

    private fun pruneExpired(nowMs: Long) {
        recentButlerActions.entries.removeIf { (_, v) -> nowMs - v.issuedAtMs > overrideWindowMs }
        cooldowns.entries.removeIf { (_, v) -> v.untilMs <= nowMs }
    }

    private fun echoToleranceForProperty(property: String): Double {
        val p = property.lowercase()
        return if (
            "brightness" in p ||
            "volume" in p ||
            "position" in p ||
            "curtain" in p ||
            "percent" in p
        ) {
            percentageEchoTolerance
        } else {
            0.05
        }
    }

    private fun valuesMatchWithTolerance(expected: JsonElement, actual: JsonElement, tol: Double): Boolean {
        if (expected == actual) return true
        val ePrim = expected as? JsonPrimitive ?: return false
        val aPrim = actual as? JsonPrimitive ?: return false
        if (ePrim.isString || aPrim.isString) return false
        if (ePrim.content == "true" || ePrim.content == "false" || aPrim.content == "true" || aPrim.content == "false") {
            return false
        }
        val a = ePrim.doubleOrNull ?: return false
        val b = aPrim.doubleOrNull ?: return false
        return abs(a - b) <= tol
    }
}
