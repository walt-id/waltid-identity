package id.walt.sdjwt

/** Only [publicReason] is suitable for returning to a protocol client. */
class SDJwtVerificationException(message: String, cause: Throwable? = null, val publicReason: Reason? = null) : Exception(message, cause) {
    enum class Reason(val description: String) {
        UNSUPPORTED_HASH_ALGORITHM("Unsupported _sd_alg value"),
        INVALID_DIGEST_ARRAY("_sd must be a JSON array"),
    }
}
