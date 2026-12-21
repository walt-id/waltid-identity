package id.walt.walletdemo.compose.logic

import id.walt.wallet2.mobile.WalletFailure

internal actual fun platformWalletFailureMessage(error: Throwable, openingOffer: Boolean): String? {
    val failure = WalletFailure.classify(error)
    if (openingOffer) when (failure) {
        WalletFailure.invalidInput -> return "Could not read this credential offer. Check the link with the issuer."
        WalletFailure.databaseKeyMissing, WalletFailure.databaseUnlockFailed, WalletFailure.unsupportedDatabaseVersion,
        WalletFailure.encryptionConfigurationFailed, WalletFailure.storage, WalletFailure.storageInUse ->
            return "Wallet storage is unavailable. Try opening the offer again later."
        else -> Unit
    }
    return failure.takeUnless { it == WalletFailure.internalFailure }?.userMessage
}
