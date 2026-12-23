package id.walt.commons.web.plugins

import id.walt.commons.config.ConfigManager
import id.walt.commons.config.list.WebConfig
import io.ktor.http.HttpMethod
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.hostWithPort
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.cors.CORSConfig
import io.ktor.server.plugins.cors.routing.CORS

/** Use the startup-loaded web configuration for all API2 browser access. */
fun Application.configureCors(configure: CORSConfig.() -> Unit = {}) {
    // Embedded service modules can run without ServiceMain; keep the same closed defaults there.
    val config = if (ConfigManager.registeredConfigurations.any { it.type == WebConfig::class })
        ConfigManager.getConfig<WebConfig>() else WebConfig()
    install(CORS) {
        config.corsAllowedOrigins.forEach { origin ->
            val url = Url(origin)
            require(url.protocol in setOf(URLProtocol.HTTP, URLProtocol.HTTPS) && url.host.isNotBlank() &&
                    url.encodedPath in setOf("", "/") && url.parameters.isEmpty() && url.fragment.isEmpty() &&
                    url.user == null && url.password == null && '*' !in origin) {
                "corsAllowedOrigins must contain exact HTTP(S) origins without paths, credentials, or wildcards"
            }
            allowHost(url.hostWithPort, schemes = listOf(url.protocol.name))
        }
        allowCredentials = config.corsAllowCredentials
        allowHeaders { true }
        listOf(HttpMethod.Options, HttpMethod.Get, HttpMethod.Post, HttpMethod.Put,
            HttpMethod.Delete, HttpMethod.Patch, HttpMethod.Head).forEach(::allowMethod)
        allowNonSimpleContentTypes = true
        configure()
    }
}
