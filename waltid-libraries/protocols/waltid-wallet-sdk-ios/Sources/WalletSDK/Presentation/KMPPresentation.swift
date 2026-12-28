import Foundation
#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

extension WalletCore.PresentationPreviewResult {
    func toSwiftPreviewResult(
        discardOnFailure: (WalletCore.PresentationPreviewHandle) async -> Void
    ) async throws -> PresentationPreviewResult {
        let handle: WalletCore.PresentationPreviewHandle
        do {
            switch onEnum(of: self) {
            case let .ready(result):
                handle = result.preview.previewHandle
                return .ready(try result.preview.toSwiftPreview())
            case let .invalid(result):
                handle = result.previewHandle
                return .invalid(PresentationPreviewError(
                    previewHandle: try PresentationPreviewHandle(value: handle.value, historyEntryID: handle.historyEntryId),
                    request: try result.request.toSwiftRequestContext(),
                    code: result.errorCode.toSwiftErrorCode(),
                    message: result.message
                ))
            }
        } catch {
            // The host never received a handle it could dismiss.
            await discardOnFailure(handle)
            throw error
        }
    }
}

extension WalletCore.ReviewedPresentationClaims {
    func toSwiftClaims() -> ReviewedPresentationClaims {
        let identity: SelfIssuedIDTokenSubject?
        switch onEnum(of: idTokenSubject) {
        case let .did(value): identity = .did(subject: value.subject, keyID: value.keyId)
        case let .jwkThumbprint(value): identity = .jwkThumbprint(subject: value.subject, publicJWK: value.publicKeyJwk)
        case nil: identity = nil
        }
        return ReviewedPresentationClaims(credentials: credentials.map { claim in
            PresentationCredentialClaims(queryID: claim.queryId, credentialID: claim.credentialId, format: claim.format,
                claimsJSON: claim.claimsJson, wholeCredential: claim.wholeCredential, locations: claim.locations.map {
                    PresentationClaimLocation(sourcePathJSON: $0.sourcePathJson, receivedPathJSON: $0.receivedPathJson,
                        sharedBy: $0.sharedBy, alwaysCarried: $0.alwaysCarried, isBinary: $0.isBinary,
                        intentToRetain: $0.intentToRetain?.boolValue)
                })
        }, idTokenSubject: identity)
    }
}

// Foundation may escape or normalize a URL during parsing. Never display or deliver a different address.
private func exactResponseURL(_ value: String) throws -> URL {
    guard let url = URL(string: value), url.scheme != nil, url.absoluteString.utf8.elementsEqual(value.utf8) else {
        throw WalletError.invalidInput("The wallet cannot represent the response destination exactly.")
    }
    return url
}

extension WalletCore.PresentationPreview {
    func toSwiftPreview() throws -> PresentationPreview {
        PresentationPreview(
            previewHandle: try PresentationPreviewHandle(value: previewHandle.value, historyEntryID: previewHandle.historyEntryId),
            request: try request.toSwiftRequestInfo(),
            credentialOptions: try requiredBridgeArray(credentialOptions, of: WalletCore.PresentationCredentialOption.self)
                .map { try $0.toSwiftCredentialOption() },
            credentialRequirements: try requiredBridgeArray(credentialRequirements, of: WalletCore.PresentationCredentialRequirement.self)
                .map { try $0.toSwiftCredentialRequirement() }
        )
    }
}

extension WalletCore.PresentationCredentialOption {
    func toSwiftCredentialOption() throws -> PresentationCredentialOption {
        try PresentationCredentialOption(
            queryID: queryId,
            credential: credential.toSwiftSummary(),
            multiple: multiple,
            disclosures: requiredBridgeArray(disclosures, of: WalletCore.PresentationDisclosure.self)
                .map { $0.toSwiftDisclosure() },
            disclosureChoices: requiredBridgeArray(disclosureChoices, of: [String].self)
        )
    }
}

func requiredCredentialDataJSON(_ value: String?) throws -> String {
    guard let value else { throw WalletError.internalFailure("Wallet core omitted credential data") }
    return value
}

extension PresentationErrorCode {
    func toKMPErrorCode() -> WalletCore.PresentationErrorCode {
        switch self {
        case .accessDenied:
            return .accessDenied
        case .invalidRequest:
            return .invalidRequest
        case .invalidClient:
            return .invalidClient
        case .invalidScope:
            return .invalidScope
        case .unauthorizedClient:
            return .unauthorizedClient
        case .unsupportedResponseType:
            return .unsupportedResponseType
        case .serverError:
            return .serverError
        case .temporarilyUnavailable:
            return .temporarilyUnavailable
        case .vpFormatsNotSupported:
            return .vpFormatsNotSupported
        case .invalidRequestURIMethod:
            return .invalidRequestUriMethod
        case .invalidTransactionData:
            return .invalidTransactionData
        case .walletUnavailable:
            return .walletUnavailable
        }
    }
}

extension WalletCore.PresentationErrorCode {
    func toSwiftErrorCode() -> PresentationErrorCode {
        switch self {
        case .accessDenied:
            return .accessDenied
        case .invalidRequest:
            return .invalidRequest
        case .invalidClient:
            return .invalidClient
        case .invalidScope:
            return .invalidScope
        case .unauthorizedClient:
            return .unauthorizedClient
        case .unsupportedResponseType:
            return .unsupportedResponseType
        case .serverError:
            return .serverError
        case .temporarilyUnavailable:
            return .temporarilyUnavailable
        case .vpFormatsNotSupported:
            return .vpFormatsNotSupported
        case .invalidRequestUriMethod:
            return .invalidRequestURIMethod
        case .invalidTransactionData:
            return .invalidTransactionData
        case .walletUnavailable:
            return .walletUnavailable
        }
    }
}

extension WalletCore.PresentationResult {
    func toSwiftPresentationResult() throws -> PresentationResult {
        switch self {
        case let result as WalletCore.PresentationResultAcknowledged:
            let redirect: URL?
            do {
                redirect = try result.redirectUrl.map(exactResponseURL)
            } catch {
                // The POST already happened. Never surface a local input failure or echo a response code.
                return .unconfirmed(statusCode: 200)
            }
            return .acknowledged(verifierResponseJSON: result.verifierResponseJson, redirectURL: redirect)
        case let result as WalletCore.PresentationResultOpenUrl:
            return .openURL(try exactResponseURL(result.url), deliverBefore: result.deliverBefore?.toDate())
        case let result as WalletCore.PresentationResultSubmitForm:
            return .submitForm(html: result.html, deliverBefore: result.deliverBefore?.toDate())
        case let result as WalletCore.PresentationResultHttpError:
            return .httpError(statusCode: Int(result.statusCode), verifierResponseJSON: result.verifierResponseJson)
        case let result as WalletCore.PresentationResultUnconfirmed:
            return .unconfirmed(statusCode: result.statusCode?.intValue)
        default:
            throw WalletError.internalFailure("Unknown presentation result type: \(type(of: self))")
        }
    }
}

private extension WalletCore.PartialPresentationRequest {
    func toSwiftRequestContext() throws -> PartialPresentationRequest {
        try PartialPresentationRequest(
            clientID: clientId,
            requestAuthentication: try requestAuthentication.toSwiftRequestAuthentication(),
            responseEncryption: try responseEncryption.toSwiftResponseEncryption(),
            responseURI: exactResponseURL(responseUri),
            verifierMetadata: verifierMetadata?.toSwiftVerifierMetadata(),
            state: state,
            nonce: nonce
        )
    }
}

private extension WalletCore.PresentationRequest {
    func toSwiftRequestInfo() throws -> PresentationRequest {
        try PresentationRequest(
            clientID: clientId,
            requestAuthentication: try requestAuthentication.toSwiftRequestAuthentication(),
            nonce: nonce,
            responseEncryption: try responseEncryption.toSwiftResponseEncryption(),
            responseURI: exactResponseURL(responseUri),
            verifierMetadata: verifierMetadata?.toSwiftVerifierMetadata(),
            state: state,
            responseMode: responseMode,
            transactionData: try requiredBridgeArray(transactionData, of: WalletCore.PresentationTransactionData.self)
                .map { try $0.toSwiftTransactionData() }
        )
    }
}

private extension WalletCore.PresentationRequestAuthentication {
    func toSwiftRequestAuthentication() throws -> PresentationRequestAuthentication {
        switch self {
        case is WalletCore.PresentationRequestAuthenticationUnauthenticated:
            return .unauthenticated
        case let authenticated as WalletCore.PresentationRequestAuthenticationAuthenticated:
            return .authenticated(
                compactRequestObject: authenticated.compactRequestObject,
                algorithm: authenticated.algorithm,
                keyID: authenticated.keyId,
                clientIdentificationMethod: authenticated.clientIdentificationMethod.toSwiftClientIdentificationMethod()
            )
        default:
            throw WalletError.internalFailure("Unsupported request authentication: \(type(of: self))")
        }
    }
}

private extension WalletCore.ClientIdentificationMethod {
    func toSwiftClientIdentificationMethod() -> ClientIdentificationMethod {
        switch self {
        case .preRegistered:
            return .preRegistered
        case .x509SanDns:
            return .x509SanDNS
        case .x509Hash:
            return .x509Hash
        case .decentralizedIdentifier:
            return .decentralizedIdentifier
        case .verifierAttestation:
            return .verifierAttestation
        }
    }
}

private extension WalletCore.PresentationResponseEncryption {
    func toSwiftResponseEncryption() throws -> PresentationResponseEncryption {
        switch self {
        case is WalletCore.PresentationResponseEncryptionNotRequired:
            return .notRequired
        case let encryption as WalletCore.PresentationResponseEncryptionRequired:
            return .required(ResponseEncryptionDetails(
                keyManagementAlgorithm: encryption.keyManagementAlgorithm,
                contentEncryptionAlgorithm: encryption.contentEncryptionAlgorithm,
                verifierKeyID: encryption.verifierKeyId,
                verifierKeyThumbprint: encryption.verifierKeyThumbprint
            ))
        default:
            throw WalletError.internalFailure("Unsupported presentation response encryption")
        }
    }
}

extension WalletCore.MetadataDisplay {
    func toSwiftMetadataDisplay() -> MetadataDisplay {
        MetadataDisplay(
            name: name,
            locale: locale,
            logoURI: logoUri,
            logoAltText: logoAltText,
            description: descriptionText,
            backgroundColor: backgroundColor,
            backgroundImageURI: backgroundImageUri,
            textColor: textColor
        )
    }
}

private extension WalletCore.VerifierMetadata {
    func toSwiftVerifierMetadata() -> VerifierMetadata {
        VerifierMetadata(
            display: display?.toSwiftMetadataDisplay(),
            clientURI: clientUri,
            policyURI: policyUri,
            termsOfServiceURI: termsOfServiceUri,
            fromRegistration: fromRegistration
        )
    }
}

extension WalletCore.PresentationCredentialRequirement {
    func toSwiftCredentialRequirement() throws -> PresentationCredentialRequirement {
        let options = try requiredBridgeArray(options, of: [String].self)
        guard PresentationCredentialRequirement.hasValidOptions(options) else { throw WalletError.internalFailure("Invalid credential requirement") }
        return try PresentationCredentialRequirement(options: options, required: required)
    }
}

private extension WalletCore.PresentationDisclosure {
    func toSwiftDisclosure() -> PresentationDisclosure {
        let inclusion: DisclosureDisposition
        switch disposition {
        case .additionalCleartext: inclusion = .additionalCleartext
        case .requiredCleartext: inclusion = .requiredCleartext
        case .optionalCleartext: inclusion = .optionalCleartext
        case .requiredSelective: inclusion = .requiredSelective
        case .fixedSelective: inclusion = .fixedSelective
        case .selectable: inclusion = .selectable
        }
        return PresentationDisclosure(
            path: path,
            valueJSON: valueJson,
            disposition: inclusion,
            name: name,
            displayValue: displayValue,
            intentToRetain: intentToRetain?.boolValue
        )
    }
}

private extension WalletCore.PresentationTransactionData {
    func toSwiftTransactionData() throws -> PresentationTransactionData {
        try PresentationTransactionData(
            type: type,
            displayName: displayName,
            credentialQueryIDs: try requiredBridgeArray(credentialQueryIds, of: String.self),
            rawJSON: rawJson,
            detailsJSON: detailsJson
        )
    }
}
#endif
