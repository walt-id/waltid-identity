package id.walt.mdoc.issuance

import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

enum class MsoValidUntilSource {
    EXPLICIT,
    FALLBACK,
    DEFAULT,
}

data class ResolvedMsoValidity(
    val validFrom: Instant?,
    val validUntil: Instant?,
    val expectedUpdate: Instant?,
    val validUntilSource: MsoValidUntilSource,
)

object MsoValidityResolver {

    fun resolve(
        signed: Instant,
        validFrom: Instant? = null,
        explicitValidUntil: Instant? = null,
        expectedUpdate: Instant? = null,
        fallbackValidUntil: Instant? = null,
        requireExpectedUpdateWithinWindow: Boolean = false,
    ): ResolvedMsoValidity = resolve(
        signed, validFrom, explicitValidUntil, expectedUpdate, fallbackValidUntil, requireExpectedUpdateWithinWindow, null,
    )

    fun resolve(
        signed: Instant,
        validFrom: Instant?,
        explicitValidUntil: Instant?,
        expectedUpdate: Instant?,
        fallbackValidUntil: Instant?,
        requireExpectedUpdateWithinWindow: Boolean,
        signerNotAfter: Instant?,
        issuedAt: Instant = signed,
    ): ResolvedMsoValidity {
        val signedTDate = truncateMdocTDate(signed)
        val from = validFrom?.let(::truncateMdocTDate)
        val validUntilSource = when {
            explicitValidUntil != null -> MsoValidUntilSource.EXPLICIT
            fallbackValidUntil != null -> MsoValidUntilSource.FALLBACK
            else -> MsoValidUntilSource.DEFAULT
        }
        val validUntil = (explicitValidUntil ?: fallbackValidUntil)?.let {
            requireMdocValidUntilWithinSignerValidity(it, signerNotAfter)
            truncateMdocTDate(it)
        }
        val update = expectedUpdate?.let(::truncateMdocTDate)
        val windowStart = from ?: signedTDate

        if (validUntil != null) {
            requirePositiveMdocValidity(windowStart, validUntil)
            requireMdocValidUntilAfterIssuance(validUntil, issuedAt)
        }
        if (from != null && from < signedTDate) {
            throw MdocValidityWindowException("msoData.validFrom cannot be before the MSO signed time")
        }
        if (requireExpectedUpdateWithinWindow && update != null) {
            val windowEnd = validUntil ?: truncateMdocTDate(signedTDate + 365.days)
            if (update < windowStart) {
                throw IllegalArgumentException("msoData.expectedUpdate cannot be before validFrom")
            }
            if (update > windowEnd) {
                throw IllegalArgumentException("msoData.expectedUpdate cannot be after validUntil")
            }
        }

        return ResolvedMsoValidity(
            validFrom = from,
            validUntil = validUntil,
            expectedUpdate = update,
            validUntilSource = validUntilSource,
        )
    }
}
