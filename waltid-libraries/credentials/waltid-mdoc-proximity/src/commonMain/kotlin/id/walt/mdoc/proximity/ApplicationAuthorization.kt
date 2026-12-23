package id.walt.mdoc.proximity

import kotlinx.io.bytestring.ByteString
import org.kotlincrypto.hash.sha2.SHA256

/**
 * One wallet-validated value that is safe to show during holder consent.
 *
 * @constructor Provide nonblank display text and a stable, nonblank field identifier.
 */
data class MdocApplicationAuthorizationDetail(
    /** Stable identifier within this authorization. */
    val id: String,
    /** Text to show beside the value. */
    val label: String,
    /** Profile-validated value to show before consent. */
    val value: String,
) {
    init {
        require(id.isNotBlank()) { "Application authorization detail id must not be blank" }
        require(label.isNotBlank()) { "Application authorization detail label must not be blank" }
        require(value.isNotBlank()) { "Application authorization detail value must not be blank" }
    }
}

/**
 * Profile-neutral application authorization prepared by a wallet-owned profile implementation.
 *
 * The proximity engine neither parses application extensions nor assigns application meaning. It
 * carries these already validated, display-safe values through consent and binds them to the opaque
 * profile result used to construct the response.
 *
 * @constructor Bind the versioned profile and its unique display details to a 32-byte result digest.
 */
class MdocApplicationAuthorization(
    /** Stable, versioned profile identifier. */
    val profileId: String,
    /** Heading for the holder's authorization decision. */
    val displayTitle: String,
    details: List<MdocApplicationAuthorizationDetail>,
    /** SHA-256 binding to the validated result and its device-signed response mapping. */
    val resultBindingDigest: ByteString,
) {
    /** Ordered, display-safe values supplied by the wallet application profile. */
    private val ownedDetails: List<MdocApplicationAuthorizationDetail> = details.toList()
    /** Ordered details to show under [displayTitle]. */
    val details: List<MdocApplicationAuthorizationDetail> get() = ownedDetails.toList()

    init {
        require(profileId.isNotBlank()) { "Application profile id must not be blank" }
        require(displayTitle.isNotBlank()) { "Application authorization title must not be blank" }
        require(this.details.isNotEmpty()) { "Application authorization details must not be empty" }
        require(this.details.distinctBy(MdocApplicationAuthorizationDetail::id).size == this.details.size) {
            "Application authorization detail ids must be unique"
        }
        require(resultBindingDigest.size == SHA256_BYTES) {
            "Application result binding must be a SHA-256 digest"
        }
    }

    internal fun consentBindingDigest(): ByteString {
        val material = buildList {
            add(PROFILE_BINDING_DOMAIN.encodeToByteArray())
            add(profileId.encodeToByteArray())
            add(displayTitle.encodeToByteArray())
            add(resultBindingDigest.toByteArray())
            details.forEach { detail ->
                add(detail.id.encodeToByteArray())
                add(detail.label.encodeToByteArray())
                add(detail.value.encodeToByteArray())
            }
        }.fold(bindingIntBytes(details.size)) { bytes, value -> bytes + bindingLengthPrefixed(value) }
        return ByteString(SHA256().digest(material))
    }

    private companion object {
        const val SHA256_BYTES = 32
        const val PROFILE_BINDING_DOMAIN = "walt.id/mdoc-application-authorization/v1"
    }
}

internal fun bindingIntBytes(value: Int): ByteArray = byteArrayOf(
    (value ushr 24).toByte(),
    (value ushr 16).toByte(),
    (value ushr 8).toByte(),
    value.toByte(),
)

internal fun bindingLengthPrefixed(value: ByteArray): ByteArray = bindingIntBytes(value.size) + value
