@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.wallet2.mobile

import id.walt.mdoc.proximity.mobile.IosBleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.IosWifiAwareProximityTransportFactory
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.wallet2.mobile.digitalcredentials.IosIdentityDocumentRegistry
import id.walt.wallet2.mobile.digitalcredentials.WalletAppGroupAccess
import id.walt.wallet2.mobile.digitalcredentials.RegistryProjection
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.persistence.keys.IosPlatformKeyProvider
import kotlinx.serialization.ExperimentalSerializationApi

/**
 * iOS [Wallet] factory backed by Keychain/Secure Enclave managed keys, the Crypto2 software-key fallback,
 * and a native SQLDelight database.
 */
public actual class WalletFactory(
    private val nfcHostPlatformAdapter: NfcHostPlatformAdapter? = null,
) {
    /**
     * Opens the wallet with native SQLDelight storage and the default iOS key provider.
     */
    public actual suspend fun open(config: WalletConfiguration): Wallet {
        val sharedAccess = config.digitalCredentials.crossProcessAccess
        val registry = config.digitalCredentials.resolveRegistry {
            IosIdentityDocumentRegistry(
                appGroupIdentifier = sharedAccess?.appGroupIdentifier,
                walletId = config.walletId,
            )
        }
        val platform = WalletPlatformServices(
            IosPlatformKeyProvider(), registry,
            if (registry is IosIdentityDocumentRegistry) RegistryProjection.MdocIdentity else RegistryProjection.Full,
            IosBleProximityTransportFactory(), nfcHostPlatformAdapter, IosWifiAwareProximityTransportFactory(),
            "${sharedAccess?.keychainAccessGroup.orEmpty()}/${config.walletId}",
            id.walt.wallet2.persistence.encryption.IosDatabaseEncryptionKeyProvider(sharedAccess?.keychainAccessGroup),
        )
        return when (val persistence = config.persistence) {
            is WalletPersistence.HostManaged -> openHostWallet(config, persistence.store, platform)
            is WalletPersistence.BuiltIn -> openBuiltInWallet(config, platform, sharedAccess)
        }
    }
}
