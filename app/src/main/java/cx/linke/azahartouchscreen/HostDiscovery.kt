// Copyright 2026 The azahar-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.azahartouchscreen

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ext.SdkExtensions
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executor

internal fun selectIpv4Address(addresses: Iterable<InetAddress>): String? {
    val v4 = addresses.filterIsInstance<Inet4Address>()
    val preferred = v4.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
    return (preferred ?: v4.firstOrNull())?.hostAddress
}

class HostDiscovery(context: Context, private val listener: Listener) {

    interface Listener {
        fun onServicesChanged(services: List<NsdServiceInfo>)

        fun onServiceFound(service: NsdServiceInfo)

        fun onDiscoveryError(message: String)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { mainHandler.post(it) }
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val multicastLock: WifiManager.MulticastLock? =
        (appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createMulticastLock("azahar-touchscreen-mdns")
            ?.apply { setReferenceCounted(false) }

    private val services = LinkedHashMap<String, NsdServiceInfo>()
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private var resolveToken: Long = 0L
    private var resolveTimeoutRunnable: Runnable? = null
    private var activeInfoCallback: Any? = null
    private var activeResolveListener: NsdManager.ResolveListener? = null

    val isRunning: Boolean
        get() = discoveryListener != null

    fun currentServices(): List<NsdServiceInfo> = services.values.toList()

    fun start() {
        if (discoveryListener != null) return

        acquireMulticastLock()
        services.clear()

        val dl =
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {
                    Log.d(TAG, "mDNS discovery started for $serviceType")
                }

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    mainHandler.post {
                        if (discoveryListener !== this) return@post
                        services[serviceInfo.serviceName] = serviceInfo
                        listener.onServicesChanged(services.values.toList())
                        listener.onServiceFound(serviceInfo)
                    }
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    mainHandler.post {
                        if (discoveryListener !== this) return@post
                        if (services.remove(serviceInfo.serviceName) != null) {
                            listener.onServicesChanged(services.values.toList())
                        }
                    }
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    mainHandler.post {
                        if (discoveryListener === this) {
                            discoveryListener = null
                            releaseMulticastLock()
                        }
                    }
                }

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    mainHandler.post {
                        if (discoveryListener === this) {
                            discoveryListener = null
                            releaseMulticastLock()
                            listener.onDiscoveryError("Host discovery failed (code $errorCode)")
                        }
                    }
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    mainHandler.post {
                        if (discoveryListener === this) {
                            discoveryListener = null
                            releaseMulticastLock()
                        }
                        Log.w(TAG, "stopServiceDiscovery failed (code $errorCode)")
                    }
                }
            }

        discoveryListener = dl
        runCatching {
                nsdManager.discoverServices(Protocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, dl)
            }
            .onFailure { e ->
                discoveryListener = null
                releaseMulticastLock()
                listener.onDiscoveryError(e.message ?: "Host discovery failed")
            }
    }

    fun stop() {
        cancelResolve()
        val dl = discoveryListener
        discoveryListener = null
        if (dl != null) {
            runCatching { nsdManager.stopServiceDiscovery(dl) }
        }
        releaseMulticastLock()
        services.clear()
    }

    fun resolve(
        service: NsdServiceInfo,
        onSuccess: (HostEndpoint) -> Unit,
        onFailure: (String) -> Unit,
    ) {
        cancelResolve()
        val token = ++resolveToken

        val timeout = Runnable {
            if (resolveToken != token) return@Runnable
            cancelResolve()
            onFailure("Timed out resolving ${service.serviceName}")
        }
        resolveTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, RESOLVE_TIMEOUT_MS)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Api34.register(
                nsdManager = nsdManager,
                service = service,
                executor = mainExecutor,
                setActive = { activeInfoCallback = it },
                onUpdated = { updated ->
                    if (resolveToken != token) return@register
                    val ipv4 = selectIpv4Address(updated.hostAddresses)
                    if (updated.port > 0 && ipv4 != null) {
                        val cb = activeInfoCallback
                        activeInfoCallback = null
                        cancelTimeout()
                        if (cb != null) {
                            runCatching { Api34.unregister(nsdManager, cb) }
                        }
                        onSuccess(
                            HostEndpoint(
                                name = updated.serviceName,
                                host = ipv4,
                                port = updated.port,
                            )
                        )
                    }
                },
                onRegistrationFailed = { errorCode ->
                    if (resolveToken != token) return@register
                    // Never unregister a callback whose registration failed.
                    activeInfoCallback = null
                    cancelTimeout()
                    onFailure("Failed to resolve host (code $errorCode)")
                },
                onLost = {
                    if (resolveToken != token) return@register
                    cancelResolve()
                    onFailure("Host went offline during resolution")
                },
                onRegisterException = { error ->
                    if (resolveToken != token) return@register
                    activeInfoCallback = null
                    cancelTimeout()
                    onFailure(error.message ?: "Failed to resolve host")
                },
            )
        } else {
            val rl =
                object : NsdManager.ResolveListener {
                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        mainHandler.post {
                            if (resolveToken != token) return@post
                            activeResolveListener = null
                            cancelTimeout()
                            @Suppress("DEPRECATION") val host = resolved.host
                            val ipv4 = selectIpv4Address(listOfNotNull(host))
                            if (ipv4 != null && resolved.port > 0) {
                                onSuccess(
                                    HostEndpoint(
                                        name = resolved.serviceName,
                                        host = ipv4,
                                        port = resolved.port,
                                    )
                                )
                            } else {
                                onFailure("No IPv4 address for ${resolved.serviceName}")
                            }
                        }
                    }

                    override fun onResolveFailed(failed: NsdServiceInfo, errorCode: Int) {
                        mainHandler.post {
                            if (resolveToken != token) return@post
                            activeResolveListener = null
                            cancelTimeout()
                            onFailure("Failed to resolve host (code $errorCode)")
                        }
                    }
                }
            activeResolveListener = rl
            runCatching { @Suppress("DEPRECATION") nsdManager.resolveService(service, rl) }
                .onFailure { e ->
                    if (resolveToken == token) {
                        activeResolveListener = null
                        cancelTimeout()
                        onFailure(e.message ?: "Failed to resolve host")
                    }
                }
        }
    }

    fun cancelResolve() {
        resolveToken++
        cancelTimeout()

        val cb = activeInfoCallback
        activeInfoCallback = null
        if (cb != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { Api34.unregister(nsdManager, cb) }
        }

        val rl = activeResolveListener
        activeResolveListener = null
        if (
            rl != null &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= 7
        ) {
            runCatching { Api33Ext7.stopResolution(nsdManager, rl) }
        }
    }

    private fun cancelTimeout() {
        resolveTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        resolveTimeoutRunnable = null
    }

    private fun acquireMulticastLock() {
        runCatching {
            val lock = multicastLock ?: return
            if (!lock.isHeld) {
                lock.acquire()
            }
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            val lock = multicastLock ?: return
            if (lock.isHeld) {
                lock.release()
            }
        }
    }

    private object Api33Ext7 {
        @SuppressLint("NewApi")
        fun stopResolution(nsdManager: NsdManager, listener: NsdManager.ResolveListener) {
            nsdManager.stopServiceResolution(listener)
        }
    }

    @TargetApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private object Api34 {
        fun register(
            nsdManager: NsdManager,
            service: NsdServiceInfo,
            executor: Executor,
            setActive: (Any?) -> Unit,
            onUpdated: (NsdServiceInfo) -> Unit,
            onRegistrationFailed: (Int) -> Unit,
            onLost: () -> Unit,
            onRegisterException: (Throwable) -> Unit,
        ) {
            val cb =
                object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        onRegistrationFailed(errorCode)
                    }

                    override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                        onUpdated(serviceInfo)
                    }

                    override fun onServiceLost() {
                        onLost()
                    }

                    override fun onServiceInfoCallbackUnregistered() = Unit
                }
            setActive(cb)
            runCatching { nsdManager.registerServiceInfoCallback(service, executor, cb) }
                .onFailure(onRegisterException)
        }

        fun unregister(nsdManager: NsdManager, callback: Any) {
            nsdManager.unregisterServiceInfoCallback(callback as NsdManager.ServiceInfoCallback)
        }
    }

    private companion object {
        const val TAG = "HostDiscovery"
        const val RESOLVE_TIMEOUT_MS = 5_000L
    }
}
