import SwiftUI
import WalletDemoIdentityDocumentSupport
import UIKit
import sharedUI

private let providerSessions = WalletProviderSessions(service: "id.walt.wallet.compose.provider-session")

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
        #if DEBUG
        let testOrigin = ProcessInfo.processInfo.environment["WALLET_TEST_HTTP_ORIGIN"]
        #else
        let testOrigin: String? = nil
        #endif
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
            developmentHttpOrigin: testOrigin,
            signingProtectionMode: signingProtectionMode,
            onBackgroundStatusEnrollmentChanged: onBackgroundStatusEnrollmentChanged,
            onCredentialStatusNoticesCleared: onCredentialStatusNoticesCleared,
            backgroundStatusSchedulingAvailable: { KotlinBoolean(bool: backgroundStatusSchedulingAvailable()) },
            walletProviderDisplayName: walletProviderDisplayName,
            walletProviderBaseUrl: walletProviderBaseUrl,
            walletProviderServicePath: walletProviderServicePath,
            loadWalletProviderSession: providerSessions.load,
            saveWalletProviderSession: { account, token in KotlinBoolean(bool: providerSessions.save(account, token)) }
        )
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {
    }
}

// Preview reusable content in WalletDemoSharingUI or the shared Compose component
// previews. Constructing this host initializes a real wallet and is not a preview fixture.
