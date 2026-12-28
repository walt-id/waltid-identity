package id.walt.wallet2.mobile

import id.walt.crypto.exceptions.CryptoArgumentException
import id.walt.crypto.exceptions.CryptoStateException
import id.walt.crypto2.keys.KeyUseAuthorizationException
import id.walt.errors.ClientStateConflictException
import id.walt.wallet2.consent.PaymentConsentException
import id.walt.wallet2.handlers.IssuanceOutcomeUncertainException
import id.walt.wallet2.handlers.IssuanceSessionStorageException
import id.walt.wallet2.handlers.PresentationReviewChangedException
import id.walt.wallet2.handlers.PreviewSessionException
import id.walt.wallet2.mobile.history.HistoryIntegrityFailure
import id.walt.wallet2.mobile.identity.SigningIdentityException
import id.walt.wallet2.mobile.migration.HistoryTooLargeException
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import id.walt.wallet2.status.CredentialStatusReviewChangedException
import id.walt.webdatafetching.DataFetchingException
import id.walt.webdatafetching.ssrf.BlockedAddressException
import id.waltid.openid4vci.wallet.DiscoveryException
import id.waltid.openid4vp.wallet.UnsafePresentationErrorResponseException
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ResponseException
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlinx.serialization.Serializable

/**
 * Categories for thrown wallet errors. Use [userMessage] for display and keep exception details private.
 * A category alone cannot establish whether a request was sent. Check issuance receipts and
 * presentation results before deciding whether another attempt is safe.
 */
@Serializable
public enum class WalletFailure(
    /** Display-safe fallback, independent of protocol bodies and provider exception messages. */
    public val userMessage: String,
) {
    /** The request, argument or review handle is invalid for the current wallet state. */
    invalidInput("The wallet request is invalid or has expired."),
    /** Request validation failed and the wallet could not report the protocol error safely. */
    presentationValidation("The request is invalid and the wallet cannot safely report it to the verifier."),
    /** Access to local wallet records failed. Read the inventory before repeating a write. */
    storage("Wallet storage is unavailable."),
    /** The database and its managed key no longer match. Preserve the existing installation. */
    databaseKeyMissing("The original wallet database key is missing."),
    /** The installed SDK cannot migrate this database. */
    unsupportedDatabaseVersion("This version cannot open the wallet database."),
    /** The database or its protected key could not be opened. */
    databaseUnlockFailed("The wallet database could not be unlocked."),
    /** The platform cannot configure encrypted storage. */
    encryptionConfigurationFailed("Encrypted wallet storage could not be configured."),
    /** Inspect the signing identity recovery state before another attempt. */
    signingIdentity("The signing identity needs attention."),
    /** A conflicting wallet or operation still owns the store. */
    storageInUse("Wallet storage is in use. Finish the active operation or close other wallets before trying again."),
    /** The operation was cancelled. Suspend callers propagate their coroutine cancellation. */
    cancelled("The wallet operation was cancelled."),
    /** A protected key operation requires attention from the holder or key provider. */
    authorization("The wallet key could not be authorized."),
    /** The wallet could not prepare or accept the reviewed payment. */
    paymentConsent("Payment authorization could not be completed."),
    /** No more specific category describes the failure. */
    internalFailure("The wallet operation could not be completed."),
    /** The selected credential’s status changed after review. Obtain fresh approval. */
    credentialStatusReviewChanged("Credential status changed. Review it again before sharing."),
    /** The selection or holder changed after review. Obtain fresh approval. */
    presentationReviewChanged("The presentation changed. Review it again before sharing."),
    /** The transport deadline expired while waiting for a response. */
    timeout("The wallet service did not respond in time."),
    /** A transport read or connection failed. */
    network("The wallet service could not be reached."),
    /** The peer returned an unsuccessful HTTP response. */
    remoteResponse("The remote service returned an error."),
    /** A cryptographic operation failed. */
    crypto("The requested cryptographic operation failed."),
    /** The issuance claim is active or its outcome is unknown. Check the original transaction. */
    issuanceOutcomeUncertain("Issuance is already in progress or its outcome is unknown. Check its status."),
    /** Finish any pending close or deletion on this handle. Open a new wallet for ordinary operations. */
    walletClosed("This wallet is closed."),
    /** The history selected for transfer exceeds the entry or file size limit. */
    historyTooLarge("Transaction history is too large for this transfer. Continue without history or delete older entries and try again.");

    /** Classifies thrown errors. Issuance and presentation results carry their own recovery state. */
    public companion object {
        /** Classifies a thrown failure without parsing its message. Rethrow parent cancellation in suspend callers. */
        public fun classify(error: Throwable): WalletFailure = when (error) {
            is CancellationException -> cancelled
            is IssuanceOutcomeUncertainException -> issuanceOutcomeUncertain
            is UnsafePresentationErrorResponseException -> presentationValidation
            is PresentationReviewChangedException -> presentationReviewChanged
            is CredentialStatusReviewChangedException -> credentialStatusReviewChanged
            is PaymentConsentException -> paymentConsent
            is KeyUseAuthorizationException -> authorization
            is WalletStorageInUseException -> storageInUse
            is WalletClosedException -> walletClosed
            is HistoryTooLargeException -> historyTooLarge
            is SigningIdentityException -> signingIdentity
            is WalletPersistenceException.DatabaseKeyMissing -> databaseKeyMissing
            is WalletPersistenceException.UnsupportedDatabaseVersion -> unsupportedDatabaseVersion
            is WalletPersistenceException.DatabaseUnlockFailed -> databaseUnlockFailed
            is WalletPersistenceException.EncryptionConfigurationFailed -> encryptionConfigurationFailed
            is HistoryIntegrityFailure, is CredentialStoreAccessException, is IssuanceSessionStorageException -> storage
            is DiscoveryException.Timeout -> timeout
            is DiscoveryException.Network -> network
            is DiscoveryException.Http -> remoteResponse
            is CryptoArgumentException, is CryptoStateException -> crypto
            is HttpRequestTimeoutException, is SocketTimeoutException, is ConnectTimeoutException -> timeout
            is ResponseException -> remoteResponse
            is IOException -> when (val cause = error.cause) {
                is HttpRequestTimeoutException, is SocketTimeoutException, is ConnectTimeoutException,
                is BlockedAddressException, is DataFetchingException -> classify(cause)
                else -> network
            }
            is DataFetchingException -> if (error.statusCode != null) remoteResponse else when (val cause = error.cause) {
                is IOException, is HttpRequestTimeoutException, is ResponseException -> classify(cause)
                is BlockedAddressException, is IllegalArgumentException -> invalidInput
                else -> internalFailure
            }
            is IllegalArgumentException, is ClientStateConflictException,
            is PreviewSessionException, is BlockedAddressException -> invalidInput
            else -> internalFailure
        }
    }
}
