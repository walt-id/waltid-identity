import Foundation
import XCTest
@testable import WalletSDK
#if canImport(WalletCore) && os(iOS)
import WalletCore
#endif

final class CredentialStatusTests: XCTestCase {
#if canImport(WalletCore) && os(iOS)
    func testStoredDisplayUsesSharedLanguageAndPathRulesWithoutDetailReads() throws {
        let row = WalletSDK.CredentialSummary(id: "one", format: "jwt_vc_json", metadataJSON: #"""
        {
            "issuerDisplay":[{"name":"Default"},{"name":"Amt","locale":"de"}],
            "credentialDisplay":[{"name":"Karte","locale":"de","logo":{"uri":"file:///private","alt_text":"Wappen"}},
                {"name":"Card","logo":{"uri":"https://issuer.example/logo"}}],
            "credentialClaims":[{"path":["home","name"],"display":[{"name":"Home"}]},
                {"path":["work",null,"name"],"mandatory":true,"display":[{"name":"Dienst","locale":"de"}]}]
        }
        """#)
        let locales = ["de_AT", "en"]
        let card = row.display(preferredLocales: locales)
        XCTAssertEqual(card.title, "Karte")
        XCTAssertEqual(card.issuer?.name, "Amt")
        XCTAssertNil(card.credential?.logoURI)
        XCTAssertEqual(row.display().credential?.logoURI, "https://issuer.example/logo")
        let labels = row.claimLabels(preferredLocales: locales)
        XCTAssertEqual(labels.map(\.pathJSON), [#"["home","name"]"#, #"["work",null,"name"]"#])
        XCTAssertEqual(labels.map(\.name), ["Home", "Dienst"])
        XCTAssertEqual(labels.last?.mandatory, true)
    }

    func testUnreadableAdvisoryCannotHideAReadableCredentialAtTheActualBridgeBoundary() throws {
        let stored = WalletCore.WalletCredential(
            id: "identity",
            format: "dc+sd-jwt",
            credentialDataJson: #"{"name":"Example"}"#,
            issuer: "https://issuer.example",
            subject: nil,
            label: "Resident card",
            addedAt: nil,
            metadataJson: nil
        )
        let value = try WalletBridgeCredentialRead(credential: stored, statusJson: #"{"status":"future-wire-shape"}"#).toSwiftCredential()
        XCTAssertEqual(value.id, "identity")
        XCTAssertEqual(value.label, "Resident card")
        XCTAssertEqual(value.credentialDataJSON, #"{"name":"Example"}"#)
        XCTAssertNil(value.status, "Unreadable data must not invent no-reference or clear evidence")
        XCTAssertThrowsError(try decodeCredentialStatusSnapshot(#"{"status":"future-wire-shape"}"#))
    }
#endif
    func testSnapshotPreservesStoreCoverageTypedPreviousEvidenceAndNanosecondDates() throws {
        let snapshot = try decodeCredentialStatusSnapshot(Self.snapshot)
        let record = try XCTUnwrap(snapshot.credentials.first)
        XCTAssertEqual(record.storeIndex, 2)
        XCTAssertEqual(record.credentialID, "identity")
        XCTAssertEqual(snapshot.refreshingCredentialIDs, ["identity"])
        XCTAssertEqual(record.value.presentation.issue, .revoked)
        XCTAssertEqual(record.value.presentation.freshness, .stale)
        XCTAssertEqual(record.value.presentation.coverage, .partial)
        XCTAssertTrue(record.value.presentation.lastKnown)
        XCTAssertEqual(record.value.presentation.references.first?.result, .revoked)
        XCTAssertEqual(record.value.presentation.references.first?.freshness, .stale)
        guard case let .bitstring(referenceID, purpose, .failed(_, cause, previous)) =
            try XCTUnwrap(record.value.status.entries.first) else {
            return XCTFail("The protocol owner and typed previous observation must survive the bridge")
        }
        XCTAssertEqual(referenceID, "reference-1")
        XCTAssertEqual(purpose.known, .revocation)
        XCTAssertEqual(cause, .reason(.timeout))
        XCTAssertEqual(previous?.value, 1)
        XCTAssertLessThan(try XCTUnwrap(previous?.checkedAt), snapshot.evaluatedAt)
        XCTAssertTrue(record.value.status.hasCheckError)
    }

    func testSnapshotRetainsTheVersionNeededToAcknowledgeAPendingNotice() throws {
        var payload = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(Self.snapshot.utf8)) as? [String: Any])
        XCTAssertTrue(try decodeCredentialStatusSnapshot(Self.snapshot).pendingNotices.isEmpty)
        payload["pendingNotices"] = [[
            "reference": ["storeIndex": 2, "credentialId": "identity"],
            "version": "notice-42", "kind": "REVOKED",
            "checkedAt": "2026-11-12T09:00:00Z", "historical": true
        ]]
        let json = try XCTUnwrap(String(data: JSONSerialization.data(withJSONObject: payload), encoding: .utf8))
        let snapshot = try decodeCredentialStatusSnapshot(json)
        XCTAssertEqual(snapshot.pendingNotices, [PendingCredentialStatusNotice(
            credentialID: "identity", version: "notice-42", kind: .revoked,
            checkedAt: try XCTUnwrap(ISO8601DateFormatter().date(from: "2026-11-12T09:00:00Z")), historical: true
        )])
    }

    func testFuturePresentationCodesRemainConservativeWithoutChangingTheProducerRevision() throws {
        let future = Self.snapshot.replacingOccurrences(of: #""kind":"REVOKED""#, with: #""kind":"FUTURE_STATUS""#)
            .replacingOccurrences(of: #""issue":"REVOKED""#, with: #""issue":"FUTURE_ISSUE""#)
        let value = try XCTUnwrap(decodeCredentialStatusSnapshot(future).credentials.first?.value)
        XCTAssertEqual(value.presentation.kind, .unknown)
        XCTAssertEqual(value.presentation.issue, .unknown)
        XCTAssertNotEqual(value.presentation.issue, .none)
        XCTAssertEqual(value.presentation.advisoryRevision, "opaque-shared-revision-1")
    }

    func testConsentRevisionIsOpaqueAndRequiredRatherThanRecomputedBySwift() throws {
        let original = try XCTUnwrap(decodeCredentialStatusSnapshot(Self.snapshot).credentials.first?.value.presentation)
        XCTAssertEqual(original.advisoryRevision, "opaque-shared-revision-1")
        let later = Self.snapshot.replacingOccurrences(of: "2026-11-12T09:00:00Z", with: "2026-11-12T09:05:00Z")
        let updated = try XCTUnwrap(decodeCredentialStatusSnapshot(later).credentials.first?.value.presentation)
        XCTAssertEqual(original.advisoryRevision, updated.advisoryRevision)
        let revised = Self.snapshot.replacingOccurrences(of: "opaque-shared-revision-1", with: "opaque-shared-revision-2")
        XCTAssertEqual(try decodeCredentialStatusSnapshot(revised).credentials.first?.value.presentation.advisoryRevision,
            "opaque-shared-revision-2")
        for invalid in [Self.snapshot.replacingOccurrences(of: #""advisoryRevision":"opaque-shared-revision-1","#, with: ""),
                        Self.snapshot.replacingOccurrences(of: "opaque-shared-revision-1", with: "")] {
            XCTAssertThrowsError(try decodeCredentialStatusSnapshot(invalid))
        }
    }

    func testSnapshotRejectsDuplicateScopedRecordsWhileKeepingDifferentStoresDistinct() throws {
        var root = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(Self.snapshot.utf8)) as? [String: Any])
        let record = try XCTUnwrap((root["credentials"] as? [[String: Any]])?.first)
        root["credentials"] = [record, record]
        let duplicate = try XCTUnwrap(String(data: JSONSerialization.data(withJSONObject: root), encoding: .utf8))
        XCTAssertThrowsError(try decodeCredentialStatusSnapshot(duplicate))

        var otherStore = record
        otherStore["reference"] = ["storeIndex": 3, "credentialId": "identity"]
        root["credentials"] = [record, otherStore]
        let distinct = try XCTUnwrap(String(data: JSONSerialization.data(withJSONObject: root), encoding: .utf8))
        let snapshot = try decodeCredentialStatusSnapshot(distinct)
        XCTAssertEqual(snapshot.credentials.map(\.storeIndex), [2, 3])
        XCTAssertEqual(snapshot.credentials.map(\.credentialID), ["identity", "identity"])
    }

    func testProtocolCasesKeepTheirScalarTypesAndPurposeVocabularies() throws {
        let json = #"""
        {"type":"references","entries":[
          {"type":"token","referenceId":"token","check":{"type":"observed","observation":{"value":4,
            "checkedAt":"2026-11-12T09:00:00Z","freshUntil":"2026-11-12T09:15:00Z"}}},
          {"type":"mso","referenceId":"mso","check":{"type":"observed","observation":{"value":"REVOKED",
            "checkedAt":"2026-11-12T09:00:00Z","freshUntil":"2026-11-12T09:15:00Z"}}},
          {"type":"legacy","referenceId":"legacy","purpose":"refresh","check":{"type":"observed","observation":{"value":true,
            "checkedAt":"2026-11-12T09:00:00Z","freshUntil":"2026-11-12T09:15:00Z"}}},
          {"type":"bitstring","referenceId":"bitstring","purpose":"refresh","check":{"type":"observed","observation":{"value":255,
            "checkedAt":"2026-11-12T09:00:00Z","freshUntil":"2026-11-12T09:15:00Z"}}}
        ]}
        """#
        let metadata = try decodeCredentialStatus(CredentialStatusMetadata.self, json: json)
        guard case .token(_, .observed(let token)) = metadata.entries[0],
              case .mso(_, .observed(let mso)) = metadata.entries[1],
              case .legacy(_, let legacyPurpose, .observed(let legacy)) = metadata.entries[2],
              case .bitstring(_, let bitstringPurpose, .observed(let bitstring)) = metadata.entries[3] else {
            return XCTFail("Every protocol must decode with its own value type")
        }
        XCTAssertEqual(token.value.code, 4)
        XCTAssertEqual(token.value.kind, .reserved)
        XCTAssertEqual(mso.value, .revoked)
        XCTAssertNil(legacyPurpose.known)
        XCTAssertEqual(legacyPurpose.value, "refresh")
        XCTAssertTrue(legacy.value)
        XCTAssertEqual(bitstringPurpose.known, .refresh)
        XCTAssertEqual(bitstring.value, 255)
        XCTAssertFalse(metadata.hasCheckError, "An adverse issuer result is not a check error")
        XCTAssertEqual(try decodeCredentialStatus(CredentialStatusMetadata.self,
            json: #"{"type":"discovery_failed","problem":"RESOURCE_LIMIT"}"#), .discoveryFailed(.resourceLimit))
    }

    func testMsoListsRetainTheirProtocolAndRejectInvalidTags() throws {
        let json = #"""
        {"type":"references","entries":[
          {"type":"mso","referenceId":"bits","protocol":"ISO_MSO_STATUS_LIST","check":{"type":"not_checked"}},
          {"type":"mso","referenceId":"ids","protocol":"ISO_MSO_IDENTIFIER_LIST","check":{"type":"observed",
            "observation":{"value":"REVOKED","checkedAt":"2026-11-12T09:00:00Z","freshUntil":"2026-11-12T09:15:00Z"}}}
        ]}
        """#
        let metadata = try decodeCredentialStatus(CredentialStatusMetadata.self, json: json)
        XCTAssertEqual(metadata.entries.map(\.referenceID), ["bits", "ids"])
        guard case .mso(_, .notChecked) = metadata.entries[0],
              case .msoIdentifierList(_, .observed(let observation)) = metadata.entries[1] else {
            return XCTFail("The two MSO mechanisms must remain distinguishable")
        }
        XCTAssertEqual(observation.value, .revoked)
        XCTAssertFalse(metadata.hasCheckError)
        for invalid in [#""TOKEN_STATUS_LIST""#, #""future""#, "null"] {
            let malformed = json.replacingOccurrences(of: #""ISO_MSO_IDENTIFIER_LIST""#, with: invalid)
            XCTAssertThrowsError(try decodeCredentialStatus(CredentialStatusMetadata.self, json: malformed))
        }
    }

    func testInvalidEvidenceCannotDecodeAsClearAndErrorsDoNotExposePayloads() throws {
        let invalid = [
            Self.snapshot.replacingOccurrences(of: #""value":1"#, with: #""value":256"#),
            Self.snapshot.replacingOccurrences(of: #""value":1"#, with: #""value":true"#),
            Self.snapshot.replacingOccurrences(of: #""value":1"#, with: #""value":null"#),
            Self.snapshot.replacingOccurrences(of: #""value":1"#, with: #""value":1,"protocol":"MSO_STATUS_LIST""#),
            Self.snapshot.replacingOccurrences(of: #""type":"bitstring""#, with: #""type":"mso""#),
            Self.snapshot.replacingOccurrences(of: #""type":"bitstring""#, with: #""type":"future""#),
            Self.snapshot.replacingOccurrences(of: "2026-11-12T10:00:00.123456789Z", with: "secret-invalid-date"),
            Self.snapshot.replacingOccurrences(of: #""freshUntil":"2026-11-12T09:15:00Z""#,
                with: #""freshUntil":"2026-11-12T09:15:00Z","validUntil":"2026-11-12T09:10:00Z""#)
        ]
        for json in invalid {
            XCTAssertThrowsError(try decodeCredentialStatusSnapshot(json)) { error in
                XCTAssertEqual(error as? WalletError, .internalFailure("Invalid credential status data"))
                XCTAssertFalse(error.localizedDescription.contains("secret-invalid-date"))
            }
        }
    }

    private static let snapshot = #"""
    {
      "evaluatedAt":"2026-11-12T10:00:00.123456789Z",
      "refreshing":[{"storeIndex":2,"credentialId":"identity"}],
      "credentials":[{
        "reference":{"storeIndex":2,"credentialId":"identity"},
        "status":{"type":"references","entries":[{
          "type":"bitstring","referenceId":"reference-1","purpose":"revocation",
          "check":{"type":"failed","cause":{"type":"reason","reason":"TIMEOUT"},
            "attemptedAt":"2026-11-12T10:00:00Z",
            "previous":{"value":1,"checkedAt":"2026-11-12T09:00:00Z","freshUntil":"2026-11-12T09:15:00Z"}}
        },{"type":"unsupported","referenceId":"reference-2","method":"OtherStatus"}]},
        "presentation":{"kind":"REVOKED","issue":"REVOKED","freshness":"STALE","action":"RETRY",
          "advisoryRevision":"opaque-shared-revision-1","lastKnown":true,
          "lastCheckedAt":"2026-11-12T09:00:00Z","lastAttemptAt":"2026-11-12T10:00:00Z",
          "failure":{"type":"reason","reason":"TIMEOUT"},"purposes":["revocation"],"coverage":"PARTIAL",
          "references":[{"referenceId":"reference-1","protocol":"BITSTRING_STATUS_LIST","purpose":"revocation",
            "result":"REVOKED","freshness":"STALE","checkedAt":"2026-11-12T09:00:00Z","freshUntil":"2026-11-12T09:15:00Z",
            "attemptedAt":"2026-11-12T10:00:00Z","failure":{"type":"reason","reason":"TIMEOUT"}},
            {"referenceId":"reference-2","method":"OtherStatus"}]}
      }]
    }
    """#
}
