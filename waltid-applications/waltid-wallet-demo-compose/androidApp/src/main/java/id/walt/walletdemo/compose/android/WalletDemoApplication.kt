package id.walt.walletdemo.compose.android

import android.app.Application
import id.walt.walletdemo.compose.logic.AndroidIssuanceRecovery
import id.walt.walletdemo.compose.ui.installWalletImageLoader

class WalletDemoApplication : Application() {
    internal val issuanceRecovery = AndroidIssuanceRecovery()

    override fun onCreate() {
        super.onCreate()
        installWalletImageLoader()
        registerActivityLifecycleCallbacks(AndroidCredentialStatusNotifications)
    }
}
