package id.walt.walletdemo.compose.logic

import android.content.Context

fun createAndroidDemoWalletProviderPreferences(
    context: Context,
    config: DemoWalletConfig,
): WalletDemoProviderPreferences {
    val preferences = context.applicationContext.getSharedPreferences("walt_wallet_demo_provider", Context.MODE_PRIVATE)
    val key = "choice:${config.walletId}"
    return WalletDemoProviderPreferences(
        preset = config.walletProviderPreset,
        read = { preferences.getString(key, null) },
        write = { value ->
            synchronized(preferences) {
                val previous = preferences.getString(key, null)
                preferences.commitAccessChange("Wallet Provider choice could not be saved",
                    change = { putString(key, value) }, restore = { putString(key, previous) })
            }
        },
        readSession = { providerId ->
            AndroidWalletProviderSessions.read(context.applicationContext, providerSessionAccount(config.walletId, providerId))
        },
        writeSession = { providerId, token ->
            AndroidWalletProviderSessions.write(context.applicationContext, providerSessionAccount(config.walletId, providerId), token)
        },
    )
}
