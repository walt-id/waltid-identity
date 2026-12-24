package id.walt.commons.featureflag

import id.walt.commons.config.ConfigManager
import id.walt.commons.config.NetworkFetchGuardConfig
import id.walt.commons.config.list.WebConfig
import id.walt.commons.http.ServiceWebDataFetcherConfiguration
import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.commons.web.modules.ServiceHealthChecksDebugModule
import id.walt.webdatafetching.WebDataFetcherId
import id.walt.webdatafetching.WebDataFetcherManager
import id.walt.webdatafetching.config.HttpEngine
import io.klogging.noCoLogger

object CommonsFeatureCatalog : ServiceFeatureCatalog {

    private val log = noCoLogger<CommonsFeatureCatalog>()

    val proximityVerifierFeature = OptionalFeature(
        "proximity-verifier", "Verify ISO 18013-5 responses submitted by an external reader", default = false,
    )

    val webFeature = BaseFeature("web", "Web service", WebConfig::class)
    val webDataFetcherFeature =
        OptionalFeature("httpclient", "HTTP Web Data Fetcher", ServiceWebDataFetcherConfiguration::class, default = true, {
            val config = ConfigManager.getConfig<ServiceWebDataFetcherConfiguration>()
            WebDataFetcherManager.applyConfigurations(config.globalDefault, config.service.orEmpty())
            val overridden = WebDataFetcherId.entries.filter { id ->
                id.directConnection && (config.globalDefault != null || config.service?.containsKey(id.name) == true) &&
                    WebDataFetcherManager.getConfigurationForId(id.name, null).let {
                        it.logging.enable || it.http !in setOf(HttpEngine.OkHttp, HttpEngine.Native)
                    }
            }
            if (overridden.isNotEmpty()) {
                log.warn { "httpclient.conf: $overridden use direct OkHttp connections with wire logging disabled." }
            }
        })

    val persistenceFeature = OptionalFeature("persistence", "Storage", PersistenceConfiguration::class, false)

    val featureFlagInformationEndpointFeature = OptionalFeature(
        "feature-flag-information-endpoint",
        "Enables endpoints related to showing information about available features on this service instance",
        default = true
    )
    val healthChecksFeature = OptionalFeature("healthchecks", "Enables healthcheck endpoints", default = true)

    val debugEndpointsFeature = OptionalFeature(
        "debug-endpoints",
        "Enables various debug endpoints",
        default = false,
        config = ServiceHealthChecksDebugModule.ServiceDebugModuleConfiguration::class
    )
    val openApiFeature = OptionalFeature("openapi", "Enables openapi endpoints", default = true)

    val authenticationServiceFeature = OptionalFeature("authservice", "Enables user authentication", default = true)

    /**
     * Loads `network-fetch-guard.conf`. Not one of this catalog's [baseFeatures]: the Enterprise stack registers
     * its own feature under the same name, and a feature name can only be enabled once per process.
     */
    val networkFetchGuardFeature = BaseFeature(
        "network-fetch-guard",
        "Private-network guard for outbound requests",
        NetworkFetchGuardConfig::class,
    )

    override val baseFeatures: List<BaseFeature> = listOf(webFeature)
    override val optionalFeatures: List<OptionalFeature> =
        listOf(
            persistenceFeature,
            featureFlagInformationEndpointFeature,
            healthChecksFeature,
            debugEndpointsFeature,
            openApiFeature,
            authenticationServiceFeature,
            webDataFetcherFeature
        )
}
