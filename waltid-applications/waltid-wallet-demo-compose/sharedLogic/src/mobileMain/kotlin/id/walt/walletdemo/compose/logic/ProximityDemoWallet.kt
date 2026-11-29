package id.walt.walletdemo.compose.logic

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import id.walt.wallet2.mobile.proximity.ProximityCapabilities
import id.walt.wallet2.mobile.proximity.ProximityConfiguration
import id.walt.wallet2.mobile.proximity.ProximitySession

/** Narrow shared boundary used by the proximity journey controller. */
interface ProximityPresentationBackend {
    suspend fun proximityPresentationCapabilities(
        configuration: ProximityConfiguration,
    ): ProximityCapabilities

    suspend fun startProximityPresentation(
        configuration: ProximityConfiguration,
    ): ProximitySession
}

/** Mobile demo backend that adds the Wallet SDK proximity capability without transport internals. */
interface ProximityDemoWallet : DemoWallet, ProximityPresentationBackend

/** The platform stores this wallet's opaque IDs before the browser can leave the app. */
@Serializable
internal data class BrowserIssuance(val sessionId: String, val authorizationId: String)

/** Additional wallet capabilities available when the mobile host opens encrypted local storage. */
interface MobileDemoWallet : ProximityDemoWallet {
    suspend fun migrationWallet(): id.walt.wallet2.mobile.Wallet
}

internal class LazyProximityDemoWallet(
    private val readAuthorization: () -> String?,
    private val writeAuthorization: (String?) -> Unit,
    createWallet: suspend () -> MobileDemoWallet,
) : LazyDemoWallet<MobileDemoWallet>(createWallet), MobileDemoWallet {
    private fun pending(): BrowserIssuance? = readAuthorization()?.let { Json.decodeFromString<BrowserIssuance>(it) }

    override fun pendingAuthorizationId(): String? = pending()?.authorizationId

    override suspend fun beginAuthorizationIssuance(sessionId: String, redirectUri: String, credentials: List<WalletDemoCredentialSelection>) =
        super.beginAuthorizationIssuance(sessionId, redirectUri, credentials).also {
            writeAuthorization(Json.encodeToString(BrowserIssuance(sessionId, it.id)))
        }

    override suspend fun completeAuthorization(authorizationId: String, callbackUri: String) =
        super.completeAuthorization(authorizationId, callbackUri).also {
            // A failure to load the SDK session leaves its continuation in storage.
            val storageFailure = it is WalletDemoIssuanceOutcome.Failed && it.kind == WalletDemoIssuanceFailureKind.Storage
            if (!storageFailure && pendingAuthorizationId() == authorizationId) writeAuthorization(null)
        }

    override suspend fun cancelIssuance(sessionId: String) = super.cancelIssuance(sessionId).also {
        if (pending()?.sessionId == sessionId) writeAuthorization(null)
    }

    override suspend fun deleteWallet() {
        super.deleteWallet()
        writeAuthorization(null)
    }

    override suspend fun migrationWallet() = wallet().migrationWallet()

    override suspend fun proximityPresentationCapabilities(
        configuration: ProximityConfiguration,
    ): ProximityCapabilities =
        wallet().proximityPresentationCapabilities(configuration)

    override suspend fun startProximityPresentation(
        configuration: ProximityConfiguration,
    ): ProximitySession =
        wallet().startProximityPresentation(configuration)
}
