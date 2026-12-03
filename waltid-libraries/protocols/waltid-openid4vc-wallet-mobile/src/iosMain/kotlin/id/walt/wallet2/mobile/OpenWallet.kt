package id.walt.wallet2.mobile

import id.walt.mdoc.proximity.mobile.IosBleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.IosWifiAwareProximityTransportFactory
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.wallet2.mobile.digitalcredentials.IosIdentityDocumentRegistry
import id.walt.wallet2.mobile.digitalcredentials.RegistryProjection
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.persistence.keys.IosPlatformKeyProvider

/**
 * Opens persistent storage, initializing it on first use. Reopen with the same wallet ID, storage and key.
 * The caller owns the handle and must finish active work before calling [Wallet.close].
 * Opening can fail if storage is unavailable or the configured key cannot unlock the database.
 *
 * @param config Wallet identity, persistence and feature settings. Cross-process access uses the App Group
 * and Keychain group in the digital credential configuration.
 * @param nfcHostPlatformAdapter Optional host integration for NFC engagement.
 */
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
