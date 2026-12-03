package id.walt.mdoc.issuance

import id.walt.certificate.x509.X509Certificate
import id.walt.credentials.mapping.JsonCredentialMapping
import id.walt.credentials.mapping.MappingExpressionEvaluator
import id.walt.credentials.mapping.mappingDataFunctions
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.time.Clock
import kotlin.time.Instant

/** Resolves literal timestamps and issuance templates before applying the mdoc validity rules. */
object MsoDataMapping {
    private val timestampFunctions = setOf(
        "timestamp", "timestamp-seconds", "timestamp-in", "timestamp-in-seconds",
        "timestamp-before", "timestamp-before-seconds", "timestamp-ebsi", "timestamp-ebsi-in",
    )

    /** Check the bounds known before redemption. External data functions are evaluated only at issuance. */
    suspend fun validateOfferValidity(
        msoData: MsoData?,
        signerValidity: X509Certificate.Validity,
        earliestSigningClock: Clock,
        policy: MdocValidityPolicy,
    ) {
        val issuedAt = earliestSigningClock.now()
        val signed = policy.signingValidity(issuedAt, signerValidity).signed
        val evaluate = MappingExpressionEvaluator(mappingDataFunctions(earliestSigningClock))::evaluate
        val rawStart = msoData?.validFrom
        val from = resolveInstant(
            rawStart?.takeIf(::isOfferTimestamp), "validFrom", evaluate, policy.roundTimestampFunctions, signed,
        )
        val rawEnd = msoData?.validUntil
        val end = resolveInstant(
            rawEnd?.takeIf(::isOfferTimestamp), "validUntil", evaluate, roundTimestampFunctions = false,
            signerNotAfter = signerValidity.notAfter,
        )
        if (rawStart != null && !JsonCredentialMapping.isTemplate(rawStart) && from != null) {
            requireMdocValidFromAtOrAfterSigning(truncateMdocTDate(from), signed)
        }
        // A timestamp function without an offset can never expire after redemption.
        if (end != null && rawEnd != null && JsonCredentialMapping.isTemplate(rawEnd) && ':' !in rawEnd) {
            requireMdocValidUntilAfterIssuance(end, issuedAt)
        }
        // A relative or default expiry can move later at redemption. Only a literal sets a tighter upper bound.
        val fixedEnd = if (rawEnd != null && !JsonCredentialMapping.isTemplate(rawEnd)) end else null
        val earliestStart = maxOf(signed, truncateMdocTDate(from ?: signed))
        val latestEnd = truncateMdocTDate(fixedEnd ?: signerValidity.notAfter)
        requirePositiveMdocValidity(earliestStart, latestEnd)
        requireMdocValidUntilAfterIssuance(latestEnd, issuedAt)
    }

    private fun isOfferTimestamp(raw: String): Boolean =
        !JsonCredentialMapping.isTemplate(raw) || MappingExpressionEvaluator.functionName(raw) in timestampFunctions

    suspend fun resolve(
        msoData: MsoData?,
        signed: Instant,
        fallbackValidUntil: Instant? = null,
        policy: MdocValidityPolicy = MdocValidityPolicy(),
        evaluate: suspend (String) -> JsonElement,
    ): ResolvedMsoValidity {
        return resolve(msoData, signed, fallbackValidUntil, policy, signerNotAfter = null, evaluate = evaluate)
    }

    suspend fun resolve(
        msoData: MsoData?,
        signed: Instant,
        fallbackValidUntil: Instant?,
        policy: MdocValidityPolicy,
        signerNotAfter: Instant?,
        issuedAt: Instant = signed,
        evaluate: suspend (String) -> JsonElement,
    ): ResolvedMsoValidity {
        msoData?.requireNonBlankFields()
        return MsoValidityResolver.resolve(
            signed = signed,
            validFrom = resolveInstant(msoData?.validFrom, "validFrom", evaluate, policy.roundTimestampFunctions, signed),
            explicitValidUntil = resolveInstant(msoData?.validUntil, "validUntil", evaluate, policy.roundTimestampFunctions, signerNotAfter = signerNotAfter),
            expectedUpdate = resolveInstant(msoData?.expectedUpdate, "expectedUpdate", evaluate, policy.roundTimestampFunctions),
            fallbackValidUntil = fallbackValidUntil,
            requireExpectedUpdateWithinWindow = policy.requireExpectedUpdateWithinWindow,
            signerNotAfter = signerNotAfter,
            issuedAt = issuedAt,
        )
    }

    private suspend fun resolveInstant(
        raw: String?,
        fieldName: String,
        evaluate: suspend (String) -> JsonElement,
        roundTimestampFunctions: Boolean,
        signed: Instant? = null,
        signerNotAfter: Instant? = null,
    ): Instant? {
        if (raw.isNullOrBlank()) return null
        val primitive = JsonPrimitive(raw)
        val isTemplate = JsonCredentialMapping.isTemplate(raw)
        val resolved = try {
            if (isTemplate) {
                evaluate(raw)
            } else {
                primitive
            }
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid msoData.$fieldName data function: ${e.message}", e)
        }
        val timestamp = parseInstant(resolved, fieldName)
        if (signerNotAfter != null) requireMdocValidUntilWithinSignerValidity(timestamp, signerNotAfter)
        if (!roundTimestampFunctions || !isTemplate) return timestamp
        val function = MappingExpressionEvaluator.functionName(raw)
        if (function !in timestampFunctions) return timestamp

        val rounded = roundMdocTimestampDownToTwelveHours(timestamp)
        // A new signer certificate can put signed after the start of the UTC window.
        // Preserve a valid start in that window without making an earlier override valid.
        return if (signed != null && timestamp >= signed) maxOf(signed, rounded) else rounded
    }

    fun parseInstant(element: JsonElement, fieldName: String): Instant {
        val primitive = element as? JsonPrimitive
            ?: throw IllegalArgumentException("msoData.$fieldName must resolve to a timestamp")
        primitive.longOrNull?.let { return Instant.fromEpochSeconds(it) }
        val content = primitive.contentOrNull
            ?: throw IllegalArgumentException("msoData.$fieldName must resolve to a timestamp")
        return try {
            Instant.parse(content)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("msoData.$fieldName is not a valid ISO-8601 timestamp: $content", e)
        }
    }
}
