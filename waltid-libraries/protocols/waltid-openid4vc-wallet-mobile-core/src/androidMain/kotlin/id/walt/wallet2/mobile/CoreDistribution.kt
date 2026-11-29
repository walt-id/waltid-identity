package id.walt.wallet2.mobile

import android.content.Context
import id.walt.wallet2.persistence.encryption.WalletPersistenceException

internal suspend fun openBuiltInWallet(config: WalletConfiguration, platform: WalletPlatformServices, context: Context): Wallet =
    throw WalletPersistenceException.BackendUnavailable(config.walletId)
