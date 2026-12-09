package id.walt.walletdemo.compose.logic

import android.content.Context

fun createAndroidDemoWalletProviderPreferences(
    context: Context,
    config: DemoWalletConfig,
): WalletDemoProviderPreferences {
    val preferences = context.applicationContext.getSharedPreferences("walt_wallet_demo_provider_v1", Context.MODE_PRIVATE)
    val key = "choice:${config.walletId}"
    return WalletDemoProviderPreferences(
        preset = config.walletProviderPreset,
        invalidPreset = config.invalidWalletProviderPreset,
        read = { preferences.all[key]?.let { it as? String ?: "" } },
        write = { value ->
            synchronized(preferences) {
                val previous = preferences.all[key]?.let { it as? String ?: "" }
                preferences.commitAccessChange("Wallet Provider choice could not be saved",
                    change = { putString(key, value) }, restore = { putString(key, previous) })
            }
        },
        readSession = {
            AndroidWalletProviderSessions.read(context.applicationContext, config.walletId)
        },
        writeSession = { token ->
            AndroidWalletProviderSessions.write(context.applicationContext, config.walletId, token)
        },
    )
}
