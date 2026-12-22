import Foundation

/// Input used to start either OpenID4VCI issuance grant.
public struct IssuanceRequest: Equatable, Sendable, CustomStringConvertible {
    /// Printable form for diagnostics that omits the credential offer.
    public var description: String { "IssuanceRequest(<redacted>)" }

    /// OpenID4VCI offer URL. For an inline JSON offer, encode it once as the `credential_offer`
    /// query value. See the [inline offer example](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials#configure-browser-returns).
    /// Treat the whole URL as a secret. It can contain a grant.
    public let offer: URL

    /// Key for DPoP and default credential proofs. Omit it to use the active signing identity's key.
    public let keyID: String?

    /// Holder DID matching the proof key. Automatic selection of the active identity's DID requires
    /// ``SigningIdentityConfiguration/enableHolderDid``. Supply a matching DID for a different key
    /// when the issuer requires one. SD-JWT VC and mdoc prefer direct key binding when available.
    public let did: String?
    /// Minimum policy for the OAuth key and every credential proof, rechecked on resume.
    /// Restricted requests require the active managed identity for all targets. The wallet cannot
    /// establish equivalent protection for separate keys or generated copies.
    public let keyPolicy: SigningIdentityKeyPolicy

    /// Creates an issuance request.
    ///
    /// - Parameters:
    ///   - offer: Credential-offer URL to resolve.
    ///   - keyID: Optional identifier of the selected holder key.
    ///   - did: Optional holder DID URL identifying the selected key.
    ///   - keyPolicy: Minimum protection for the selected identity and every proof holder.
    public init(
        offer: URL,
        keyID: String? = nil,
        did: String? = nil,
        keyPolicy: SigningIdentityKeyPolicy = .generalPurpose
    ) {
        self.offer = offer
        self.keyID = keyID
        self.did = did
        self.keyPolicy = keyPolicy
    }
}

/// OAuth registration used by the app when starting issuance.
public struct IssuanceClientRegistration: Equatable, Sendable {
    /// Registered OAuth client identifier.
    public let clientID: String
    /// Exact callback URI registered with the authorization server.
    public let redirectURI: URL
    /// Exact server identifier for a redirect registered exclusively to that server. The wallet
    /// checks it against discovery before launch. Leave nil for a shared redirect, which requires
    /// a matching `iss` on every reply. A dedicated redirect also requires `iss` when advertised
    /// and checks it whenever present.
    public let dedicatedAuthorizationServer: String?

    /// Creates an application-owned registration.
    /// - Parameters:
    ///   - clientID: Identifier of the registered OAuth client.
    ///   - redirectURI: Registered callback URI handled by the app.
    ///   - dedicatedAuthorizationServer: The only server registered for this redirect, or nil for shared callbacks.
    public init(clientID: String, redirectURI: URL, dedicatedAuthorizationServer: String? = nil) {
        self.clientID = clientID
        self.redirectURI = redirectURI
        self.dedicatedAuthorizationServer = dedicatedAuthorizationServer
    }
}
