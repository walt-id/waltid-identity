import SwiftUI
import Security
import UIKit
import sharedUI

struct ContentView: UIViewControllerRepresentable {
    let walletId: String
    let attestationBaseUrl: String
    let attestationAttesterPath: String
    let attestationBearerToken: String
    let attestationHostHeader: String
    let transactionDataProfilesUrl: String
    /// App Group the Compose wallet shares with the document-provider extension.
    let appGroupIdentifier: String
    /// Build-expanded shared Keychain access group; empty when this build has no such entitlement.
    let keychainAccessGroup: String
    /// Called from Kotlin after the wallet's credential set changed, so this process can reconcile
    /// Apple's registration store. Only the app may call `IdentityDocumentServices`.
    let onDigitalCredentialRegistryChanged: () -> Void
    let signingProtectionMode: String
    let walletProviderDisplayName: String
    let walletProviderBaseUrl: String
    let walletProviderServicePath: String
    let onBackgroundStatusEnrollmentChanged: (String?) -> Void
    let onCredentialStatusNoticesCleared: () -> Void
    let backgroundStatusSchedulingAvailable: () -> Bool

    func makeUIViewController(context: Context) -> UIViewController {
        let nfcHost = ComposeNfcHostPlatformAdapter()
        return sharedUI.WalletDemoIosKt.walletDemoViewController(
            appGroupIdentifier: appGroupIdentifier,
            keychainAccessGroup: keychainAccessGroup,
            nfcHostPlatformAdapter: nfcHost,
            systemPresentationActive: { KotlinBoolean(bool: nfcHost.isPresenting) },
            requestNfcPresentment: { Task { await nfcHost.present() } },
            onDigitalCredentialRegistryChanged: onDigitalCredentialRegistryChanged,
            walletId: walletId,
            attestationBaseUrl: attestationBaseUrl,
            attestationAttesterPath: attestationAttesterPath,
            attestationBearerToken: attestationBearerToken,
            attestationHostHeader: attestationHostHeader,
            transactionDataProfilesUrl: transactionDataProfilesUrl,
            signingProtectionMode: signingProtectionMode,
            onBackgroundStatusEnrollmentChanged: onBackgroundStatusEnrollmentChanged,
            onCredentialStatusNoticesCleared: onCredentialStatusNoticesCleared,
            backgroundStatusSchedulingAvailable: { KotlinBoolean(bool: backgroundStatusSchedulingAvailable()) },
            walletProviderDisplayName: walletProviderDisplayName,
            walletProviderBaseUrl: walletProviderBaseUrl,
            walletProviderServicePath: walletProviderServicePath,
            loadWalletProviderSession: WalletProviderSession.load,
            saveWalletProviderSession: { account, token in KotlinBoolean(bool: WalletProviderSession.save(account, token)) }
        )
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {
    }
}

private enum WalletProviderSession {
    private static func query(_ account: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "id.walt.wallet.compose.provider-session",
            kSecAttrAccount as String: account,
        ]
    }

    static func load(_ account: String) -> String? {
        var attributes = query(account)
        attributes[kSecReturnData as String] = true
        attributes[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        let status = SecItemCopyMatching(attributes as CFDictionary, &item)
        if status == errSecItemNotFound { return "" }
        guard status == errSecSuccess,
              let data = item as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func save(_ account: String, _ token: String?) -> Bool {
        let attributes = query(account)
        guard let token else {
            let status = SecItemDelete(attributes as CFDictionary)
            return status == errSecSuccess || status == errSecItemNotFound
        }
        let data = Data(token.utf8)
        let update = [kSecValueData as String: data]
        let status = SecItemUpdate(attributes as CFDictionary, update as CFDictionary)
        if status != errSecItemNotFound { return status == errSecSuccess }

        var item = attributes
        item[kSecValueData as String] = data
        item[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        return SecItemAdd(item as CFDictionary, nil) == errSecSuccess
    }
}

// Preview reusable content in WalletDemoSharingUI or the shared Compose component
// previews. Constructing this host initializes a real wallet and is not a preview fixture.
