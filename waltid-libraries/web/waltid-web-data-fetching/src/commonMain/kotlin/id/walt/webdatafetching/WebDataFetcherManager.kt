package id.walt.webdatafetching

import id.walt.webdatafetching.ssrf.validateDirectConnection
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

object WebDataFetcherManager {

    private val log = KotlinLogging.logger { }

    private data class Layer(
        val configuration: WebDataFetchingConfiguration = WebDataFetchingConfiguration.Default,
        val urlRevision: Long = 0,
    ) {
        fun replace(next: WebDataFetchingConfiguration) =
            Layer(next, if (next.url == configuration.url) urlRevision else urlRevision + 1)
    }

    private data class Settings(val global: Layer = Layer(), val perId: Map<String, Layer> = emptyMap())

    private val settings = MutableStateFlow(Settings())

    var globalDefaultConfiguration: WebDataFetchingConfiguration
        get() = settings.value.global.configuration
        set(value) = applyConfigurations(value, emptyMap())

    internal fun urlPolicyRevision(id: String): String {
        val current = settings.value
        return "${current.global.urlRevision}:${current.perId[id]?.urlRevision ?: 0}"
    }

    fun getConfigurationForId(id: String, instanceDefaultConfiguration: WebDataFetchingConfiguration?): WebDataFetchingConfiguration {
        val result = settings.value.configurationFor(id, instanceDefaultConfiguration)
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

    // Precedence: global default < instance default < per-ID override.
    private fun Settings.configurationFor(
        id: String,
        instanceDefaultConfiguration: WebDataFetchingConfiguration? = null,
    ): WebDataFetchingConfiguration {
        var result = global.configuration
        if (instanceDefaultConfiguration != null) result = result.mergeWith(instanceDefaultConfiguration)
        val perIdConfig = perId[id]?.configuration
        if (perIdConfig != null) result = result.mergeWith(perIdConfig)
        return result
    }

    fun applyConfigurations(configs: Map<String, WebDataFetchingConfiguration>) = applyConfigurations(null, configs)

    /** Validate the merged settings before publishing any part of a service configuration. */
    fun applyConfigurations(globalDefault: WebDataFetchingConfiguration?, configs: Map<String, WebDataFetchingConfiguration>) {
        log.trace { "Applying configurations for ${configs.keys}" }
        settings.update { current ->
            val updated = configs.mapValues { (id, config) -> (current.perId[id] ?: Layer()).replace(config) }
            val next = Settings(globalDefault?.let(current.global::replace) ?: current.global, current.perId + updated)
            for (id in WebDataFetcherId.entries) {
                if (id.directConnection) next.configurationFor(id.name).validateDirectConnection(id.name)
            }
            next
        }
    }

    fun appendConfiguration(id: String, configuration: WebDataFetchingConfiguration) {
        applyConfigurations(mapOf(id to configuration))
    }
}
