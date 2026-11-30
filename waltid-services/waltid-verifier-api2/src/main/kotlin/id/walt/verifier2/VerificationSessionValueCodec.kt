package id.walt.verifier2

/**
 * Encodes each session value that [RedisVerificationSessionRepository] writes, and decodes it on read.
 *
 * The store passes the session id and version, so that a cipher can bind each value to its record. A codec that
 * encrypts plugs in here, and the store does not change. [decode] throws [UndecodableSessionValueException] when a
 * stored value does not decode, and the store reports that as a corrupted session.
 */
interface VerificationSessionValueCodec {
    fun encode(sessionId: String, version: Long, value: ByteArray): ByteArray
    fun decode(sessionId: String, version: Long, stored: ByteArray): ByteArray

    /** Stores the serialised session as it is. */
    object Identity : VerificationSessionValueCodec {
        override fun encode(sessionId: String, version: Long, value: ByteArray): ByteArray = value
        override fun decode(sessionId: String, version: Long, stored: ByteArray): ByteArray = stored
    }
}

/** A stored value that the codec cannot decode: a wrong key, a changed byte, or a value moved from another record. */
class UndecodableSessionValueException(message: String) : RuntimeException(message)
