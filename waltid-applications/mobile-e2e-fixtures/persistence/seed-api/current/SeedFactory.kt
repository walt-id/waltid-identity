package id.walt.wallet2.mobile.test

import android.content.Context
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.wallet2.mobile.*
import id.walt.wallet2.mobile.identity.WalletKeyAuthorization

internal suspend fun openUpgradeWallet(context: Context, id: String): Wallet =
    WalletFactory(context).open(WalletConfiguration(walletId = id,
        keyAuthorization = WalletKeyAuthorization(KeyUseAuthorizationPolicy.None)))

internal suspend fun Wallet.eraseUpgradeWallet() = deleteLocalData()
