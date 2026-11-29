import Foundation
import WalletSDKShared

/// Reads the first credential in the shared QA wallet when the user invokes its action.
@objc(PersistenceAction)
final class PersistenceAction: NSObject, NSExtensionRequestHandling {
    func beginRequest(with context: NSExtensionContext) {
        Task {
            do {
                let wallet = try await Wallet(configuration: SharedWallet.configuration())
                let count = try await wallet.credentialsPage(limit: 1).count
                try await wallet.close()
                let result = NSExtensionItem()
                result.attributedContentText = NSAttributedString(string: "Stored \(count)")
                context.completeRequest(returningItems: [result])
            } catch {
                context.cancelRequest(withError: error)
            }
        }
    }
}
