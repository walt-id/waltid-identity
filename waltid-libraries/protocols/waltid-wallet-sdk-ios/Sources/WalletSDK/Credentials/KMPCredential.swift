import Foundation
#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

extension WalletCore.CredentialSummary {
    func toSwiftSummary() -> CredentialSummary {
        CredentialSummary(id: id, format: format, issuer: issuer, subject: subject, label: label,
                          addedAt: addedAt.flatMap(parseWalletISO8601Date), typeMetadataJSON: typeMetadataJson,
                          metadataJSON: metadataJson)
    }
}

extension WalletBridgeCredentialRead {
    func toSwiftCredential() throws -> Credential {
        // Advisory decoding cannot remove an otherwise readable credential. The status snapshot /
        // stream still reports invalid status data explicitly; nil is never a clear assessment.
        try credential.toSwiftCredential(status: try? decodeCredentialStatus(CredentialStatus.self, json: statusJson))
    }
}

extension WalletCore.WalletCredential {
    func toSwiftCredential(status: CredentialStatus? = nil) throws -> Credential {
        Credential(
            id: id,
            format: format,
            credentialDataJSON: try requiredCredentialDataJSON(credentialDataJson),
            issuer: issuer,
            subject: subject,
            label: label,
            addedAt: addedAt.flatMap(parseWalletISO8601Date),
            metadataJSON: metadataJson,
            status: status
        )
    }
}

/// Offline display hints selected by ``CredentialSummary/display(preferredLocales:)``.
public struct CredentialCard: Equatable, Sendable {
    /// Localized name, humanized type, stored label or format, in that order.
    public let title: String
    /// Unverified issuer branding. Fall back to the row's issuer identifier if needed.
    public let issuer: MetadataDisplay?
    /// Suggested styling. Artwork links must have an HTTPS prefix. The SDK does not fetch them here.
    public let credential: MetadataDisplay?
}

/// An advertised claim description. Match the entire path to an actual value before showing its label.
public struct CredentialClaimLabel: Equatable, Sendable {
    /// OpenID4VCI path as a JSON array. Preserve string keys, integer indexes or map keys, and null wildcards.
    public let pathJSON: String
    /// Selected display name, or nil when the host should supply a fallback.
    public let name: String?
    /// Whether the issuer advertised the claim as required, or nil when unspecified.
    public let mandatory: Bool?
}

extension CredentialSummary {
    /// Builds a card offline. Missing or malformed hints fall back to the type, stored label or format.
    /// Artwork remains untrusted and requires an app loading policy.
    /// - Parameter preferredLocales: Language tags in preference order. Lookup shortens each tag,
    ///   then falls back to an untagged entry or the first entry.
    public func display(preferredLocales: [String] = []) -> CredentialCard {
        let card = coreSummary.display(preferredLocales: preferredLocales)
        return CredentialCard(title: card.title, issuer: card.issuer?.toSwiftMetadataDisplay(),
                              credential: card.credential?.toSwiftMetadataDisplay())
    }

    /// Selects claim descriptions in metadata order. Labels alone cannot establish presence or disclosure.
    /// - Parameter preferredLocales: Language tags matched as in ``display(preferredLocales:)``.
    /// - Returns: An empty list for missing, malformed or conflicting definitions and unknown formats.
    public func claimLabels(preferredLocales: [String] = []) -> [CredentialClaimLabel] {
        coreSummary.claimLabels(preferredLocales: preferredLocales).map {
            CredentialClaimLabel(pathJSON: $0.pathJson, name: $0.name, mandatory: $0.mandatory?.boolValue)
        }
    }

    private var coreSummary: WalletCore.CredentialSummary {
        WalletCore.CredentialSummary(id: id, format: format, issuer: issuer, subject: subject, label: label,
                                     addedAt: nil, typeMetadataJson: typeMetadataJSON, metadataJson: metadataJSON)
    }
}
#endif
