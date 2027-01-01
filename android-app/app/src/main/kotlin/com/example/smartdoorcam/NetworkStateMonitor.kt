package com.example.smartdoorcam

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList

enum class NetworkKind(val arabicLabel: String) {
    WIFI("Wi-Fi"),
    CELLULAR("4G/5G"),
    OTHER("شبكة"),
    NONE("غير متصل")
}

/**
 * Monitors active transport (Wi-Fi vs 4G/5G Cellular) so:
 * 1. Door open & live WebRTC adapt cleanly across Wi-Fi <-> 4G/5G handoffs.
 * 2. Cellular safety confirmation can trigger automatically when away from home.
 * 3. LAN Auto-Sync for shared faces triggers silently whenever joining Home Wi-Fi.
 */
object NetworkStateMonitor {
    private val lock = Any()
    private val _networkKind = MutableStateFlow(NetworkKind.OTHER)
    val networkKind: StateFlow<NetworkKind> = _networkKind.asStateFlow()

    @Volatile
    private var registered = false

    @Volatile
    private var onWifiConnectedListener: (() -> Unit)? = null

    @Volatile
    private var onNetworkChangedListener: ((NetworkKind) -> Unit)? = null

    @Volatile
    private var offlineSinceMonoMs: Long = 0L

    private val reconnectListeners = CopyOnWriteArrayList<(Long, NetworkKind) -> Unit>()

    fun setListeners(onWifiConnected: (() -> Unit)? = null, onNetworkChanged: ((NetworkKind) -> Unit)? = null) {
        onWifiConnectedListener = onWifiConnected
        onNetworkChangedListener = onNetworkChanged
    }

    fun addReconnectListener(listener: (offlineDurationMs: Long, nextKind: NetworkKind) -> Unit) {
        if (!reconnectListeners.contains(listener)) reconnectListeners.add(listener)
    }

    fun removeReconnectListener(listener: (offlineDurationMs: Long, nextKind: NetworkKind) -> Unit) {
        reconnectListeners.remove(listener)
    }

    fun currentKind(context: Context): NetworkKind {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return NetworkKind.OTHER
            val net = cm.activeNetwork ?: return NetworkKind.NONE
            val caps = cm.getNetworkCapabilities(net) ?: return NetworkKind.NONE
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.CELLULAR
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkKind.OTHER
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> NetworkKind.OTHER
                else -> NetworkKind.NONE
            }
        } catch (_: Exception) {
            NetworkKind.OTHER
        }
    }

    fun isCellular(context: Context): Boolean = currentKind(context) == NetworkKind.CELLULAR
    fun isWifi(context: Context): Boolean = currentKind(context) == NetworkKind.WIFI

    fun start(context: Context) {
        val appCtx = context.applicationContext
        val initial = currentKind(appCtx)
        _networkKind.value = initial
        if (initial == NetworkKind.NONE && offlineSinceMonoMs == 0L) {
            offlineSinceMonoMs = SystemClock.elapsedRealtime()
        }
        if (registered) return
        synchronized(lock) {
            if (registered) return
            try {
                val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        update(appCtx)
                    }

                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        update(appCtx)
                    }

                    override fun onLost(network: Network) {
                        update(appCtx)
                    }
                }
                // Use registerDefaultNetworkCallback so non-default background radios don't trigger false handoffs!
                cm.registerDefaultNetworkCallback(cb)
                registered = true
            } catch (_: Exception) {
            }
        }
    }

    private fun update(context: Context) {
        val prev = _networkKind.value
        val next = currentKind(context)
        _networkKind.value = next
        if (next != prev) {
            if (next == NetworkKind.NONE) {
                if (offlineSinceMonoMs == 0L) {
                    offlineSinceMonoMs = SystemClock.elapsedRealtime()
                }
            } else if (prev == NetworkKind.NONE || offlineSinceMonoMs > 0L) {
                val started = offlineSinceMonoMs
                offlineSinceMonoMs = 0L
                val offlineMs = if (started > 0L) (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L) else 0L
                for (listener in reconnectListeners) {
                    runCatching { listener(offlineMs, next) }
                }
            }
            runCatching { onNetworkChangedListener?.invoke(next) }
            if (next == NetworkKind.WIFI) {
                runCatching { onWifiConnectedListener?.invoke() }
            }
        }
    }
}
