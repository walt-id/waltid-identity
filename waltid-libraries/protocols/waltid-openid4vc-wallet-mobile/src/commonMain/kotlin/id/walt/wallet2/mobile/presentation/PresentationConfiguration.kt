package id.walt.wallet2.mobile.presentation

import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.verifier.openid.transactiondata.Ts12Payment
import id.walt.wallet2.consent.PaymentCredentialIssuer
import kotlinx.serialization.json.Json

/**
 * Rules for authenticating OpenID4VP verifiers and interpreting transaction data during consent.
 * Collection inputs are captured on construction. The host supplies the X.509 trust store and optional registry evaluator.
 * To replace a transaction profile, supply a new section with one entry for its type.
 *
 * @constructor Captures trust collections, client metadata and profiles. Register each nonblank type once.
 * Static schemas are compiled here; lazily loaded schemas are compiled before reviewing a transaction. The default rejects transactions and trusts no payment issuers.
 */
public class PresentationConfiguration(
    verifierTrust: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
    transactionDataProfiles: List<TransactionDataProfile> = emptyList(),
    paymentCredentialIssuers: List<PaymentCredentialIssuer> = emptyList(),
    /** Optional profile source, called only for a transaction request. Failures can be retried. */
    public val transactionDataProfilesLoader: (suspend () -> List<TransactionDataProfile>)? = null,
) {
    /** Preserve the existing constructor and Kotlin default-argument entry point. */
    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        verifierTrust: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        transactionDataProfiles: List<TransactionDataProfile> = emptyList(),
        paymentCredentialIssuers: List<PaymentCredentialIssuer> = emptyList(),
    ) : this(verifierTrust, transactionDataProfiles, paymentCredentialIssuers, null)

    /** Wallet-owned client metadata and the host's verifier trust sources. */
    public val verifierTrust: ClientIdTrustConfiguration
        get() = capturedTrust.copy(
            preRegisteredClients = registeredMetadata.mapValues { (_, metadata) -> Json.decodeFromString(metadata) },
        )

    private val capturedTrust = verifierTrust.copy(
        trustedVerifierAttestationIssuers = buildSet { addAll(verifierTrust.trustedVerifierAttestationIssuers) },
        preRegisteredClients = emptyMap(),
    )
    // Pre-registered metadata contains nested caller-owned lists and JSON objects.
    private val registeredMetadata = verifierTrust.preRegisteredClients.mapValues { (_, metadata) ->
        Json.encodeToString(metadata)
    }

    /** Opt-in transaction types. A request fails if any item has an unknown type or invalid details. */
    public val transactionDataProfiles: List<TransactionDataProfile> = buildList {
        addAll(transactionDataProfiles)
        require(distinctBy { it.type }.size == size) { "Transaction profile types must be unique" }
        for (profile in this) {
            require(profile.type.isNotBlank() && profile.displayName.isNotBlank()) {
                "Transaction profile type and name must be nonblank"
            }
            require((profile.type == Ts12Payment.TYPE) == (profile.detailsSchemaJson == null)) {
                "Use TransactionDataProfile.payment() for the built-in payment type"
            }
        }
    }

    internal val transactionRegistry = TransactionDataTypeRegistry(
        this.transactionDataProfiles.map { it.type }.toSet(),
        this.transactionDataProfiles.mapNotNull { profile -> profile.detailsSchemaJson?.let { profile.type to it } }.toMap(),
    )

    /** SD-JWT payment issuer keys trusted independently of verifier and issuance settings. Mdoc ignores these keys. */
    public val paymentCredentialIssuers: List<PaymentCredentialIssuer> = buildList { addAll(paymentCredentialIssuers) }
}

/**
 * One transaction type the host can explain. Use [payment] for the built-in payment profile.
 * Register custom types only when the wallet's SD-JWT or mdoc hash binding matches their rules.
 */
public class TransactionDataProfile private constructor(
    /** Exact wire identifier used to select the validation and display rules. */
    public val type: String,
    /** Wallet-owned review title. Use authenticated issuer instructions for an SD-JWT payment. */
    public val displayName: String,
    internal val detailsSchemaJson: String?,
    internal val allowMdoc: Boolean,
) {
    /**
     * Registers a custom type. Supply a trusted, self-contained JSON Schema for the complete
     * type-specific details object, excluding the OpenID4VP envelope. Require the necessary
     * fields and constrain their types and values. Reject unrecognized instructions at every
     * level. Display every accepted detail alongside the selected credential.
     *
     * @param type Collision-resistant wire name. The built-in payment identifier is reserved.
     * @param detailsSchemaJson Local JSON Schema. References must resolve within the supplied document.
     * @param displayName Title for review. Defaults to the wire name.
     */
    public constructor(type: String, detailsSchemaJson: String, displayName: String = type) :
        this(type, displayName, detailsSchemaJson, false)

    /** Built-in profiles with validation supplied by the wallet. */
    public companion object {
        /**
         * Enables issuer-directed SD-JWT payment consent. Configure independent issuer keys in
         * [PresentationConfiguration.paymentCredentialIssuers] and display [ReviewedTransaction.payment].
         * Missing issuer trust, invalid instructions or incomplete translations block SD-JWT review.
         * Use a generated, non-exportable hardware P-256 key. Choose current-set biometrics for
         * operating-system authorization on every use. For timed keys the wallet prompts again
         * and limits the signer to the approved payment operation.
         *
         * @param allowMdoc Also accept an mdoc authorized by its issuer for the payment namespace.
         * Both formats require fresh biometric signing. The mdoc recipient can verify device binding
         * and the transaction hash. Only the SD-JWT key-binding JWT carries authentication methods.
         */
        public fun payment(allowMdoc: Boolean = false): TransactionDataProfile =
            TransactionDataProfile(Ts12Payment.TYPE, "Payment", null, allowMdoc)
    }
}
