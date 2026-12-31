package id.walt.verifierdemo

import id.walt.verifier.mobile.VerificationPhase
import kotlin.time.Duration
import kotlin.time.TimeSource

/** One per exchange. Only completed, observed steps are reported. */
internal class ExchangeTimer(private val clock: TimeSource = TimeSource.Monotonic) {
    private var label: String? = null
    private var start = clock.markNow()

    fun observe(phase: VerificationPhase): Pair<String, Duration>? {
        val next = when (phase) {
            VerificationPhase.CONNECTING -> "Bluetooth connection"
            VerificationPhase.SENDING_REQUEST -> "Request"
            VerificationPhase.AWAITING_RESPONSE -> "Until first wallet data"
            VerificationPhase.RECEIVING_RESPONSE -> "Bluetooth transfer"
            VerificationPhase.DECODING_RESPONSE -> "Response decoding"
            VerificationPhase.VERIFYING -> "Document checks"
            VerificationPhase.CHECKING_STATUS -> "Credential status"
            VerificationPhase.CLOSING -> "Closing the connection"
            else -> null
        }
        if (next == label) return null
        val previous = label?.let { it to start.elapsedNow() }
        label = next
        start = clock.markNow()
        return previous
    }
}
