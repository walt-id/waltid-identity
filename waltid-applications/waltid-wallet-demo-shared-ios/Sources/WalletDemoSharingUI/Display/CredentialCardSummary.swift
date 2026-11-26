import Foundation
import WalletSDK

public struct CredentialCardItem: Identifiable {
    public let id: String
    public let summary: CredentialCardSummary

    public init(id: String, summary: CredentialCardSummary) {
        self.id = id
        self.summary = summary
    }
}

public struct CredentialCardSummary {
    public let title: String
    public let issuer: String
    public let backgroundColor: String?
    public let backgroundImageURI: String?
    public let textColor: String?
    public let logoURI: String?
    public let logoAltText: String?

    public init(
        title: String,
        issuer: String = "",
        backgroundColor: String? = nil,
        backgroundImageURI: String? = nil,
        textColor: String? = nil,
        logoURI: String? = nil,
        logoAltText: String? = nil
    ) {
        self.title = title
        self.issuer = issuer
        self.backgroundColor = backgroundColor
        self.backgroundImageURI = backgroundImageURI
        self.textColor = textColor
        self.logoURI = logoURI
        self.logoAltText = logoAltText
    }

    public static func offered(from credential: IssuanceCredentialPreview, issuer: String = "") -> CredentialCardSummary {
        CredentialCardSummary(
            title: CredentialTitles.displayName(
                format: credential.format,
                credentialDataJSON: credential.typePayloadJSON,
                displayName: credential.display.name,
                fallback: credential.format
            ),
            issuer: issuer,
            backgroundColor: credential.display.backgroundColor,
            backgroundImageURI: credential.display.backgroundImageURI,
            textColor: credential.display.textColor,
            logoURI: credential.display.logoURI,
            logoAltText: credential.display.logoAltText
        )
    }

    /// The list card uses issuer artwork and a title; personal claim groups stay unopened.
    public static func stored(from credential: Credential) -> CredentialCardSummary {
        stored(format: credential.format, label: credential.label, typeMetadataJSON: credential.credentialDataJSON, metadataJSON: credential.metadataJSON)
    }

    public static func stored(from summary: CredentialSummary, includeIssuer: Bool = false) -> CredentialCardSummary {
        let issuer = includeIssuer ? issuerName(
            StoredCredentialMetadataParser.issuerDisplay(from: summary.metadataJSON, preferredLocales: Locale.preferredLanguages)?.name,
            fallback: summary.issuer
        ) : ""
        return stored(format: summary.format, label: summary.label, typeMetadataJSON: summary.typeMetadataJSON,
                      metadataJSON: summary.metadataJSON, issuer: issuer)
    }

    private static func stored(format: String, label: String?, typeMetadataJSON: String, metadataJSON: String?,
                               issuer: String = "") -> CredentialCardSummary {
        let display = StoredCredentialMetadataParser.credentialDisplay(
            from: metadataJSON, preferredLocales: Locale.preferredLanguages
        )
        return CredentialCardSummary(
            title: CredentialTitles.displayName(
                format: format,
                credentialDataJSON: typeMetadataJSON,
                displayName: display?.name,
                fallback: label ?? format
            ),
            issuer: issuer,
            backgroundColor: display?.backgroundColor,
            backgroundImageURI: display?.backgroundImageURI,
            textColor: display?.textColor,
            logoURI: display?.logoURI,
            logoAltText: display?.logoAltText
        )
    }
}

extension CredentialDetails {
    public var cardSummary: CredentialCardSummary {
        CredentialCardSummary(
            title: cardTitle,
            issuer: issuerName(issuerDisplay?.name, fallback: issuer),
            backgroundColor: credentialDisplay?.backgroundColor,
            backgroundImageURI: credentialDisplay?.backgroundImageURI,
            textColor: credentialDisplay?.textColor,
            logoURI: credentialDisplay?.logoURI,
            logoAltText: credentialDisplay?.logoAltText
        )
    }
}

private func issuerName(_ name: String?, fallback: String?) -> String {
    name?.trimmingCharacters(in: .whitespacesAndNewlines).nonEmpty
        ?? fallback?.trimmingCharacters(in: .whitespacesAndNewlines).nonEmpty
        ?? CredentialDisplayText.unknown
}

private extension String {
    var nonEmpty: String? { isEmpty ? nil : self }
}
