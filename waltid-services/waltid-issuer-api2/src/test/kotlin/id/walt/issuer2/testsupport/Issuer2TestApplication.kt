package id.walt.issuer2.testsupport

import id.walt.commons.config.ConfigManager
import id.walt.commons.web.modules.AuthenticationServiceModule
import id.walt.issuer2.application.Issuer2Module
import id.walt.issuer2.configurePlugins
import id.walt.issuer2.config.AuthenticationServiceConfig
import id.walt.issuer2.config.Issuer2MetadataConfig
import id.walt.issuer2.config.Issuer2ProfilesConfig
import id.walt.issuer2.config.Issuer2ServiceConfig
import id.walt.issuer2.issuer2Module
import id.walt.issuer2.service.openid4vci.CredentialProofKeyAcceptance
import id.walt.issuer2.service.openid4vci.CredentialProofKeyCommitment
import id.walt.issuer2.repository.openid4vci.ConfiguredPreAuthorizedCodeRepository
import id.walt.issuer2.web.plugins.issuer2AuthenticationPluginAmendment
import id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeRepository
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.routing.routing
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation as ServerContentNegotiation
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Path

fun ApplicationTestBuilder.installIssuer2WithConfigFiles(
    credentialProofKeyAcceptance: CredentialProofKeyAcceptance? = null,
    json: Json = issuer2TestJson,
    configureProfilesConfig: (Issuer2ProfilesConfig) -> Issuer2ProfilesConfig = { it },
    configureMetadataConfig: (Issuer2MetadataConfig) -> Issuer2MetadataConfig = { it },
    configureAuthenticationConfig: (AuthenticationServiceConfig) -> AuthenticationServiceConfig = { it },
    preAuthorizedCodeRepository: PreAuthorizedCodeRepository? = null,
    credentialProofKeyCommitment: CredentialProofKeyCommitment? = null,
    profilesFile: Path? = null,
    configureServiceConfig: (Issuer2ServiceConfig) -> Issuer2ServiceConfig = { it },
) {
    loadIssuer2ConfigFiles(profilesFile = profilesFile)
    val authenticationConfig = ConfigManager.getConfig<AuthenticationServiceConfig>()
    ConfigManager.loadedConfigurations["authentication-service" to AuthenticationServiceConfig::class] =
        configureAuthenticationConfig(authenticationConfig)
    val serviceConfig = ConfigManager.getConfig<Issuer2ServiceConfig>()
    ConfigManager.loadedConfigurations["issuer-service" to Issuer2ServiceConfig::class] =
        configureServiceConfig(serviceConfig)
    val profilesConfig = ConfigManager.getConfig<Issuer2ProfilesConfig>()
    ConfigManager.loadedConfigurations["issuer2-profiles" to Issuer2ProfilesConfig::class] =
        configureProfilesConfig(profilesConfig)
    val metadataConfig = ConfigManager.getConfig<Issuer2MetadataConfig>()
    ConfigManager.loadedConfigurations["credential-issuer-metadata" to Issuer2MetadataConfig::class] =
        configureMetadataConfig(metadataConfig)
    application {
        install(ServerContentNegotiation) {
            json(json)
        }
        installIssuer2AuthenticationForTests()
        if (preAuthorizedCodeRepository == null && credentialProofKeyCommitment == null) {
            issuer2Module(withPlugins = true, credentialProofKeyAcceptance = credentialProofKeyAcceptance)
        } else {
            configurePlugins()
            val module = Issuer2Module(
                serviceConfig = ConfigManager.getConfig(),
                metadataConfig = ConfigManager.getConfig(),
                profilesConfig = ConfigManager.getConfig(),
                credentialProofKeyAcceptance = credentialProofKeyAcceptance,
                credentialProofKeyCommitment = credentialProofKeyCommitment,
                preAuthorizedCodeRepository = preAuthorizedCodeRepository ?: ConfiguredPreAuthorizedCodeRepository(),
            )
            monitor.subscribe(ApplicationStopped) { module.close() }
            routing {
                module.managementController.register(this)
                module.openId4VciController.register(this)
            }
        }
    }
}

fun Application.installIssuer2AuthenticationForTests() {
    runBlocking { issuer2AuthenticationPluginAmendment() }
    AuthenticationServiceModule.run { enable() }
}

fun ApplicationTestBuilder.apiClient() = createClient {
    followRedirects = false
    install(ClientContentNegotiation) {
        json(issuer2TestJson)
    }
}
