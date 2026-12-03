package id.walt.mdoc.issuance

import id.walt.certificate.x509.X509Certificate
import id.walt.mdoc.objects.mso.ValidityInfo
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

data class MdocValidityPolicy(
    val roundTimestampFunctions: Boolean = false,
    val requireExpectedUpdateWithinWindow: Boolean = false,
) {
    internal fun recordedValidity(
        signed: Instant,
        validFrom: Instant?,
        validUntil: Instant?,
        expectedUpdate: Instant?,
        signerValidity: X509Certificate.Validity?,
    ): ValidityInfo {
        val recordedSigned = truncateMdocTDate(signed)
        signerValidity?.let { requireMdocSignedWithinCertificateValidity(recordedSigned, it) }
        return ValidityInfo(
            signed = recordedSigned,
            validFrom = validFrom?.let(::truncateMdocTDate) ?: recordedSigned,
            validUntil = boundedMdocValidUntil(validUntil, signed + 3650.days, signerValidity?.notAfter),
            expectedUpdate = expectedUpdate?.let(::truncateMdocTDate),
        )
    }

    /** Establishes the recorded signing time and certificate-bounded fallback validity. */
    fun signingValidity(issuedAt: Instant, certificateValidity: X509Certificate.Validity): ValidityInfo {
        if (issuedAt < certificateValidity.notBefore) {
            throw MdocValidityWindowException("Document signer certificate is not yet valid at issuance")
        }
        if (truncateMdocTDate(certificateValidity.notAfter) <= issuedAt) {
            throw MdocValidityWindowException("Document signer certificate has no remaining validity for a new MSO")
        }
        val validity = if (roundTimestampFunctions) {
            roundedMdocValidity(issuedAt, certificateValidity, validFrom = null, validUntil = null)
        } else {
            val signed = truncateMdocTDate(issuedAt)
            ValidityInfo(signed, signed, boundedMdocValidUntil(null, issuedAt + 365.days, certificateValidity.notAfter))
        }
        requireMdocSignedWithinCertificateValidity(validity.signed, certificateValidity)
        return validity
    }
}

fun roundedMdocValidity(
    now: Instant,
    certificateValidity: X509Certificate.Validity,
    validFrom: Instant?,
    validUntil: Instant?,
): ValidityInfo {
    val base = roundMdocTimestampDownToTwelveHours(now)
    // A newly valid certificate must not appear to have signed before its validity began.
    val signed = truncateMdocTDate(maxOf(base, certificateValidity.notBefore.ceilToSecond()))
    return ValidityInfo(
        signed = signed,
        // ISO mdoc tdates are whole UTC seconds; truncate before the issuer encodes the MSO.
        validFrom = truncateMdocTDate(validFrom ?: signed),
        validUntil = boundedMdocValidUntil(validUntil, base + 365.days, certificateValidity.notAfter),
    )
}

class MdocValidityWindowException internal constructor(message: String) : IllegalArgumentException(message)

/** An MSO needs a remaining validity window at the actual, unrounded time of issuance. */
internal fun requireMdocValidUntilAfterIssuance(validUntil: Instant, issuedAt: Instant) {
    if (validUntil <= issuedAt) {
        throw MdocValidityWindowException("msoData.validUntil must be after the issuance time")
    }
}

internal fun requireMdocValidFromAtOrAfterSigning(validFrom: Instant, signed: Instant) {
    if (validFrom < signed) {
        throw MdocValidityWindowException("msoData.validFrom cannot be before the MSO signed time")
    }
}

internal fun requireMdocValidUntilWithinSignerValidity(expiry: Instant, signerNotAfter: Instant?) {
    if (signerNotAfter != null && expiry > signerNotAfter) {
        throw MdocValidityWindowException("msoData.validUntil must be on or before the document signer certificate notAfter")
    }
}

internal fun requirePositiveMdocValidity(validFrom: Instant, validUntil: Instant) {
    if (validUntil <= validFrom) {
        throw MdocValidityWindowException("msoData.validUntil must be after validFrom (start $validFrom, end $validUntil)")
    }
}

private fun boundedMdocValidUntil(explicit: Instant?, fallback: Instant, signerNotAfter: Instant?): Instant {
    if (explicit != null) requireMdocValidUntilWithinSignerValidity(explicit, signerNotAfter)
    return truncateMdocTDate(explicit ?: minOf(fallback, signerNotAfter ?: fallback))
}

/** Round down to a 12-hour UTC boundary to reduce linkability. */
fun roundMdocTimestampDownToTwelveHours(instant: Instant): Instant {
    val windowSeconds = 43_200L
    return Instant.fromEpochSeconds(instant.epochSeconds.floorDiv(windowSeconds) * windowSeconds)
}

fun requireMdocSignedWithinCertificateValidity(signed: Instant, validity: X509Certificate.Validity) {
    require(validity.notBefore <= signed) {
        "MSO signed is before the document signer certificate notBefore"
    }
    require(signed <= validity.notAfter) {
        "MSO signed is after the document signer certificate notAfter"
    }
}

fun truncateMdocTDate(instant: Instant): Instant = Instant.fromEpochSeconds(instant.epochSeconds)

private fun Instant.ceilToSecond(): Instant =
    Instant.fromEpochSeconds(epochSeconds + if (nanosecondsOfSecond == 0) 0L else 1L)
