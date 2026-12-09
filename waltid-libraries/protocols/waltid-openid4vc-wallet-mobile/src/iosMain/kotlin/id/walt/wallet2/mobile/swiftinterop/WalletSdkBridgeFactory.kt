package id.walt.wallet2.mobile.swiftinterop

import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.WalletEvent
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.open
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Internal entry point for the matching Swift adapter. Kotlin applications use [Wallet.open].
 * Swift applications use [WalletSDK](https://ios-sdk.docs.walt.id/documentation/walletsdk/).
 */
public class WalletSdkBridgeFactory private constructor(
    private val createDependencies: suspend (WalletConfiguration) -> WalletSdkBridgeDependencies,
) {
    /** Opens the platform wallet with the optional app-owned NFC host adapter. */
    public constructor(nfcHostPlatformAdapter: NfcHostPlatformAdapter? = null) : this({ config ->
        val wallet = Wallet.open(config, nfcHostPlatformAdapter)
        WalletSdkBridgeDependencies(DefaultWalletSdkBridgeOperations(wallet), wallet.events)
    })

    /**
     * Creates an iOS wallet bridge from the supplied configuration.
     */
    public suspend fun create(
        configuration: WalletBridgeConfiguration = WalletBridgeConfiguration(),
    ): WalletBridgeResult<WalletSdkBridge> =
        walletBridgeCall {
            val dependencies = createDependencies(configuration.toWalletConfiguration())
            WalletSdkBridge.forOperations(dependencies.operations, dependencies.eventFlow)
        }

    internal companion object {
        internal fun forOperationsFactory(
            createOperations: suspend (WalletConfiguration) -> WalletSdkBridgeOperations,
        ): WalletSdkBridgeFactory = WalletSdkBridgeFactory { config ->
            WalletSdkBridgeDependencies(createOperations(config), emptyFlow())
        }
    }
}

internal data class WalletSdkBridgeDependencies(
    val operations: WalletSdkBridgeOperations,
    val eventFlow: Flow<WalletEvent>,
)
