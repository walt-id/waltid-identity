package id.walt.mdoc.issuance

import id.walt.certificate.x509.X509Certificate
import id.walt.credentials.mapping.mappingDataFunctions
import id.walt.credentials.mapping.JsonCredentialMapping
import id.walt.credentials.mapping.MappingExpressionEvaluator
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

    /** Validate known validity bounds before approving an offer; defer other data functions to issuance. */
    suspend fun validateOfferValidity(
        msoData: MsoData?,
        signerValidity: X509Certificate.Validity,
        earliestSigningClock: Clock,
        policy: MdocValidityPolicy,
        enforceSignerExpiry: Boolean,
    ) {
        msoData?.requireNonBlankFields()
        val issuedAt = earliestSigningClock.now()
        val signingValidity = policy.signingValidity(issuedAt, signerValidity)
        val signed = signingValidity.signed
        val offerClock = object : Clock { override fun now() = issuedAt }
        val evaluate = MappingExpressionEvaluator(mappingDataFunctions(offerClock))::evaluate
        val rawStart = msoData?.validFrom
        val from = resolveInstant(rawStart?.takeIf(::isOfferTimestamp), "validFrom", evaluate, policy.roundTimestampFunctions, signed)
        val rawEnd = msoData?.validUntil
        val end = resolveInstant(rawEnd?.takeIf(::isOfferTimestamp), "validUntil", evaluate, roundTimestampFunctions = false)
        if (rawStart != null && !JsonCredentialMapping.isTemplate(rawStart) && from != null) {
            require(truncateMdocTDate(from) >= signed) { "msoData.validFrom cannot be before the MSO signed time" }
        }
        if (enforceSignerExpiry && end != null) require(end <= signerValidity.notAfter) {
            "msoData.validUntil exceeds the signer certificate validity"
        }
        val isExpiryTemplate = rawEnd != null && JsonCredentialMapping.isTemplate(rawEnd)
        if (isExpiryTemplate && end != null) require(end > issuedAt) { "msoData.validUntil must be after issuance" }
        // The v1.3.x offer may contain a previously accepted explicit expiry. Revalidate the
        // signer bound when completion supplies a replacement expiry or certificate chain.
        val latestEnd = end?.let(::truncateMdocTDate) ?: signingValidity.validUntil
        val earliestStart = maxOf(signed, truncateMdocTDate(from ?: signed))
        require(latestEnd > earliestStart) { "msoData.validUntil must be after validFrom" }
        require(latestEnd > issuedAt) { "msoData.validUntil must be after issuance" }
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
        msoData?.requireNonBlankFields()
        return MsoValidityResolver.resolve(
            signed = signed,
            validFrom = resolveInstant(msoData?.validFrom, "validFrom", evaluate, policy.roundTimestampFunctions, signed),
            explicitValidUntil = resolveInstant(msoData?.validUntil, "validUntil", evaluate, policy.roundTimestampFunctions),
            expectedUpdate = resolveInstant(msoData?.expectedUpdate, "expectedUpdate", evaluate, policy.roundTimestampFunctions),
            fallbackValidUntil = fallbackValidUntil,
            requireExpectedUpdateWithinWindow = policy.requireExpectedUpdateWithinWindow,
        )
    }

    private suspend fun resolveInstant(
        raw: String?,
        fieldName: String,
        evaluate: suspend (String) -> JsonElement,
        roundTimestampFunctions: Boolean,
        signed: Instant? = null,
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
