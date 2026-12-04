package id.walt.verifier2.status

import id.walt.commons.config.ConfigManager
import id.walt.commons.config.NetworkFetchGuardConfig
import id.walt.commons.config.applyNetworkFetchGuardConfig
import id.walt.policies2.vc.policies.status.CredentialFetcher
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class StatusTransportConfigurationTest {
    @Test
    fun statusTransportUsesTheNetworkConfigLoadedByServiceStartup() = runTest {
        val property = "config.file.network-fetch-guard"
        val previousProperty = System.getProperty(property)
        val key = "network-fetch-guard" to NetworkFetchGuardConfig::class
        val registered = ConfigManager.registeredConfigurations.filter { it.id == key.first }
        ConfigManager.registeredConfigurations.removeAll(registered.toSet())
        ConfigManager.registerConfig(key.first, key.second)
        val loaded = ConfigManager.loadedConfigurations.remove(key)
        val preloaded = ConfigManager.preloadedConfigurations.remove(key)
        val loader = ConfigManager.configLoaders.remove(key.first)
        val previous = PrivateNetworkGuardSettings.allowLoopback
        val explicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        val privateNetworks = PrivateNetworkGuardSettings.allowPrivateNetworks
        val trustedHosts = PrivateNetworkGuardSettings.trustedHostSuffixes
        val file = Files.createTempFile("status-network-config", ".conf")
        var requests = 0
        try {
            System.setProperty(property, file.toString())
            HttpClient(MockEngine { requests++; respond("list") }).use { client ->
                CredentialFetcher(client).use { fetcher ->
                    for (allowed in listOf(false, true)) {
                        Files.writeString(file, "allowLoopback=$allowed")
                        ConfigManager.loadConfig(ConfigManager.ConfigData(key.first, key.second), emptyArray()).getOrThrow()
                        // The same application step is called by verifier Main's initialization.
                        applyNetworkFetchGuardConfig()
                        assertEquals(allowed, fetcher.fetch("http://127.0.0.1/list").isSuccess)
                    }
                    assertEquals(1, requests)
                }
            }
        } finally {
            if (previousProperty == null) System.clearProperty(property) else System.setProperty(property, previousProperty)
            ConfigManager.registeredConfigurations.removeIf { it.id == key.first }
            ConfigManager.registeredConfigurations.addAll(registered)
            ConfigManager.loadedConfigurations.remove(key)
            ConfigManager.preloadedConfigurations.remove(key)
            ConfigManager.configLoaders.remove(key.first)
            loaded?.let { ConfigManager.loadedConfigurations[key] = it }
            preloaded?.let { ConfigManager.preloadedConfigurations[key] = it }
            loader?.let { ConfigManager.configLoaders[key.first] = it }
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = previous
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
            PrivateNetworkGuardSettings.allowPrivateNetworks = privateNetworks
            PrivateNetworkGuardSettings.trustedHostSuffixes = trustedHosts
            Files.delete(file)
        }
    }
}
