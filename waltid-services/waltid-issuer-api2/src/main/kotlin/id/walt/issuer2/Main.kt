package id.walt.issuer2

import io.ktor.server.application.ApplicationStopped

import id.walt.commons.ServiceConfiguration
import id.walt.commons.ServiceInitialization
import id.walt.commons.ServiceMain
import id.walt.commons.config.ConfigManager
import id.walt.commons.config.applyNetworkFetchGuardConfig
import id.walt.commons.featureflag.CommonsFeatureCatalog
import id.walt.commons.web.WebService
import id.walt.commons.web.plugins.publicCorsRoute
import id.walt.crypto.keys.aws.WaltCryptoAws
import id.walt.crypto.keys.azure.WaltCryptoAzure
import id.walt.did.dids.DidService
import id.walt.issuer2.application.Issuer2Module
import id.walt.issuer2.config.Issuer2ServiceConfig
import id.walt.issuer2.config.registerIssuer2ConfigDecoders
import id.walt.issuer2.service.openid4vci.CredentialProofKeyAcceptance
import id.walt.issuer2.web.plugins.configureHTTP
import id.walt.issuer2.web.installCrlDistribution
import id.walt.issuer2.web.plugins.configureMonitoring
import id.walt.issuer2.web.plugins.configureRouting
import id.walt.issuer2.web.plugins.issuer2AuthenticationPluginAmendment
import id.walt.ktornotifications.WebhookNotifier
import io.ktor.server.application.Application
import io.ktor.server.http.content.staticResources
import io.ktor.server.routing.routing

suspend fun main(args: Array<String>) {
    registerIssuer2ConfigDecoders()

    ServiceMain(
        ServiceConfiguration("issuer2", version = BuildConfig.VERSION),
        ServiceInitialization(
            features = FeatureCatalog,
            featureAmendments = mapOf(
                CommonsFeatureCatalog.authenticationServiceFeature to issuer2AuthenticationPluginAmendment
            ),
            init = {
                applyNetworkFetchGuardConfig()
                DidService.minimalInit()
                WaltCryptoAws.init()
                WaltCryptoAzure.init()
                WebhookNotifier.start("issuer2")
            },
            run = WebService(Application::issuer2Module).run()
        )
    ).main(args)
}

fun Application.configurePlugins() {
    configureHTTP()
    configureMonitoring()
    configureRouting()
}

@JvmOverloads
fun Application.issuer2Module(
    withPlugins: Boolean = true,
    credentialProofKeyAcceptance: CredentialProofKeyAcceptance? = null,
) {
    if (withPlugins) {
        configurePlugins()
    }

    val module = Issuer2Module.load(credentialProofKeyAcceptance)
    monitor.subscribe(ApplicationStopped) { module.close() }
    ConfigManager.getConfig<Issuer2ServiceConfig>().crlDistribution?.let { installCrlDistribution(it) }
    routing {
        publicCorsRoute("/static/credential-cards").staticResources("", "static/credential-cards")
        module.managementController.register(this)
        module.openId4VciController.register(this)
    }
}
