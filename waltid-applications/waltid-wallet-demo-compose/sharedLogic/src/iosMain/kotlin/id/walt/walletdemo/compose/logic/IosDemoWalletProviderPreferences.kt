package id.walt.walletdemo.compose.logic

import platform.Foundation.NSUserDefaults

fun createIosDemoWalletProviderPreferences(
    config: DemoWalletConfig,
    loadSession: (String) -> String?,
    saveSession: (String, String?) -> Boolean,
): WalletDemoProviderPreferences {
    val defaults = NSUserDefaults.standardUserDefaults
    val key = "wallet-provider-choice-v1:${config.walletId}"
    return WalletDemoProviderPreferences(
        preset = config.walletProviderPreset,
        invalidPreset = config.invalidWalletProviderPreset,
        read = { if (defaults.objectForKey(key) == null) null else defaults.stringForKey(key).orEmpty() },
        write = { value ->
            if (value == null) defaults.removeObjectForKey(key) else defaults.setObject(value, forKey = key)
            check(defaults.synchronize()) { "Could not save Wallet Provider settings." }
        },
        readSession = {
            // The Swift Keychain adapter returns an empty string for a missing item and null for a read failure.
            checkNotNull(loadSession(config.walletId)) {
                "Could not read the Wallet Provider session from Keychain."
            }.ifEmpty { null }
        },
        writeSession = { token ->
            check(saveSession(config.walletId, token)) {
                "Could not save the Wallet Provider session in Keychain."
            }
        },
    )
}
