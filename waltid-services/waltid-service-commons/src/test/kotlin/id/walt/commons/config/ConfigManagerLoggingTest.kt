package id.walt.commons.config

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
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Isolated
class ConfigManagerLoggingTest {
    data class TestConfig(val value: String)
    data class NumericConfig(val value: Int)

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
        val property = "config.file.$id"
        val previous = System.setProperty(property, file.toString())
        try {
            val loaded = ConfigManager.loadConfig(ConfigData(id, TestConfig::class), emptyArray())
            assertEquals(TestConfig(marker), loaded.getOrThrow())
            assertSafeLog(Level.TRACE, "TestConfig")
            assertFalse(events.any { file.toString() in it.toString() })
        } finally {
            if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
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
                    throw IllegalStateException(assertNotNull(result.exceptionOrNull()))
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
        assertFalse(marker in stderr.toString())
        assertTrue(events.any { it.logger == "ServiceMain" && it.level == Level.ERROR })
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
