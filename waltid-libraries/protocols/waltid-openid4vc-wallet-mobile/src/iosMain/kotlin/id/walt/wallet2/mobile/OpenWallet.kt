package id.walt.wallet2.mobile

import id.walt.mdoc.proximity.mobile.IosBleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.IosWifiAwareProximityTransportFactory
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.wallet2.mobile.digitalcredentials.IosIdentityDocumentRegistry
import id.walt.wallet2.mobile.digitalcredentials.RegistryProjection
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.persistence.keys.IosPlatformKeyProvider

/** Opens persistent storage for [config], initializing it on first use. The caller owns the returned handle. */
public suspend fun Wallet.Companion.open(
    config: WalletConfiguration = WalletConfiguration(),
    nfcHostPlatformAdapter: NfcHostPlatformAdapter? = null,
): Wallet {
    val sharedAccess = config.digitalCredentials.crossProcessAccess
    val registry = config.digitalCredentials.resolveRegistry {
        IosIdentityDocumentRegistry(
            appGroupIdentifier = sharedAccess?.appGroupIdentifier,
            walletId = config.walletId,
        )
    }
    val platform = WalletPlatformServices(
        // Signing keys use the first keychain-access-groups entitlement in each participating target.
        keys = IosPlatformKeyProvider(),
        keyNamespace = "${sharedAccess?.keychainAccessGroup.orEmpty()}/${config.walletId}",
        registry = registry,
        projection = if (registry is IosIdentityDocumentRegistry) RegistryProjection.MdocIdentity else RegistryProjection.Full,
        ble = IosBleProximityTransportFactory(),
        nfc = nfcHostPlatformAdapter,
        wifi = IosWifiAwareProximityTransportFactory(),
    )
    return when (val persistence = config.persistence) {
        is WalletPersistence.HostManaged -> openHostWallet(config, persistence.store, platform)
        is WalletPersistence.BuiltIn -> openBuiltInWallet(config, platform, sharedAccess)
    }
}
