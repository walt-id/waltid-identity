import Foundation
#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

extension WalletCore.WalletEvent {
    func toSwiftEvent() -> WalletEvent {
        switch self {
        case .issuanceOfferResolved: return .issuanceOfferResolved
        case .issuanceAttestationObtained: return .issuanceAttestationObtained
        case .issuanceTokenObtained: return .issuanceTokenObtained
        case .issuanceProofSigned: return .issuanceProofSigned
        case .issuanceCredentialReceived: return .issuanceCredentialReceived
        case .issuanceDeferred: return .issuanceDeferred
        case .issuanceCredentialStored: return .issuanceCredentialStored
        case .issuanceCompleted: return .issuanceCompleted
        case .issuanceFailed: return .issuanceFailed
        case .presentationRequestParsed: return .presentationRequestParsed
        case .presentationCredentialsSelected: return .presentationCredentialsSelected
        case .presentationResponsePrepared: return .presentationResponsePrepared
        case .presentationCompleted: return .presentationCompleted
        case .presentationFailed: return .presentationFailed
        }
    }
}

extension WalletBridgeError {
    func toSwiftWalletError() -> WalletError {
        switch category {
        case .presentationReviewChanged:
            return .presentationReviewChanged
        case .credentialStatusReviewChanged:
            return .credentialStatusReviewChanged
        case .presentationValidation:
            guard let presentationValidationFailure else {
                return .internalFailure("Presentation validation error did not include a failure reason")
            }
            return .presentationValidation(
                code: presentationValidationFailure.errorCode.toSwiftErrorCode(),
                message: presentationValidationFailure.message,
                responseSafetyFailure: presentationValidationFailure.responseSafetyFailure
            )
        case .historyTooLarge: return .historyTooLarge
        case .invalidInput:
            if let bindingFailure { return .issuanceBinding(bindingFailure.toSwiftBindingFailure()) }
            return .invalidInput(message)
        case .storageInUse:
            return .storageInUse(message)
        case .walletClosed: return .walletClosed
        case .databaseKeyMissing:
            return .databaseKeyMissing(message)
        case .unsupportedDatabaseVersion:
            return .unsupportedDatabaseVersion(message)
        case .databaseUnlockFailed:
            return .databaseUnlockFailed(message)
        case .encryptionConfigurationFailed:
            return .encryptionConfigurationFailed(message)
        case .paymentConsent:
            guard let paymentConsentFailure else {
                return .internalFailure("Payment consent error did not include a failure reason")
            }
            return .paymentConsent(paymentConsentFailure.toSwiftPaymentFailure(), message: message)
        case .signingIdentity:
            guard let signingIdentityFailure else {
                return .internalFailure("Missing signing identity failure")
            }
            return .signingIdentity(KMPSigningIdentityCore.failure(signingIdentityFailure))
        case .authorization:
            guard let authorizationFailure else {
                return .internalFailure("Authorization error did not include a failure reason")
            }
            return .keyUseAuthorization(authorizationFailure.toSwiftAuthorizationFailure())
        case .storage: return .storage(message)
        case .cancelled: return .cancelled
        case .timeout: return .timeout
        case .network: return .network
        case .remoteResponse: return .remoteResponse
        case .crypto: return .crypto
        case .issuanceOutcomeUncertain: return .issuanceOutcomeUncertain
        case .internalFailure:
            return .internalFailure(message)
        }
    }
}
#endif
