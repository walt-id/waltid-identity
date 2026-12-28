package id.walt.commons.config

import com.sksamuel.hoplite.ConfigException
import com.sksamuel.hoplite.hocon.HoconParser
import com.sksamuel.hoplite.parsers.Parser
import id.walt.commons.ServiceConfiguration
import id.walt.commons.ServiceInitialization
import id.walt.commons.ServiceMain
import id.walt.commons.config.ConfigManager.ConfigData
import id.walt.commons.config.statics.RunConfiguration
import id.walt.commons.featureflag.BaseFeature
import id.walt.commons.featureflag.FeatureManager
import id.walt.commons.logging.LoggingManager
import io.klogging.Level
import io.klogging.config.loggingConfiguration
import io.klogging.events.LogEvent
import io.klogging.sending.EventSender
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.reflect.KClass
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Isolated
class ConfigManagerLoggingTest {
    data class TestConfig(val value: String)
    data class NumericConfig(val value: Int)
    data class ServiceConfig(val urlHost: String, val enabled: Boolean)
    data class ProfileConfig(val profiles: Map<String, NumericConfig>)

    private val events = mutableListOf<LogEvent>()
    private val id = "config-log-test"
    private val marker = "synthetic-config-marker"

    @BeforeEach
    fun captureLogs() {
        loggingConfiguration(append = false) {
            minDirectLogLevel(Level.TRACE)
            sink("capture", EventSender { events.addAll(it) })
            logging { fromMinLevel(Level.TRACE) { toSink("capture") } }
        }
    }

    @AfterEach
    fun cleanUp() {
        loggingConfiguration(append = false, LoggingManager.loggingSetup.config)
        FeatureManager.preclear()
        ConfigManager.preclear()
    }

    @Test
    fun `loading logs the config identity without its values or override path`(@TempDir directory: Path) {
        val file = directory.resolve("private-path.conf")
        file.writeText("value = \"$marker\"")
        val loaded = loadFile(file, TestConfig::class)
        assertEquals(TestConfig(marker), loaded.getOrThrow())
        assertSafeLog(Level.TRACE, "TestConfig")
        assertFalse(events.any { file.toString() in it.toString() })
    }

    private fun loadFile(file: Path, type: KClass<*>): Result<WaltConfig> {
        val property = "config.file.$id"
        val previous = System.setProperty(property, file.toString())
        try {
            return ConfigManager.loadConfig(ConfigData(id, type), emptyArray())
        } finally {
            if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
        }
    }

    @Test
    fun `reports missing and mistyped fields with types and line without the rejected text`(@TempDir directory: Path) {
        val file = directory.resolve("$marker.conf")
        file.writeText("# settings\nenabled = \"$marker\"")
        assertTrue(loadFile(file, ServiceConfig::class).isFailure)
        val message = configError()
        assertContains(message, "urlHost")
        assertContains(message, "missing")
        assertContains(message, "String")
        assertContains(message, "enabled")
        assertContains(message, "Boolean")
        assertContains(message, "line 2")
    }

    @Test
    fun `diagnosing a nested failure reads once and omits dynamic map keys`(@TempDir directory: Path) {
        var reads = 0
        val callbacks = mutableListOf<Throwable>()
        ConfigManager.customizeConfigLoader(ProfileConfig::class) {
            val parser = HoconParser()
            addParser("conf", object : Parser by parser {
                override fun load(input: InputStream, source: String) = parser.load(input, source).also { reads++ }
            })
            addOnFailureCallback { callbacks.add(it) }
        }
        val file = directory.resolve("profiles.conf")
        file.writeText("profiles.\"$marker\".value = invalid")
        val error = assertIs<ConfigException>(loadFile(file, ProfileConfig::class).exceptionOrNull())
        assertEquals(1, reads)
        assertEquals(error.message, callbacks.single().message)
        val message = configError()
        assertContains(message, "profiles")
        assertContains(message, "value")
        assertContains(message, "Int")
        assertContains(message, "line 1")
    }

    @Test
    fun `identifies a missing override file without its path`(@TempDir directory: Path) {
        assertTrue(loadFile(directory.resolve("$marker.conf"), TestConfig::class).isFailure)
        assertContains(configError(), "file not found")
    }

    @Test
    fun `reports the syntax error line without the parser excerpt`(@TempDir directory: Path) {
        val file = directory.resolve("$marker.conf")
        file.writeText("value = \"$marker\"\n}")
        assertTrue(loadFile(file, TestConfig::class).isFailure)
        val message = configError()
        assertContains(message, "syntax error")
        assertContains(message, "line 2")
    }

    @Test
    fun `distinguishes an unresolved substitution from a syntax error without naming it`(@TempDir directory: Path) {
        val file = directory.resolve("substitution.conf")
        file.writeText("value = \${$marker}")
        assertTrue(loadFile(file, TestConfig::class).isFailure)
        val message = configError()
        assertContains(message, "unresolved substitution")
        assertContains(message, "line 1")
    }

    private fun configError(): String {
        assertFalse(events.any { marker in it.toString() })
        return events.single { it.logger == "ConfigManager" && it.level == Level.ERROR }.message.also {
            assertContains(it, id)
        }
    }

    @Test
    fun `preloading logs the config identity and uses the supplied instance`() {
        val config = TestConfig(marker)
        ConfigManager.preloadConfig(id, config)
        assertSafeLog(Level.DEBUG, "TestConfig")
        assertSame(config, ConfigManager.loadConfig(ConfigData(id, TestConfig::class), emptyArray()).getOrThrow())
        assertSafeLog(Level.INFO, "TestConfig")
    }

    @Test
    fun `a rejected value is returned to the caller but never logged`() {
        val result = ConfigManager.loadConfig(ConfigData(id, NumericConfig::class), arrayOf("--value=$marker"))
        val error = assertNotNull(result.exceptionOrNull())
        assertContains(error.stackTraceToString(), marker)
        assertSafeLog(Level.ERROR, "NumericConfig")
    }

    private class Exited(val status: Int) : RuntimeException()

    @Test
    fun `the process entry point keeps wrapped config failures out of logs and stderr`() {
        val service = ServiceMain(
            ServiceConfiguration("test-service", version = "test"),
            ServiceInitialization(
                features = emptyList(),
                pre = {
                    val result = ConfigManager.loadConfig(ConfigData(id, NumericConfig::class), arrayOf("--value=$marker"))
                    throw ConfigException("wrapper $marker", assertNotNull(result.exceptionOrNull()))
                },
                init = {},
                run = {},
            ),
        ).apply { exit = { throw Exited(it) } }
        val previous = System.err
        val stderr = ByteArrayOutputStream()
        try {
            System.setErr(PrintStream(stderr))
            val exit = assertFailsWith<Exited> { service.main(emptyArray()) }
            assertEquals(1, exit.status)
        } finally {
            System.setErr(previous)
        }
        assertContains(stderr.toString(), "test-service")
        assertContains(stderr.toString(), id)
        assertFalse(marker in stderr.toString())
        assertTrue(events.any { it.logger == "ServiceMain" && it.level == Level.ERROR && id in it.message })
        assertSafeLog(Level.ERROR, "NumericConfig")
    }

    @Test
    fun `feature startup does not repeat parser or custom loader errors`() = runBlocking {
        val previousArgs = runCatching { RunConfiguration.args }.getOrDefault(emptyArray())
        val previousConfigArgs = runCatching { RunConfiguration.configArgs }.getOrDefault(emptyArray())
        try {
            RunConfiguration.args = emptyArray()
            RunConfiguration.configArgs = arrayOf("--value=$marker")
            FeatureManager.registerFeature(BaseFeature(id, "Invalid number", NumericConfig::class))
            FeatureManager.registerFeature(BaseFeature("custom", "Custom loader", TestConfig::class))
            ConfigManager.customizeConfigLoader(TestConfig::class) { error("Rejected $marker") }

            assertFalse(FeatureManager.tryLoad(emptyMap()))
            assertTrue(events.any {
                it.logger == "FeatureManager" && it.level == Level.ERROR && id in it.message && "custom" in it.message
            })
            assertSafeLog(Level.ERROR, "NumericConfig")
        } finally {
            RunConfiguration.args = previousArgs
            RunConfiguration.configArgs = previousConfigArgs
        }
    }

    private fun assertSafeLog(level: Level, type: String) {
        assertFalse(events.any { marker in it.toString() }, "Configuration value reached the log")
        assertTrue(events.any {
            it.logger == "ConfigManager" && it.level == level && id in it.message && type in it.message
        }, "Missing config ID or type at $level")
    }
}
