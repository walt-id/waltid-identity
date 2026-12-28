package id.walt.wallet2.mobile.swiftinterop

import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.open

/**
 * Internal entry point for the matching Swift adapter. Kotlin applications use [Wallet.open].
 * Swift applications use [WalletSDK](https://ios-sdk.docs.walt.id/documentation/walletsdk/).
 */
public class WalletSdkBridgeFactory private constructor(
    private val createBridge: suspend (WalletConfiguration) -> WalletSdkBridge,
) {
    /** Opens the platform wallet with the optional app-owned NFC host adapter. */
    public constructor(nfcHostPlatformAdapter: NfcHostPlatformAdapter? = null) : this({ config ->
        WalletSdkBridge(Wallet.open(config, nfcHostPlatformAdapter))
    })

    /**
     * Creates an iOS wallet bridge from the supplied configuration.
     */
    public suspend fun create(
        configuration: WalletBridgeConfiguration = WalletBridgeConfiguration(),
    ): WalletBridgeResult<WalletSdkBridge> =
        walletBridgeCall {
            createBridge(configuration.toWalletConfiguration())
        }

    internal companion object {
        internal fun forOperationsFactory(
            createOperations: suspend (WalletConfiguration) -> WalletSdkBridgeOperations,
        ): WalletSdkBridgeFactory = WalletSdkBridgeFactory { config ->
            WalletSdkBridge.forOperations(createOperations(config))
        }
    }
}
