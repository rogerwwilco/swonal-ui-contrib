package com.swonal.wear.companion.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.swonal.wear.shared.WearDataPaths
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

data class MobileDiscoveredKiosk(
    val serviceName: String,
    val hostAddress: String,
    val port: Int
) {
    val baseUrl: String
        get() {
            val cleanHost = hostAddress.substringBefore('%').trim()
            val formattedHost = if (cleanHost.contains(':') && !cleanHost.startsWith("[")) {
                "[$cleanHost]"
            } else {
                cleanHost
            }
            return "http://$formattedHost:$port"
        }
}

/**
 * Discovers Swonal Kiosk instances advertised via `_swonal._tcp.` on the local Wi-Fi network,
 * using a serialized FIFO resolve queue so Android's NsdManager never fails with FAILURE_ALREADY_ACTIVE.
 */
class MobileNsdDiscovery(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val _kiosks = MutableStateFlow<List<MobileDiscoveredKiosk>>(emptyList())
    val kiosks: StateFlow<List<MobileDiscoveredKiosk>> = _kiosks.asStateFlow()

    private val lock = Any()
    private val discoveredByUrl = linkedMapOf<String, MobileDiscoveredKiosk>()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun startDiscovery() {
        val manager = nsdManager ?: return
        synchronized(lock) {
            if (discoveryListener != null) return
            discoveredByUrl.clear()
            resolveQueue.clear()
            resolving = false
            _kiosks.value = emptyList()

            val listener = object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "NSD startDiscoveryFailed: $errorCode")
                    stopDiscovery()
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onDiscoveryStopped(serviceType: String) {}

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (!serviceInfo.serviceType.contains("_swonal._tcp")) return
                    enqueueResolve(manager, serviceInfo)
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    synchronized(lock) {
                        if (discoveryListener == null) return
                        discoveredByUrl.entries.removeAll { it.value.serviceName == serviceInfo.serviceName }
                        _kiosks.value = discoveredByUrl.values.toList()
                    }
                }
            }

            discoveryListener = listener
            runCatching {
                multicastLock = wifiManager?.createMulticastLock("swonal_mobile_nsd")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            runCatching {
                manager.discoverServices(WearDataPaths.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            }.onFailure {
                discoveryListener = null
                runCatching { multicastLock?.release() }
                multicastLock = null
            }
        }
    }

    private fun enqueueResolve(manager: NsdManager, info: NsdServiceInfo) {
        val next = synchronized(lock) {
            if (discoveryListener == null) return
            resolveQueue.addLast(info)
            if (resolving) return
            resolving = true
            resolveQueue.removeFirst()
        }
        resolveNext(manager, next)
    }

    @Suppress("DEPRECATION")
    private fun resolveNext(manager: NsdManager, info: NsdServiceInfo) {
        val started = runCatching {
            manager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    pumpQueue(manager)
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    val candidates = buildList {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            addAll(resolved.hostAddresses)
                        }
                        resolved.host?.let { add(it) }
                    }
                    val host = selectPreferredAddress(candidates)?.hostAddress
                    val port = resolved.port.takeIf { it in 1..65535 }
                    if (host != null && port != null) {
                        val kiosk = MobileDiscoveredKiosk(
                            serviceName = resolved.serviceName ?: "Swonal Kiosk",
                            hostAddress = host,
                            port = port
                        )
                        synchronized(lock) {
                            if (discoveryListener != null) {
                                discoveredByUrl[kiosk.baseUrl] = kiosk
                                _kiosks.value = discoveredByUrl.values.toList()
                            }
                        }
                    }
                    pumpQueue(manager)
                }
            })
        }.isSuccess
        if (!started) pumpQueue(manager)
    }

    private fun pumpQueue(manager: NsdManager) {
        val next = synchronized(lock) {
            if (discoveryListener == null || resolveQueue.isEmpty()) {
                resolving = false
                null
            } else {
                resolveQueue.removeFirst()
            }
        }
        if (next != null) resolveNext(manager, next)
    }

    fun restartDiscovery() {
        stopDiscovery()
        startDiscovery()
    }

    fun stopDiscovery() {
        val manager = nsdManager ?: return
        synchronized(lock) {
            val listener = discoveryListener ?: return
            discoveryListener = null
            resolveQueue.clear()
            resolving = false
            runCatching { manager.stopServiceDiscovery(listener) }
            runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
            multicastLock = null
        }
    }

    companion object {
        private const val TAG = "MobileNsdDiscovery"

        /**
         * Selects the best reachable LAN address from NSD results:
         * - Rejects loopback, wildcard, and link-local IPv6 (`fe80::...`, which becomes unreachable
         *   once the interface scope `%wlan0` is stripped for HTTP URLs).
         * - Prefers IPv4 (`Inet4Address`) over IPv6 when both are advertised.
         */
        internal fun selectPreferredAddress(addresses: List<InetAddress>): InetAddress? {
            val usable = addresses.filter { addr ->
                !addr.isLoopbackAddress &&
                    !addr.isAnyLocalAddress &&
                    !(addr is Inet6Address && addr.isLinkLocalAddress)
            }
            if (usable.isEmpty()) return null
            return usable.firstOrNull { it is Inet4Address } ?: usable.first()
        }
    }
}
