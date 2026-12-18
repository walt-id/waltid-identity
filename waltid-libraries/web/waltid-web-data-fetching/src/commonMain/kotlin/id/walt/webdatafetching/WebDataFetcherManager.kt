package id.walt.webdatafetching

import io.github.oshai.kotlinlogging.KotlinLogging

object WebDataFetcherManager {

    private val log = KotlinLogging.logger { }

    private val fetcherConfigurations = HashMap<String, WebDataFetchingConfiguration>()
    var globalDefaultConfiguration: WebDataFetchingConfiguration = WebDataFetchingConfiguration.Default

    fun getConfigurationForId(id: String, instanceDefaultConfiguration: WebDataFetchingConfiguration?): WebDataFetchingConfiguration {
        // Compose layers: global default < instance default < per-ID override.
        // Each layer only overrides fields that were explicitly set (non-null / non-default).
        var result = globalDefaultConfiguration
        if (instanceDefaultConfiguration != null) result = result.mergeWith(instanceDefaultConfiguration)
        val perIdConfig = fetcherConfigurations[id]
        if (perIdConfig != null) result = result.mergeWith(perIdConfig)
        // A policy decision belongs to the configured provider. Preserve its non-2xx response and
        // keep the verifier session header at that destination even when general redirects are enabled.
        if (id == WebDataFetcherId.WEBHOOK_POLICY2.name) return result.copy(
            request = result.request?.copy(expectSuccess = false),
            engine = result.engine?.copy(followRedirects = false),
        )
        // A reviewed wallet response discloses data to one destination. General fetch settings
        // must not resend it, log it, change the HTTP method or turn an HTTP error into an exception.
        if (id == WebDataFetcherId.OPENID4VP_WALLET_POST_TOKEN.name) {
            return result.copy(
                retry = null,
                engine = result.engine?.copy(followRedirects = false),
                request = result.request?.copy(method = null, expectSuccess = false),
                logging = result.logging.copy(enable = false),
            )
        }
        return result
    }

    fun applyConfigurations(configs: Map<String, WebDataFetchingConfiguration>) {
        log.trace { "Applying configurations for ${configs.keys}" }
        fetcherConfigurations.putAll(configs)
    }

    fun appendConfiguration(id: String, configuration: WebDataFetchingConfiguration) {
        fetcherConfigurations[id] = configuration
    }
}
