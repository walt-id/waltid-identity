import XCTest
import WalletDemoIdentityDocumentSupport
import WalletSDK

final class IdentityDocumentProviderMappingTests: XCTestCase {
    func testSealedResponseBytesAreDecodedFromTheAnnexCEnvelope() throws {
        let sealed = Data([0xDE, 0xAD, 0xBE, 0xEF, 0xFA])
        let encoded = sealed.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")

        XCTAssertEqual(try encryptedResponseData(fromResponseJSON: #"{"response":"\#(encoded)"}"#), sealed)
    }

    func testResponseWithoutTheEnvelopeMemberIsRejected() {
        XCTAssertThrowsError(try encryptedResponseData(fromResponseJSON: #"{"vp_token":"x"}"#)) { error in
            XCTAssertEqual(error as? IdentityDocumentSupportFailure, .invalidResponseEncoding)
        }
    }

    func testNonBase64URLResponseIsRejected() {
        XCTAssertThrowsError(try encryptedResponseData(fromResponseJSON: #"{"response":"not base64!"}"#)) { error in
            XCTAssertEqual(error as? IdentityDocumentSupportFailure, .invalidResponseEncoding)
        }
    }

    func testTheTwoDemosDoNotShareACrossProcessNamespace() {
        let native = IdentityDocumentNamespace.nativeDemo
        let compose = IdentityDocumentNamespace.composeDemo

        XCTAssertNotEqual(native.appGroupIdentifier, compose.appGroupIdentifier)
        XCTAssertNotEqual(native.keychainAccessGroupSuffix, compose.keychainAccessGroupSuffix)
        XCTAssertEqual(
            native.supportedDocumentTypes,
            compose.supportedDocumentTypes,
            "Both demos issue the same credentials, so they must advertise the same doctypes"
        )
        XCTAssertFalse(
            native.supportedDocumentTypes.contains("org.iso.23220.photoid.1"),
            "Photo ID is not issued by the demo and must not be advertised"
        )
    }

    func testTheHostAppResolvesItsSharedKeychainGroupFromTheBuild() throws {
        // Proves INFOPLIST_KEY_WALTKeychainAccessGroup reached the built app: without it, the wallet
        // silently writes its signing key to a group the extension cannot read.
        let resolved = try XCTUnwrap(
            IdentityDocumentNamespace.nativeDemo.keychainAccessGroup,
            "The app bundle is missing \(IdentityDocumentNamespace.keychainAccessGroupInfoKey)"
        )

        XCTAssertTrue(
            resolved.hasSuffix(IdentityDocumentNamespace.nativeDemo.keychainAccessGroupSuffix),
            "Expected the build to expand AppIdentifierPrefix ahead of the shared suffix, got \(resolved)"
        )
        XCTAssertNotEqual(
            resolved,
            IdentityDocumentNamespace.nativeDemo.keychainAccessGroupSuffix,
            "AppIdentifierPrefix was not expanded, so the group is not the one the entitlement grants"
        )
    }
}
