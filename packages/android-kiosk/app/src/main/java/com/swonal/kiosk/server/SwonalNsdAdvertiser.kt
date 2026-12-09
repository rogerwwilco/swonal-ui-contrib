package com.swonal.kiosk.server

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log

/**
 * Advertises the Swonal Kiosk embedded companion server over LAN mDNS/NSD (`_swonal._tcp.`)
 * so Wear OS watches (e.g., Pixel Watch 5) and phone companions can auto-discover the Kiosk
 * without manually typing an IP address.
 *
 * Strictly API 16+ (Android 6.0 / API 23 safe) and fail-safe: any NSD error is logged and
 * ignored so motor safety and kiosk operation are never impacted.
 */
class SwonalNsdAdvertiser(context: Context) {
    private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val lock = Any()
    private var registrationListener: NsdManager.RegistrationListener? = null

    fun start(port: Int, serviceName: String = DEFAULT_SERVICE_NAME) {
        val manager = nsdManager ?: return
        if (port !in 1..65535) return
        synchronized(lock) {
            stopLocked(manager)
            val info = NsdServiceInfo().apply {
                this.serviceName = serviceName
                this.serviceType = SERVICE_TYPE
                this.port = port
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(registered: NsdServiceInfo) {
                    Log.i(TAG, "Advertised Swonal NSD service '${registered.serviceName}' on port $port")
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "Swonal NSD registration failed (code=$errorCode)")
                    synchronized(lock) {
                        if (registrationListener === this) registrationListener = null
                    }
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                    Log.i(TAG, "Unregistered Swonal NSD service '${serviceInfo.serviceName}'")
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "Swonal NSD unregistration failed (code=$errorCode)")
                }
            }
            registrationListener = listener
            runCatching {
                manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            }.onFailure { err ->
                Log.w(TAG, "Failed to register Swonal NSD service", err)
                registrationListener = null
            }
        }
    }

    fun stop() {
        val manager = nsdManager ?: return
        synchronized(lock) {
            stopLocked(manager)
        }
    }

    private fun stopLocked(manager: NsdManager) {
        val listener = registrationListener ?: return
        registrationListener = null
        runCatching { manager.unregisterService(listener) }
    }

    companion object {
        private const val TAG = "SwonalNsdAdvertiser"
        const val SERVICE_TYPE = "_swonal._tcp."
        const val DEFAULT_SERVICE_NAME = "Swonal-Tonal"
    }
}
