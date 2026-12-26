package id.walt.commons.config

import com.sksamuel.hoplite.*
import io.klogging.noCoLogger
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.reflect.KClass
import kotlin.reflect.jvm.jvmName

typealias WaltConfig = Any

class ConfigurationException(override val cause: ConfigException) : IllegalArgumentException() {
    fun errorMessage() = cause.localizedMessage.replace(" com.typesafe.config.ConfigException\$Parse: Reader:", "")
}

object ConfigManager {

    private val log = noCoLogger("ConfigManager")

    val registeredConfigurations = ConcurrentLinkedQueue<ConfigData>()
    val loadedConfigurations = HashMap<Pair<String, KClass<out WaltConfig>>, WaltConfig>()
    val preloadedConfigurations = HashMap<Pair<String, KClass<out WaltConfig>>, WaltConfig>()

    val configLoaders = HashMap<String, ConfigLoader>()

    /**
     * Custom decoders that can be registered by services before config loading.
     * These are added to all config loaders.
     */
    private val customDecoders = mutableListOf<com.sksamuel.hoplite.decoder.Decoder<*>>()

    /**
     * Register a custom Hoplite decoder that will be used for all config loading.
     * Should be called before configs are loaded (e.g., in service initialization).
     */
    fun registerCustomDecoder(decoder: com.sksamuel.hoplite.decoder.Decoder<*>) {
        customDecoders.add(decoder)
    }

    private val configLoaderCustomizations = mutableMapOf<KClass<out WaltConfig>, ConfigLoaderBuilder.() -> Unit>()

    /**
     * Customize only loaders for [type], before configuration sources are merged and decoded.
     * Registering again for the same type replaces its previous customization.
     */
    fun customizeConfigLoader(type: KClass<out WaltConfig>, configure: ConfigLoaderBuilder.() -> Unit) {
        configLoaderCustomizations[type] = configure
    }

    fun preclear() {
        registeredConfigurations.clear()
        loadedConfigurations.clear()
        preloadedConfigurations.clear()
        configLoaders.clear()
        customDecoders.clear()
        configLoaderCustomizations.clear()
    }

    fun preloadAndRegisterConfig(id: String, config: WaltConfig) {
        registerConfig(id, config::class)
        preloadConfig(id, config)
    }

    private fun configName(id: String, type: KClass<*>) = "\"$id\" (${type.simpleName ?: type.jvmName})"

    fun preloadConfig(id: String, config: WaltConfig) {
        log.debug { "Preloading config ${configName(id, config::class)}" }
        preloadedConfigurations[Pair(id, config::class)] = config
    }

    /** The returned failure can contain configuration values. Keep it out of logs and error summaries. */
    @OptIn(ExperimentalHoplite::class)
    fun loadConfig(config: ConfigData, args: Array<String>): Result<WaltConfig> {
        val id = config.id
        val fullName = configName(id, config.type)
        log.debug { "Loading configuration: $fullName..." }

        val type = config.type
        val configKey = Pair(id, type)

        preloadedConfigurations[configKey]?.let {
            loadedConfigurations[configKey] = it
            log.info { "Using preloaded config $fullName" }
            return Result.success(it)
        }

        var reason: String? = null
        return runCatching {
            val loader = ConfigLoaderBuilder.empty()
                .addDefaultDecoders()
                .addDefaultPreprocessors()
                //.addDefaultNodeTransformers()
                .addDefaultParamMappers()
                .addDefaultPropertySources()
                .addDefaultParsers()

                .addDecoder(JsonElementDecoder())
                .apply {
                    // Add any custom decoders registered by services
                    customDecoders.forEach { addDecoder(it) }
                }
                .apply { configLoaderCustomizations[type]?.invoke(this) }
                .addCommandLineSource(args)
                .addEnvironmentSource(allowUppercaseNames = false)
                // Check for system property config.file.<id> first, then fall back to default path
                .apply {
                    val configFileProperty = System.getProperty("config.file.$id")
                    if (configFileProperty != null) {
                        addFileSource(configFileProperty, optional = false)
                    } else {
                        addFileSource("config/$id.conf", optional = true)
                    }
                }
                .withExplicitSealedTypes()
                .build()
            configLoaders[id] = loader
            HopliteConfigLoader.load(loader, type) { reason = it.safeDescription() }
        }.onSuccess {
            log.trace { "Loaded config $fullName" }
            loadedConfigurations[configKey] = it
        }.onFailure {
            val summary = "Could not load configuration for $fullName: ${reason ?: it.javaClass.simpleName}"
            it.addSuppressed(ConfigDiagnostic(summary))
            log.error { summary }
        }
    }

    inline fun <reified ConfigClass : WaltConfig> getConfigIdentifier(): String =
        registeredConfigurations.firstOrNull { it.type == ConfigClass::class }?.id
            ?: throw IllegalArgumentException(
                "No such configuration registered: \"${ConfigClass::class.jvmName}\"!"
            )

    inline fun <reified ConfigClass : WaltConfig> getConfigLoader(): ConfigLoader =
        getConfigIdentifier<ConfigClass>().let { configKey ->
            configLoaders[configKey] ?: error("No config loader registered for: $configKey")
        }

    inline fun <reified ConfigClass : WaltConfig> getConfig(): ConfigClass =
        getConfigIdentifier<ConfigClass>().let { configKey ->
            (loadedConfigurations[Pair(configKey, ConfigClass::class)]
                ?: throw IllegalArgumentException("No loaded configuration: \"$configKey\""))
                .let { loadedConfig ->
                    loadedConfig as? ConfigClass
                        ?: throw IllegalArgumentException(
                            "Invalid config class type: \"${loadedConfig::class.jvmName}\" is not a \"${ConfigClass::class.jvmName}\"!"
                        )
                }
        }

    fun registerConfig(
        id: String,
        type: KClass<out WaltConfig>,
    ) = registerConfig(ConfigData(id, type))

    private fun registerConfig(data: ConfigData) {
        require(!registeredConfigurations.any { it.id == data.id }) { "A configuration with the name \"${data.id}\" already exists!" }

        registeredConfigurations.add(data)
    }

    fun testWithConfigs(vararg configs: Pair<String, KClass<out Any>>) = testWithConfigs(configs.toList())

    fun testWithConfigs(configs: List<Pair<String, KClass<out Any>>>) {
        log.info { "ConfigManager with test configurations:" }
        registeredConfigurations.clear()

        configs.forEach {
            registerConfig(it.first, it.second)
        }

        loadConfigs()
    }

    fun loadConfigs(args: Array<String> = emptyArray()) {
        log.debug { "Loading configurations..." }

        registeredConfigurations.forEach { loadConfig(it, args) }
    }

    data class ConfigData(
        val id: String,
        val type: KClass<out WaltConfig>,
    )
}
