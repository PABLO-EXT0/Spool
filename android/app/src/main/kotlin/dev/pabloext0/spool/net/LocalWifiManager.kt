package dev.pabloext0.spool.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import dev.pabloext0.spool.link.ConnectionCandidate
import dev.pabloext0.spool.link.ConnectionKind
import dev.pabloext0.spool.link.ConnectionPriority
import dev.pabloext0.spool.link.ConnectionSelection
import dev.pabloext0.spool.link.DEFAULT_HTTPS_PORT
import dev.pabloext0.spool.link.FallbackSocketFactory
import dev.pabloext0.spool.link.PrivateLanGuard
import dev.pabloext0.spool.ui.DiscoveredHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory

/**
 * Manages LAN-only connectivity for Spool:
 * - mDNS / NSD discovery of `_spool._tcp.` services
 * - Wi-Fi [Network] binding so traffic stays off cellular
 * - Direct Wi-Fi hotspot joining via [WifiNetworkSpecifier]
 * - Deterministic route selection via [ConnectionPriority]
 */
class LocalWifiManager(context: Context) {
    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val nsdManager =
        appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

    private val _discoveredHosts = MutableStateFlow<List<DiscoveredHost>>(emptyList())
    val discoveredHosts: StateFlow<List<DiscoveredHost>> = _discoveredHosts.asStateFlow()

    private val _connectionKind = MutableStateFlow(ConnectionKind.OFFLINE)
    val connectionKind: StateFlow<ConnectionKind> = _connectionKind.asStateFlow()

    private val discoveredMap = ConcurrentHashMap<String, DiscoveredHost>()

    @Volatile
    private var wifiNetwork: Network? = null

    @Volatile
    private var directWifiNetwork: Network? = null

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var directWifiCallback: ConnectivityManager.NetworkCallback? = null

    var onWifiAvailable: (() -> Unit)? = null
    var onWifiLost: (() -> Unit)? = null

    fun startMonitoring() {
        if (wifiCallback != null) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                wifiNetwork = network
                refreshConnectionKind()
                onWifiAvailable?.invoke()
            }

            override fun onLost(network: Network) {
                if (wifiNetwork == network) {
                    wifiNetwork = null
                    refreshConnectionKind()
                    onWifiLost?.invoke()
                }
            }
        }
        wifiCallback = callback
        runCatching {
            connectivityManager.registerNetworkCallback(request, callback)
        }
    }

    fun activeSocketFactory(awayMode: Boolean = false): SocketFactory? {
        if (awayMode) return null
        val direct = directWifiNetwork
        if (direct != null) return FallbackSocketFactory(direct.socketFactory)
        if (hasActiveVpn()) return null
        val wifi = wifiNetwork
        if (wifi != null) return FallbackSocketFactory(wifi.socketFactory)
        return null
    }

    fun isAnyNetworkConnected(): Boolean = runCatching {
        val active = connectivityManager.activeNetwork ?: return@runCatching false
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }.getOrDefault(false)

    fun hasActiveVpn(): Boolean = runCatching {
        val active = connectivityManager.activeNetwork
        if (active != null && connectivityManager.getNetworkCapabilities(active)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        ) {
            return@runCatching true
        }
        @Suppress("DEPRECATION")
        connectivityManager.allNetworks.any { network ->
            connectivityManager.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }.getOrDefault(false)

    fun isWifiConnected(): Boolean =
        directWifiNetwork != null || wifiNetwork != null || hasActiveWifiTransport()

    fun isOnCellular(): Boolean = runCatching {
        val active = connectivityManager.activeNetwork ?: return@runCatching false
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return@runCatching false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }.getOrDefault(false)

    fun probeTcpReachable(host: String, port: Int, timeoutMs: Int = 1_500): Boolean {
        if (host.isBlank() || port !in 1..65535) return false
        var socket: Socket? = null
        return try {
            val factory = activeSocketFactory(awayMode = false)
            socket = factory?.createSocket() ?: Socket()
            socket.connect(InetSocketAddress(host.trim(), port), timeoutMs.coerceAtLeast(250))
            true
        } catch (_: Exception) {
            false
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun hasActiveWifiTransport(): Boolean = runCatching {
        val active = connectivityManager.activeNetwork ?: return@runCatching false
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return@runCatching false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(false)

    private fun refreshConnectionKind() {
        _connectionKind.value = when {
            directWifiNetwork != null -> ConnectionKind.DIRECT_WIFI
            wifiNetwork != null || hasActiveWifiTransport() -> ConnectionKind.HOME_LAN
            else -> ConnectionKind.OFFLINE
        }
    }

    fun selectRoute(
        homeLanHost: String?,
        homeLanPort: Int = DEFAULT_HTTPS_PORT,
        homeLanReachable: Boolean,
        directWifiHost: String? = null,
        directWifiPort: Int = DEFAULT_HTTPS_PORT,
        directWifiReachable: Boolean = false,
        manualAddress: String? = null,
        manualPort: Int = DEFAULT_HTTPS_PORT,
        manualReachable: Boolean = false,
    ): ConnectionSelection {
        val selection = ConnectionPriority.select(
            homeLan = homeLanHost?.let {
                ConnectionCandidate(ConnectionKind.HOME_LAN, it, homeLanPort, homeLanReachable)
            },
            directWifi = directWifiHost?.let {
                ConnectionCandidate(ConnectionKind.DIRECT_WIFI, it, directWifiPort, directWifiReachable)
            },
            manualAddress = manualAddress,
            manualPort = manualPort,
            manualReachable = manualReachable,
        )
        _connectionKind.value = selection.kind
        return selection
    }

    fun startDiscovery() {
        val manager = nsdManager ?: return
        stopDiscovery()
        discoveredMap.clear()
        _discoveredHosts.value = emptyList()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_spool._tcp")) return
                runCatching {
                    @Suppress("DEPRECATION")
                    manager.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit

                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val hostIp = serviceInfo.host?.hostAddress ?: return
                            if (!PrivateLanGuard.isPrivateLanHost(hostIp)) return
                            val port = serviceInfo.port.takeIf { it in 1..65535 } ?: DEFAULT_HTTPS_PORT
                            val fpRaw = serviceInfo.attributes["fp"]?.let {
                                String(it, StandardCharsets.UTF_8)
                            }.orEmpty()
                            val fpShort = if (fpRaw.length >= 12) fpRaw.take(12) else fpRaw.ifEmpty { "unverified" }
                            val name = serviceInfo.serviceName ?: hostIp
                            discoveredMap["$hostIp:$port"] = DiscoveredHost(
                                name = name,
                                host = hostIp,
                                port = port,
                                fingerprintShort = fpShort,
                            )
                            _discoveredHosts.value = discoveredMap.values.sortedBy { it.name.lowercase() }
                        }
                    })
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                val lostName = service.serviceName ?: return
                discoveredMap.entries.removeAll { it.value.name == lostName }
                _discoveredHosts.value = discoveredMap.values.sortedBy { it.name.lowercase() }
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveryListener = listener
        runCatching {
            manager.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    fun stopDiscovery() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        runCatching { nsdManager?.stopServiceDiscovery(listener) }
    }

    fun connectDirectWifi(
        ssid: String,
        passphrase: String,
        onResult: (Result<Network>) -> Unit,
    ) {
        if (ssid.isBlank()) {
            onResult(Result.failure(IllegalArgumentException("Wi-Fi SSID cannot be empty")))
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onResult(Result.failure(UnsupportedOperationException("Direct Wi-Fi requires Android 10+")))
            return
        }

        releaseDirectWifi()

        val specifierBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid.trim())
        if (passphrase.isNotEmpty()) {
            specifierBuilder.setWpa2Passphrase(passphrase)
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifierBuilder.build())
            .build()

        var delivered = false
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                directWifiNetwork = network
                _connectionKind.value = ConnectionKind.DIRECT_WIFI
                if (!delivered) {
                    delivered = true
                    onResult(Result.success(network))
                }
            }

            override fun onUnavailable() {
                if (!delivered) {
                    delivered = true
                    onResult(Result.failure(IllegalStateException("Could not join Direct Wi-Fi '$ssid'")))
                }
            }

            override fun onLost(network: Network) {
                if (directWifiNetwork == network) {
                    directWifiNetwork = null
                    refreshConnectionKind()
                }
            }
        }
        directWifiCallback = callback
        runCatching {
            connectivityManager.requestNetwork(request, callback)
        }.onFailure { err ->
            directWifiCallback = null
            if (!delivered) {
                delivered = true
                onResult(Result.failure(err))
            }
        }
    }

    fun releaseDirectWifi() {
        val cb = directWifiCallback ?: return
        directWifiCallback = null
        directWifiNetwork = null
        runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        refreshConnectionKind()
    }

    fun close() {
        stopDiscovery()
        releaseDirectWifi()
        wifiCallback?.let { cb ->
            wifiCallback = null
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
    }

    companion object {
        const val NSD_SERVICE_TYPE = "_spool._tcp."
    }
}
