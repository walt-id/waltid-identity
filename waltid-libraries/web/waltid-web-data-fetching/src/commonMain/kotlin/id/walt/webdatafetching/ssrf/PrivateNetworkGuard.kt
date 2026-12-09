package id.walt.webdatafetching.ssrf

import id.walt.webdatafetching.WebDataFetchingConfiguration
import id.walt.webdatafetching.config.url.UrlConfiguration
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import kotlin.concurrent.Volatile

/** Thrown when a request targets a blocked address. Callers should not echo [message] verbatim to untrusted clients. */
class BlockedAddressException(message: String) : Exception(message)

/**
 * Deployment-level opt-outs for [installPrivateNetworkGuard], read live on every guarded request rather than
 * captured once at client-construction time - a host app sets these once at startup (from its own config), before
 * any guarded `HttpClient` is built.
 *
 * Link-local addresses (which includes the 169.254.169.254 cloud-metadata address), multicast, and wildcard
 * targets have no legitimate use for a server-side fetch and stay blocked unconditionally - there is no flag, and
 * no host trust, that lets a request reach one. Loopback and RFC1918/IPv6-ULA private ranges default to blocked
 * too, but many real deployments run their issuer/verifier/wallet services as siblings on the same host or the
 * same private network, where a wallet legitimately needs to reach its own org's issuer at a private address.
 *
 * [allowLoopback] / [allowPrivateNetworks] are a blunt, process-wide opt-out: fine for a single-tenant or
 * self-hosted deployment, but wrong for a shared multi-tenant instance - enabling either to work around one
 * tenant's topology reopens the whole private range to every tenant's caller-supplied URLs on that process,
 * including the exact internal targets this guard exists to block.
 *
 * [trustedHostSuffixes] is the precise alternative: a hostname that equals, or is a subdomain of, one of these
 * suffixes skips *only* the loopback/private-network check (never the unconditional block above), regardless of
 * what IP it actually resolves to. This is for exactly one situation - DNS resolving a deployment's *own* public
 * hostname to a private/loopback address, e.g. via NAT-hairpin or split-horizon resolution, which is a routing
 * optimization, not a signal that the target is actually internal. It is deliberately not a general allowlist of
 * trusted external issuers: unrelated public hostnames never need it, since they resolve publicly.
 */
object PrivateNetworkGuardSettings {
    @Volatile
    private var allowLoopbackValue: Boolean = false

    /**
     * False until [allowLoopback] is assigned. While this is false, JVM tests may allow loopback via the
     * `walt.ssrf.allowLoopback` system property. An assignment, including `false`, wins over that property.
     */
    @Volatile
    var allowLoopbackExplicit: Boolean = false
        private set

    var allowLoopback: Boolean
        get() = allowLoopbackValue
        set(value) {
            allowLoopbackValue = value
            allowLoopbackExplicit = true
        }

    /** Returns to the unset default so the test system property can apply again. */
    fun clearAllowLoopbackChoice() {
        allowLoopbackExplicit = false
        allowLoopbackValue = false
    }

    @Volatile
    var allowPrivateNetworks: Boolean = false

    @Volatile
    var trustedHostSuffixes: Set<String> = emptySet()

    /** True if [host] equals, or is a subdomain of, one of [trustedHostSuffixes]. */
    fun isTrustedHost(host: String): Boolean =
        trustedHostSuffixes.any { suffix ->
            host.equals(suffix, ignoreCase = true) || host.endsWith(".$suffix", ignoreCase = true)
        }
}

/**
 * Installs a guard that resolves the target host to its actual IP address(es) before connecting, and refuses
 * blocked targets - checked against the resolved address, not the hostname string, so a DNS name that merely
 * *looks* public cannot be used to reach an internal address. See [PrivateNetworkGuardSettings] for exactly what's
 * blocked and what's configurable. Redirects are followed only when this client's `followRedirects` is true,
 * and then only for GET and HEAD. A 301, 302, or 303 is resent as GET with no body. `Authorization` is dropped
 * when the next hop changes scheme, host, or port. Every hop is checked again. Clients that disable redirects
 * (the webhook notifier, and WebDataFetcher's default) get the first response back and nothing else is requested.
 * An unresolvable host is left as a DNS failure, not reported as a blocked address.
 *
 * This exists for server-side HTTP clients that fetch caller-supplied URLs (issuer metadata, `request_uri`,
 * `credential_offer_uri`, token/credential endpoints, ...) - i.e. clients where an SSRF turns "the server made a
 * request" into "the attacker made a request as the server, from inside the network." It is not meaningful for a
 * client acting only on behalf of the end user running it (a wallet app talking to its own device), which is why
 * only the JVM/Android actual performs a real check; other platforms install a no-op.
 *
 * On OkHttp, including the JVM Native web-data-fetching engine, the same policy is also applied in the DNS
 * implementation OkHttp uses to connect, so the addresses that were checked are the ones the connection uses.
 * Other engines are checked before the engine connects.
 */
expect fun HttpClientConfig<*>.installPrivateNetworkGuard()

internal expect fun HttpClientConfig<*>.installPrivateNetworkGuard(directConnection: Boolean, urlPolicy: () -> UrlConfiguration?)

internal expect fun WebDataFetchingConfiguration.validateDirectConnection(id: String)

internal expect fun WebDataFetchingConfiguration.directHttpClient(id: String, configure: HttpClientConfig<*>.() -> Unit): HttpClient
