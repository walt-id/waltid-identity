package id.walt.walletdemo.compose.logic

import platform.Foundation.NSUserDefaults

fun createIosDemoWalletProviderPreferences(
    config: DemoWalletConfig,
    loadSession: (String) -> String?,
    saveSession: (String, String?) -> Boolean,
): WalletDemoProviderPreferences {
    val defaults = NSUserDefaults.standardUserDefaults
    val key = "wallet-provider-choice:${config.walletId}"
    return WalletDemoProviderPreferences(
        preset = config.walletProviderPreset,
        read = { defaults.stringForKey(key) },
        write = { value ->
            if (value == null) defaults.removeObjectForKey(key) else defaults.setObject(value, forKey = key)
        },
        readSession = { providerId ->
            // The Swift Keychain adapter returns an empty string for a missing item and null for a read failure.
            checkNotNull(loadSession(providerSessionAccount(config.walletId, providerId))) {
                "Could not read the Wallet Provider session from Keychain."
            }.ifEmpty { null }
        },
        writeSession = { providerId, token ->
            check(saveSession(providerSessionAccount(config.walletId, providerId), token)) {
                "Could not save the Wallet Provider session in Keychain."
            }
        },
    )
}
