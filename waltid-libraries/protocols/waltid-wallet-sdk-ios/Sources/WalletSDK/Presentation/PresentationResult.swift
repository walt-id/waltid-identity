import Foundation

/// Next action after approval or refusal. If cancellation or process death interrupts a direct
/// post, check with the verifier before attempting another disclosure.
///
/// See [delivery and recovery](https://docs.walt.id/community-stack/mobile-wallet/present-credentials#deliver-the-result) and [OpenID4VP response delivery](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-8.2).
public enum PresentationResult: Equatable, Sendable, CustomStringConvertible {
    /// Open the reviewed URL once, unchanged, after checking app policy. Hand off before the
    /// deadline, or immediately when the request supplied none. The URL can contain credentials.
    case openURL(URL, deliverBefore: Date? = nil)

    /// Submit this sensitive HTML once in an isolated browser without an app scripting bridge.
    /// Submit before the deadline, or immediately when the request supplied none.
    case submitForm(html: String, deliverBefore: Date? = nil)

    /// The endpoint acknowledged the approval or refusal with HTTP 200 and a JSON object.
    /// Check app policy before opening a continuation. Confirm verification separately.
    case acknowledged(verifierResponseJSON: String, redirectURL: URL? = nil)

    /// The endpoint returned an HTTP error and may already hold the disclosed data.
    /// The optional JSON error object can contain sensitive information.
    case httpError(statusCode: Int, verifierResponseJSON: String?)

    /// Delivery was attempted without a valid acknowledgement. Even a 2xx reply can be malformed.
    /// Check with the verifier before retrying. A missing status means no usable HTTP status arrived.
    case unconfirmed(statusCode: Int?)

    /// Diagnostic description without URLs, forms, verifier replies or identifiers.
    public var description: String {
        switch self {
        case .openURL: return "openURL"
        case .submitForm: return "submitForm"
        case .acknowledged: return "acknowledged"
        case .httpError: return "httpError"
        case .unconfirmed: return "unconfirmed"
        }
    }
}
