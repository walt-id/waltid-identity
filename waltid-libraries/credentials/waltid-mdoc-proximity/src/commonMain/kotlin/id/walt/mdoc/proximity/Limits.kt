package id.walt.mdoc.proximity

import kotlinx.io.bytestring.ByteString
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Independent protocol budgets. A response must also fit the encrypted envelope, bearer and reader limits.
 *
 * @constructor Supply positive limits. Defaults apply separately to each session.
 */
data class MdocProximityLimits(
    /** Maximum encoded engagement or handover size in bytes. */
    val maximumEngagementOrHandoverBytes: Int = 64 * 1024,
    /** Maximum decrypted DeviceRequest size in bytes. */
    val maximumRequestBytes: Int = 1024 * 1024,
    /** Maximum encoded DeviceResponse size before session encryption, in bytes. */
    val maximumResponseBytes: Int = 8 * 1024 * 1024,
    /** Maximum encoded session envelope size in bytes, including encryption overhead. */
    val maximumSessionMessageBytes: Int = 8 * 1024 * 1024,
    /** Combined session message budget in both directions, in bytes. */
    val maximumCumulativeSessionBytes: Long = 64L * 1024 * 1024,
    /** Upper bound on document count in a request or response. */
    val maximumDocuments: Int = 16,
    /** Namespace count allowed in one document. */
    val maximumNamespacesPerDocument: Int = 64,
    /** Requested or returned elements allowed in one namespace. */
    val maximumElementsPerNamespace: Int = 256,
    /** Maximum certificates per reader chain. */
    val maximumReaderCertificateChainLength: Int = 10,
    /** Maximum combined encoded bytes in one reader certificate chain. */
    val maximumReaderCertificateBytes: Int = 512 * 1024,
    /** Maximum CBOR nesting accepted by the bounded decoder. */
    val maximumCborDepth: Int = 32,
    /** Maximum number of CBOR items visited per bounded decoding pass. */
    val maximumCborItems: Int = 1000000,
    /** Maximum request and response rounds in one session, including continuing exchanges. */
    val maximumExchanges: Int = 8,
) {
    init {
        require(maximumEngagementOrHandoverBytes > 0 && maximumRequestBytes > 0)
        require(maximumResponseBytes > 0 && maximumSessionMessageBytes > 0 && maximumCumulativeSessionBytes > 0)
        require(maximumDocuments > 0 && maximumNamespacesPerDocument > 0)
        require(maximumElementsPerNamespace > 0 && maximumReaderCertificateChainLength > 0)
        require(maximumReaderCertificateBytes > 0 && maximumCborDepth > 0 && maximumCborItems > 0)
        require(maximumExchanges > 0)
    }

    /** Throws [ProximityException] when engagement or handover bytes exceed their limit. */
    fun requireEngagementOrHandover(bytes: ByteString) = requireSize(
        bytes, maximumEngagementOrHandoverBytes, "engagement_too_large", "Engagement or handover data exceeds the configured limit"
    )

    /** Checks the decrypted request size and throws [ProximityException] on overflow. */
    fun requireRequest(bytes: ByteString) = requireSize(
        bytes, maximumRequestBytes, "request_too_large", "DeviceRequest exceeds the configured limit"
    )

    /** Checks the clear response size and throws [ProximityException] on overflow. */
    fun requireResponse(bytes: ByteString) = requireSize(
        bytes, maximumResponseBytes, "response_too_large", "DeviceResponse exceeds the configured limit"
    )

    /** Checks the encoded session envelope size and throws [ProximityException] on overflow. */
    fun requireSessionMessage(bytes: ByteString) = requireSize(
        bytes, maximumSessionMessageBytes, "message_too_large", "Proximity session message exceeds the configured limit"
    )

    private fun requireSize(bytes: ByteString, maximum: Int, code: String, message: String) {
        if (bytes.size > maximum) throw ProximityException(ProximityError.Protocol(code, message))
    }
}

/**
 * Phase deadlines share one total session deadline. A later phase can have less time left.
 *
 * @constructor Supply positive durations. Reaching a deadline ends the current attempt.
 */
data class MdocProximityTimeouts(
    /** Time allowed to establish contact while offering QR engagement. */
    val qrEngagementLifetime: Duration = 120.seconds,
    /** Time allowed for session establishment after QR engagement. */
    val qrSessionEstablishment: Duration = 60.seconds,
    /** Time allowed for session establishment after NFC engagement. */
    val nfcSessionEstablishment: Duration = 30.seconds,
    /** Deadline for waiting on a prepared transport connection. */
    val transportConnection: Duration = 30.seconds,
    /** Time allowed for request handling or waiting for the next request. */
    val request: Duration = 60.seconds,
    /** Time for the consent callback to return a decision. */
    val consent: Duration = 120.seconds,
    /** Time allowed to resolve the approved response, including protected key access. */
    val keyAuthorization: Duration = 60.seconds,
    /** Time budget for sending a graceful end to the session. */
    val gracefulTermination: Duration = 5.seconds,
    /** Overall budget across preparation, user interaction and every exchange. */
    val totalSession: Duration = 5.minutes,
) {
    init {
        require(
            listOf(
                qrEngagementLifetime,
                qrSessionEstablishment,
                nfcSessionEstablishment,
                transportConnection,
                request,
                consent,
                keyAuthorization,
                gracefulTermination,
                totalSession,
            ).all { it.isPositive() }
        ) { "Proximity timeouts must be positive" }
    }
}
