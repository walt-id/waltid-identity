package id.walt.wallet2.handlers

import id.walt.errors.ClientStateConflictException

/**
 * A retained offer and the authorization server selected during discovery.
 * Check the issuer and server relationship against your deployment before accepting.
 */
class WalletIssuanceOfferReview internal constructor(
    /** Retained review and batch limit. Use its wallet-local ID for later decisions. */
    val session: WalletIssuanceBatchSession,
    /** Discovered authorization server identifier. Match the full value to a trusted registration. */
    val authorizationServer: String,
    /**
     * Configurations for which the app should supply a wallet client ID before acceptance. This
     * includes targets that could delegate to a Wallet Provider, even if a later custom decision
     * ultimately needs no ID. Anonymous token requests still omit the ID.
     */
    val clientIdRequiredFor: Set<String>,
    /** Locked targets and holder choices on a retry, or null before acceptance. */
    val acceptedCredentials: List<PreparedCredential>?,
    /** Only this key can satisfy the host's retained policy, or null for unrestricted selection. */
    val requiredHolderKeyId: String?,
    /** Effective proof requirements by credential configuration ID, derived from the retained issuer metadata. */
    internal val holderBindingRequirements: Map<String, IssuanceBindingRequirement>,
) {
    /** Effective requirement for this configuration, or null if its ID was not offered. */
    fun bindingRequirement(credential: WalletIssuanceCredentialPreview): IssuanceBindingRequirement? =
        holderBindingRequirements[credential.configurationId]

    /**
     * The concrete bindings and whether the app generated them for this offer.
     *
     * @constructor Record the accepted bindings and whether the wallet created them for this offer.
     */
    data class PreparedCredential(
        /** Exact configuration, dataset choice and prepared holder bindings to reuse on retry. */
        val selection: WalletCredentialSelection,
        /** True when the wallet prepared these keys for this acceptance. */
        val generatedForOffer: Boolean = false,
    )
}

/** The offer is already claimed. Check its receipt before starting another exchange. */
class IssuanceOutcomeUncertainException internal constructor() : ClientStateConflictException("Issuance is already claimed")

/** The wallet could not read the stored session. Keep the current review and try reading again. */
class IssuanceSessionStorageException internal constructor(cause: Exception) :
    Exception("Could not read the issuance session", cause)

/** A retained grant can be in use even when there is no offer left to review. */
sealed interface IssuanceOfferState {
    data class AwaitingConsent(val review: WalletIssuanceOfferReview) : IssuanceOfferState
    data object InProgress : IssuanceOfferState
    data object Ended : IssuanceOfferState
}
