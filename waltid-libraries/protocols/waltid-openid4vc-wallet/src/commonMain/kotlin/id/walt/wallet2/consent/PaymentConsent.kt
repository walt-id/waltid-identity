package id.walt.wallet2.consent

import id.walt.errors.ClientFacingError
import id.walt.errors.HttpStatusError

/** Why the wallet cannot prepare authoritative payment consent. */
enum class PaymentConsentFailure {
    /** The attestation could not be authenticated against the configured payment issuers. */
    UNTRUSTED_CREDENTIAL,
    /** Required issuer instructions could not be retrieved. Retry preparation when reachable. */
    METADATA_UNAVAILABLE,
    /** The supplied display instructions cannot be used safely. */
    INVALID_METADATA,
    /** A fetched document differs from the digest committed by its reference. Stop review. */
    INTEGRITY_MISMATCH,
    /** The issuer selected a schema the wallet cannot render. */
    UNSUPPORTED_SCHEMA,
    /** This transaction or choice of authorizing credential is outside the configured profile. */
    UNSUPPORTED_PAYMENT,
    /** The payment payload fails validation. Request a corrected transaction. */
    INVALID_PAYMENT,
    /** No usable language covers all required instructions. Try another preferred locale. */
    MISSING_TRANSLATION,
    /** Prepare and show the payment before asking the holder to authorize it. */
    CONSENT_REQUIRED,
    /** The previous approval no longer applies. Obtain a fresh review and decision. */
    STALE_CONSENT,
}

/**
 * Payment review failed. Use the reason to choose the next action and localize the message.
 *
 * @constructor Describe the failure using wallet-owned wording.
 */
class PaymentConsentException(
    /** Stable category, independent of issuer wording. */
    val reason: PaymentConsentFailure,
) : IllegalStateException(when (reason) {
    PaymentConsentFailure.UNTRUSTED_CREDENTIAL -> "The payment credential could not be authenticated."
    PaymentConsentFailure.METADATA_UNAVAILABLE -> "Payment instructions could not be retrieved."
    PaymentConsentFailure.INVALID_METADATA -> "The issuer's payment instructions are invalid."
    PaymentConsentFailure.INTEGRITY_MISMATCH -> "Payment instructions do not match the credential's integrity reference."
    PaymentConsentFailure.UNSUPPORTED_SCHEMA -> "This wallet does not support the specified payment schema."
    PaymentConsentFailure.UNSUPPORTED_PAYMENT -> "This wallet does not support the payment or the selected credential."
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
enum class PaymentFieldPlacement {
    /** Emphasize this value in the main review. */
    PROMINENT,
    /** Show this value in the main review before approval. */
    MAIN,
    /** Make this value available in the detailed view before approval. */
    DETAILS,
    /** Exclude this field from the prescribed display. The transaction still covers it. */
    OMITTED,
}

/** Validated plain-text field. Even omitted fields remain part of the signed transaction. */
class PaymentConsentField internal constructor(
    path: List<String>,
    /** Localized plain-text name supplied by the issuer. */
    val label: String,
    /** Optional localized explanation to accompany the field. */
    val descriptionText: String?,
    /** Validated display text for this payment value. Render as plain text. */
    val value: String,
    /** Where the issuer requires the field to appear. */
    val placement: PaymentFieldPlacement,
) {
    /** Ordered JSON object member names from the payment root. Treat each component literally. */
    val path: List<String> = buildList { addAll(path) }
}

/** Immutable localized issuer instructions. Missing optional title/denial label use wallet-owned UI text. */
class PaymentConsent internal constructor(
    /** Language selected across the required instructions using the caller’s preferences. */
    val locale: String,
    /** Optional localized heading. Supply a wallet heading when absent. */
    val title: String?,
    /** Optional issuer guidance to display alongside any required wallet warning. */
    val securityHint: String?,
    /** Localized label for the explicit approval action. */
    val affirmativeAction: String,
    /** Optional decline label. Keep a wallet-owned decline action available when absent. */
    val denialAction: String?,
    fields: List<PaymentConsentField>,
) {
    /** Ordered fields for this transaction, including fields marked for omission. Respect each placement. */
    val fields: List<PaymentConsentField> = buildList { addAll(fields) }
}

internal const val TS12_PAYMENT_TYPE = "urn:eudi:sca:payment:1"
internal const val SCA_ATTESTATION_CATEGORY = "urn:eu:europa:ec:eudi:sua:sca"
internal fun consentFailure(reason: PaymentConsentFailure): Nothing = throw PaymentConsentException(reason)
