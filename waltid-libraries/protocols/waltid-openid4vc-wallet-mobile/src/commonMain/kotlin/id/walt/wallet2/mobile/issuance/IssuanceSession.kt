package id.walt.wallet2.mobile.issuance

import id.walt.wallet2.handlers.IssuanceClientIdentification
import id.walt.wallet2.handlers.WalletIssuanceAuthorization
import id.walt.wallet2.handlers.WalletIssuanceGrant
import id.walt.wallet2.handlers.WalletIssuanceOfferPreview
import id.walt.wallet2.handlers.WalletIssuanceOfferReview
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceTransactionCode
import id.walt.wallet2.mobile.Wallet

/** Durable reference for reopening or cancelling an issuance offer.
 * @property value Stable reference issued by this wallet.
 */
public data class IssuanceSessionId(public val value: String) {
    init { require(value.isNotBlank()) }
    /** Diagnostic form that omits the durable reference. */
    public override fun toString(): String = "IssuanceSessionId(redacted)"
}

/** Durable reference saved alongside a browser launch for callback delivery after restart.
 * @property value Opaque reference bound to the browser authorization.
 */
public data class IssuanceAuthorizationId(public val value: String) {
    init { require(value.isNotBlank()) }
    /** Diagnostic form that omits the durable reference. */
    public override fun toString(): String = "IssuanceAuthorizationId(redacted)"
}

/** Reviewed offer with the one grant the wallet selected during discovery. */
public sealed class IssuanceSession private constructor(
    internal val snapshot: WalletIssuanceOfferReview,
) {
    /** Stable reference to this wallet's retained offer. */
    public val id: IssuanceSessionId = IssuanceSessionId(snapshot.session.id)
    /** Verified authorization server identifier for looking up the host registration. */
    public val authorizationServer: String get() = snapshot.authorizationServer
    /** Issuer and credentials to show before acceptance. */
    public val offer: WalletIssuanceOfferPreview get() = snapshot.session.offer
    /** Maximum number of instances advertised by the issuer. */
    public val batchSize: Int? get() = snapshot.session.batchSize
    /** Localized display metadata by credential configuration. */
    public val credentialDisplayMetadata: Map<String, String> get() = snapshot.session.credentialDisplayMetadata

    /** Browser authorization becomes available after the offer review. */
    public class AuthorizationCode internal constructor(
        snapshot: WalletIssuanceOfferReview, private val wallet: Wallet,
    ) : IssuanceSession(snapshot) {
        /**
         * Prepares a browser request for [registration] at [authorizationServer].
         * Omit [credentials] to use the wallet's default selection, or choose offered configurations and holder keys.
         * Save the returned authorization ID with the wallet ID before launching the browser.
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
        /** Identification required by this server and the configured method of client authentication. */
        public val clientIdentification: IssuanceClientIdentification get() = snapshot.clientIdentification
        /** Input requested by the issuer, when a separate transaction code is required. */
        public val transactionCode: WalletIssuanceTransactionCode? get() = offer.transactionCode

        /**
         * Redeems the reviewed offer. Supply the holder's [transactionCode] when the offer requests one
         * and [clientId] when [clientIdentification] requires an identified client.
         * Omit [credentials] for the default selection. Inspect the outcome even on failure:
         * earlier targets may already be stored or awaiting deferred collection.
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
    /** Durable reference to persist before opening the browser. */
    public val id: IssuanceAuthorizationId,
    /** Browser request to launch for this authorization. */
    public val request: WalletIssuanceAuthorization,
    private val wallet: Wallet,
) {
    /** Validates the returned callback and continues issuance. */
    public suspend fun complete(callbackUri: String): WalletIssuanceOutcome =
        wallet.completeAuthorization(id, callbackUri)
}
