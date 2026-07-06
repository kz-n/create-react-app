package com.flacsync.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.net.InetAddress

/**
 * Registers this device as a `_flacsync._tcp` service on the local network
 * and discovers the peer doing the same. No permissions beyond INTERNET are
 * needed for NSD/mDNS.
 *
 * To stop both devices dialling each other at once, only the device whose
 * instance name sorts *higher* opens the outgoing connection; the other just
 * waits to be connected to.
 */
class NsdHelper(
    context: Context,
    private val serviceName: String,
    private val onPeerFound: (host: InetAddress, port: Int, peerServiceName: String) -> Unit,
) {
    companion object {
        private const val TAG = "FlacSyncNsd"
        const val SERVICE_TYPE = "_flacsync._tcp."
    }

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    /** Name actually granted by NSD (it may de-duplicate by appending a suffix). */
    @Volatile
    var registeredName: String = serviceName
        private set

    fun start(listenPort: Int) {
        register(listenPort)
        discover()
    }

    private fun register(listenPort: Int) {
        val info = NsdServiceInfo().apply {
            this.serviceName = this@NsdHelper.serviceName
            serviceType = SERVICE_TYPE
            port = listenPort
        }
        registrationListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(nsdServiceInfo: NsdServiceInfo) {
                registeredName = nsdServiceInfo.serviceName
                Log.i(TAG, "Registered as ${nsdServiceInfo.serviceName}")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "Registration failed: $errorCode")
            }

            override fun onServiceUnregistered(arg: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, registrationListener)
    }

    private fun discover() {
        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}

            override fun onServiceFound(service: NsdServiceInfo) {
                // Some devices report the type with a trailing dot, some without.
                if (service.serviceType.trimEnd('.') != SERVICE_TYPE.trimEnd('.')) return
                if (service.serviceName == registeredName) return // that's us
                resolve(service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                Log.i(TAG, "Peer lost: ${service.serviceName}")
            }

            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "Discovery start failed: $errorCode")
                runCatching { nsdManager.stopServiceDiscovery(this) }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
    }

    @Suppress("DEPRECATION") // resolveService: fine on all supported API levels
    private fun resolve(service: NsdServiceInfo) {
        nsdManager.resolveService(service, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "Resolve failed for ${serviceInfo.serviceName}: $errorCode")
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val host = serviceInfo.host ?: return
                Log.i(TAG, "Resolved peer ${serviceInfo.serviceName} at $host:${serviceInfo.port}")
                onPeerFound(host, serviceInfo.port, serviceInfo.serviceName)
            }
        })
    }

    /** True if this device should be the one to dial out to [peerServiceName]. */
    fun shouldInitiateConnectionTo(peerServiceName: String): Boolean =
        registeredName > peerServiceName

    /** Re-arm discovery, e.g. after the connection dropped: onServiceFound
     *  fires only once per service appearance, so a fresh browse is needed. */
    fun restartDiscovery() {
        discoveryListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
        discoveryListener = null
        discover()
    }

    fun stop() {
        registrationListener?.let { runCatching { nsdManager.unregisterService(it) } }
        discoveryListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
        registrationListener = null
        discoveryListener = null
    }
}
