package dev.pabloext0.spool.link

data class ConnectionCandidate(
    val kind: ConnectionKind,
    val host: String,
    val port: Int = DEFAULT_HTTPS_PORT,
    val reachable: Boolean,
)

data class ConnectionSelection(
    val kind: ConnectionKind,
    val host: String? = null,
    val port: Int? = null,
    val source: String,
)

/**
 * Deterministic connection selector preferring HOME_LAN over DIRECT_WIFI,
 * falling back to a PrivateLanGuard-validated manual address, and OFFLINE otherwise.
 * Never falls back to WAN, cloud, or cellular endpoints.
 */
object ConnectionPriority {
    fun select(
        homeLan: ConnectionCandidate? = null,
        directWifi: ConnectionCandidate? = null,
        manualAddress: String? = null,
        manualPort: Int = DEFAULT_HTTPS_PORT,
        manualReachable: Boolean = false,
        allowEmulatorHost: Boolean = false,
    ): ConnectionSelection {
        if (homeLan != null &&
            homeLan.reachable &&
            homeLan.port in 1..65535 &&
            PrivateLanGuard.isPrivateLanHost(homeLan.host, allowEmulatorHost)
        ) {
            return ConnectionSelection(
                kind = ConnectionKind.HOME_LAN,
                host = homeLan.host.trim(),
                port = homeLan.port,
                source = "home_lan",
            )
        }

        if (directWifi != null &&
            directWifi.reachable &&
            directWifi.port in 1..65535 &&
            PrivateLanGuard.isPrivateLanHost(directWifi.host, allowEmulatorHost)
        ) {
            return ConnectionSelection(
                kind = ConnectionKind.DIRECT_WIFI,
                host = directWifi.host.trim(),
                port = directWifi.port,
                source = "direct_wifi",
            )
        }

        val trimmedManual = manualAddress?.trim()
        if (!trimmedManual.isNullOrEmpty() &&
            manualReachable &&
            manualPort in 1..65535 &&
            PrivateLanGuard.isPrivateLanHost(trimmedManual, allowEmulatorHost)
        ) {
            return ConnectionSelection(
                kind = ConnectionKind.HOME_LAN,
                host = trimmedManual,
                port = manualPort,
                source = "manual",
            )
        }

        return ConnectionSelection(
            kind = ConnectionKind.OFFLINE,
            host = null,
            port = null,
            source = "offline",
        )
    }
}
