package id.walt.wallet2.mobile.test

import android.content.Context
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.wallet2.mobile.*

internal suspend fun openUpgradeWallet(context: Context, id: String): MobileWallet =
    MobileWalletFactory(context).create(MobileWalletConfig(walletId = id,
        defaultKeyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.None))

internal suspend fun MobileWallet.eraseUpgradeWallet() = deleteWallet()
