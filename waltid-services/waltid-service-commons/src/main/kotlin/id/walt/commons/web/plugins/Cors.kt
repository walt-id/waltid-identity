package id.walt.commons.web.plugins

import id.walt.commons.config.ConfigManager
import id.walt.commons.config.list.WebConfig
import io.ktor.http.HttpMethod
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.hostWithPort
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.plugins.cors.CORSConfig
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.application
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey

private const val ANY_ORIGIN = "*"

/** Response headers exposed on public routes. Present only when those routes accept any origin. */
private val publicCorsExposedHeaders = AttributeKey<Set<String>>("PublicCorsExposedHeaders")

/**
 * Use the startup-loaded web configuration for all API2 browser access. Call this before registering routes.
 *
 * Every route accepts only same-origin requests and the exact origins in `corsAllowedOrigins`, unless it is
 * registered through [publicCorsRoute]. Those routes also accept any origin, without credentials, when there is no
 * web configuration, or when `corsAllowedOrigins` is empty or contains `"*"`.
 */
fun Application.configureCors(exposedHeaders: Set<String> = emptySet()) {
    // Embedded service modules can run without ServiceMain; they get the same defaults there.
    val config = if (ConfigManager.registeredConfigurations.any { it.type == WebConfig::class })
        ConfigManager.getConfig<WebConfig>() else WebConfig()
    val publicRoutesAllowAnyOrigin = config.corsAllowedOrigins.isEmpty() || ANY_ORIGIN in config.corsAllowedOrigins
    val trustedOrigins = config.corsAllowedOrigins.filterNot { it == ANY_ORIGIN }.map(::parseExactOrigin)

    require(!(config.corsAllowCredentials && publicRoutesAllowAnyOrigin)) {
        "corsAllowCredentials requires corsAllowedOrigins to list only exact origins"
    }

    // On the routing root rather than the application, so that public routes can override it.
    routing {
        install(CORS) {
            trustedOrigins.forEach { allowHost(it.hostWithPort, schemes = listOf(it.protocol.name)) }
            allowCredentials = config.corsAllowCredentials
            allowApiRequests(exposedHeaders)
        }
    }
    if (publicRoutesAllowAnyOrigin) attributes.put(publicCorsExposedHeaders, exposedHeaders)
}

/**
 * Returns the route at [path] for responses that any origin may read, such as protocol metadata.
 *
 * Do not use it for stored credentials, sessions or management operations. It is a plain [route] when the
 * configuration lists only exact origins, or when the host application did not call [configureCors].
 */
fun Route.publicCorsRoute(path: String): Route = route(path) {
    val exposedHeaders = application.attributes.getOrNull(publicCorsExposedHeaders)
    // Registering the same path twice reuses its node, which already has the policy.
    if (exposedHeaders != null && (this as RoutingNode).pluginOrNull(CORS) == null) {
        install(CORS) {
            anyHost()
            allowApiRequests(exposedHeaders)
        }
    }
}

private fun CORSConfig.allowApiRequests(exposed: Set<String>) {
    allowHeaders { true }
    listOf(HttpMethod.Options, HttpMethod.Get, HttpMethod.Post, HttpMethod.Put,
        HttpMethod.Delete, HttpMethod.Patch, HttpMethod.Head).forEach(::allowMethod)
    allowNonSimpleContentTypes = true
    exposed.forEach(::exposeHeader)
}

private fun parseExactOrigin(origin: String): Url {
    val url = Url(origin)
    require(url.protocol in setOf(URLProtocol.HTTP, URLProtocol.HTTPS) && url.host.isNotBlank() &&
            url.encodedPath in setOf("", "/") && url.parameters.isEmpty() && url.fragment.isEmpty() &&
            url.user == null && url.password == null && '*' !in origin) {
        "corsAllowedOrigins must contain \"$ANY_ORIGIN\" or exact HTTP(S) origins without paths, credentials, or wildcards"
    }
    return url
}
