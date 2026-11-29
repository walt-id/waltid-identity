package id.walt.walletdemo.compose.logic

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

/** Additional wallet capabilities available when the mobile host opens encrypted local storage. */
interface MobileDemoWallet : ProximityDemoWallet {
    suspend fun migrationWallet(): id.walt.wallet2.mobile.Wallet
}

internal class LazyProximityDemoWallet(
    createWallet: suspend () -> MobileDemoWallet,
) : LazyDemoWallet<MobileDemoWallet>(createWallet), MobileDemoWallet {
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
