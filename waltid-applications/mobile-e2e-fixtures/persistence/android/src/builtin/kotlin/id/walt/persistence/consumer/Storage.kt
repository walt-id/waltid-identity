package id.walt.persistence.consumer

import android.content.Context
import id.walt.wallet2.mobile.persistence.WalletPersistence

internal fun Context.persistence(): WalletPersistence = WalletPersistence()
