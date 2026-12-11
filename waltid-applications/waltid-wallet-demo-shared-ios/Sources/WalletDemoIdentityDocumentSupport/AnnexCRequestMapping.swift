import Foundation

/// Extracts the encrypted ISO 18013-7 response bytes from the wallet's response JSON.
///
/// Apple wants raw sealed bytes, whereas the wallet core returns the Annex C JSON envelope whose
/// `response` member is base64url-encoded.
///
/// - Throws: ``IdentityDocumentSupportFailure/invalidResponseEncoding`` if the envelope is missing
///   the member or it is not base64url.
public func encryptedResponseData(fromResponseJSON json: String) throws -> Data {
    let envelope = (try? JSONSerialization.jsonObject(with: Data(json.utf8))) as? [String: Any]
    guard let encoded = envelope?["response"] as? String,
          let sealed = Data(base64URLEncoded: encoded) else {
        throw IdentityDocumentSupportFailure.invalidResponseEncoding
    }
    return sealed
}

/// Raw post-consent Annex C request Apple releases once the user has agreed to share.
public struct RawAnnexCRequest: Decodable, Equatable, Sendable {
    /// Base64url-encoded ISO 18013-5 `DeviceRequest`.
    public let deviceRequest: String
    /// Base64url-encoded `DCAPIEncryptionInfo` naming the reader's HPKE recipient key.
    public let encryptionInfo: String

    /// Decodes a raw request from the bytes Apple hands to `sendResponse`.
    public init(data: Data) throws {
        self = try JSONDecoder().decode(Self.self, from: data)
    }
}

extension Data {
    /// Decodes unpadded base64url, the encoding every Annex C field uses.
    public init?(base64URLEncoded value: String) {
        var normalized = value.replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        normalized.append(String(repeating: "=", count: (4 - normalized.count % 4) % 4))
        self.init(base64Encoded: normalized)
    }
}
