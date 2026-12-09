package com.miloco.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DiscoveredLanHost(
    val serviceName: String,
    val hostAddress: String,
    val tlsPort: Int,
    val homeId: String,
    val homeEpoch: Long,
    val hostInstanceId: String,
    val certFp: String,
) {
    val httpsBaseUrl: String get() = "https://$hostAddress:$tlsPort"
}

/**
 * Android `NsdManager` (`_miloco._tcp.`) LAN zero-config discovery & split-brain watcher (`docs/architecture.md` §5.1 & §6.1).
 *
 * - On `HOME_HOST`: advertises `_miloco._tcp.` with TXT (`home_id`, `home_epoch`, `instance_id`, `cert_fp`)
 *   and monitors sibling peers to trigger immediate `STANDBY_CONFLICT` demotion if a higher-epoch host appears.
 * - On `UNDECIDED` / `COMPANION_CLIENT`: runs lightweight foreground-only discovery while `MainActivity` is visible,
 *   using 0 background threads or locks once the UI closes.
 */
class MilocoNsdCoordinator(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val nsdManager: NsdManager? = appContext.getSystemService(NsdManager::class.java)
    private val wifiManager: WifiManager? = appContext.getSystemService(WifiManager::class.java)
    private val discovered = ConcurrentHashMap<String, DiscoveredLanHost>()
    private val _discoveredFlow = MutableStateFlow<List<DiscoveredLanHost>>(emptyList())
    val discoveredFlow: StateFlow<List<DiscoveredLanHost>> = _discoveredFlow.asStateFlow()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var peerObserver: ((DiscoveredLanHost) -> Unit)? = null

    @Synchronized
    fun startHostAdvertising(
        homeId: String,
        homeEpoch: Long,
        hostInstanceId: String,
        certFp: String,
        tlsPort: Int = 18443,
        onPeerObserved: (DiscoveredLanHost) -> Unit,
    ) {
        stopHostAdvertising()
        val mgr = nsdManager ?: return
        peerObserver = onPeerObserved

        val info = NsdServiceInfo().apply {
            serviceName = "Miloco3-$hostInstanceId"
            serviceType = SERVICE_TYPE
            port = tlsPort
            runCatching {
                setAttribute("home_id", homeId)
                setAttribute("home_epoch", homeEpoch.toString())
                setAttribute("instance_id", hostInstanceId)
                setAttribute("cert_fp", certFp)
            }
        }
        val reg = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "Registered _miloco._tcp. LAN host: ${serviceInfo.serviceName} (epoch=$homeEpoch)")
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed: code=$errorCode")
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        runCatching {
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, reg)
            registrationListener = reg
        }
        startDiscoveryInternal()
    }

    @Synchronized
    fun stopHostAdvertising() {
        peerObserver = null
        val mgr = nsdManager
        val reg = registrationListener
        registrationListener = null
        if (mgr != null && reg != null) {
            runCatching { mgr.unregisterService(reg) }
        }
        stopDiscovery()
    }

    @Synchronized
    fun startForegroundDiscovery() {
        startDiscoveryInternal()
    }

    @Synchronized
    fun stopForegroundDiscoveryIfNotAdvertising() {
        if (registrationListener == null) {
            stopDiscovery()
        }
    }

    @Synchronized
    fun stopDiscovery() {
        val mgr = nsdManager
        val disc = discoveryListener
        discoveryListener = null
        if (mgr != null && disc != null) {
            runCatching { mgr.stopServiceDiscovery(disc) }
        }
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }

    private fun startDiscoveryInternal() {
        if (discoveryListener != null) return
        val mgr = nsdManager ?: return
        runCatching {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("miloco3_nsd_lock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { mgr.stopServiceDiscovery(this) }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_miloco._tcp")) return
                runCatching {
                    @Suppress("DEPRECATION")
                    mgr.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) = Unit
                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                handleResolvedPeer(resolved)
                            }
                        },
                    )
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                discovered.remove(serviceInfo.serviceName)
                _discoveredFlow.value = discovered.values.sortedByDescending { it.homeEpoch }
            }
        }

        runCatching {
            mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            discoveryListener = listener
        }
    }

    private fun handleResolvedPeer(resolved: NsdServiceInfo) {
        @Suppress("DEPRECATION")
        val addr = resolved.host?.hostAddress ?: return
        val attrs = resolved.attributes
        fun attrStr(key: String): String =
            attrs[key]?.let { String(it, Charsets.UTF_8) }?.trim().orEmpty()

        val fp = attrStr("cert_fp")
        if (fp.length != 64) return
        val peer = DiscoveredLanHost(
            serviceName = resolved.serviceName,
            hostAddress = addr,
            tlsPort = resolved.port.takeIf { it > 0 } ?: 18443,
            homeId = attrStr("home_id").ifEmpty { "home_default" },
            homeEpoch = attrStr("home_epoch").toLongOrNull() ?: 1L,
            hostInstanceId = attrStr("instance_id").ifEmpty { resolved.serviceName },
            certFp = fp,
        )
        discovered[peer.serviceName] = peer
        _discoveredFlow.value = discovered.values.sortedByDescending { it.homeEpoch }
        peerObserver?.invoke(peer)
    }

    companion object {
        private const val TAG = "MilocoNsdCoordinator"
        const val SERVICE_TYPE = "_miloco._tcp."

        fun detectLocalLanIpv4(): String? = detectAllHostIpv4Addresses().firstOrNull()

        fun detectAllHostIpv4Addresses(): List<String> = runCatching {
            val out = ArrayList<String>()
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching emptyList()
            for (nif in ifaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.") || ip.startsWith("100.")) {
                            out.add(ip)
                        }
                    }
                }
            }
            // Prefer household LAN 192.168.x.x first, followed by Tailscale 100.x.y.z
            out.distinct().sortedBy { if (it.startsWith("192.168.")) 0 else 1 }
        }.getOrDefault(emptyList())
    }
}
