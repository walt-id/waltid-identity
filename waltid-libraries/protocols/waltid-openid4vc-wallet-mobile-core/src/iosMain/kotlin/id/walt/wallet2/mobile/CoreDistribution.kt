package id.walt.wallet2.mobile

import id.walt.wallet2.mobile.digitalcredentials.WalletAppGroupAccess
import id.walt.wallet2.persistence.encryption.WalletPersistenceException

internal suspend fun openBuiltInWallet(config: WalletConfiguration, platform: WalletPlatformServices, sharedAccess: WalletAppGroupAccess?): Wallet =
    throw WalletPersistenceException.BackendUnavailable(config.walletId)
