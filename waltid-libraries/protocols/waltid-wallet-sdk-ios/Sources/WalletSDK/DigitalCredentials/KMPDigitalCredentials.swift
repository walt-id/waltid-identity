import Foundation
#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

extension AnnexCReaderPolicy {
    func toKMP() -> WalletCore.AnnexCReaderPolicy {
        switch self {
        case let .requireTrusted(evaluator):
            return WalletCore.AnnexCReaderPolicy.RequireTrusted(evaluator: evaluator.toKMPReaderEvaluator())
        case let .allowUntrusted(evaluator):
            return WalletCore.AnnexCReaderPolicy.AllowUntrusted(evaluator: evaluator?.toKMPReaderEvaluator())
        }
    }
}

extension AnnexCParsedRequest {
    func toKMPParsedRequest() -> WalletCore.AnnexCParsedRequest {
        WalletCore.AnnexCParsedRequest(
            documents: documents.map {
                WalletCore.AnnexCDocumentRequest(
                    docType: $0.documentType,
                    intentToRetain: $0.intentToRetain.mapValues { $0.mapValues { KotlinBoolean(bool: $0) } },
                    mandatory: $0.mandatory
                )
            },
            readerCertificateChains: readerCertificateChains.map { $0.map { $0.base64URLEncodedString() } }
        )
    }
}

extension WalletCore.DigitalCredentialCapabilities {
    func toSwiftCapabilities() -> DigitalCredentialCapabilities {
        DigitalCredentialCapabilities(
            platform: platform,
            platformAvailable: platformAvailable,
            minimumOSVersion: minimumOsVersion,
            registrationAvailable: registrationAvailable,
            capabilities: swiftArray(capabilities, of: WalletCore.DigitalCredentialCapability.self).map {
                DigitalCredentialCapability(
                    protocolIdentifier: $0.protocol,
                    // `identifier`, not String(describing:): SKIE renders these as Swift enums, so
                    // describing them would publish compiler-derived case names as API.
                    credentialFormats: swiftArray($0.credentialFormats, of: WalletCore.DigitalCredentialFormat.self).map(\.identifier),
                    requestProtection: swiftArray($0.requestProtection, of: WalletCore.DigitalCredentialRequestProtection.self).map(\.identifier),
                    responseProtection: swiftArray($0.responseProtection, of: WalletCore.DigitalCredentialResponseProtection.self).map(\.identifier),
                    supported: $0.supported,
                    unsupportedReason: $0.unsupportedReason
                )
            }
        )
    }
}

extension WalletCore.AnnexCPreview {
    func toSwiftPreview() throws -> AnnexCPresentationPreview {
        guard let chains = parsedRequest.readerCertificateChains else {
            throw WalletError.internalFailure("Missing platform reader certificate information")
        }
        return AnnexCPresentationPreview(
            requestID: requestId,
            verifiedOrigin: verifiedOrigin,
            parsedRequest: AnnexCParsedRequest(
                documents: try requiredBridgeArray(parsedRequest.documents, of: WalletCore.AnnexCDocumentRequest.self).map {
                    AnnexCDocumentRequest(
                        documentType: $0.docType,
                        intentToRetain: $0.intentToRetain.mapValues { $0.mapValues { $0.boolValue } },
                        mandatory: $0.mandatory
                    )
                },
                readerCertificateChains: try requiredBridgeArray(
                    chains, of: [String].self
                ).map { try $0.map { try decodedBase64URL($0, context: "reader certificate") } }
            ),
            credentialOptions: try requiredBridgeArray(credentialOptions, of: WalletCore.PresentationCredentialOption.self).map { try $0.toSwiftCredentialOption() },
            credentialRequirements: try requiredBridgeArray(
                credentialRequirements, of: WalletCore.PresentationCredentialRequirement.self
            ).map { try $0.toSwiftCredentialRequirement() },
            readerTrust: try readerAuthentication.toSwiftReaderTrust()
        )
    }
}

extension AnnexCSubmission {
    func toKMPSubmission() -> WalletCore.AnnexCSubmission {
        WalletCore.AnnexCSubmission(
            requestId: requestID,
            verifiedOrigin: verifiedOrigin,
            deviceRequestBase64Url: deviceRequestBase64URL,
            encryptionInfoBase64Url: encryptionInfoBase64URL,
            selectedCredentialOptions: selectedCredentialOptions.map {
                WalletCore.PresentationCredentialSelection(queryId: $0.queryID, credentialId: $0.credentialID)
            }
        )
    }
}
private extension WalletCore.DigitalCredentialReaderAuthentication {
    func toSwiftReaderTrust() throws -> ReaderTrust {
        switch self {
        case is WalletCore.DigitalCredentialReaderAuthentication.NotApplicable: return .notApplicable
        case is WalletCore.DigitalCredentialReaderAuthentication.NotAuthenticated: return .notAuthenticated
        case is WalletCore.DigitalCredentialReaderAuthentication.PendingRawRequest: return .pendingRawRequest
        case let verified as WalletCore.DigitalCredentialReaderAuthentication.Verified:
            let decision = verified.trust
            if decision.state == .trusted, let displayName = decision.displayName {
                return .trusted(certificateSubject: displayName)
            }
            return .untrusted(reason: decision.reason ?? "The reader is not trusted")
        default: throw WalletError.internalFailure("Unrecognized reader authentication")
        }
    }
}
#endif
