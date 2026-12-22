package id.walt.verifier2

import id.walt.commons.testing.E2ETest
import io.klogging.events.LogEvent
import io.klogging.sending.EventSender
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logging
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertFalse

// The E2E client logs full requests and responses by default, independently of the service.
internal fun E2ETest.verifierTestClient() = testHttpClient {
    install(Logging) { level = LogLevel.NONE }
}

// E2ETest prints each successful return value, including the full session in the final summary.
internal suspend fun <T> E2ETest.testWithPrivateResult(name: String, block: suspend () -> T): T {
    val result = runCatching { block() }
    addTestResult(name, result.map { Unit })
    return result.getOrThrow()
}

internal object VerifierLogCapture : EventSender {
    @Volatile
    private var events: ConcurrentLinkedQueue<LogEvent>? = null

    suspend fun <T> record(block: suspend () -> T): Pair<T, List<LogEvent>> {
        val captured = ConcurrentLinkedQueue<LogEvent>()
        events = captured
        return try {
            block() to captured.toList()
        } finally {
            events = null
        }
    }

    override fun invoke(batch: List<LogEvent>) {
        events?.addAll(batch)
    }
}

internal fun List<LogEvent>.assertOmits(vararg markers: String) {
    val exposed = any { event ->
        markers.any { it in event.message || it in event.stackTrace.orEmpty() || it in event.items.toString() }
    }
    assertFalse(exposed, "Presentation data appeared in verifier diagnostics")
}
