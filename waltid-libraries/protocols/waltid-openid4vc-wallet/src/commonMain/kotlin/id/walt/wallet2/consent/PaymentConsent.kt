package id.walt.wallet2.consent

import id.walt.errors.ClientFacingError
import id.walt.errors.HttpStatusError

/** Why the wallet cannot prepare authoritative payment consent. */
enum class PaymentConsentFailure {
    UNTRUSTED_CREDENTIAL,
    METADATA_UNAVAILABLE,
    INVALID_METADATA,
    INTEGRITY_MISMATCH,
    UNSUPPORTED_SCHEMA,
    UNSUPPORTED_PAYMENT,
    INVALID_PAYMENT,
    MISSING_TRANSLATION,
    CONSENT_REQUIRED,
    STALE_CONSENT,
}

/** A typed failure with wallet-owned wording; remote metadata is never used as an error message. */
class PaymentConsentException(val reason: PaymentConsentFailure) : IllegalStateException(when (reason) {
    PaymentConsentFailure.UNTRUSTED_CREDENTIAL -> "The payment credential could not be authenticated."
    PaymentConsentFailure.METADATA_UNAVAILABLE -> "Payment instructions could not be retrieved."
    PaymentConsentFailure.INVALID_METADATA -> "The issuer's payment instructions are invalid."
    PaymentConsentFailure.INTEGRITY_MISMATCH -> "Payment instructions do not match the credential's integrity reference."
    PaymentConsentFailure.UNSUPPORTED_SCHEMA -> "This wallet does not support the specified payment schema."
    PaymentConsentFailure.UNSUPPORTED_PAYMENT -> "This wallet does not support this payment shape or currency."
    PaymentConsentFailure.INVALID_PAYMENT -> "The requested payment contains invalid values."
    PaymentConsentFailure.MISSING_TRANSLATION -> "Required payment instructions are unavailable in your preferred languages."
    PaymentConsentFailure.CONSENT_REQUIRED -> "Review the payment before authorizing it."
    PaymentConsentFailure.STALE_CONSENT -> "The payment selection changed. Review it again before authorizing."
}), HttpStatusError, ClientFacingError {
    override val status: Int
        get() = when (reason) {
            // The payment must be reviewed (again) before it can be authorized.
            PaymentConsentFailure.CONSENT_REQUIRED, PaymentConsentFailure.STALE_CONSENT -> 409
            // The issuer's payment instructions could not be fetched: an upstream failure.
            PaymentConsentFailure.METADATA_UNAVAILABLE -> 502
            // The credential or payment cannot be processed by this wallet as presented.
            else -> 422
        }
}

/** Placement prescribed by the attestation type, resolved once in shared code. */
enum class PaymentFieldPlacement { PROMINENT, MAIN, DETAILS, OMITTED }

/** Validated plain-text field. Even omitted fields remain part of the signed transaction. */
class PaymentConsentField internal constructor(
    path: List<String>,
    val label: String,
    val descriptionText: String?,
    val value: String,
    val placement: PaymentFieldPlacement,
) {
    val path: List<String> = buildList { addAll(path) }
}

/** Immutable localized issuer instructions. Missing optional title/denial label use wallet-owned UI text. */
class PaymentConsent internal constructor(
    val locale: String,
    val title: String?,
    val securityHint: String?,
    val affirmativeAction: String,
    val denialAction: String?,
    fields: List<PaymentConsentField>,
) {
    val fields: List<PaymentConsentField> = buildList { addAll(fields) }
}

internal const val TS12_PAYMENT_TYPE = "urn:eudi:sca:payment:1"
internal const val SCA_ATTESTATION_CATEGORY = "urn:eu:europa:ec:eudi:sua:sca"
internal fun consentFailure(reason: PaymentConsentFailure): Nothing = throw PaymentConsentException(reason)
