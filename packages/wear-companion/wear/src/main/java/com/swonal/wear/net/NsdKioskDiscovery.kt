package com.swonal.wear.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.swonal.wear.shared.WearDataPaths
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DiscoveredKiosk(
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
 * Discovers Swonal Kiosk instances advertised on the local Wi-Fi network via mDNS/NSD
 * (`_swonal._tcp.`) so Pixel Watch users can connect with a single tap instead of typing an IP.
 *
 * Serializes `NsdManager.resolveService()` calls via a FIFO queue to prevent Android's
 * `FAILURE_ALREADY_ACTIVE` error when multiple announcements arrive concurrently.
 */
class NsdKioskDiscovery(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val _kiosks = MutableStateFlow<List<DiscoveredKiosk>>(emptyList())
    val kiosks: StateFlow<List<DiscoveredKiosk>> = _kiosks.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val lock = Any()
    private val discoveredByUrl = linkedMapOf<String, DiscoveredKiosk>()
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

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "NSD stopDiscoveryFailed: $errorCode")
                }

                override fun onDiscoveryStarted(serviceType: String) {
                    _isScanning.value = true
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    _isScanning.value = false
                }

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (!serviceInfo.serviceType.contains("_swonal._tcp")) return
                    enqueueResolve(manager, serviceInfo)
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    synchronized(lock) {
                        if (discoveryListener == null) return
                        val iter = discoveredByUrl.entries.iterator()
                        while (iter.hasNext()) {
                            if (iter.next().value.serviceName == serviceInfo.serviceName) {
                                iter.remove()
                            }
                        }
                        _kiosks.value = discoveredByUrl.values.toList()
                    }
                }
            }

            discoveryListener = listener
            runCatching {
                multicastLock = wifiManager?.createMulticastLock("swonal_wear_nsd")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            runCatching {
                manager.discoverServices(WearDataPaths.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            }.onFailure {
                Log.w(TAG, "Failed to start NSD discovery", it)
                discoveryListener = null
                _isScanning.value = false
                runCatching { multicastLock?.release() }
                multicastLock = null
            }
        }
    }

    private fun enqueueResolve(manager: NsdManager, info: NsdServiceInfo) {
        val nextToResolve = synchronized(lock) {
            if (discoveryListener == null) return
            resolveQueue.addLast(info)
            if (resolving) return
            resolving = true
            resolveQueue.removeFirst()
        }
        resolveNext(manager, nextToResolve)
    }

    @Suppress("DEPRECATION")
    private fun resolveNext(manager: NsdManager, info: NsdServiceInfo) {
        val started = runCatching {
            manager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.d(TAG, "NSD resolveFailed for ${serviceInfo.serviceName}: $errorCode")
                    pumpResolveQueue(manager)
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    val host = resolved.host?.hostAddress
                    val port = resolved.port.takeIf { it in 1..65535 }
                    if (host != null && port != null) {
                        val kiosk = DiscoveredKiosk(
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
                    pumpResolveQueue(manager)
                }
            })
        }.isSuccess
        if (!started) {
            pumpResolveQueue(manager)
        }
    }

    private fun pumpResolveQueue(manager: NsdManager) {
        val next = synchronized(lock) {
            if (discoveryListener == null || resolveQueue.isEmpty()) {
                resolving = false
                null
            } else {
                resolveQueue.removeFirst()
            }
        }
        if (next != null) {
            resolveNext(manager, next)
        }
    }

    fun stopDiscovery() {
        val manager = nsdManager ?: return
        synchronized(lock) {
            val listener = discoveryListener ?: return
            discoveryListener = null
            resolveQueue.clear()
            resolving = false
            _isScanning.value = false
            runCatching { manager.stopServiceDiscovery(listener) }
            runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
            multicastLock = null
        }
    }

    private companion object {
        const val TAG = "NsdKioskDiscovery"
    }
}
