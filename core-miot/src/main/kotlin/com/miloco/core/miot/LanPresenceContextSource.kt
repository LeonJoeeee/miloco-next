package com.miloco.core.miot

import com.miloco.core.domain.ContextSource
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class LanDeviceWatchTarget(
    val wifiDeviceTag: String,
    val hostOrIp: String,
)

/**
 * Household LAN Wi-Fi Arrival / Departure `ContextSource` (`docs/architecture.md` §3.3.3 & §7):
 * - Immediately emits `wifi_joined` (`0.78` arrival prior) on first reachable ping/probe;
 * - Requires `offlineMissThreshold` (default `3`) consecutive misses before emitting `wifi_left`,
 *   preventing mobile Wi-Fi power-save micro-sleeps from flapping home/away state!
 */
class LanPresenceContextSource(
    targets: List<LanDeviceWatchTarget> = emptyList(),
    private val offlineMissThreshold: Int = 3,
    private val reachabilityProbe: (suspend (String) -> Boolean)? = null,
) : ContextSource {
    override val sourceName: String = "lan-wifi-presence"
    private val watchedTargets = ConcurrentHashMap<String, LanDeviceWatchTarget>().apply {
        targets.forEach { put(it.wifiDeviceTag, it) }
    }
    private val currentlyOnline = ConcurrentHashMap<String, Boolean>()
    private val consecutiveMisses = ConcurrentHashMap<String, Int>()

    fun setTargets(newTargets: List<LanDeviceWatchTarget>) {
        val validTags = newTargets.map { it.wifiDeviceTag }.toSet()
        watchedTargets.clear()
        newTargets.forEach { watchedTargets[it.wifiDeviceTag] = it }
        currentlyOnline.keys.retainAll(validTags)
        consecutiveMisses.keys.retainAll(validTags)
    }

    fun listTargets(): List<LanDeviceWatchTarget> = watchedTargets.values.sortedBy { it.wifiDeviceTag }

    override suspend fun pollEvents(nowMs: Long): List<PerceptEventInput> {
        val snapshot = watchedTargets.entries.toList()
        if (snapshot.isEmpty()) return emptyList()
        val probe = reachabilityProbe
        val probeResults = coroutineScope {
            snapshot.map { (tag, target) ->
                async {
                    val reachable = if (probe != null) {
                        runCatching { probe.invoke(target.hostOrIp) }.getOrDefault(false)
                    } else {
                        defaultReachable(target.hostOrIp)
                    }
                    Triple(tag, target, reachable)
                }
            }.awaitAll()
        }

        val out = ArrayList<PerceptEventInput>()
        for ((tag, target, reachable) in probeResults) {
            val wasOnline = currentlyOnline[tag] ?: false
            if (reachable) {
                consecutiveMisses[tag] = 0
                if (!wasOnline) {
                    currentlyOnline[tag] = true
                    out.add(
                        PerceptEventInput(
                            eventTimeMs = nowMs,
                            roomId = "entryway",
                            modality = Modality.PRESENCE,
                            salience = Salience.URGENT,
                            source = sourceName,
                            summary = "家人设备 $tag (${target.hostOrIp}) 连入家庭局域网 Wi-Fi",
                            payload = buildJsonObject {
                                put("event", "wifi_joined")
                                put("wifi_device", tag)
                                put("host", target.hostOrIp)
                            },
                        ),
                    )
                }
            } else if (wasOnline) {
                val misses = (consecutiveMisses[tag] ?: 0) + 1
                consecutiveMisses[tag] = misses
                if (misses >= offlineMissThreshold) {
                    currentlyOnline[tag] = false
                    consecutiveMisses[tag] = 0
                    out.add(
                        PerceptEventInput(
                            eventTimeMs = nowMs,
                            roomId = "entryway",
                            modality = Modality.PRESENCE,
                            salience = Salience.PASSIVE,
                            source = sourceName,
                            summary = "家人设备 $tag 离开家庭局域网 Wi-Fi",
                            payload = buildJsonObject {
                                put("event", "wifi_left")
                                put("wifi_device", tag)
                            },
                        ),
                    )
                }
            }
        }
        return out
    }

    private suspend fun defaultReachable(hostOrIp: String): Boolean = withContext(Dispatchers.IO) {
        runCatching { InetAddress.getByName(hostOrIp).isReachable(800) }.getOrDefault(false)
    }
}
