import Foundation
import WalletDemoSharingUI
import XCTest
@testable import WalletSDK
@testable import iosApp

/// Shared, non-personal input also consumed by Compose Android and Compose iOS.
struct WalletVisualFixtures {
    private let root: [String: Any]
    let resourceDirectory: URL

    func history() throws -> [WalletHistorySummary] {
        let data = try JSONSerialization.data(withJSONObject: XCTUnwrap(root["history"]))
        return try JSONDecoder().decode([WalletHistorySummary].self, from: data)
    }

    init() throws {
        let applications = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent()
        resourceDirectory = applications.appendingPathComponent("waltid-wallet-demo-test-fixtures/resources/files")
        let url = resourceDirectory.appendingPathComponent("wallet-visual-data.json")
        root = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
        XCTAssertEqual(root["schemaVersion"] as? Int, 1)
    }

    func credentialStatus(_ name: String) throws -> CredentialStatus {
        let data = try Data(contentsOf: resourceDirectory.appendingPathComponent("credential-status.json"))
        let root = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        let values = try XCTUnwrap(root["values"] as? [String: Any])
        let encoded = try JSONSerialization.data(withJSONObject: XCTUnwrap(values[name]))
        return try decodeCredentialStatus(CredentialStatus.self, json: XCTUnwrap(String(data: encoded, encoding: .utf8)))
    }

    func noReferenceStatusContext() throws -> CredentialStatusUIContext {
        var ids = [try text(object(root, "credential"), "id"), try nearbyCredential().id]
        for group in ["sharing", "sharingInformation", "sharingDates"] {
            ids += try array(object(root, group), "credentials").map { try text($0, "credentialId") }
        }
        let status = try credentialStatus("not_provided")
        return CredentialStatusUIContext(values: Dictionary(uniqueKeysWithValues: Set(ids).map { ($0, status) }),
            storeIndices: Dictionary(uniqueKeysWithValues: Set(ids).map { ($0, 0) }))
    }

    func readerTrustImport() throws -> ProximityReaderTrustImportPreview {
        let value = try object(root, "readerTrust")
        let authority = ProximityReaderTrustAnchorImportPreview(displayName: try text(value, "displayName"),
            subject: try text(value, "subject"), issuer: try text(value, "issuer"), sha256Fingerprint: try text(value, "fingerprint"),
            validFrom: try XCTUnwrap(ISO8601DateFormatter().date(from: text(value, "validFrom"))),
            validUntil: try XCTUnwrap(ISO8601DateFormatter().date(from: text(value, "validUntil"))), profile: "X.509 CA certificate")
        return ProximityReaderTrustImportPreview(kind: .readerCA, sourceName: try text(value, "sourceName"),
            readerAuthorities: [authority], ricalProviders: [], policyEffect: "Only trusted readers can proceed to review.",
            resultingSettings: .init(readerPolicy: .requireTrusted))
    }

    @MainActor
    func keySetupOptions() throws -> [WalletIdentityScreenModel.SetupOption] {
        try array(object(root, "keySetup"), "options").map { item in
            func choice(_ name: String) throws -> WalletIdentityScreenModel.Selection {
                let value = try object(item, name)
                return .init(id: try text(value, "id"), title: try text(value, "title"), detail: try text(value, "detail"))
            }
            return .init(recovery: try choice("recovery"), storage: try choice("storage"), approval: try choice("approval"),
                restoring: false, perform: {})
        }
    }

    func credentialDetails() throws -> CredentialDetails {
        CredentialDisplayNormalizer.details(for: try credential())
    }

    func localizedCredentialDetails() throws -> CredentialDetails {
        let data = try Data(contentsOf: resourceDirectory.appendingPathComponent("credential-information.json"))
        let contract = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        let stored = try credential()
        let value = Credential(
            id: stored.id,
            format: stored.format,
            credentialDataJSON: try json(object(contract, "credentialData")),
            issuer: stored.issuer,
            subject: nil,
            label: stored.label,
            addedAt: stored.addedAt,
            metadataJSON: try json(object(contract, "metadata"))
        )
        return CredentialDisplayNormalizer.details(for: value, preferredLocales: try XCTUnwrap(contract["preferredLocales"] as? [String]))
    }

    func credential() throws -> Credential {
        let value = try object(root, "credential")
        let issuer = try object(root, "issuer")
        let metadata: [String: Any] = [
            "issuerDisplay": [["name": try text(issuer, "name"), "locale": "en"]],
            "credentialDisplay": [["name": try text(value, "title"), "locale": "en"]],
        ]
        return Credential(
            id: try text(value, "id"),
            format: try text(value, "format"),
            credentialDataJSON: try json(object(value, "data")),
            issuer: try text(issuer, "identifier"),
            subject: nil,
            label: try text(value, "title"),
            addedAt: ISO8601DateFormatter().date(from: try text(value, "addedAt")),
            metadataJSON: try json(metadata)
        )
    }

    func credentialImages() throws -> [ClaimItem] {
        let value = try object(root, "credential")
        return try [("portraitFile", "portrait", "Portrait", "image/jpeg"),
                    ("signatureFile", "signature_usual_mark", "Signature", "image/png")].map { file, path, label, mime in
            let bytes = try Data(contentsOf: resourceDirectory.appendingPathComponent(text(value, file)))
            return ClaimItem(path: .topLevel(path), label: label,
                value: .image(encoded: "data:\(mime);base64,\(bytes.base64EncodedString())", data: bytes,
                              mimeType: mime, byteCount: bytes.count), rawValue: nil)
        }
    }

    func nearbyReviewData() throws -> [String: String] {
        try XCTUnwrap(object(object(root, "nearby"), "review") as? [String: String])
    }

    func nearbyCredential() throws -> Credential {
        let value = try nearbyReviewData()
        func field(_ name: String) throws -> String { try XCTUnwrap(value[name]) }
        let metadata: [String: Any] = [
            "credentialDisplay": [["name": try field("title"), "background_color": try field("backgroundColor")]],
            "credentialClaims": [["path": [try field("namespace"), try field("element")],
                "display": [["name": try field("label"), "locale": "en"]]]]]
        return Credential(
            id: try field("credentialId"),
            format: "mso_mdoc",
            credentialDataJSON: try json([field("namespace"): [field("element"): field("value")]]),
            issuer: try field("issuer"),
            subject: nil,
            label: try field("title"),
            addedAt: nil,
            metadataJSON: try json(metadata)
        )
    }

    func nearbyQrPayload() throws -> String { try text(object(root, "nearby"), "qrPayload") }
    func partialResultStatus() throws -> String { try text(object(root, "batchOutcome"), "status") }
    func deferredCredential() throws -> DeferredCredential {
        let value = try object(root, "batchOutcome")
        return DeferredCredential(id: try XCTUnwrap(DeferredIssuanceID(rawValue: text(value, "pendingId"))),
            credentialConfigurationID: try text(value, "pendingConfigurationId"), intervalSeconds: 5,
            status: .awaitingIssuer, displayMetadataJSON: try json(object(value, "pendingMetadata")))
    }

    func offer() throws -> IssuanceOfferPreview {
        let value = try object(root, "offer")
        let issuer = try object(root, "issuer")
        return IssuanceOfferPreview(
            grant: .preAuthorizedCode,
            issuer: .init(
                identifier: try text(issuer, "identifier"),
                metadataProvenance: .unsigned,
                display: .init(name: try text(issuer, "name"), locale: "en")
            ),
            credentials: try array(value, "credentials").map { item in
                let claims = try array(item, "claims").map { claim -> [String: Any] in
                    ["path": try XCTUnwrap(claim["path"] as? [String]),
                     "mandatory": try XCTUnwrap(claim["mandatory"] as? Bool),
                     "display": [["name": try text(claim, "label"), "locale": "en"]]]
                }
                let metadata = try JSONSerialization.data(withJSONObject: ["credentialClaims": claims])
                return .init(
                    configurationID: try text(item, "configurationId"),
                    format: try text(item, "format"),
                    display: .init(
                        name: try text(item, "title"),
                        backgroundColor: try text(item, "backgroundColor"),
                        textColor: "#FFFFFF"
                    ),
                    metadataJSON: String(data: metadata, encoding: .utf8)
                )
            },
            transactionCode: nil, batchSize: try XCTUnwrap(value["batchSize"] as? Int)
        )
    }

    func copies() throws -> [String: Int] {
        Dictionary(uniqueKeysWithValues: try array(object(root, "offer"), "credentials").map {
            (try text($0, "configurationId"), try XCTUnwrap($0["copies"] as? Int))
        })
    }

    func sharingReview(payment: Bool = false) throws -> SharingReviewModel {
        try sharingReview(key: "sharing", payment: payment)
    }

    func informationReview(multiple: Bool = false) throws -> SharingReviewModel {
        try sharingReview(key: "sharingInformation", payment: false, includeAlternatives: true, multiple: multiple)
    }

    func dateReview() throws -> SharingReviewModel {
        try sharingReview(key: "sharingDates", payment: false)
    }

    private func sharingReview(key: String, payment: Bool, includeAlternatives: Bool = false, multiple: Bool = false) throws -> SharingReviewModel {
        let value = try object(root, key)
        let origin = try text(value, "origin")
        let all = try array(value, "credentials")
        let annexC = key == "sharing" && !payment
        let candidates = includeAlternatives ? (multiple ? all : Array(all.prefix(2))) : (payment ? all : Array(all.prefix(1)))
        let options: [PresentationCredentialOption] = try candidates.map { item in
            try PresentationCredentialOption(
                queryID: try text(item, "queryId"), credential: .init(id: try text(item, "credentialId"), format: try text(item, "format"), issuer: try text(item, "issuer"), subject: nil, label: try text(item, "title"), metadataJSON: try (item["backgroundColor"] as? String).map {
                    try json(["credentialDisplay": [["name": try text(item, "title"), "background_color": $0]]])
                }),
                disclosures: try array(item, "disclosures").map { claim in
                    let value = try XCTUnwrap(claim["value"])
                    let encoded = try JSONSerialization.data(withJSONObject: value, options: [.fragmentsAllowed])
                    let disposition: DisclosureDisposition
                    switch (try XCTUnwrap(claim["selective"] as? Bool), try XCTUnwrap(claim["required"] as? Bool), try XCTUnwrap(claim["selectable"] as? Bool), claim["requested"] as? Bool ?? true) {
                    case (false, false, false, false): disposition = .additionalCleartext
                    case (false, true, false, true): disposition = .requiredCleartext
                    case (false, false, false, true): disposition = .optionalCleartext
                    case (true, true, false, true): disposition = .requiredSelective
                    case (true, false, false, true): disposition = .fixedSelective
                    case (true, false, true, true): disposition = .selectable
                    default: throw WalletError.invalidInput("Invalid fixture disclosure")
                    }
                    return PresentationDisclosure(
                        path: try text(claim, "path"),
                        valueJSON: try XCTUnwrap(String(data: encoded, encoding: .utf8)),
                        disposition: disposition,
                        name: try text(claim, "label"),
                        displayValue: (value as? String) ?? String(data: encoded, encoding: .utf8),
                        intentToRetain: annexC ? true : nil
                    )
                }
            )
        }
        let authorizer = payment ? try XCTUnwrap(options.first { $0.queryID == "payment" }).selection : nil
        return SharingReviewModel(request: SharingRequest(
            requester: SharingRequester(fallbackName: origin, verifiedOrigin: origin),
            readerTrust: annexC ? .pendingVerification : nil,
            responseProtection: .encrypted(mechanism: annexC ? .annexCHPKE : .dcAPIJWT),
            transactionData: payment ? [ClaimGroup(id: "transaction:0", title: "Payment", items: [], transactionType: "urn:eudi:sca:payment:1",
                authorizer: authorizer)] : []),
            credentialOptions: options,
            credentialRequirements: try Set(options.map(\.queryID)).sorted().map { try .init(options: [[$0]]) })
    }

    func payment(localized: Bool = false, recurring: Bool? = nil) throws -> PaymentConsent {
        let key = recurring.map { $0 ? "paymentRecurring" : "paymentScheduled" } ?? (localized ? "paymentLocalized" : "payment")
        let value = try object(root, key)
        let placements: [String: PaymentConsentFieldPlacement] = [
            "Prominent": .prominent, "Main": .main, "Details": .details, "Omitted": .omitted,
        ]
        return PaymentConsent(
            revision: try text(value, "revision"), locale: try text(value, "locale"),
            title: value["title"] as? String, securityHint: value["securityHint"] as? String,
            affirmativeAction: try text(value, "affirmativeAction"), denialAction: value["denialAction"] as? String,
            requiresUnsignedRequestWarning: value["requiresUnsignedRequestWarning"] as? Bool ?? true,
            fields: try array(value, "fields").map { field in
                PaymentConsentField(label: try text(field, "name"), description: nil, value: try text(field, "value"),
                                    placement: try XCTUnwrap(placements[text(field, "placement")]),
                                    path: field["path"] as? [String] ?? [])
            }
        )
    }

    private func object(_ parent: [String: Any], _ key: String) throws -> [String: Any] {
        try XCTUnwrap(parent[key] as? [String: Any], "Missing fixture object: \(key)")
    }
    private func array(_ parent: [String: Any], _ key: String) throws -> [[String: Any]] {
        try XCTUnwrap(parent[key] as? [[String: Any]], "Missing fixture array: \(key)")
    }
    private func text(_ parent: [String: Any], _ key: String) throws -> String {
        try XCTUnwrap(parent[key] as? String, "Missing fixture text: \(key)")
    }
    private func json(_ value: [String: Any]) throws -> String {
        try XCTUnwrap(String(data: JSONSerialization.data(withJSONObject: value, options: [.sortedKeys]), encoding: .utf8))
    }
}
