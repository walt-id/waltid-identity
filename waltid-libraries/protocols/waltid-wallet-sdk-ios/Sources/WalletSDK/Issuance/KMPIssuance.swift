import Foundation
#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

extension Waltid_openid4vc_walletWalletIssuanceSigningReview {
    func toSwiftSigningReview() throws -> IssuanceSigningReview {
        IssuanceSigningReview(
            offer: try session.offer.toSwiftIssuanceOfferPreview(
                batchSize: session.batchSize?.intValue, displayMetadata: session.credentialDisplayMetadata
            ),
            remaining: try requiredBridgeArray(remaining, of: Waltid_openid4vc_walletPendingIssuanceTarget.self).map {
                PendingIssuanceTarget(
                    target: IssuanceCredentialTarget(configurationID: $0.target.credentialConfigurationId,
                                                     credentialIdentifier: $0.target.credentialIdentifier),
                    copies: Int($0.copies)
                )
            }
        )
    }
}

extension IssuanceRequest {
    func toKMP() -> WalletCore.IssuanceRequest {
        .init(offer: WalletCore.CredentialOfferInputUri(value: offer.absoluteString),
              keyId: keyID, did: did, keyPolicy: keyPolicy.toKMPSigningIdentityPolicy())
    }
}

extension Waltid_openid4vc_walletWalletIssuanceOfferReview {
    func toSwiftOfferReview() throws -> IssuanceOfferReview {
        var requirements: [String: IssuanceBindingRequirement] = [:]
        for credential in session.offer.credentials {
            let requirement = bindingRequirement(credential: credential)
            switch requirement {
            case is Waltid_openid4vc_walletIssuanceBindingRequirementNoProof:
                requirements[credential.configurationId] = .noProof
            case is Waltid_openid4vc_walletIssuanceBindingRequirementDirectKey:
                requirements[credential.configurationId] = .directKey
            case let did as Waltid_openid4vc_walletIssuanceBindingRequirementDid:
                requirements[credential.configurationId] = .did(methods: try requiredBridgeSet(did.methods, of: String.self))
            case is Waltid_openid4vc_walletIssuanceBindingRequirementUnsupported:
                requirements[credential.configurationId] = .unsupported
            default: throw WalletError.internalFailure("Unknown holder binding requirement")
            }
        }
        return IssuanceOfferReview(
            id: session.id,
            offer: try session.offer.toSwiftIssuanceOfferPreview(batchSize: session.batchSize?.intValue, displayMetadata: session.credentialDisplayMetadata),
            authorizationServer: authorizationServer,
            clientIDRequiredFor: try requiredBridgeSet(clientIdRequiredFor, of: String.self),
            holderBindingRequirements: requirements,
            acceptedCredentials: try acceptedCredentials?.map { prepared in
                let selection = prepared.selection
                let holders: IssuanceCredentialHolders
                if prepared.generatedForOffer {
                    holders = .newKeys(count: selection.holderBindings.count)
                } else {
                    holders = .existing(try selection.holderBindings.map { binding in
                        guard let id = binding.keyId else {
                            throw WalletError.internalFailure("An accepted issuance holder has no key ID.")
                        }
                        return IssuanceHolderBinding(keyID: id, did: binding.did)
                    })
                }
                return try IssuanceCredentialSelection(configurationID: selection.credentialConfigurationId,
                    holders: holders, credentialIdentifier: selection.credentialIdentifier)
            }
        )
    }
}

extension Waltid_openid4vc_walletWalletIssuanceAuthorization {
    func toSwiftIssuanceAuthorization() throws -> IssuanceAuthorization {
        guard let authorizationURL = URL(string: url), let callbackURL = URL(string: redirectUri) else {
            throw WalletError.internalFailure("Wallet core returned an invalid issuance URL.")
        }
        return IssuanceAuthorization(
            url: authorizationURL,
            state: state,
            redirectURI: callbackURL,
            pkce: IssuancePKCEState(
                codeChallenge: pkce.codeChallenge,
                codeChallengeMethod: pkce.codeChallengeMethod
            ),
            pushedAuthorizationRequestUsed: pushedAuthorizationRequestUsed,
            requestURIExpiresAt: requestUriExpiresAtEpochMilliseconds.map {
                Date(timeIntervalSince1970: TimeInterval($0.int64Value) / 1000.0)
            }
        )
    }
}

extension Waltid_openid4vc_walletWalletIssuanceOutcome {
    func toSwiftIssuanceOutcome() throws -> IssuanceOutcome {
        let owner = IssuanceSessionID(rawValue: sessionId)
        func requiredOwner() throws -> IssuanceSessionID {
            guard let owner else { throw WalletError.internalFailure("Missing issuance session ID.") }
            return owner
        }
        func saved(_ ids: Any, _ targets: [String: Waltid_openid4vci_walletCredentialIssuanceTarget]) throws -> [IssuedCredential] {
            try requiredBridgeArray(ids, of: String.self).map { id in
                IssuedCredential(id: id, target: targets[id].map {
                    IssuanceCredentialTarget(configurationID: $0.credentialConfigurationId, credentialIdentifier: $0.credentialIdentifier)
                })
            }
        }
        switch onEnum(of: self) {
        case let .stored(value):
            return .stored(
                sessionID: try requiredOwner(),
                stored: try saved(value.credentialIds, value.storedTargets)
            )
        case let .deferred(value):
            return .deferred(
                sessionID: try requiredOwner(),
                stored: try saved(value.storedCredentialIds, value.storedTargets),
                credentials: try requiredBridgeArray(
                    value.credentials,
                    of: Waltid_openid4vc_walletWalletDeferredCredential.self
                ).map { try $0.toSwiftDeferredCredential() }
            )
        case .cancelled:
            return .cancelled(sessionID: try requiredOwner())
        case let .failed(value):
            let retry: IssuanceRetry?
            switch value.retry {
            case .offer: retry = .offer
            case .signing: retry = .signing
            case nil: retry = nil
            }
            let failure: IssuanceFailure
            if let binding = value.error.bindingFailure {
                failure = IssuanceFailure(bindingFailure: binding.toSwiftBindingFailure(),
                                          message: value.error.message, canRetryOffer: retry == .offer)
            } else {
                failure = IssuanceFailure(code: value.error.code.toSwiftIssuanceErrorCode(),
                                          message: value.error.message,
                                          targetFailure: try value.failure?.toSwiftTargetFailure(), retry: retry)
            }
            return .failed(
                sessionID: owner,
                error: failure,
                stored: try saved(value.storedCredentialIds, value.storedTargets),
                deferredCredentials: try requiredBridgeArray(value.deferredCredentials, of: Waltid_openid4vc_walletWalletIssuanceContinuation.self)
                    .map { try $0.toSwiftDeferredCredential() }
            )
        }
    }
}

extension IssuanceCredentialSelection {
    func toKMPSelection() throws -> WalletCore.IssuanceCredentialSelection {
        let selection: any WalletCore.IssuanceHolders
        switch holders {
        case .existing(let bindings):
            selection = WalletCore.IssuanceHoldersExisting(bindings: bindings.map { WalletCore.IssuanceHolderBinding(keyId: $0.keyID, did: $0.did) })
        case .newKeys(let count):
            selection = WalletCore.IssuanceHoldersNewKeys(count: Int32(count))
        }
        return WalletCore.IssuanceCredentialSelection(credentialConfigurationId: configurationID,
            holders: selection, credentialIdentifier: credentialIdentifier)
    }
}

extension Waltid_openid4vc_walletWalletDeferredCredential {
    func toSwiftDeferredCredential() throws -> DeferredCredential {
        guard let id = DeferredIssuanceID(rawValue: id) else {
            throw WalletError.internalFailure("Wallet core returned an invalid deferred reference")
        }
        return DeferredCredential(id: id, credentialConfigurationID: credentialConfigurationId,
            intervalSeconds: intervalSeconds?.int64Value, credentialIdentifier: credentialIdentifier)
    }
}

extension Waltid_openid4vc_walletWalletIssuanceContinuation {
    func toSwiftDeferredCredential() throws -> DeferredCredential {
        guard let id = DeferredIssuanceID(rawValue: id) else {
            throw WalletError.internalFailure("Wallet core returned an invalid deferred reference")
        }
        return DeferredCredential(id: id, credentialConfigurationID: credentialConfigurationId,
            intervalSeconds: intervalSeconds?.int64Value, credentialIdentifier: credentialIdentifier,
            status: status.toSwift(), displayMetadataJSON: displayMetadataJson,
            retention: retention.map { .init(sessionID: $0.sessionId.flatMap(IssuanceSessionID.init(rawValue:)), persisted: $0.persisted) })
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceOfferPreview {
    func toSwiftIssuanceOfferPreview(batchSize: Int?, displayMetadata: [String: String]) throws -> IssuanceOfferPreview {
        let selected: IssuanceGrant
        switch grant {
        case .authorizationCode: selected = .authorizationCode
        case .preAuthorizedCode: selected = .preAuthorizedCode
        }
        return IssuanceOfferPreview(
            grant: selected,
            issuer: try issuer.toSwiftIssuanceIssuerPreview(),
            credentials: try requiredBridgeArray(credentials, of: Waltid_openid4vc_walletWalletIssuanceCredentialPreview.self)
                .map { $0.toSwiftIssuanceCredentialPreview(metadataJSON: displayMetadata[$0.configurationId]) },
            transactionCode: transactionCode?.toSwiftIssuanceTransactionCode(),
            batchSize: batchSize
        )
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceIssuerPreview {
    func toSwiftIssuanceIssuerPreview() throws -> IssuanceIssuerPreview {
        IssuanceIssuerPreview(
            identifier: identifier,
            metadataProvenance: try metadataProvenance.toSwiftMetadataProvenance(),
            display: .init(
                name: name,
                locale: locale,
                logoURI: logoUri.flatMap(URL.init(string:))?.absoluteString,
                logoAltText: logoAltText
            )
        )
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceMetadataProvenance {
    func toSwiftMetadataProvenance() throws -> MetadataProvenance {
        switch self {
        case is Waltid_openid4vc_walletWalletIssuanceMetadataProvenanceUnsigned:
            return .unsigned
        case let signed as Waltid_openid4vc_walletWalletIssuanceMetadataProvenanceSigned:
            let trust: MetadataTrustType
            switch signed.trustType {
            case .trustedIssuer: trust = .trustedIssuer
            case .trustedDelegate: trust = .trustedDelegate
            }
            return .signed(
                SignedMetadataProvenance(
                    compactJWT: signed.compactJwt,
                    algorithm: signed.algorithm,
                    keyID: signed.keyId,
                    trustType: trust
                )
            )
        default:
            throw WalletError.internalFailure("Unsupported issuer metadata provenance: \(type(of: self))")
        }
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceCredentialPreview {
    func toSwiftIssuanceCredentialPreview(metadataJSON: String?) -> IssuanceCredentialPreview {
        IssuanceCredentialPreview(
            configurationID: configurationId,
            format: format,
            display: .init(
                name: name,
                logoURI: logoUri.flatMap(URL.init(string:))?.absoluteString,
                logoAltText: logoAltText,
                description: descriptionText,
                backgroundColor: backgroundColor,
                backgroundImageURI: backgroundImageUri.flatMap(URL.init(string:))?.absoluteString,
                textColor: textColor
            ),
            vct: vct,
            doctype: doctype,
            metadataJSON: metadataJSON
        )
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceTransactionCode {
    func toSwiftIssuanceTransactionCode() -> IssuanceTransactionCode {
        IssuanceTransactionCode(
            inputMode: inputMode,
            length: length.map { Int($0.int32Value) },
            descriptionText: descriptionText
        )
    }
}

extension Waltid_openid4vc_walletWalletIssuanceReceipt {
    func toSwiftReceipt() throws -> IssuanceReceipt {
        func delivery(_ value: String) throws -> DeferredIssuanceID {
            guard let id = DeferredIssuanceID(rawValue: value) else {
                throw WalletError.internalFailure("Wallet core returned an invalid deferred reference")
            }
            return id
        }
        let step: IssuanceReceipt.Stage
        switch stage {
        case .token: step = .token
        case .credential: step = .credential
        case .collection: step = .collection
        case .storage: step = .storage
        }
        let result: IssuanceReceipt.Status
        switch status {
        case .unconfirmed: result = .unconfirmed
        case .failed: result = .failed
        case .pending: result = .pending
        case .stored: result = .stored
        }
        return try IssuanceReceipt(deliveryID: deliveryId.map(delivery), stage: step, status: result,
            storedCredentialIDs: storedCredentialIds, pendingDeliveryIDs: pendingDeliveryIds.map(delivery))
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceContinuationStatus {
    func toSwift() -> IssuanceContinuationStatus {
        switch self {
        case .awaitingIssuer: return .awaitingIssuer
        case .awaitingLocalSave: return .awaitingLocalSave
        case .remoteOutcomeUncertain: return .remoteOutcomeUncertain
        case .storageOutcomeUncertain: return .storageOutcomeUncertain
        case .unresolved: return .unresolved
        }
    }
}

private extension Waltid_openid4vc_walletCredentialIssuanceFailure {
    func toSwiftTargetFailure() throws -> IssuanceTargetFailure {
        let stage: IssuanceFailureStage
        switch self.stage {
        case .proof: stage = .proof
        case .request: stage = .request
        case .response: stage = .response
        case .storage: stage = .storage
        case .observer: stage = .observer
        }
        return IssuanceTargetFailure(
            target: IssuanceCredentialTarget(configurationID: target.credentialConfigurationId, credentialIdentifier: target.credentialIdentifier),
            stage: stage,
            notAttempted: try requiredBridgeArray(notAttempted, of: Waltid_openid4vci_walletCredentialIssuanceTarget.self).map {
                IssuanceCredentialTarget(configurationID: $0.credentialConfigurationId, credentialIdentifier: $0.credentialIdentifier)
            })
    }
}

extension Waltid_openid4vc_walletIssuanceBindingFailure {
    func toSwiftBindingFailure() -> IssuanceBindingFailure {
        let correction: IssuanceBindingFailureReason
        switch reason {
        case .missingDid: correction = .missingDID
        case .incompatibleHolder: correction = .incompatibleHolder
        case .unsupportedBinding: correction = .unsupportedBinding
        }
        return IssuanceBindingFailure(reason: correction, selectionIndex: Int(selectionIndex),
                                      holderIndex: holderIndex?.intValue)
    }
}

private extension Waltid_openid4vc_walletWalletIssuanceErrorCode {
    func toSwiftIssuanceErrorCode() -> IssuanceErrorCode {
        switch self {
        case .invalidSession: return .invalidSession
        case .invalidCallback: return .invalidCallback
        case .invalidInput: return .invalidInput
        case .authorizationFailed: return .authorizationFailed
        case .issuerMetadata: return .issuerMetadata
        case .issuerNotTrusted: return .issuerNotTrusted
        case .issuerTrustUnavailable: return .issuerTrustUnavailable
        case .issuerResponse: return .issuerResponse
        case .network: return .network
        case .remoteOutcomeUncertain: return .remoteOutcomeUncertain
        case .storageOutcomeUncertain: return .storageOutcomeUncertain
        case .crypto: return .crypto
        case .storage: return .storage
        case .protocol: return .protocol
        case .walletUnitRevoked: return .walletUnitRevoked
        }
    }
}
#endif
