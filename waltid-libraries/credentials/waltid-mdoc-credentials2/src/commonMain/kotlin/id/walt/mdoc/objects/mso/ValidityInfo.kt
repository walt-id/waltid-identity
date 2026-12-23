package id.walt.mdoc.objects.mso

import id.walt.mdoc.encoding.MdocTDateInstantSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Issuer timestamps for the MSO under [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html)
 * §9.1.2.4. The wire format uses whole UTC seconds. Issuers can reduce timestamp precision further to limit
 * correlation.
 *
 * @constructor Supply ordered bounds. Use precheck for structural validation and validate for the
 *   inspection time.
 */
@OptIn(ExperimentalUnsignedTypes::class)
@Serializable
data class ValidityInfo(
    /** When the issuer signed the MSO. Check this instant against the signer certificate validity. */
    @SerialName("signed")
    @Serializable(with = MdocTDateInstantSerializer::class)
    val signed: Instant,

    /** First valid instant. It may equal the signing time or follow it. */
    @SerialName("validFrom")
    @Serializable(with = MdocTDateInstantSerializer::class)
    val validFrom: Instant,

    /**
     * Last valid instant. It must follow validFrom and should fall within the signing certificate’s
     * validity.
     */
    @SerialName("validUntil")
    @Serializable(with = MdocTDateInstantSerializer::class)
    val validUntil: Instant,

    /** Optional time when the issuer expects to refresh the MSO. A planned update does not change expiry. */
    @SerialName("expectedUpdate")
    @Serializable(with = MdocTDateInstantSerializer::class)
    val expectedUpdate: Instant? = null
) {
    /**
     * Checks the inclusive validity window at the current system time. A future start or past expiry
     * throws.
     */
    fun validate() = validate(Clock.System.now())

    /**
     * Rejects inspection times outside the inclusive validity window. Check timestamp ordering separately
     * with precheck.
     */
    fun validate(now: Instant) {
        require(validFrom <= now) { "MSO is not yet valid (becomes valid in ${validFrom - now})" }
        require(validUntil >= now) { "MSO is no longer valid (expired ${now - validUntil} ago)" }
    }

    /**
     * ISO/IEC 18013-5:2021 §9.1.2.4 structural check: `signed <= validFrom < validUntil`.
     * [expectedUpdate] is optional and is not bounded by this ISO rule; use
     * [requireExpectedUpdateWithinWindow] for the opt-in issuer policy.
     */
    fun precheck() {
        require(signed <= validFrom) { "signed must be at or before validFrom" }
        require(validFrom < validUntil) { "validUntil must be after validFrom" }
    }

    /**
     * Opt-in issuer policy, off by default. ISO does not require [expectedUpdate] to lie in the
     * validity window; enable this only when the product should reject an earlier planned refresh.
     */
    fun requireExpectedUpdateWithinWindow() {
        val update = expectedUpdate ?: return
        require(update >= validFrom) { "expectedUpdate cannot be before validFrom" }
        require(update <= validUntil) { "expectedUpdate cannot be after validUntil" }
    }

    /** Verify the ETSI TS 119 472-1 requirements for whole-second validity timestamps. */
    fun requireEtsiPrecision() {
        require(validFrom.nanosecondsOfSecond == 0) {
            "MSO validityInfo.validFrom SHALL NOT contain fractions of seconds " +
                "(EAA-6.2.7.1-05 ETSI TS 119 472-1); got: ${validFrom}"
        }
        require(validUntil.nanosecondsOfSecond == 0) {
            "MSO validityInfo.validUntil SHALL NOT contain fractions of seconds " +
                "(EAA-6.2.7.1-05 ETSI TS 119 472-1); got: ${validUntil}"
        }
    }
}
