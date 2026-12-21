package id.walt.walletdemo.compose.android

import id.walt.walletdemo.compose.logic.IssuanceReviewState
import id.walt.walletdemo.compose.logic.toDemoReviewState
import id.walt.wallet2.mobile.issuance.DeferredIssuanceId
import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.wallet2.mobile.issuance.IssuanceAuthorizationId
import id.walt.wallet2.mobile.issuance.IssuanceSessionId
import android.content.Context
import android.content.Intent
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.fragment.app.FragmentActivity
import id.walt.wallet2.handlers.WalletIssuanceAuthorization
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialCreateProvider
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.issuance.IssuanceClientRegistration
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.walletdemo.compose.logic.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Android provider boundary; all protocol validation and issuance behavior remain in the SDK. */
internal interface DigitalCredentialCreateClient {
    data class Offer(
        val origin: String,
        val session: WalletDemoIssuanceSession,
        val holder: WalletDemoHolderBinding,
        val acknowledge: () -> Intent,
    )
    data class Authorization(val id: IssuanceAuthorizationId, val request: WalletIssuanceAuthorization)
    suspend fun prepare(): Offer
    suspend fun issuanceReviewState(id: String): IssuanceReviewState
    suspend fun approveSigning(id: String): WalletDemoIssuanceOutcome
    suspend fun declineSigning(id: String): WalletDemoIssuanceOutcome
    suspend fun accept(id: String, code: String?, selections: List<WalletDemoCredentialSelection>): WalletDemoIssuanceOutcome
    suspend fun authorize(id: String, selections: List<WalletDemoCredentialSelection>): Authorization
    suspend fun completeAuthorization(id: IssuanceAuthorizationId, callback: String): WalletDemoIssuanceOutcome
    suspend fun cancel(id: String)
    suspend fun resume(id: String): WalletDemoIssuanceOutcome
    suspend fun credential(id: String): WalletDemoCredential?
    suspend fun close()
    suspend fun deliveryResults(sessionId: String): List<WalletDemoDeliveryResult> = emptyList()
    suspend fun continuations(): List<WalletDemoDeferredCredential>
}

@OptIn(ExperimentalDigitalCredentialApi::class)
internal class WalletDigitalCredentialCreateClient(
    private val context: Context,
    private val activity: () -> FragmentActivity?,
) : DigitalCredentialCreateClient {
    private var provider: AndroidIssuanceRecovery.Provider? = null
    private val config = demoWalletConfig()
    private val preferences = createAndroidDemoWalletProviderPreferences(context, config)

    private fun issuanceWallet(): Wallet {
        preferences.providerForIssuance()
        return wallet()
    }

    private fun wallet(): Wallet {
        preferences.checkWalletAccess()
        return requireNotNull(provider) { "Wallet has not opened" }.created.wallet
    }

    override suspend fun prepare(): DigitalCredentialCreateClient.Offer {
        val allowlist = context.assets.open("privileged_apps.json").bufferedReader().use { it.readText() }
        val input = AndroidDigitalCredentialCreateProvider.extract(requireNotNull(activity()), credentialBrokers, allowlist)
        preferences.checkIssuanceSetup()
        val recovery = (context.applicationContext as WalletDemoApplication).issuanceRecovery
        val created = recovery.openProvider(context, config, activity).also { provider = it }.created
        currentCoroutineContext().ensureActive()
        val identity = created.bootstrap(config.selectedSigningProtection(context))
        currentCoroutineContext().ensureActive()
        val session = issuanceWallet().startIssuance(IssuanceRequest(
            offer = CredentialOfferInput.InlineJson(input.offerJson),
        )).toDemoIssuanceSession()
        return DigitalCredentialCreateClient.Offer(
            input.verifiedOrigin, session, WalletDemoHolderBinding(identity.keyId), input::acknowledgment,
        )
    }

    override suspend fun issuanceReviewState(id: String) = wallet().issuanceReviewState(IssuanceSessionId(id)).toDemoReviewState()
    override suspend fun approveSigning(id: String) = issuanceWallet().retryIssuanceSigning(IssuanceSessionId(id)).toDemoIssuanceOutcome()
    override suspend fun declineSigning(id: String) = wallet().declineIssuanceSigning(IssuanceSessionId(id)).toDemoIssuanceOutcome()
    override suspend fun accept(id: String, code: String?, selections: List<WalletDemoCredentialSelection>) =
        issuanceWallet().acceptDemoOffer(id, code, selections)
    override suspend fun authorize(id: String, selections: List<WalletDemoCredentialSelection>) =
        (requireNotNull(issuanceWallet().resumeIssuance(IssuanceSessionId(id))) as IssuanceSession.AuthorizationCode)
            .beginAuthorization(IssuanceClientRegistration("eudiw-abca", DigitalCredentialCreateAuthHandoff.REDIRECT_URI), selections.toIssuanceSelections())
            .let { pending -> DigitalCredentialCreateClient.Authorization(pending.id, pending.request) }
    override suspend fun completeAuthorization(id: IssuanceAuthorizationId, callback: String) =
        issuanceWallet().completeAuthorization(id, callback).toDemoIssuanceOutcome()
    override suspend fun close() {
        provider?.release()
        provider = null
        WalletDemoCredentialStoreNotifier.notifyChanged()
    }
    override suspend fun cancel(id: String) { provider?.created?.wallet?.cancelIssuance(IssuanceSessionId(id)) }
    override suspend fun resume(id: String) = wallet().resumeDeferredIssuance(DeferredIssuanceId(id)).toDemoIssuanceOutcome()
    override suspend fun credential(id: String) = wallet().credentialWithStatus(id)?.credential?.toDemoCredential()
    override suspend fun deliveryResults(sessionId: String) = wallet().deliveryResults(sessionId)
    override suspend fun continuations() = wallet().listDeferredIssuance().map { it.toDemoDeferredCredential() }
}
