// doc-snippet:start swift-account
import WalletSDK

func openWallet(walletID: String) async throws -> Wallet {
    try await Wallet(configuration: .init(walletID: walletID))
}

extension AccountScreen {
    func showIdentity(_ wallet: Wallet) async throws {
        let identity = await wallet.signingIdentity
        switch try await identity.state() {
        case .absent: await offerSetupOrRecovery(identity)
        case .active: handleResult(try await identity.initialize())
        case .pending(let id, let action): reviewPending(id, action)
        case .unavailable(let id, let reason): checkAccessOrRepair(id, reason)
        }
    }
}
// doc-snippet:end swift-account

@MainActor
protocol AccountScreen {
    func offerSetupOrRecovery(_ identity: SigningIdentityManager) async
    func handleResult(_ result: SigningIdentityOperationResult)
    func reviewPending(_ id: String, _ action: SigningIdentityPendingAction)
    func checkAccessOrRepair(_ id: String?, _ reason: SigningIdentityFailure)
}
