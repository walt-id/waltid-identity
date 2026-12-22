package id.walt.verifier2

import io.klogging.events.LogEvent
import io.klogging.sending.EventSender
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertFalse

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
