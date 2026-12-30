import CryptoKit
import Foundation
import Security

/// Only the public key leaves the device for certification by a test reader CA.
enum DemoReaderKey {
    enum Failure: Error { case unavailable }

    static func load() throws -> SecKey {
        let tag = Data("id.walt.verifierdemo.reader".utf8)
        let query: [CFString: Any] = [
            kSecClass: kSecClassKey, kSecAttrApplicationTag: tag,
            kSecAttrKeyClass: kSecAttrKeyClassPrivate, kSecReturnRef: true
        ]
        var result: CFTypeRef?
        switch SecItemCopyMatching(query as CFDictionary, &result) {
        case errSecSuccess: return result as! SecKey
        case errSecItemNotFound: break
        default: throw Failure.unavailable
        }
        var attributes: [CFString: Any] = [
            kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom, kSecAttrKeySizeInBits: 256,
            kSecPrivateKeyAttrs: [
                kSecAttrIsPermanent: true, kSecAttrApplicationTag: tag,
                kSecAttrAccessible: kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            ] as [CFString: Any]
        ]
        #if !targetEnvironment(simulator)
        attributes[kSecAttrTokenID] = kSecAttrTokenIDSecureEnclave
        #endif
        guard let key = SecKeyCreateRandomKey(attributes as CFDictionary, nil) else { throw Failure.unavailable }
        return key
    }

    /// The Kotlin reader expects the fixed-width ES256 signature, including leading zeroes.
    static func sign(_ message: Data) throws -> Data {
        guard let signature = SecKeyCreateSignature(
            try load(), .ecdsaSignatureMessageX962SHA256, message as CFData, nil
        ) else { throw Failure.unavailable }
        return try P256.Signing.ECDSASignature(derRepresentation: signature as Data).rawRepresentation
    }

    static func publicPEM() throws -> String {
        guard let key = SecKeyCopyPublicKey(try load()),
              let data = SecKeyCopyExternalRepresentation(key, nil) else { throw Failure.unavailable }
        return try P256.Signing.PublicKey(x963Representation: data as Data).pemRepresentation
    }
}

func demoIssuerRoot() -> String? {
    var roots = [String]()
    for name in ["oss-issuer2-test-iaca", "issuer2-demo-mdl-root-ca", "portal2-demo-iacas", "sandbox-test-ca"] {
        guard let url = Bundle.main.url(forResource: name, withExtension: "pem"),
              let pem = try? String(contentsOf: url, encoding: .utf8) else { return nil }
        roots.append(pem)
    }
    return roots.joined(separator: "\n")
}
