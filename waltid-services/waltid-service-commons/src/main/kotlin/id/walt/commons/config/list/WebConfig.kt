package id.walt.commons.config.list

import kotlinx.serialization.Serializable

@Serializable
data class WebConfig(
    /**
     * What host should the server listen on, mostly either
     * - 127.0.0.1: only locally accessible
     * - 0.0.0.0: accessible from all network interfaces
     */
    val webHost: String = "0.0.0.0",
    val webPort: Int = 3000,

    /**
     * Slower, but human-readable: Pretty-print encoded JSON results
     */
    val humanReadableResultEncoding: Boolean = false,

    /**
     * Exact HTTP(S) browser origins allowed to call every route, such as `https://wallet.example:8443`.
     * When empty or containing `"*"`, any other origin may call the public protocol routes, without credentials.
     */
    val corsAllowedOrigins: List<String> = emptyList(),
    /** Send credentialed CORS responses to the listed origins. Requires [corsAllowedOrigins] to list only exact origins. */
    val corsAllowCredentials: Boolean = false,
)
