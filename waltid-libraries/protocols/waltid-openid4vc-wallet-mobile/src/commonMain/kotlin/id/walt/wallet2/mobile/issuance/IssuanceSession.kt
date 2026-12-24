package id.walt.wallet2.mobile.issuance

import id.walt.wallet2.handlers.WalletIssuanceAuthorization
import id.walt.wallet2.handlers.WalletIssuanceContinuation
import id.walt.wallet2.handlers.WalletIssuanceGrant
import id.walt.wallet2.handlers.IssuanceBindingRequirement
import id.walt.wallet2.handlers.IssuanceBindingException
import id.walt.wallet2.handlers.WalletIssuanceCredentialPreview
import id.walt.wallet2.handlers.WalletIssuanceOfferPreview
import id.walt.wallet2.handlers.WalletIssuanceOfferReview
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceTransactionCode
import id.walt.wallet2.mobile.Wallet

/**
 * Durable reference for reopening or cancelling an issuance offer.
 *
 * @constructor Restore the nonblank reference returned by [Wallet.startIssuance]. Use [Wallet.resumeIssuance] to
 * check whether the offer is still retained.
 */
public data class IssuanceSessionId(
    /**
     * Private wallet-local offer reference. Save it with the account for [Wallet.resumeIssuance] or cancellation
     * while the offer is retained.
     */
    public val value: String,
) {
    init { require(value.isNotBlank()) }
    /** Diagnostic form that omits the durable reference. */
    public override fun toString(): String = "IssuanceSessionId(redacted)"
}

/**
 * Original offer for a result, suitable for [Wallet.recentIssuanceResults]. A failed lookup by
 * [DeferredIssuanceId] can have no known owner. Never substitute that delivery ID for an offer ID.
 */
public val WalletIssuanceOutcome.offerSessionId: IssuanceSessionId?
    get() = sessionId.takeIf { it.isNotBlank() }?.let(::IssuanceSessionId)

/** Original review for a listed delivery. Absent for isolated requests and references outside a live listing. */
public val WalletIssuanceContinuation.offerSessionId: IssuanceSessionId?
    get() = retention?.sessionId?.let(::IssuanceSessionId)

/**
 * Durable reference saved alongside a browser launch for callback delivery after restart.
 *
 * @constructor Restore the nonblank reference saved before browser launch. Reopen the same wallet to deliver the
 * callback.
 */
public data class IssuanceAuthorizationId(
    /**
     * Private wallet-local reference for [Wallet.completeAuthorization]. Save it with the account before
     * launching the browser and restore it on callback.
     */
    public val value: String,
) {
    init { require(value.isNotBlank()) }
    /** Diagnostic form that omits the durable reference. */
    public override fun toString(): String = "IssuanceAuthorizationId(redacted)"
}

/** Reviewed offer with the one grant the wallet selected during discovery. */
public sealed class IssuanceSession private constructor(
    internal val snapshot: WalletIssuanceOfferReview,
) {
    /**
     * Save this private offer reference with the account. Use [Wallet.resumeIssuance] while acceptance is
     * pending.
     */
    public val id: IssuanceSessionId = IssuanceSessionId(snapshot.session.id)
    /**
     * Identifier matched against the selected server's discovery document. Check your own issuer and server
     * allowlist before acceptance. Stop if a required registration is missing.
     */
    public val authorizationServer: String get() = snapshot.authorizationServer
    /** Issuer and credentials to show before acceptance. */
    public val offer: WalletIssuanceOfferPreview get() = snapshot.session.offer

    /**
     * Check a credential from [offer] before asking for approval. Returns null for a configuration ID
     * outside this offer. Acceptance checks the selected key and any required DID again.
     */
    public fun bindingRequirement(credential: WalletIssuanceCredentialPreview): IssuanceBindingRequirement? =
        snapshot.bindingRequirement(credential)

    /**
     * Maximum copies per selected target. When the issuer advertises no batch size, this is null and
     * the wallet permits one copy. Check the outcome for actual delivery.
     */
    public val batchSize: Int? get() = snapshot.session.batchSize
    /** Localized display metadata by credential configuration. */
    public val credentialDisplayMetadata: Map<String, String> get() = snapshot.session.credentialDisplayMetadata

    /**
     * Choices already accepted when this review was loaded, or null if the holder can still choose.
     * After a retryable failure, reopen the offer and pass this list back as `credentials`, even if you
     * originally omitted it. The wallet reuses the accepted keys, including [IssuanceHolders.NewKeys].
     * Start a new offer to change these choices.
     */
    public val acceptedCredentials: List<IssuanceCredentialSelection>? =
        snapshot.acceptedCredentials?.map { it.toMobileSelection() }

    /** Browser authorization becomes available after the offer review. */
    public class AuthorizationCode internal constructor(
        snapshot: WalletIssuanceOfferReview, private val wallet: Wallet,
    ) : IssuanceSession(snapshot) {
        /**
         * Accepts the reviewed offer for browser authorization with [registration] at [authorizationServer].
         *
         * Preparation can create holder keys and contact the server before the browser opens.
         * Omit [credentials] only for a single configuration with the default holder.
         * For a retry, pass the reopened session's [acceptedCredentials] when present.
         * The wallet reuses the same keys and proof bindings.
         * Before launching the system browser, index the wallet, session and authorization IDs by request state
         * in protected storage. A shared redirect requires an issuer response on both success and error.
         *
         * @throws IssuanceBindingException when the holder needs to correct a binding before browser handoff.
         */
        public suspend fun beginAuthorization(
            registration: IssuanceClientRegistration,
            credentials: List<IssuanceCredentialSelection>? = null,
        ): PendingIssuanceAuthorization = PendingIssuanceAuthorization(
            IssuanceAuthorizationId(id.value), wallet.beginAuthorizationIssuance(id.value, registration, credentials), wallet,
        )
    }

    /** Pre-authorized issuance may require a separately delivered transaction code or client identity. */
    public class PreAuthorized internal constructor(
        snapshot: WalletIssuanceOfferReview, private val wallet: Wallet,
    ) : IssuanceSession(snapshot) {
        /**
         * Whether to supply a wallet OAuth client ID to [accept]. Pass the same [credentials] as for
         * acceptance, including any explicit choices on retry. Reopen after a failure
         * to account for a retained ID.
         *
         * A Wallet Provider can need the ID for its unit even when the token request stays anonymous
         * and the proof omits `iss`. If your policy can delegate to a configured provider, this returns
         * true for selected credentials requiring key attestation. The policy runs only on acceptance.
         * Choosing a custom attester can make the ID unnecessary for that exchange.
         */
        public fun requiresClientId(credentials: List<IssuanceCredentialSelection>? = null): Boolean =
            credentials?.any { it.credentialConfigurationId in snapshot.clientIdRequiredFor }
                ?: snapshot.clientIdRequiredFor.isNotEmpty()

        /**
         * Transaction Code (`tx_code`) input rules, or null when no code is requested. Preserve leading zeroes
         * when passing the holder's input to [accept].
         */
        public val transactionCode: WalletIssuanceTransactionCode? get() = offer.transactionCode

        /**
         * Redeems the reviewed offer. Supply the holder's [transactionCode] when the offer requests one
         * and the wallet OAuth [clientId] when [requiresClientId] returns true.
         * Omit [credentials] only for a single configuration with the default holder.
         * For a retry, pass the reopened session's [acceptedCredentials] when present.
         * The wallet reuses the same keys and proof bindings.
         *
         * Check `error.bindingFailure` before retrying an invalid holder choice. A protected key can prompt
         * separately for the token, holder proof and credential request. The wallet skips optional
         * notifications that would require interactive signing. Authentication never replaces holder consent.
         *
         * Inspect the outcome even on failure. Earlier targets may already be stored or awaiting
         * deferred collection. Before repeating an interrupted
         * operation, check [Wallet.pendingIssuanceSigning] and [Wallet.listDeferredIssuance].
         */
        public suspend fun accept(
            transactionCode: String? = null,
            credentials: List<IssuanceCredentialSelection>? = null,
            clientId: String? = null,
        ): WalletIssuanceOutcome = wallet.continuePreAuthorizedIssuance(id.value, clientId, transactionCode, credentials)
    }

    internal companion object {
        fun from(snapshot: WalletIssuanceOfferReview, wallet: Wallet): IssuanceSession =
            when (snapshot.session.offer.grant) {
                WalletIssuanceGrant.AUTHORIZATION_CODE -> AuthorizationCode(snapshot, wallet)
                WalletIssuanceGrant.PRE_AUTHORIZED_CODE -> PreAuthorized(snapshot, wallet)
            }
    }
}

/** Browser request and its wallet-bound callback continuation. Save [id] before opening [request]. */
public class PendingIssuanceAuthorization internal constructor(
    /**
     * Save this handle with the account and session under the request state before launch.
     * Reopen that wallet for [Wallet.completeAuthorization]. The return expires ten minutes after preparation.
     */
    public val id: IssuanceAuthorizationId,
    /** Browser request to launch for this authorization. */
    public val request: WalletIssuanceAuthorization,
    private val wallet: Wallet,
) {
    /**
     * Pass the complete callback URI unchanged to the same wallet. The wallet validates the callback against its
     * retained session before continuing. After a restart, call [Wallet.completeAuthorization] with the saved
     * [id].
     */
    public suspend fun complete(callbackUri: String): WalletIssuanceOutcome =
        wallet.completeAuthorization(id, callbackUri)
}
