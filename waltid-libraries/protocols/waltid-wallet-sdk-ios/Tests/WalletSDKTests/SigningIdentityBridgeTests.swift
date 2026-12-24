#if canImport(WalletCore) && os(iOS)
import XCTest
@preconcurrency import WalletCore
@testable import WalletSDK

final class SigningIdentityBridgeTests: XCTestCase {
    func testTimeoutBoundariesAgreeForAdditionalKeysAndIdentityConfiguration() {
        let policies: [(WalletSDK.WalletKeyUseAuthorizationPolicy, Bool)] = [
            (.deviceCredential(timeoutSeconds: -1), false),
            (.deviceCredential(timeoutSeconds: 0), true),
            (.biometricOrDeviceCredential(timeoutSeconds: 30), true),
            (.biometricOrDeviceCredential(timeoutSeconds: 31), false),
            (.biometricTimedReuse(timeoutSeconds: 0), false),
            (.biometricTimedReuse(timeoutSeconds: 1), true),
            (.biometricTimedReuse(timeoutSeconds: 30), true),
            (.biometricTimedReuse(timeoutSeconds: .max), false),
        ]
        for (policy, valid) in policies {
            let configuration = WalletSDK.SigningIdentityConfiguration(authorization: .explicit(policy))
            if valid {
                XCTAssertNoThrow(try policy.toKMPAuthorizationPolicy())
                XCTAssertNoThrow(try configuration.toKMPSigningIdentityConfiguration())
            } else {
                XCTAssertThrowsError(try policy.toKMPAuthorizationPolicy())
                XCTAssertThrowsError(try configuration.toKMPSigningIdentityConfiguration())
            }
        }
    }

    func testRecoveryReceiptsPreserveWhoConfirmed() {
        XCTAssertEqual(WalletCore.RecoveryReceipt.acceptedLocally.toSwiftReceipt(), .acceptedLocally)
        XCTAssertEqual(WalletCore.RecoveryReceipt.confirmedByProvider.toSwiftReceipt(), .confirmedByProvider)
        XCTAssertEqual(WalletRecoveryReceipt.acceptedLocally.toKMPReceipt(), .acceptedLocally)
        XCTAssertEqual(WalletRecoveryReceipt.confirmedByProvider.toKMPReceipt(), .confirmedByProvider)
    }

    func testConfirmationAndLocalRetentionVaryIndependently() throws {
        let local = try WalletSDK.SigningIdentityConfiguration(
            recoveryConfirmation: .localAcceptance, localRecoveryMaterial: .discardAfterConfirmation
        ).toKMPSigningIdentityConfiguration()
        XCTAssertEqual(local.recoveryConfirmation, .localAcceptance)
        XCTAssertEqual(local.localRecoveryMaterial, .discardAfterConfirmation)

        let provider = try WalletSDK.SigningIdentityConfiguration(
            recoveryConfirmation: .providerConfirmation, localRecoveryMaterial: .retain
        ).toKMPSigningIdentityConfiguration()
        XCTAssertEqual(provider.recoveryConfirmation, .providerConfirmation)
        XCTAssertEqual(provider.localRecoveryMaterial, .retain)
    }
}
#endif
