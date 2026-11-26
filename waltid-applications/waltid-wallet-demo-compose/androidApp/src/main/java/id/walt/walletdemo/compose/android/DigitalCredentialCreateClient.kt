package id.walt.walletdemo.compose.android

import id.walt.wallet2.handlers.WalletIssuanceContinuation
import id.walt.wallet2.mobile.issuance.MobileWalletIssuanceSession
import id.walt.wallet2.mobile.issuance.MobileWalletAuthorizationId
import id.walt.wallet2.mobile.issuance.MobileWalletIssuanceSessionId
import android.content.Context
import android.content.Intent
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.fragment.app.FragmentActivity
import id.walt.wallet2.handlers.WalletIssuanceAuthorization
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialCreateProvider
import id.walt.wallet2.mobile.MobileWallet
import id.walt.wallet2.mobile.issuance.IssuanceClientRegistration
import id.walt.wallet2.mobile.issuance.MobileWalletCredentialOffer
import id.walt.wallet2.mobile.issuance.MobileWalletIssuanceRequest
import id.walt.walletdemo.compose.logic.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Android provider boundary; all protocol validation and issuance behavior remain in the SDK. */
internal interface DigitalCredentialCreateClient {
    data class Offer(val protocol: String, val session: WalletDemoIssuanceSession, val holder: WalletDemoHolderBinding)
    suspend fun prepare(intent: Intent): Offer
    suspend fun approveSigning(id: String): WalletDemoIssuanceOutcome
    suspend fun declineSigning(id: String): WalletDemoIssuanceOutcome
    suspend fun accept(id: String, code: String?, selections: List<WalletDemoCredentialSelection>): WalletDemoIssuanceOutcome
    suspend fun issuanceReviewState(id: String): IssuanceReviewState
    suspend fun authorize(id: String, selections: List<WalletDemoCredentialSelection>): WalletIssuanceAuthorization
    suspend fun continueAuthorization(id: String, callback: String): WalletDemoIssuanceOutcome
    suspend fun cancel(id: String)
    suspend fun resume(id: String): WalletDemoIssuanceOutcome
    suspend fun credential(id: String): WalletDemoCredential?
    suspend fun close()
    suspend fun continuations(): List<WalletDemoDeferredCredential>
}

@OptIn(ExperimentalDigitalCredentialApi::class)
internal class MobileDigitalCredentialCreateClient(
    private val context: Context,
    private val activity: () -> FragmentActivity?,
) : DigitalCredentialCreateClient {
    private var wallet: MobileWallet? = null
    private val config = demoWalletConfig()
    private val preferences = createAndroidDemoWalletProviderPreferences(context, config)
    private val pinStore = createAndroidDemoPinStore(context, config.walletId)

    private fun wallet(): MobileWallet {
        preferences.loadForIssuance(pinStore::hasPin)
        return requireNotNull(wallet) { "Wallet has not opened" }
    }

    override suspend fun prepare(intent: Intent): DigitalCredentialCreateClient.Offer {
        val allowlist = context.assets.open("privileged_apps.json").bufferedReader().use { it.readText() }
        val input = AndroidDigitalCredentialCreateProvider.extract(intent, allowlist)
        preferences.loadForIssuance(pinStore::hasPin)
        val created = createAndroidDemoMobileWallet(context, config, activity)
        wallet = created.wallet
        currentCoroutineContext().ensureActive()
        val identity = created.bootstrap(config.selectedSigningProtection(context))
        currentCoroutineContext().ensureActive()
        val session = wallet().startIssuance(MobileWalletIssuanceRequest(
            offer = MobileWalletCredentialOffer.InlineJson(input.request.offerJson),
        )).toDemoIssuanceSession()
        return DigitalCredentialCreateClient.Offer(input.request.protocol, session, WalletDemoHolderBinding(identity.keyId))
    }

    override suspend fun approveSigning(id: String) = wallet().retryIssuanceSigning(id).toDemoIssuanceOutcome()
    override suspend fun declineSigning(id: String) = wallet().declineIssuanceSigning(id).toDemoIssuanceOutcome()
    override suspend fun accept(id: String, code: String?, selections: List<WalletDemoCredentialSelection>) =
        (requireNotNull(wallet().resumeIssuance(MobileWalletIssuanceSessionId(id))) as MobileWalletIssuanceSession.PreAuthorized)
            .accept(code, selections.toMobileSelections(), clientId = "eudiw-abca").toDemoIssuanceOutcome()
    override suspend fun authorize(id: String, selections: List<WalletDemoCredentialSelection>) =
        (requireNotNull(wallet().resumeIssuance(MobileWalletIssuanceSessionId(id))) as MobileWalletIssuanceSession.AuthorizationCode)
            .beginAuthorization(IssuanceClientRegistration("eudiw-abca", DigitalCredentialCreateAuthHandoff.REDIRECT_URI), selections.toMobileSelections()).request
    override suspend fun continueAuthorization(id: String, callback: String) =
        wallet().continueAuthorizationIssuance(MobileWalletAuthorizationId(id), callback).toDemoIssuanceOutcome()
    override suspend fun cancel(id: String) { wallet().cancelIssuance(MobileWalletIssuanceSessionId(id)) }
    override suspend fun resume(id: String) = wallet().resumeDeferredIssuance(WalletIssuanceContinuation(id)).toDemoIssuanceOutcome()
    override suspend fun credentials() = wallet().credentials().map { it.toDemoCredential() }
    override suspend fun continuations() = wallet().listDeferredIssuance().map { it.toDemoDeferredCredential() }
}
