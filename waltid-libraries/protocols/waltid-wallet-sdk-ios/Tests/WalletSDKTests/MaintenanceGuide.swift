// doc-snippet:start swift-maintenance
import WalletSDK

func enableChecks(_ wallet: Wallet) async throws -> String? {
    try await wallet.setCredentialStatusMaintenance(.enabled)?.binding
}

func runCheck(
    savedBinding: String,
    originalCrossProcessAccess: WalletCrossProcessAccess?
) async throws -> CredentialStatusMaintenanceResult {
    try await Wallet.refreshDueStatusesForExistingWallet(
        binding: savedBinding,
        crossProcessAccess: originalCrossProcessAccess
    )
}
// doc-snippet:end swift-maintenance
