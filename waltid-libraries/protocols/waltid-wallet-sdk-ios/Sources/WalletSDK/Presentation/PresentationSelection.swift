import Foundation

/// Card and claim choices for review. Submit the wallet-issued review after the holder confirms it.
public struct PresentationSelection: Equatable, Sendable {
    /// Credential options selected by the holder.
    public let credentials: [PresentationCredentialSelection]
    /// Optional claims to disclose. Nil uses request-matched defaults. An empty array selects no optional claims and must still satisfy a complete alternative.
    public let disclosures: [PresentationDisclosureSelection]?

    /// Captures the holder's selection for a particular presentation preview.
    /// - Parameters:
    ///   - credentials: Selected credential options from this preview.
    ///   - disclosures: Selected claims, or nil for the request-matched defaults.
    public init(credentials: [PresentationCredentialSelection], disclosures: [PresentationDisclosureSelection]? = nil) {
        self.credentials = credentials
        self.disclosures = disclosures
    }
}

/// A wallet credential that satisfies one presentation credential query.
public struct PresentationCredentialOption: Equatable, Identifiable, Sendable {
    /// Stable UI identifier made from query and credential IDs.
    public var id: String { selection.id }

    /// Selection value to pass back when this option is shared.
    public var selection: PresentationCredentialSelection {
        PresentationCredentialSelection(queryID: queryID, credentialID: credential.id)
    }

    /// DCQL credential query identifier.
    public let queryID: String

    /// Card metadata for the match. Use the reviewed claims for consent.
    public let credential: CredentialSummary

    /// Whether the DCQL credential query allows sharing multiple matching credentials.
    public let multiple: Bool

    /// Claims available for review.
    public let disclosures: [PresentationDisclosure]

    /// Complete alternatives of optional disclosure path tokens, in verifier preference order.
    /// Choose one inner array for this card. An empty inner array permits required disclosures alone.
    /// An empty outer array means there are no grouped alternatives, as in Annex C.
    /// Review the resulting claims before consent. A token can also reveal other values.
    public let disclosureChoices: [[String]]

    /// Creates the review option for one credential that matches the query.
    /// - Parameters:
    ///   - queryID: Non-blank identifier of the matched credential query.
    ///   - credential: Wallet credential with its display data and stored metadata.
    ///   - multiple: Whether the query accepts more than one credential.
    ///   - disclosures: Claims available to review for this match.
    ///   - disclosureChoices: Complete alternatives of optional path tokens, if constrained.
    public init(queryID: String, credential: CredentialSummary, multiple: Bool = false,
                disclosures: [PresentationDisclosure] = [], disclosureChoices: [[String]] = []) throws {
        guard isPresentationIdentifierNonBlank(queryID) else { throw WalletError.invalidInput("A credential query ID is required") }
        self.queryID = queryID
        self.credential = credential
        self.multiple = multiple
        self.disclosureChoices = disclosureChoices
        self.disclosures = disclosures
    }
}

/// A selected presentation credential option.
public struct PresentationCredentialSelection: Equatable, Hashable, Identifiable, Sendable {
    /// Stable UI identifier made from query and credential IDs.
    public var id: String { "\(queryID.count):\(queryID)\(credentialID.count):\(credentialID)" }

    /// DCQL credential query identifier.
    public let queryID: String

    /// Wallet-local credential identifier.
    public let credentialID: String

    /// Creates a selected presentation credential option.
    ///
    /// - Parameters:
    ///   - queryID: DCQL credential query identifier from the preview option.
    ///   - credentialID: Wallet-local credential identifier from the preview option.
    public init(queryID: String, credentialID: String) {
        self.queryID = queryID
        self.credentialID = credentialID
    }
}

/// A selected selectively disclosable presentation claim.
public struct PresentationDisclosureSelection: Equatable, Hashable, Identifiable, Sendable {
    /// Stable UI identifier made from query, credential, and disclosure path.
    public var id: String { "\(queryID.count):\(queryID)\(credentialID.count):\(credentialID)\(path.count):\(path)" }

    /// DCQL credential query identifier.
    public let queryID: String

    /// Wallet-local credential identifier.
    public let credentialID: String

    /// Opaque disclosure path token from ``PresentationDisclosure/path``.
    public let path: String

    /// Creates a selected presentation disclosure.
    ///
    /// - Parameters:
    ///   - queryID: DCQL credential query identifier from the preview option.
    ///   - credentialID: Wallet-local credential identifier from the preview option.
    ///   - path: Opaque disclosure path token from the preview disclosure.
    public init(queryID: String, credentialID: String, path: String) {
        self.queryID = queryID
        self.credentialID = credentialID
        self.path = path
    }
}

/// Inclusion of a claim in this particular presentation.
public enum DisclosureDisposition: Equatable, Sendable {
    /// Cleartext shared with the credential outside the requested claims.
    case additionalCleartext
    /// A required claim carried in cleartext.
    case requiredCleartext
    /// An optional requested claim carried in cleartext.
    case optionalCleartext
    /// A selectively disclosable claim included by the accepted request.
    case requiredSelective
    /// The format supports selective disclosure, but this optional claim has no independent toggle.
    case fixedSelective
    /// An optional claim subject to ``PresentationCredentialOption/disclosureChoices``.
    case selectable

    /// Whether the credential format supports selective disclosure of this claim.
    public var selectivelyDisclosable: Bool { self == .requiredSelective || self == .fixedSelective || self == .selectable }
    /// Whether the accepted request requires the claim.
    public var required: Bool { self == .requiredCleartext || self == .requiredSelective }
    /// Whether this claim participates in a choice. Check ``PresentationCredentialOption/disclosureChoices``.
    public var selectable: Bool { self == .selectable }
    /// Whether the verifier requested the claim.
    public var requested: Bool { self != .additionalCleartext }
}

/// Credential value that may be shared.
public struct PresentationDisclosure: Equatable, Identifiable, Sendable {
    /// Stable display identifier.
    public var id: String { path }

    /// For OpenID4VP, pass this opaque claim path token back unchanged.
    /// For Annex C this is a JSON array of two strings, the namespace and element identifier.
    public let path: String

    /// Claim name when known.
    public let name: String?

    /// Raw claim value encoded as JSON.
    public let valueJSON: String

    /// Human-readable value when trivially available.
    public let displayValue: String?

    /// Annex C reader's stated retention intent. For OpenID4VP use the reviewed claim locations.
    public let intentToRetain: Bool?

    /// The inclusion state for this claim in the current presentation.
    public let disposition: DisclosureDisposition
    /// Whether the credential format supports selective disclosure of this claim.
    public var selectivelyDisclosable: Bool { disposition.selectivelyDisclosable }
    /// Whether the accepted request requires the claim.
    public var required: Bool { disposition.required }
    /// Whether this claim participates in a choice. Check ``PresentationCredentialOption/disclosureChoices``.
    public var selectable: Bool { disposition.selectable }
    /// Whether the verifier requested the claim.
    public var requested: Bool { disposition.requested }

    /// Creates the display value and inclusion rules for a reviewed claim.
    /// - Parameters:
    ///   - path: Opaque claim path supplied by the wallet.
    ///   - valueJSON: Claim value encoded as JSON.
    ///   - disposition: Inclusion state for this matched request.
    ///   - name: Optional name suitable for display.
    ///   - displayValue: Optional human-readable representation.
    ///   - intentToRetain: Reader's stated intent for this Annex C element, if available.
    public init(
        path: String, valueJSON: String, disposition: DisclosureDisposition,
        name: String? = nil, displayValue: String? = nil, intentToRetain: Bool? = nil
    ) {
        self.path = path
        self.name = name
        self.valueJSON = valueJSON
        self.displayValue = displayValue
        self.intentToRetain = intentToRetain
        self.disposition = disposition
    }
}

func isPresentationIdentifierNonBlank(_ value: String) -> Bool {
    !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
}
