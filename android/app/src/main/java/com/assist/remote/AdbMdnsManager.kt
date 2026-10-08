package com.assist.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.ConcurrentLinkedQueue

object AdbMdnsManager {
    private const val TAG = "AdbMdnsManager"
    const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp"
    const val SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp"

    var lastPairPort: Int? = null
        private set
    var lastConnectPort: Int? = null
        private set
    var lastHost: String = "127.0.0.1"
        private set

    private var nsdManager: NsdManager? = null
    private var isPairingDiscoveryActive = false
    private var isConnectDiscoveryActive = false

    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private var isResolving = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val listeners = mutableListOf<MdnsListener>()

    interface MdnsListener {
        fun onPairingPortFound(port: Int) {}
        fun onConnectPortFound(port: Int) {}
        fun onDiscoveryStatus(message: String) {}
    }

    fun addListener(listener: MdnsListener) {
        synchronized(listeners) {
            if (!listeners.contains(listener)) listeners.add(listener)
        }
        lastPairPort?.let { listener.onPairingPortFound(it) }
        lastConnectPort?.let { listener.onConnectPortFound(it) }
    }

    fun removeListener(listener: MdnsListener) {
        synchronized(listeners) {
            listeners.remove(listener)
        }
    }

    private fun notifyPairingPort(port: Int) {
        mainHandler.post {
            synchronized(listeners) {
                listeners.forEach { it.onPairingPortFound(port) }
            }
        }
    }

    private fun notifyConnectPort(port: Int) {
        mainHandler.post {
            synchronized(listeners) {
                listeners.forEach { it.onConnectPortFound(port) }
            }
        }
    }

    private fun notifyStatus(message: String) {
        mainHandler.post {
            synchronized(listeners) {
                listeners.forEach { it.onDiscoveryStatus(message) }
            }
        }
    }

    fun startDiscovery(context: Context) {
        val appContext = context.applicationContext
        if (nsdManager == null) {
            nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        }
        val mgr = nsdManager ?: return

        startPairingDiscovery(mgr)
        startConnectDiscovery(mgr)
    }

    fun stopDiscovery() {
        val mgr = nsdManager ?: return
        if (isPairingDiscoveryActive) {
            try {
                mgr.stopServiceDiscovery(pairingDiscoveryListener)
            } catch (e: Exception) {
                Log.w(TAG, "Failed stopping pairing discovery: ${e.message}")
            }
            isPairingDiscoveryActive = false
        }
        if (isConnectDiscoveryActive) {
            try {
                mgr.stopServiceDiscovery(connectDiscoveryListener)
            } catch (e: Exception) {
                Log.w(TAG, "Failed stopping connect discovery: ${e.message}")
            }
            isConnectDiscoveryActive = false
        }
        resolveQueue.clear()
        isResolving = false
    }

    private fun startPairingDiscovery(mgr: NsdManager) {
        if (isPairingDiscoveryActive) return
        try {
            mgr.discoverServices(SERVICE_TYPE_PAIRING, NsdManager.PROTOCOL_DNS_SD, pairingDiscoveryListener)
            isPairingDiscoveryActive = true
            Log.d(TAG, "Started discovery for $SERVICE_TYPE_PAIRING")
        } catch (e: Exception) {
            Log.e(TAG, "Error starting pairing discovery: ${e.message}")
        }
    }

    private fun startConnectDiscovery(mgr: NsdManager) {
        if (isConnectDiscoveryActive) return
        try {
            mgr.discoverServices(SERVICE_TYPE_CONNECT, NsdManager.PROTOCOL_DNS_SD, connectDiscoveryListener)
            isConnectDiscoveryActive = true
            Log.d(TAG, "Started discovery for $SERVICE_TYPE_CONNECT")
        } catch (e: Exception) {
            Log.e(TAG, "Error starting connect discovery: ${e.message}")
        }
    }

    private val pairingDiscoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
            Log.e(TAG, "Pairing discovery start failed: $errorCode")
            isPairingDiscoveryActive = false
        }

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
            Log.e(TAG, "Pairing discovery stop failed: $errorCode")
            isPairingDiscoveryActive = false
        }

        override fun onDiscoveryStarted(serviceType: String?) {
            Log.d(TAG, "Pairing discovery started: $serviceType")
            notifyStatus("Поиск сервиса сопряжения...")
        }

        override fun onDiscoveryStopped(serviceType: String?) {
            Log.d(TAG, "Pairing discovery stopped")
            isPairingDiscoveryActive = false
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            Log.d(TAG, "Pairing service found: ${serviceInfo.serviceName}, type=${serviceInfo.serviceType}")
            queueResolve(serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            Log.d(TAG, "Pairing service lost: ${serviceInfo.serviceName}")
        }
    }

    private val connectDiscoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
            Log.e(TAG, "Connect discovery start failed: $errorCode")
            isConnectDiscoveryActive = false
        }

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
            Log.e(TAG, "Connect discovery stop failed: $errorCode")
            isConnectDiscoveryActive = false
        }

        override fun onDiscoveryStarted(serviceType: String?) {
            Log.d(TAG, "Connect discovery started: $serviceType")
            notifyStatus("Поиск активного ADB порта...")
        }

        override fun onDiscoveryStopped(serviceType: String?) {
            Log.d(TAG, "Connect discovery stopped")
            isConnectDiscoveryActive = false
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            Log.d(TAG, "Connect service found: ${serviceInfo.serviceName}, type=${serviceInfo.serviceType}")
            queueResolve(serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            Log.d(TAG, "Connect service lost: ${serviceInfo.serviceName}")
        }
    }

    private fun queueResolve(serviceInfo: NsdServiceInfo) {
        resolveQueue.offer(serviceInfo)
        processNextResolve()
    }

    @Synchronized
    private fun processNextResolve() {
        if (isResolving) return
        val next = resolveQueue.poll() ?: return
        val mgr = nsdManager ?: return
        isResolving = true

        try {
            mgr.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "Resolve failed for ${serviceInfo.serviceName}: $errorCode")
                    isResolving = false
                    mainHandler.postDelayed({ processNextResolve() }, 150)
                }

                override fun onServiceResolved(resolvedService: NsdServiceInfo) {
                    val port = resolvedService.port
                    val type = resolvedService.serviceType ?: ""
                    val host = resolvedService.host?.hostAddress ?: "127.0.0.1"
                    Log.i(TAG, "Resolved service: type=$type, host=$host, port=$port")

                    if (type.contains("pairing", ignoreCase = true) || resolvedService.serviceName.contains("pairing", ignoreCase = true)) {
                        lastPairPort = port
                        lastHost = host
                        notifyPairingPort(port)
                    } else if (type.contains("connect", ignoreCase = true) || resolvedService.serviceName.contains("connect", ignoreCase = true) || type.contains("adb", ignoreCase = true)) {
                        lastConnectPort = port
                        lastHost = host
                        notifyConnectPort(port)
                    }

                    isResolving = false
                    mainHandler.postDelayed({ processNextResolve() }, 150)
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Exception during resolveService: ${e.message}", e)
            isResolving = false
            mainHandler.postDelayed({ processNextResolve() }, 250)
        }
    }
}
