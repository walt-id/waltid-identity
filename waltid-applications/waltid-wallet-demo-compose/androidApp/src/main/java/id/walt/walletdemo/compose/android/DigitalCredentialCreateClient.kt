package id.walt.walletdemo.compose.android

import android.content.Context
import android.content.Intent
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.fragment.app.FragmentActivity
import id.walt.wallet2.handlers.WalletIssuanceAuthorization
import id.walt.wallet2.mobile.AndroidDigitalCredentialCreateProvider
import id.walt.wallet2.mobile.MobileWallet
import id.walt.wallet2.mobile.MobileWalletCredentialOffer
import id.walt.wallet2.mobile.MobileWalletIssuanceRequest
import id.walt.walletdemo.compose.logic.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Android provider boundary; all protocol validation and issuance behavior remain in the SDK. */
internal interface DigitalCredentialCreateClient {
    data class Offer(val protocol: String, val session: WalletDemoIssuanceSession, val holder: WalletDemoHolderBinding)
    suspend fun prepare(intent: Intent): Offer
    suspend fun approveSigning(id: String): WalletDemoIssuanceOutcome
    suspend fun declineSigning(id: String): WalletDemoIssuanceOutcome
    suspend fun accept(id: String, code: String?, selections: List<WalletDemoCredentialSelection>?): WalletDemoIssuanceOutcome
    suspend fun issuanceReviewState(id: String): IssuanceReviewState
    suspend fun authorize(id: String, selections: List<WalletDemoCredentialSelection>?): WalletIssuanceAuthorization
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
            redirectUri = DigitalCredentialCreateAuthHandoff.REDIRECT_URI,
        )).toDemoIssuanceSession()
        return DigitalCredentialCreateClient.Offer(input.request.protocol, session, WalletDemoHolderBinding(identity.keyId))
    }

    override suspend fun approveSigning(id: String) = wallet().retryIssuanceSigning(id).toDemoIssuanceOutcome()
    override suspend fun declineSigning(id: String) = wallet().declineIssuanceSigning(id).toDemoIssuanceOutcome()
    override suspend fun accept(id: String, code: String?, selections: List<WalletDemoCredentialSelection>?) =
        wallet().continuePreAuthorizedIssuance(id, code, selections?.toMobileSelections()).toDemoIssuanceOutcome()
    override suspend fun issuanceReviewState(id: String) =
        requireNotNull(wallet) { "Wallet has not opened" }.issuanceReviewState(id).toDemoReviewState()
    override suspend fun authorize(id: String, selections: List<WalletDemoCredentialSelection>?) =
        wallet().beginAuthorizationIssuance(id, selections?.toMobileSelections())
    override suspend fun continueAuthorization(id: String, callback: String) =
        wallet().continueAuthorizationIssuance(id, callback).toDemoIssuanceOutcome()
    override suspend fun cancel(id: String) { wallet?.cancelIssuance(id) }
    override suspend fun resume(id: String) = wallet().resumeDeferredIssuance(id).toDemoIssuanceOutcome()
    override suspend fun credential(id: String) = wallet().credentialRead(id)?.credential?.toDemoCredential()
    override suspend fun close() {
        wallet?.close()
        wallet = null
    }
    override suspend fun continuations() = wallet().listDeferredIssuance().map { it.toDemoDeferredCredential() }
}
