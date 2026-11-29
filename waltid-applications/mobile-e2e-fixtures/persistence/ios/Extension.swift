import Foundation
import WalletSDKShared

/// Reads the foreground wallet's identity and grant in the extension process.
@objc(PersistenceAction)
final class PersistenceAction: NSObject, NSExtensionRequestHandling {
    func beginRequest(with context: NSExtensionContext) {
        Task {
            do {
                let wallet = try await Wallet(configuration: SharedWallet.configuration())
                let proof = try await SharedWallet.verification(wallet)
                try await wallet.close()
                try proof.write(to: SharedWallet.receipt(), options: [.atomic, .completeFileProtection])
                context.completeRequest(returningItems: nil)
            } catch {
                context.cancelRequest(withError: error)
            }
        }
    }
}
