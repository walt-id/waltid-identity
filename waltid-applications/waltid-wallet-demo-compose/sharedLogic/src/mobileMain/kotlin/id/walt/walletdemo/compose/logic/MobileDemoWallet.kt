package id.walt.walletdemo.compose.logic

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import id.walt.wallet2.mobile.Wallet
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

/** Mobile wallet capabilities shared by Android and iOS demo hosts. */
interface MobileDemoWallet : DemoWallet, ProximityPresentationBackend {
    suspend fun migrationWallet(): Wallet
}

/** Keep correlation for this wallet before opening the browser. Do not retain the callback or code. */
@Serializable
internal data class BrowserIssuance(
    val sessionId: String,
    val authorizationId: String,
    val redirectUri: String? = null,
    val state: String? = null,
)

internal class LazyMobileDemoWallet(
    private val readAuthorization: () -> String?,
    private val writeAuthorization: (String?) -> Unit,
    createWallet: suspend () -> MobileDemoWallet,
) : LazyDemoWallet<MobileDemoWallet>(createWallet), MobileDemoWallet {
    private fun pending(): BrowserIssuance? = readAuthorization()?.let { Json.decodeFromString<BrowserIssuance>(it) }

    override fun pendingAuthorizationId(): String? = pending()?.authorizationId

    override suspend fun beginAuthorizationIssuance(sessionId: String, redirectUri: String, credentials: List<WalletDemoCredentialSelection>) =
        super.beginAuthorizationIssuance(sessionId, redirectUri, credentials).also {
            writeAuthorization(Json.encodeToString(BrowserIssuance(sessionId, it.id, redirectUri, it.state)))
        }

    override suspend fun completeAuthorization(authorizationId: String, callbackUri: String) =
        super.completeAuthorization(authorizationId, callbackUri).let { result ->
            val owner = pending()?.takeIf { it.authorizationId == authorizationId } ?: return@let result
            if (!result.retainsBrowserAuthorization) writeAuthorization(null)
            result.withBrowserRegistration(owner.redirectUri)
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
