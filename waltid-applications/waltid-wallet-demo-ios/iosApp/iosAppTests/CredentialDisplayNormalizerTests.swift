import Foundation
@testable import WalletDemoSharingUI
import WalletSDK
import XCTest

final class CredentialDisplayNormalizerTests: XCTestCase {
    func testEffectiveMdocReviewUsesTheBinaryMarkerForImagesAndOtherBytes() throws {
        let namespace = "org.iso.18013.5.1"
        let path = "\"\(namespace)\".\"portrait\""
        let rawPortrait = "[" + Self.validPNGData.map { String(Int8(bitPattern: $0)) }.joined(separator: ",") + "]"
        let encoded = Self.validPNGBase64.replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
        let attachment = "SGVsbG8sIHdhbGxldA"
        let option = try PresentationCredentialOption(
            queryID: "mdl", credential: .init(id: "one", format: "mso_mdoc", credentialDataJSON: "{\"\(namespace)\":{\"portrait\":\(rawPortrait)}}", issuer: nil, subject: nil, label: "Driving licence"),
            disclosures: [PresentationDisclosure(
                path: path,
                valueJSON: rawPortrait,
                disposition: .requiredSelective,
                name: "Portrait"
            )]
        )
        func location(_ path: String, isBinary: Bool = false, sharedBy: [String] = []) -> PresentationClaimLocation {
            .init(sourcePathJSON: path, receivedPathJSON: path, sharedBy: sharedBy, alwaysCarried: false, isBinary: isBinary)
        }
        let prepared = ReviewedPresentationClaims(credentials: [.init(queryID: option.queryID, credentialID: option.credentialID,
            format: option.format,
            claimsJSON: """
                {"\(namespace)":{"portrait":"\(encoded)","attachment":"\(attachment)","text":"\(attachment)","blob":"\(encoded)","image":[137,80,78,71,4]}}
                """,
            wholeCredential: false, locations: [
                location("[]"), location("[\"\(namespace)\"]"),
                location("[\"\(namespace)\",\"portrait\"]", isBinary: true, sharedBy: [path]),
                location("[\"\(namespace)\",\"attachment\"]", isBinary: true),
                location("[\"\(namespace)\",\"text\"]"),
                location("[\"\(namespace)\",\"blob\"]", isBinary: true),
                location("[\"\(namespace)\",\"image\"]"),
            ] + (0...4).map { location("[\"\(namespace)\",\"image\",\($0)]") })])
        let review = try EffectivePresentationReview(prepared: prepared,
            model: .init(request: .init(requester: nil), credentialOptions: [option]),
            selection: .init(credentials: [option.selection], disclosures: []))
        let nodes = try XCTUnwrap(review.contributions.first?.nodes.first?.children)
        let photo = try XCTUnwrap(nodes.first { $0.label == "Portrait" })
        XCTAssertEqual(photo.path, [.key(namespace), .key("portrait")])
        XCTAssertEqual(photo.reason, "Required")
        XCTAssertTrue(photo.children.isEmpty)
        guard case .image(_, let data, let mimeType, _) = photo.value?.resolvedImage else {
            return XCTFail("Expected the binary portrait to render as an image")
        }
        XCTAssertEqual(mimeType, "image/png")
        XCTAssertEqual(data, Self.validPNGData)
        XCTAssertEqual(nodes.first { $0.label == "Attachment" }?.value, .text("Binary data"))
        XCTAssertEqual(nodes.first { $0.label == "Text" }?.value, .decodedText("Hello, wallet"))
        XCTAssertEqual(nodes.first { $0.label == "Blob" }?.value, .text("Binary data"))
        let numericImage = try XCTUnwrap(nodes.first { $0.label == "Image" })
        XCTAssertEqual(numericImage.kind, .array)
        XCTAssertEqual(numericImage.children.map(\.path), (0...4).map { [.key(namespace), .key("image"), .index($0)] })
        XCTAssertEqual(numericImage.children.compactMap(\.value), ["137", "80", "78", "71", "4"].map(DisplayValue.number))
    }

    func testProjectedArraySelectorsRetainUniqueLabelsAndRestrictions() throws {
        let fixture = try credentialInformationFixture()
        let metadata = String(decoding: try JSONSerialization.data(withJSONObject: XCTUnwrap(fixture["projectedArrayClaims"])), as: UTF8.self)
        let claims = StoredCredentialMetadataParser.claims(from: metadata, preferredLocales: ["en"])
        XCTAssertEqual(claims.compactMap(\.name), try XCTUnwrap(fixture["projectedArrayLabels"] as? [String]))
        XCTAssertEqual(claims.map(\.path), [[.key("accounts"), .integer("1"), .key("iban")], [.key("name")]])
        XCTAssertEqual(claims.first?.mandatory, true)
        let credential = Credential(
            id: "array-contract",
            format: "dc+sd-jwt",
            credentialDataJSON: String(decoding: try JSONSerialization.data(withJSONObject: XCTUnwrap(fixture["projectedArrayCredentialData"])), as: UTF8.self),
            issuer: nil,
            subject: nil,
            label: "Account",
            addedAt: nil,
            metadataJSON: metadata
        )
        let rows = CredentialDisplayNormalizer.details(for: credential, preferredLocales: ["en"]).groups.flatMap(\.items)
        guard case .list(let accounts, _) = try XCTUnwrap(rows.first { $0.path.id == "accounts" }).value,
              accounts.count == 2, case .object(let first) = accounts[0], case .object(let second) = accounts[1] else {
            return XCTFail("Expected two structured accounts")
        }
        XCTAssertEqual(first.first?.label, "Iban")
        XCTAssertNotEqual(first.first?.labelSource, .issuerMetadata)
        XCTAssertEqual(second.first?.label, "Second IBAN")
        XCTAssertEqual(second.first?.labelSource, .issuerMetadata)
        XCTAssertEqual(rows.first { $0.path.id == "name" }?.label, "Full name")
        let option = try PresentationCredentialOption(
            queryID: "account", credential: .init(id: credential.id, format: credential.format, credentialDataJSON: credential.credentialDataJSON, issuer: nil, subject: nil, label: "Account", metadataJSON: metadata),
            disclosures: [PresentationDisclosure(path: #"["accounts",1,"iban"]"#, valueJSON: #""DE456""#, disposition: .selectable, name: "Iban")]
        )
        let details = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true, preferredLocales: ["en"])
        XCTAssertEqual(details.groups.first { $0.id == "requested" }?.items.first?.label, "Second IBAN")
        let path = try XCTUnwrap(option.disclosures.first).path
        let prepared = ReviewedPresentationClaims(credentials: [.init(queryID: option.queryID, credentialID: option.credentialID,
            format: option.format, claimsJSON: #"{"accounts":[{"iban":"DE456"}]}"#, wholeCredential: false, locations: [
                .init(sourcePathJSON: "[]", receivedPathJSON: "[]", sharedBy: [], alwaysCarried: true),
                .init(sourcePathJSON: #"["accounts"]"#, receivedPathJSON: #"["accounts"]"#, sharedBy: [], alwaysCarried: true),
                .init(sourcePathJSON: #"["accounts",1]"#, receivedPathJSON: #"["accounts",0]"#, sharedBy: [], alwaysCarried: true),
                .init(sourcePathJSON: path, receivedPathJSON: #"["accounts",0,"iban"]"#, sharedBy: [path], alwaysCarried: false),
            ])])
        let review = try EffectivePresentationReview(prepared: prepared,
            model: .init(request: .init(requester: nil), credentialOptions: [option]),
            selection: .init(credentials: [option.selection], disclosures: []), preferredLocales: ["en"])
        let account = try XCTUnwrap(review.contributions.first?.nodes.first?.children.first)
        XCTAssertEqual(account.path, [.key("accounts"), .index(1)])
        XCTAssertEqual(account.children.first?.label, "Second IBAN")
        XCTAssertEqual(account.children.first?.value, .text("DE456"))
    }

    func testTimestampOffsetsAndUninterpretedCalendarValues() {
        let expected = WalletInstant(epochSeconds: 1793410200, nanoseconds: 123456789)
        for source in ["2026-10-30T23:30:00.123456789-02:00", "2026-10-31T03:30:00.123456789+02:00", "2026-10-31t01:30:00.123456789z", "2026-10-31T01:30:00.123456789-00:00"] {
            XCTAssertEqual(WalletInstant.parseTimestamp(source), expected, source)
            XCTAssertEqual(disclosureValue("validUntil", "\"\(source)\""), .instant(expected))
        }
        for source in ["2026-10-30", "2026-10-30T01:30:00", "2026-02-30T00:00:00Z", "2026-10-30T24:00:00Z", "2026-10-30T00:00:60Z", "2026-10-30T00:00:00+25:00", "2026-10-30T00:00:00+18:01", "0000-01-01T00:00:00Z", "2026-10-30T00:00:00+02", "2026-10-30T00:00:00+02:00:30", "2026-10-30T00:00:00Zextra", "2026-10-30T00:00:00.1234567891Z", "2026-10-30T00:00:00Z[Europe/Budapest]"] {
            XCTAssertNil(WalletInstant.parseTimestamp(source), source)
        }
    }

    func testW3cTimestampsWithoutOffsetUseUtcOnlyInTheirDefinedScope() {
        let source = "2026-10-30T23:30:00.125"
        let expected = DisplayValue.instant(WalletInstant(epochSeconds: 1793403000, nanoseconds: 125000000))
        for format in ["jwt_vc", "jwt_vc_json", "jwt_vc_json-ld", "ldp_vc", "dc+sd-jwt", "vc+sd-jwt", "mso_mdoc"] {
            for name in ["validFrom", "validUntil", "vc.validUntil", "proof.created", "vc.proof.expires", "credentialSubject.validUntil", "expiry_date"] {
                let value = disclosureValue(name, "\"\(source)\"", format: format)
                let isW3cTimestamp = ["jwt_vc", "jwt_vc_json", "jwt_vc_json-ld", "ldp_vc"].contains(format) &&
                    ["validFrom", "validUntil", "vc.validUntil", "proof.created", "vc.proof.expires"].contains(name)
                XCTAssertEqual(value, isW3cTimestamp ? expected : .text(source), "\(format) \(name)")
            }
        }
        for source in ["2026-10-30", "2026-02-30T23:30:00", "2026-10-30T23:30:00+99:99"] {
            XCTAssertEqual(disclosureValue("validUntil", "\"\(source)\"", format: "ldp_vc"), .text(source))
        }
    }

    func testMdocDateAndTimestampClaimsRetainTheirDifferentMeaningsInDetailsAndConsent() {
        for name in ["issue_date", "expiry_date", "portrait_capture_date"] {
            for source in ["2026-10-30", "2026-10-30T02:00:00+02:00"] {
                let credential = Credential(
                    id: "one",
                    format: "mso_mdoc",
                    credentialDataJSON: "{\"org.iso.18013.5.1\":{\"\(name)\":\"\(source)\"}}",
                    issuer: nil,
                    subject: nil,
                    label: "mDL",
                    addedAt: nil
                )
                let option = try! PresentationCredentialOption(
                    queryID: "mdl", credential: .init(id: "one", format: "mso_mdoc", credentialDataJSON: credential.credentialDataJSON, issuer: nil, subject: nil, label: "mDL"),
                    disclosures: [
                        PresentationDisclosure(
                            path: "org.iso.18013.5.1/\(name)",
                            valueJSON: "\"\(source)\"",
                            disposition: .requiredCleartext,
                            name: name,
                            displayValue: source
                        )
                    ]
                )
                let expected: DisplayValue = source.count == 10 ? .text(source)
                    : .instant(WalletInstant(epochSeconds: 1793318400, nanoseconds: 0))
                let requested = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true)
                let stored = CredentialDisplayNormalizer.details(for: credential)
                for details in [requested, stored] {
                    let items = details.groups.flatMap(\.items)
                    XCTAssertEqual(items.map(\.value), [expected], "\(name) \(source)")
                    XCTAssertEqual(items.first?.rawValue, "\"\(source)\"")
                }
            }
        }
    }

    func testLocalConversionKeepsTheCalendarEraUnambiguous() throws {
        let instant = try XCTUnwrap(WalletInstant.parseTimestamp("0001-01-01T00:00:00Z"))
        let formatted = instant.formatted(timeZone: try XCTUnwrap(TimeZone(identifier: "Etc/GMT+1")), locale: Locale(identifier: "en_GB"))
        XCTAssertTrue(formatted.date.contains("31 Dec"), formatted.fullText)
        XCTAssertTrue(formatted.date.contains("BC"), formatted.fullText)
        XCTAssertTrue(formatted.time == "23:00", formatted.fullText)
        XCTAssertTrue(formatted.timeZone == "UTC-01:00", formatted.fullText)
    }

    func testDateTimeDisplayUsesLocaleAndNamedZoneAtTheInstant() throws {
        let cases = [
            ("2026-03-29T00:30:00Z", "01:30", "Budapest, CET"),
            ("2026-03-29T01:30:00Z", "03:30", "Budapest, CEST"),
            ("2026-10-25T00:30:00Z", "02:30", "Budapest, CEST"),
            ("2026-10-25T01:30:00Z", "02:30", "Budapest, CET")
        ]
        for (source, time, name) in cases {
            let instant = try XCTUnwrap(WalletInstant.parseTimestamp(source))
            let text = instant.formatted(timeZone: try XCTUnwrap(TimeZone(identifier: "Europe/Budapest")), locale: Locale(identifier: "en_GB"))
            XCTAssertEqual(text.time, time)
            XCTAssertEqual(text.timeZone, name)
            XCTAssertEqual(text.fullText, "\(text.date), \(time) \u{2068}(\(name))\u{2069}")
        }
        let boundary = try XCTUnwrap(WalletInstant.parseTimestamp("2026-01-01T00:00:00Z"))
            .formatted(timeZone: try XCTUnwrap(TimeZone(identifier: "America/Los_Angeles")), locale: Locale(identifier: "en_GB"))
        XCTAssertTrue(boundary.date.contains("31 Dec 2025"), boundary.date)
        XCTAssertEqual(boundary.time, "16:00")
        XCTAssertTrue(boundary.timeZone.hasPrefix("Los Angeles, "), boundary.timeZone)
        let nonHour = try XCTUnwrap(WalletInstant.parseTimestamp("2026-10-30T00:00:34Z"))
            .formatted(timeZone: try XCTUnwrap(TimeZone(identifier: "Asia/Kathmandu")), locale: Locale(identifier: "en_GB"))
        XCTAssertEqual(nonHour.time, "05:45:34")
        XCTAssertTrue(nonHour.timeZone.hasPrefix("Kathmandu, "), nonHour.timeZone)
        let utc = try XCTUnwrap(WalletInstant.parseTimestamp("2026-10-30T00:00:00Z"))
            .formatted(timeZone: try XCTUnwrap(TimeZone(secondsFromGMT: 0)), locale: Locale(identifier: "en_GB"))
        XCTAssertEqual(utc.fullText, "\(utc.date), 00:00 \u{2068}(UTC)\u{2069}")
        XCTAssertEqual(WalletInstant(Date(timeIntervalSince1970: 1793367000.123)),
                       WalletInstant(epochSeconds: 1793367000, nanoseconds: 123000000))
        let instant = WalletInstant(epochSeconds: 1793367000, nanoseconds: 123456789)
        let zone = try XCTUnwrap(TimeZone(secondsFromGMT: 0))
        let british = instant.formatted(timeZone: zone, locale: Locale(identifier: "en_GB"))
        let american = instant.formatted(timeZone: zone, locale: Locale(identifier: "en_US"))
        let german = instant.formatted(timeZone: zone, locale: Locale(identifier: "de_DE"))
        XCTAssertTrue(british.time.contains("13:30:00.123456789"), british.fullText)
        XCTAssertTrue(american.time.contains("1:30:00.123456789") && american.time.contains("PM"), american.fullText)
        XCTAssertTrue(german.time.contains("13:30:00,123456789"), german.fullText)
    }

    func testConsentPreservesNormalizedClaimsAcrossCredentialFormats() {
        for format in ["dc+sd-jwt", "vc+sd-jwt", "jwt_vc", "jwt_vc_json", "jwt_vc_json-ld", "ldp_vc", "mso_mdoc"] {
            let disclosures = [("iat", "1793318400"), ("exp", "1801094400"), ("nbf", "1793318400.25")]
            let credential = Credential(
                id: "one",
                format: format,
                credentialDataJSON: #"{"iat":1793318400,"exp":1801094400,"nbf":1793318400.25}"#,
                issuer: nil,
                subject: nil,
                label: "Identity",
                addedAt: nil
            )
            let option = try! PresentationCredentialOption(
                queryID: "identity", credential: .init(id: "one", format: format, credentialDataJSON: credential.credentialDataJSON, issuer: nil, subject: nil, label: "Identity"),
                disclosures: disclosures.map { name, value in
                    PresentationDisclosure(
                        path: name,
                        valueJSON: value,
                        disposition: .requiredCleartext,
                        name: name,
                        displayValue: value
                    )
                }
            )
            let requested = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true).groups.flatMap(\.items)
            let expected = [WalletInstant(epochSeconds: 1793318400, nanoseconds: 0), WalletInstant(epochSeconds: 1801094400, nanoseconds: 0), WalletInstant(epochSeconds: 1793318400, nanoseconds: 250000000)]
            XCTAssertEqual(requested.map(\.value), expected.map(DisplayValue.instant), format)
            let stored = CredentialDisplayNormalizer.details(for: credential).groups.flatMap(\.items)
            for (index, disclosure) in disclosures.enumerated() {
                XCTAssertEqual(stored.first { $0.path.id == disclosure.0 }?.value, .instant(expected[index]), format)
            }
            XCTAssertEqual(requested.map(\.rawValue), disclosures.map { $0.1 })
        }
    }

    func testTemporalFormattingPreservesSecondsAndRejectsUnitGuessing() {
        let cases = [
            ("-62135596800", WalletInstant(epochSeconds: -62135596800, nanoseconds: 0)),
            ("0", WalletInstant(epochSeconds: 0, nanoseconds: 0)),
            ("-1", WalletInstant(epochSeconds: -1, nanoseconds: 0)),
            ("-0.25", WalletInstant(epochSeconds: -1, nanoseconds: 750000000)),
            ("1.793318400125e9", WalletInstant(epochSeconds: 1793318400, nanoseconds: 125000000)),
            ("1793318400.123456789", WalletInstant(epochSeconds: 1793318400, nanoseconds: 123456789)),
            ("10000000000", WalletInstant(epochSeconds: 10000000000, nanoseconds: 0)),
            ("253402300799", WalletInstant(epochSeconds: 253402300799, nanoseconds: 0)),
        ]
        for (raw, expected) in cases {
            XCTAssertEqual(disclosureValue("iat", raw), .instant(expected), raw)
            XCTAssertEqual(disclosureValue("validFrom", "\"\(raw)\""), .text(raw), raw)
        }
        for raw in ["1793318400000", "253402300800", "1e100", "1793318400.1234567891"] {
            XCTAssertEqual(disclosureValue("exp", raw), .number(raw), raw)
        }
    }

    func testTypedClaimFallbackDoesNotChangeSourceMeaning() {
        XCTAssertEqual(disclosureValue("age_over_18", "true"), .bool(true))
        XCTAssertEqual(disclosureValue("custom", #""true""#), .text("true"))
        XCTAssertEqual(disclosureValue("custom", #""false""#), .text("false"))
        XCTAssertEqual(disclosureValue("idx", "1793318400"), .number("1793318400"))
        XCTAssertEqual(disclosureValue("document_number", #""00123""#), .text("00123"))
        XCTAssertEqual(disclosureValue("custom", "null"), .null)
        for date in ["1990-01-01", "2026-10-30T23:30:00", "2026-02-30T12:00:00Z", "2026-10-30T23:30:60Z", "2026-10-30T23:30:00.1234567891Z", "not a date", "SGVsbG8gd29ybGQ="] {
            XCTAssertEqual(disclosureValue("expiry_date", "\"\(date)\""), .text(date))
        }
        XCTAssertEqual(disclosureValue("custom", "{"), .text("Fallback"))
    }

    func testNestedAndArrayTemporalValuesUseTheSameFormatting() {
        let value = disclosureValue("history", #"[{"issued_at":1793318400,"flags":[true,"true"]}]"#)
        guard case .list(let values, _) = value, case .object(let items) = values.first else {
            return XCTFail("Expected the original list and object")
        }
        XCTAssertEqual(items.first?.value, .instant(WalletInstant(epochSeconds: 1793318400, nanoseconds: 0)))
        XCTAssertEqual(items.last?.value, .list([.bool(true), .text("true")]))
        XCTAssertEqual(disclosureValue("exp", "[1793318400]"), .list([.instant(WalletInstant(epochSeconds: 1793318400, nanoseconds: 0))]))
    }

    private func credentialInformationFixture() throws -> [String: Any] {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent()
        let file = root.appendingPathComponent("waltid-wallet-demo-test-fixtures/resources/files/credential-information.json")
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any])
    }

    private func disclosureValue(_ name: String, _ json: String, format: String = "dc+sd-jwt") -> DisplayValue? {
        let option = try! PresentationCredentialOption(
            queryID: "identity", credential: .init(id: "one", format: format, credentialDataJSON: "{}", issuer: nil, subject: nil, label: "Identity"),
            disclosures: [
                PresentationDisclosure(
                    path: name,
                    valueJSON: json,
                    disposition: .requiredCleartext,
                    name: name,
                    displayValue: "Fallback"
                )
            ]
        )
        return CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true).groups.first?.items.first?.value
    }

    func testSharingKeepsUnavoidableIdentifiersAndCustomClaimsAcrossFormats() throws {
        let fixture = try credentialInformationFixture()
        for row in try XCTUnwrap(fixture["sharingVisibility"] as? [[String: Any]]) {
            let requested = try XCTUnwrap(row["requested"] as? Bool)
            let visible = try XCTUnwrap(row["visible"] as? Bool)
            let option = try! PresentationCredentialOption(
                queryID: "identity", credential: .init(id: "one", format: try XCTUnwrap(row["format"] as? String), credentialDataJSON: "{}", issuer: "Issuer", subject: nil, label: "Identity"),
                disclosures: [
                    .init(
                        path: try XCTUnwrap(row["path"] as? String),
                        valueJSON: #""Value""#,
                        disposition: requested ? .optionalCleartext : .additionalCleartext,
                        name: "Field",
                        displayValue: "Value"
                    )]
            )
            let details = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true)
            let fields = informationFields(option: option, details: details, disclosures: [])
            XCTAssertEqual(!fields.isEmpty, visible, "\(row)")
            XCTAssertEqual(fields.contains { $0.alwaysIncluded }, visible && !requested, "\(row)")
            XCTAssertTrue(fields.allSatisfy { $0.included })
        }
    }


    func testIssuerLabelsAndOrderMatchComposeForStoredAndRequestedInformation() throws {
        let fixture = try credentialInformationFixture()
        func strings(_ key: String) throws -> [String] {
            try XCTUnwrap(fixture[key] as? [String])
        }
        func json(_ key: String) throws -> String {
            String(decoding: try JSONSerialization.data(withJSONObject: XCTUnwrap(fixture[key])), as: UTF8.self)
        }
        let metadata = try json("metadata")
        let format = try XCTUnwrap(fixture["format"] as? String)
        let locales = try strings("preferredLocales")
        let credential = Credential(
            id: "metadata-contract",
            format: format,
            credentialDataJSON: try json("credentialData"),
            issuer: nil,
            subject: nil,
            label: "Identity",
            addedAt: nil,
            metadataJSON: metadata
        )
        let rows = CredentialDisplayNormalizer.details(for: credential, preferredLocales: locales).groups.flatMap(\.items)
        XCTAssertEqual(rows.map { $0.path.id }, try strings("expectedStoredRootPaths"))
        XCTAssertEqual(Array(rows.prefix(2)).map(\.label), Array(try strings("expectedLabels").prefix(2)))
        let all = allHierarchyItems(rows)
        let paths = ["family_name", "given_name", #"["ns.with.dots"].given_name"#, "address.line_1"]
        let labelled = try paths.map { path in try XCTUnwrap(all.first { $0.path.id == path }) }
        XCTAssertEqual(labelled.map(\.label), try strings("expectedLabels"))
        XCTAssertEqual(labelled.map(\.value), try strings("expectedValues").map(DisplayValue.text))
        XCTAssertTrue(labelled.allSatisfy { $0.labelSource == .issuerMetadata })
        XCTAssertEqual(Set(all.map(\.id)).count, all.count)
        XCTAssertEqual(all.first { $0.path.id == "extra" }?.value, .bool(false))
        for path in ["address", #"["ns.with.dots"]"#] {
            guard case .object = rows.first(where: { $0.path.id == path })?.value else { return XCTFail("Parent must remain visible") }
        }
        let option = try! PresentationCredentialOption(
            queryID: "identity", credential: .init(id: credential.id, format: format, credentialDataJSON: credential.credentialDataJSON, issuer: nil, subject: nil, label: "Identity", metadataJSON: metadata),
            disclosures: try strings("requestedPaths").map { PresentationDisclosure(path: $0, valueJSON: "\"Ada\"", disposition: .requiredCleartext, name: "Unhelpful fallback") }
        )
        let details = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true, preferredLocales: locales)
        let requested = try XCTUnwrap(details.groups.first { $0.id == "requested" }).items
        XCTAssertEqual(requested.map(\.label), try strings("requestedLabels"))
        XCTAssertTrue(requested.allSatisfy { $0.labelSource == .issuerMetadata })
        XCTAssertEqual(requested.map(\.displayOrder), [1, 2])
    }

    func testClaimIdentityPreservesNamespacesPunctuationAndArrayIndices() {
        let literal = ClaimItemPath.topLevel("person.name")
        let nested = ClaimItemPath.topLevel("person").child("name")
        XCTAssertNotEqual(literal, nested)
        XCTAssertEqual(literal.id, #"["person.name"]"#)
        XCTAssertNotEqual(ClaimItemPath.topLevel("list").child("0"), ClaimItemPath.topLevel("list").indexedChild(0))
        XCTAssertEqual(ClaimPathExpression.parse("['0']['*']").segments, [.key("0"), .key("*")])
        let english = ClaimGroup(id: "personal", title: "Personal details", items: [])
        let german = ClaimGroup(id: "personal", title: "Persönliche Angaben", items: [])
        XCTAssertEqual(english.id, german.id)
        let specialKey = "line\nwith \"quotes\""
        XCTAssertEqual(ClaimPathExpression.parse(ClaimItemPath.topLevel("object").child(specialKey).id).segments,
            [.key("object"), .key(specialKey)])
    }

    private func allHierarchyItems(_ items: [ClaimItem]) -> [ClaimItem] {
        items.flatMap { [$0] + hierarchyValueItems($0.value) }
    }

    private func hierarchyValueItems(_ value: DisplayValue) -> [ClaimItem] {
        switch value {
        case .object(let entries): return allHierarchyItems(entries)
        case .list(let values, _): return values.flatMap(hierarchyValueItems)
        default: return []
        }
    }

    func testNestedProtocolLikeNamesRemainOrdinaryClaimObjects() throws {
        let details = hierarchyDetails(#"{"profile":{"status":{"kind":"resident"},"cnf":{"key":"value"}}}"#)
        let profile = try XCTUnwrap(details.groups.flatMap(\.items).first)
        guard case .object(let fields) = profile.value else { return XCTFail("Expected profile") }
        for field in fields {
            guard case .object = field.value else { return XCTFail("Subject objects must not become protocol summaries") }
        }
    }

    func testScalarArrayMetadataLabelsPreserveValuesAndConcreteIndexes() throws {
        let details = hierarchyDetails(#"{"nationalities":["EX","YY"],"other_nationalities":["AA","BB"],"matrix":[[0,false],[0,false]]}"#,
            metadata: #"{"credentialClaims":[{"path":["other_nationalities",null],"display":[{"name":"Nationality"}]},{"path":["nationalities",0],"display":[{"name":"Primary nationality"}]},{"path":["matrix",null,0],"display":[{"name":"First cell"}]}]}"#)
        let roots = details.groups.flatMap(\.items)
        guard case .list(let values, let labels) = roots.first(where: { $0.path.id == "nationalities" })?.value else { return XCTFail("Expected array") }
        XCTAssertEqual(values, [.text("EX"), .text("YY")])
        XCTAssertEqual(labels, [0: "Primary nationality"])
        guard case .list(_, let otherLabels) = roots.first(where: { $0.path.id == "other_nationalities" })?.value else { return XCTFail("Expected second array") }
        XCTAssertEqual(otherLabels, [0: "Nationality", 1: "Nationality"])
        guard case .list(let rows, let rowLabels) = roots.first(where: { $0.path.id == "matrix" })?.value else { return XCTFail("Expected matrix") }
        XCTAssertTrue(rowLabels.isEmpty)
        for row in rows {
            guard case .list(let values, let labels) = row else { return XCTFail("Expected row") }
            XCTAssertEqual(values, [.number("0"), .bool(false)])
            XCTAssertEqual(labels, [0: "First cell"])
        }
    }

    func testBlankLiteralKeysKeepIdentityAndHaveVisibleFallbackLabels() {
        let roots = hierarchyDetails(#"{"":"empty key"," ":"space key"}"#).groups.flatMap(\.items)
        XCTAssertEqual(Set(roots.map { $0.path.id }), Set([#"[""]"#, #"[" "]"#]))
        XCTAssertTrue(roots.allSatisfy { !$0.label.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty })
        XCTAssertEqual(Set(roots.compactMap { item -> String? in if case .text(let value) = item.value { return value }; return nil }), Set(["empty key", "space key"]))
    }

    func testNestedDisclosureDigestsRemainTechnicalWithoutInventingClaims() throws {
        let details = hierarchyDetails(#"{"profiles":[{"country":"EX","_sd":["decoy","unavailable"]}]}"#)
        let all = allHierarchyItems(details.groups.flatMap(\.items))
        let digests = try XCTUnwrap(all.first { $0.path.id == "profiles[0]._sd" })
        XCTAssertEqual(digests.value, .text("2 disclosure digests"))
        XCTAssertTrue(digests.roles.contains(.technical))
        XCTAssertFalse(try XCTUnwrap(all.first { $0.path.id == "profiles[0].country" }).roles.contains(.technical))
        let generic = hierarchyDetails(#"{"_sd":["ordinary"]}"#, format: "custom")
        XCTAssertFalse(try XCTUnwrap(generic.groups.flatMap(\.items).first).roles.contains(.technical))
    }

    func testContradictoryStoredClaimPathsAbortMetadataProcessing() {
        let invalid = [
            #"{"credentialClaims":[{"path":["people",null,"name"]},{"path":["people",0,"age"]}]}"#,
            #"{"credentialClaims":[{"path":["people",0,"name"]},{"path":["people","0","age"]}]}"#,
            #"{"credentialClaims":[{"path":["people",null]},{"path":["people",null]}]}"#,
            #"{"credentialClaims":[{"path":["people",-0]},{"path":["people",0]}]}"#,
            #"{"credentialClaims":[{"path":["people",-1,"name"]}]}"#
        ]
        for source in invalid {
            XCTAssertTrue(StoredCredentialMetadataParser.claims(from: source, format: "dc+sd-jwt").isEmpty, source)
        }
        let maps = #"{"credentialClaims":[{"path":["namespace","element",0]},{"path":["namespace","element","0"]}]}"#
        XCTAssertEqual(StoredCredentialMetadataParser.claims(from: maps, format: "mso_mdoc").count, 2)
        XCTAssertTrue(StoredCredentialMetadataParser.claims(from: maps, format: "dc+sd-jwt").isEmpty)
    }

    private func hierarchyDetails(_ json: String, format: String = "dc+sd-jwt", metadata: String? = nil) -> CredentialDetails {
        CredentialDisplayNormalizer.details(for: Credential(
            id: "hierarchy",
            format: format,
            credentialDataJSON: json,
            issuer: nil,
            subject: nil,
            label: "Identity",
            addedAt: nil,
            metadataJSON: metadata
        ))
    }

    func testStoredObjectsKeepParentContextAndSiblingMetadataOrder() throws {
        let details = hierarchyDetails(#"{"address":{"country":"NL","postal_code":"00123"},"place_of_birth":{"country":"DE"}}"#,
            metadata: #"{"credentialClaims":[{"path":["address","postal_code"],"display":[{"name":"Postcode"}]},{"path":["place_of_birth","country"],"display":[{"name":"Birth country"}]},{"path":["address","country"],"display":[{"name":"Residence country"}]}]}"#)
        let roots = details.groups.flatMap(\.items)
        let address = try XCTUnwrap(roots.first { $0.path.id == "address" })
        guard case .object(let fields) = address.value else { return XCTFail("Address must retain its container") }
        XCTAssertEqual(fields.map(\.label), ["Postcode", "Residence country"])
        XCTAssertEqual(fields.map(\.value), [.text("00123"), .text("NL")])
        let birth = try XCTUnwrap(roots.first { $0.path.id == "place_of_birth" })
        guard case .object(let children) = birth.value else { return XCTFail("Birthplace must retain its container") }
        XCTAssertEqual(children.map(\.label), ["Birth country"])
        XCTAssertEqual(children.map(\.value), [.text("DE")])
    }

    func testEmptyContainersAndMixedArrayValuesRemainDistinct() throws {
        let details = hierarchyDetails(#"{"object":{},"array":[],"mix":[null,false,0,"",{},[]]}"#)
        let roots = details.groups.flatMap(\.items)
        XCTAssertEqual(roots.first { $0.path.id == "object" }?.value, .object([]))
        XCTAssertEqual(roots.first { $0.path.id == "array" }?.value, .list([]))
        XCTAssertEqual(roots.first { $0.path.id == "mix" }?.value, .list([.null, .bool(false), .number("0"), .text(""), .object([]), .list([])]))
    }

    func testContradictoryArrayMetadataUsesWalletFallbackWithoutReorderingEntries() throws {
        let details = hierarchyDetails(#"{"people":[{"name":"A"},{"name":"A"}]}"#,
            metadata: #"{"credentialClaims":[{"path":["people",null,"name"],"display":[{"name":"Person"}]},{"path":["people",0,"name"],"display":[{"name":"Primary person"}]}]}"#)
        let people = try XCTUnwrap(details.groups.flatMap(\.items).first)
        guard case .list(let entries, _) = people.value else { return XCTFail("Expected array") }
        let fields = try entries.map { entry -> ClaimItem in
            guard case .object(let fields) = entry else { throw NSError(domain: "Expected object", code: 1) }
            return try XCTUnwrap(fields.first)
        }
        XCTAssertEqual(fields.map(\.label), ["Name", "Name"])
        XCTAssertEqual(fields.map(\.value), [.text("A"), .text("A")])
        XCTAssertEqual(fields.map { $0.path.id }, ["people[0].name", "people[1].name"])
    }

    func testTypedMetadataPreservesMixedDefinitionsAndMandatoryHints() {
        let metadata = StoredCredentialMetadataParser.claims(from: #"""
        {"credentialClaims":[
            {"path":["given_name"],"display":[{"name":"Given name"}]},
            {"path":["nationalities",null],"mandatory":true,"display":[{"name":"Nationality"}]},
            {"path":["addresses",0,"city"],"mandatory":false,"display":[{"name":"Primary city"}]}
        ]}
        """#)
        XCTAssertEqual(metadata.map(\.name), ["Given name", "Nationality", "Primary city"])
        XCTAssertEqual(metadata.map(\.mandatory), [nil, true, false])
    }

    func testTypedMetadataFallbackOmitsPathSyntaxWhileKeepingTypedPaths() {
        let metadata = StoredCredentialMetadataParser.claims(from: #"""
        {"credentialClaims":[
            {"path":["nationalities",null]}, {"path":["other_nationalities",0]},
            {"path":["element",-7]}, {"path":["element",18446744073709551615]},
            {"path":["element",-18446744073709551616]}, {"path":[""]},
            {"path":[" "],"mandatory":"true"}
        ]}
        """#)
        XCTAssertEqual(metadata.map { $0.displayLabel(format: "dc+sd-jwt") },
            ["Nationalities", "Other nationalities", "Element", "Element", "Element", "Claim", "Claim"])
        XCTAssertEqual(metadata.map(\.path), [
            [.key("nationalities"), .wildcard], [.key("other_nationalities"), .integer("0")],
            [.key("element"), .integer("-7")], [.key("element"), .integer("18446744073709551615")],
            [.key("element"), .integer("-18446744073709551616")], [.key("")], [.key(" ")]
        ])
        XCTAssertNil(metadata.last?.mandatory)
    }

    func testTypedMetadataMatchesWholePathsWithoutAliasingKeysOrParents() {
        let metadata = StoredCredentialMetadataParser.claims(from: #"""
        {"credentialClaims":[
            {"path":["people",null,"name"],"display":[{"name":"Person name"}]},
            {"path":["address",0,"city"],"display":[{"name":"Primary city"}]},
            {"path":["object_address","0","city"],"display":[{"name":"Object city"}]},
            {"path":["a.b"],"display":[{"name":"Dotted key"}]},
            {"path":[""],"display":[{"name":"Empty key"}]},
            {"path":["*"],"display":[{"name":"Star key"}]}
        ]}
        """#)
        let item = ClaimItem(path: .topLevel("claim"), label: "Fallback", value: .text("Value"), rawValue: #""Value""#)
        for (path, expected) in [
            ("people[0].name", "Person name"), ("people[2].name", "Person name"),
            ("people[*].name", "Person name"), ("people[-1].name", "Fallback"),
            ("people.name", "Fallback"), ("people[0]", "Fallback"),
            (#"people["0"].name"#, "Fallback"), ("address[0].city", "Primary city"),
            ("address[1].city", "Fallback"), (#"address["0"].city"#, "Fallback"),
            (#"object_address["0"].city"#, "Object city"), ("object_address[0].city", "Fallback"),
            (#"["a.b"]"#, "Dotted key"), ("a.b", "Fallback"),
            (#"[""]"#, "Empty key"), (#"["*"]"#, "Star key"), ("[*]", "Fallback")
        ] {
            let actual = item.applyingClaimMetadata(metadata, format: "dc+sd-jwt", expression: .parse(path))
            XCTAssertEqual(actual.label, expected, path)
            XCTAssertEqual(actual.value, item.value, path)
            XCTAssertEqual(actual.rawValue, item.rawValue, path)
            XCTAssertEqual(actual.path, item.path, path)
        }
        let wrapped = StoredCredentialMetadataParser.claims(from: #"{"credentialClaims":[{"path":["given_name"],"display":[{"name":"First name"}]}]}"#)
        XCTAssertEqual(item.applyingClaimMetadata(wrapped, format: "jwt_vc_json", expression: .parse("vc.given_name")).label, "First name")
        let mdoc = StoredCredentialMetadataParser.claims(from: #"{"credentialClaims":[{"path":["ns","given_name"],"display":[{"name":"First name"}]}]}"#)
        XCTAssertEqual(item.applyingClaimMetadata(mdoc, format: "mso_mdoc", expression: .parse("ns.given_name.elementValue")).label, "First name")
    }

    func testInvalidTypedMetadataAndExpressionsNeverDropSegments() {
        for path in ["[]", "[true]", "[1.5]", "[1e2]", "[{}]", "[[]]"] {
            XCTAssertTrue(StoredCredentialMetadataParser.claims(from: "{\"credentialClaims\":[{\"path\":\(path)}]}").isEmpty, path)
        }
        for token in ["true", "1.5", "1e2", "18446744073709551615", "{}", "[]"] {
            XCTAssertEqual(ClaimPathExpression.parse("[\"people\",\(token),\"name\"]").segments, [], token)
        }
        let duplicate = #"{"credentialClaims":[{"path":["people",null]},{"path":["people",null]}]}"#
        XCTAssertTrue(StoredCredentialMetadataParser.claims(from: duplicate).isEmpty)
    }

    func testTypedMetadataLabelsNestedStoredAndRequestedValuesWithoutChangingData() throws {
        let metadata = #"{"credentialClaims":[{"path":["people",null,"name"],"display":[{"name":"Person name"}]}]}"#
        let credential = Credential(
            id: "typed",
            format: "dc+sd-jwt",
            credentialDataJSON: #"{"people":[{"name":"Alice"},{"name":"Bob"}]}"#,
            issuer: nil,
            subject: nil,
            label: "People",
            addedAt: nil,
            metadataJSON: metadata
        )
        let people = try XCTUnwrap(CredentialDisplayNormalizer.details(for: credential).groups.flatMap(\.items).first { $0.path.id == "people" })
        guard case .list(let values, _) = people.value else { return XCTFail("Expected the original list") }
        let rows = try values.map { value -> ClaimItem in
            guard case .object(let items) = value else { throw NSError(domain: "Expected object", code: 1) }
            return try XCTUnwrap(items.first)
        }
        XCTAssertEqual(rows.map(\.label), ["Person name", "Person name"])
        XCTAssertEqual(rows.map(\.value), [.text("Alice"), .text("Bob")])
        XCTAssertEqual(rows.map { $0.path.id }, ["people[0].name", "people[1].name"])
        let option = try PresentationCredentialOption(
            queryID: "people", credential: .init(id: "typed", format: "dc+sd-jwt", credentialDataJSON: credential.credentialDataJSON, issuer: nil, subject: nil, label: "People", metadataJSON: metadata),
            disclosures: [PresentationDisclosure(
                path: #"["people",0,"name"]"#,
                valueJSON: #""Alice""#,
                disposition: .requiredCleartext,
                name: "Fallback"
            )]
        )
        let requested = try XCTUnwrap(CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true).groups.first { $0.id == "requested" })
        XCTAssertEqual(requested.items.map(\.label), ["Person name"])
        XCTAssertEqual(requested.items.map(\.value), [.text("Alice")])
    }

    func testArrayIndexDoesNotMatchPropertyMetadata() throws {
        let metadata = #"{"credentialClaims":[{"path":["jobs","name"],"display":[{"name":"Company name"}]}]}"#
        let credential = Credential(
            id: "job-card",
            format: "dc+sd-jwt",
            credentialDataJSON: #"{"jobs":[{"name":"Engineer"}]}"#,
            issuer: nil,
            subject: nil,
            label: "Job",
            addedAt: nil,
            metadataJSON: metadata
        )
        let option = try PresentationCredentialOption(
            queryID: "job", credential: .init(id: "job-card", format: "dc+sd-jwt", credentialDataJSON: credential.credentialDataJSON, issuer: nil, subject: nil, label: "Job", metadataJSON: metadata),
            disclosures: [PresentationDisclosure(
                path: #"["jobs",0,"name"]"#,
                valueJSON: #""Engineer""#,
                disposition: .requiredCleartext,
                name: "Name"
            )]
        )
        let details = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true)
        XCTAssertEqual(details.groups.first { $0.id == "requested" }?.items.first?.label, "Name")
        let job = CredentialDisplayNormalizer.details(for: credential).groups.flatMap(\.items).first
        guard case .list(let values, _) = job?.value, case .object(let items) = values.first else {
            return XCTFail("Expected the original list and object")
        }
        XCTAssertEqual(items.first?.label, "Name")
    }

    func testMalformedOptionalMetadataDoesNotHideValidDescription() {
        let display = StoredCredentialMetadataParser.credentialDisplay(from:
            #"{"credentialDisplay":[{"name":{},"locale":[],"logo":"invalid","background_image":false,"text_color":[],"description":"  Issuer description  "}]}"#)
        XCTAssertEqual(display?.description, "Issuer description")
        XCTAssertNil(display?.name)
        XCTAssertNil(display?.logoURI)
        XCTAssertNil(display?.backgroundImageURI)
        XCTAssertNil(display?.textColor)
    }

    func testDefersAcceptedImageWhitespaceWithoutChangingBytes() throws {
        let encoded = Self.validPNGBase64
        let values = [
            "data:image/png;base64,\(encoded)",
            "data: \timage/png ;base64,\(encoded)",
            "data:image/png;base64, \t\n\(encoded)",
            String(repeating: " ", count: 160) + "DATA: image/png;BASE64,"
                + String(repeating: " ", count: 160) + encoded + "\n",
        ]
        for (format, claim) in [("dc+sd-jwt", "visual_proof"), ("mso_mdoc", "portrait")] {
            let inputs = format == "mso_mdoc" ? values + [String(repeating: " ", count: 160) + encoded] : values
            for (index, value) in inputs.enumerated() {
                let json = try JSONSerialization.data(withJSONObject: [claim: value])
                let details = CredentialDisplayNormalizer.details(
                    id: "image", title: "Image", issuer: nil, subject: nil, format: format, addedAt: nil,
                    credentialDataJSON: String(decoding: json, as: UTF8.self)
                )
                guard case .deferredImage(let source) = details.groups.first?.items.first?.value,
                      case .image(_, let data, _, _) = source.resolve() else {
                    return XCTFail("\(format) input \(index) must stay deferred and resolve as an image")
                }
                XCTAssertEqual(data, Self.validPNGData)
            }
        }
    }

    func testDefersImagesWithLongDataURLMetadata() throws {
        let metadata = "profile=" + String(repeating: "x", count: 160)
        let details = CredentialDisplayNormalizer.details(
            id: "image", title: "Image", issuer: nil, subject: nil, format: "dc+sd-jwt", addedAt: nil,
            credentialDataJSON: #"{"visual_proof":"data:image/png;\#(metadata);base64,\#(Self.validPNGBase64)"}"#
        )
        guard case .deferredImage(let source) = details.groups.first?.items.first?.value,
              case .image(_, let data, _, _) = source.resolve() else {
            return XCTFail("Image metadata length must not cause eager decoding")
        }
        XCTAssertEqual(data, Self.validPNGData)
    }

    func testDeferredByteArrayValidatesValuesAfterTheImageHeader() throws {
        let details = CredentialDisplayNormalizer.details(
            id: "bad-image", title: "Portrait", issuer: nil, subject: nil,
            format: "mso_mdoc", addedAt: nil,
            credentialDataJSON: #"{"portrait":[137,80,78,71,13,10,26,10,0,0,0,13,999]}"#
        )
        guard case .deferredImage(let source) = details.groups.first?.items.first?.value,
              case .list(let values, _) = source.resolve() else {
            return XCTFail("Malformed image arrays must keep their list fallback")
        }
        XCTAssertEqual(values.last, .number("999"))
    }

    func testRetainsNamespacedMdocObjectsWithTheirSourcePaths() {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "mso_mdoc",
            issuer: nil,
            subject: nil,
            format: "mso_mdoc",
            addedAt: nil,
            credentialDataJSON: """
            {
              "docType": "eu.europa.ec.eudi.pid.1",
              "eu.europa.ec.eudi.pid.1": {
                "resident_state": "Vienna",
                "birth_place": {
                  "locality": "Vienna",
                  "country": "Austria"
                }
              }
            }
            """
        )

        let credentialData = details.groups.first { $0.title == "Credential data" }
        XCTAssertEqual(
            credentialData?.items.map(\.path.id),
            [
                "docType",
                "[\"eu.europa.ec.eudi.pid.1\"].birth_place",
                "[\"eu.europa.ec.eudi.pid.1\"].resident_state"
            ]
        )
        XCTAssertEqual(credentialData?.items.contains { item in
            if case .object = item.value { return true }
            return false
        }, true)
    }

    func testRetainsMdocNamespacesExplicitNullsAndTypedAgeValues() throws {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "Photo ID",
            issuer: nil,
            subject: nil,
            format: "mso_mdoc",
            addedAt: nil,
            credentialDataJSON: """
            {
              "org.iso.23220.1": {
                "given_name": "Erika",
                "age_over_62": null,
                "age_over_65": false,
                "age_over_18": true,
                "age_over_21": "yes"
              },
              "org.iso.23220.dtc.1": {
                "version": null,
                "sod": null,
                "dg1": null
              }
            }
            """
        )

        let roots = details.groups.flatMap(\.items)
        let person = try XCTUnwrap(roots.first { $0.path.id == #"["org.iso.23220.1"]"# })
        guard case .object(let fields) = person.value else { return XCTFail("Expected namespace") }
        let ages = Dictionary(uniqueKeysWithValues: fields.map { ($0.label, $0.value) })
        XCTAssertEqual(ages["62 or older"], .null)
        XCTAssertEqual(ages["65 or older"], .bool(false))
        XCTAssertEqual(ages["18 or older"], .bool(true))
        XCTAssertEqual(ages["21 or older"], .text("Unsupported value"))
        let travel = try XCTUnwrap(roots.first { $0.path.id == #"["org.iso.23220.dtc.1"]"# })
        guard case .object(let elements) = travel.value else { return XCTFail("Expected namespace") }
        XCTAssertEqual(elements.count, 3)
        XCTAssertTrue(elements.allSatisfy { $0.value == .null })
        XCTAssertEqual(details.groups.first { $0.title == "Travel document data" }?.initiallyExpanded, false)
    }

    func testSummarizesProvidedMdocTravelDocumentData() throws {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "Photo ID",
            issuer: nil,
            subject: nil,
            format: "mso_mdoc",
            addedAt: nil,
            credentialDataJSON: """
            {
              "org.iso.23220.dtc.1": {
                "dtc_dg2": [1, 2, 3, 4],
                "dtc_dg1": "machine-readable-zone",
                "dtc_sod": [1, 2, 3],
                "dg_content_info": [1, 2],
                "dtc_version": "1.0"
              }
            }
            """
        )

        let travel = try XCTUnwrap(details.groups.first { $0.title == "Travel document data" })
        XCTAssertFalse(travel.initiallyExpanded)
        XCTAssertEqual(
            travel.items.map(\.label),
            [
                "Specification version",
                "Document security object (SOD)",
                "DG1: Machine-readable zone",
                "DG2: Facial image",
                "Document content information"
            ]
        )
        XCTAssertEqual(
            travel.items.map(\.value),
            [
                .text("1.0"),
                .text("Available, 3 bytes"),
                .text("Available"),
                .text("Available, 4 bytes"),
                .text("Available, 2 bytes")
            ]
        )
    }

    func testKeepsNullClaimsForNonMdocCredentials() {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "PID",
            issuer: nil,
            subject: nil,
            format: "dc+sd-jwt",
            addedAt: nil,
            credentialDataJSON: #"{"middle_name": null}"#
        )

        XCTAssertEqual(details.groups.single?.items.single?.value, .null)
    }

    func testDoesNotApplyMdocSemanticsOutsideStandardNamespaces() {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "Example",
            issuer: nil,
            subject: nil,
            format: "mso_mdoc",
            addedAt: nil,
            credentialDataJSON: #"{"example.namespace":{"age_over_18":true,"dg1":[1,2]}}"#
        )

        XCTAssertFalse(details.groups.contains { $0.title == "Age attestations" || $0.title == "Travel document data" })
    }

    func testSortsKnownClaimRowsByCredentialVocabularyInsteadOfIssuerJSONOrder() throws {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "PID",
            issuer: nil,
            subject: nil,
            format: "dc+sd-jwt",
            addedAt: nil,
            credentialDataJSON: """
            {
              "portrait": "data:image/png;base64,\(Self.syntheticPNGBase64)",
              "nationalities": ["AT", "CH"],
              "place_of_birth": {
                "region": "Vienna",
                "country": "AT",
                "locality": "Vienna"
              },
              "family_name": "Tester",
              "birthdate": "1971-09-01",
              "given_name": "Alice"
            }
            """
        )

        let personal = try XCTUnwrap(details.groups.first { $0.title == "Personal details" })
        XCTAssertEqual(
            personal.items.map(\.path.id),
            [
                "given_name",
                "family_name",
                "birthdate",
                "place_of_birth",
                "nationalities",
                "portrait"
            ]
        )
    }

    func testKeepsNestedMdocPortraitLabelWhenFlatteningNamespaceObject() throws {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "mso_mdoc",
            issuer: nil,
            subject: nil,
            format: "mso_mdoc",
            addedAt: nil,
            credentialDataJSON: """
            {
              "eu.europa.ec.eudi.pid.1": {
                "portrait": {
                  "elementValue": \(syntheticPNGByteArrayJSON())
                }
              }
            }
            """
        )

        let portrait = try XCTUnwrap(
            details.groups.flatMap(\.items).first { $0.path.id == "[\"eu.europa.ec.eudi.pid.1\"].portrait.elementValue" }
        )
        XCTAssertEqual(portrait.label, "Portrait")
        guard case .image(_, let data, let mimeType, let byteCount) = portrait.value.resolvedImage else {
            return XCTFail("Expected portrait to decode as image")
        }
        XCTAssertEqual(mimeType, "image/png")
        XCTAssertEqual(byteCount, syntheticPNGData.count)
        XCTAssertEqual(data, syntheticPNGData)
    }

    func testRendersSdJwtProtocolDataAsReadableMetadataAndKeepsClaimsGrouped() throws {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "PID (SD-JWT VC)",
            issuer: "https://issuer.example",
            subject: nil,
            format: "dc+sd-jwt",
            addedAt: nil,
            credentialDataJSON: """
            {
              "_sd": [
                "09vKrJMOlyTWM0sjpu_pdOBVBQ2M1y3KhpH515nXkpY",
                "2rsjGbaC0ky8mT0pJrPioWTq0_daw1sX76poUlgCwbI"
              ],
              "iss": "https://issuer.example",
              "iat": 1736899200,
              "exp": 1894699800,
              "vct": "urn:eudi:pid:1",
              "vct#integrity": "sha256-test",
              "_sd_alg": "sha-256",
              "cnf": {
                "jwk": {
                  "kty": "EC",
                  "crv": "P-256",
                  "x": "very-long-x-coordinate",
                  "y": "very-long-y-coordinate"
                }
              },
              "given_name": "Alice",
              "family_name": "Tester",
              "birth_given_name": "Alex",
              "birth_family_name": "Meyer",
              "birthdate": "1990-01-01",
              "place_of_birth": {
                "locality": "Berlin",
                "country": "DE"
              },
              "address": {"country": "AT", "locality": "Vienna"},
              "date_of_issuance": "2025-01-15",
              "date_of_expiry": "2030-01-15",
              "resident_country": "AT",
              "resident_state": "Vienna",
              "document_number": "A01234567"
            }
            """
        )

        let personal = try XCTUnwrap(details.groups.first { $0.title == "Personal details" })
        XCTAssertEqual(personal.items.first { $0.path.id == "given_name" }?.value, .text("Alice"))
        XCTAssertEqual(personal.items.first { $0.path.id == "birth_given_name" }?.label, "Given name at birth")
        XCTAssertEqual(personal.items.first { $0.path.id == "birth_family_name" }?.label, "Family name at birth")
        XCTAssertEqual(personal.items.first { $0.path.id == "birthdate" }?.label, "Date of birth")
        XCTAssertEqual(allHierarchyItems(personal.items).first { $0.path.id == "place_of_birth.locality" }?.label, "Locality")

        let address = try XCTUnwrap(details.groups.first { $0.title == "Address" })
        XCTAssertEqual(allHierarchyItems(address.items).first { $0.path.id == "address.country" }?.label, "Country")
        XCTAssertEqual(address.items.first { $0.path.id == "resident_country" }?.label, "Resident country")
        XCTAssertEqual(address.items.first { $0.path.id == "resident_state" }?.value, .text("Vienna"))

        let credentialData = try XCTUnwrap(details.groups.first { $0.title == "Credential data" })
        XCTAssertEqual(credentialData.items.first { $0.path.id == "date_of_issuance" }?.value, .text("2025-01-15"))
        XCTAssertEqual(credentialData.items.first { $0.path.id == "date_of_expiry" }?.value, .text("2030-01-15"))
        XCTAssertEqual(credentialData.items.first { $0.path.id == "document_number" }?.label, "Document number")

        let technical = try XCTUnwrap(details.groups.first { $0.title == "Credential metadata" })
        XCTAssertEqual(technical.items.first { $0.label == "Type metadata integrity" }?.value, .text("sha256-test"))
        XCTAssertEqual(technical.items.first { $0.path.id == "_sd" }?.value, .text("2 disclosure digests"))
        XCTAssertEqual(technical.items.first { $0.path.id == "cnf" }?.value, .text("Key-bound credential - EC - P-256"))
        XCTAssertEqual(technical.items.first { $0.path.id == "iat" }?.value, .instant(WalletInstant(epochSeconds: 1736899200, nanoseconds: 0)))
        XCTAssertEqual(technical.items.first { $0.path.id == "exp" }?.value, .instant(WalletInstant(epochSeconds: 1894699800, nanoseconds: 0)))
        XCTAssertFalse(technical.items.contains { item in
            item.value == .text("very-long-x-coordinate") ||
                item.value == .text("very-long-y-coordinate")
        })
    }

    func testRendersUndisclosedSdJwtCredentialAsReadableMetadata() throws {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "PID (SD-JWT VC)",
            issuer: "https://backend.issuer.eudiw.dev",
            subject: nil,
            format: "dc+sd-jwt",
            addedAt: nil,
            credentialDataJSON: """
            {
              "_sd": [
                "064HX7n-bAY4l5g0JpiA4wnrJ2ufmT1gYv9s5r5TaZI",
                "2HP56d9-TgEG8BERV6z9n0MKBaxeTLkcC-R_5SGiL_M",
                "71g4sTDmdx29r5RkywJ1gM4pvYA0UShWpHuIP4nwP2E"
              ],
              "iss": "https://backend.issuer.eudiw.dev",
              "iat": 1783897200,
              "exp": 1791673200,
              "vct": "urn:eudi:pid:1",
              "status": {
                "status_list": {
                  "idx": 8965,
                  "uri": "https://issuer.eudiw.dev/token_status_list/FC/urn:eudi:pid:1/15a4de9f-d535-4441-8564-02784d7b1d30"
                }
              },
              "_sd_alg": "sha-256",
              "cnf": {
                "jwk": {
                  "kty": "EC",
                  "crv": "P-256",
                  "x": "long-x-coordinate",
                  "y": "long-y-coordinate"
                }
              }
            }
            """
        )

        XCTAssertFalse(details.groups.contains { $0.title == "Personal details" })
        XCTAssertFalse(details.groups.contains { $0.title == "Address" })

        let metadata = try XCTUnwrap(details.groups.first { $0.title == "Credential metadata" })
        XCTAssertEqual(metadata.items.first { $0.path.id == "_sd" }?.label, "Disclosure digests")
        XCTAssertEqual(metadata.items.first { $0.path.id == "_sd" }?.value, .text("3 disclosure digests"))
        XCTAssertEqual(metadata.items.first { $0.path.id == "vct" }?.value, .text("Pid 1 (urn:eudi:pid:1)"))
        XCTAssertEqual(
            metadata.items.first { $0.path.id == "status" }?.value,
            .text("Status list index 8965 - https://issuer.eudiw.dev/token_status_list/FC/urn:eudi:pid:1/15a4de9f-d535-4441-8564-02784d7b1d30")
        )
        XCTAssertEqual(metadata.items.first { $0.path.id == "cnf" }?.value, .text("Key-bound credential - EC - P-256"))
        XCTAssertFalse(metadata.items.contains { item in
            item.path.id.contains("status_list") ||
                item.path.id == "cnf.jwk.x" ||
                item.path.id == "cnf.jwk.y" ||
                item.value == .text("long-x-coordinate") ||
                item.value == .text("long-y-coordinate")
        })
    }

    func testRendersAllSupportedCredentialFormats() {
        let cases: [(format: String, title: String, credentialDataJSON: String, expectedClaimPath: String)] = [
            (
                format: "jwt_vc_json",
                title: "Person credential",
                credentialDataJSON: """
                {
                  "@context": ["https://www.w3.org/2018/credentials/v1"],
                  "type": ["VerifiableCredential", "PersonCredential"],
                  "issuer": "did:web:issuer.example",
                  "credentialSubject": {
                    "given_name": "Ada",
                    "family_name": "Lovelace",
                    "portrait": "data:image/png;base64,\(Self.syntheticPNGBase64)"
                  }
                }
                """,
                expectedClaimPath: "credentialSubject.portrait"
            ),
            (
                format: "jwt_vc_json-ld",
                title: "JSON-LD credential",
                credentialDataJSON: """
                {
                  "@context": ["https://www.w3.org/2018/credentials/v1"],
                  "type": ["VerifiableCredential", "EmployeeCredential"],
                  "issuer": "did:web:issuer.example",
                  "credentialSubject": {
                    "given_name": "Jane",
                    "family_name": "Employee",
                    "role": "Engineer"
                  }
                }
                """,
                expectedClaimPath: "credentialSubject.role"
            ),
            (
                format: "ldp_vc",
                title: "Linked data credential",
                credentialDataJSON: """
                {
                  "@context": ["https://www.w3.org/2018/credentials/v1"],
                  "type": ["VerifiableCredential", "UniversityDegreeCredential"],
                  "issuer": "did:web:issuer.example",
                  "credentialSubject": {
                    "given_name": "Lin",
                    "family_name": "Graduate",
                    "degree": {
                      "type": "BachelorDegree",
                      "name": "Bachelor of Science"
                    }
                  },
                  "proof": {
                    "type": "DataIntegrityProof",
                    "cryptosuite": "eddsa-rdfc-2022"
                  }
                }
                """,
                expectedClaimPath: "credentialSubject.degree.name"
            ),
            (
                format: "jwt_vc",
                title: "Legacy JWT VC",
                credentialDataJSON: """
                {
                  "vc": {
                    "type": ["VerifiableCredential", "LegacyPersonCredential"],
                    "credentialSubject": {
                      "given_name": "Legacy",
                      "family_name": "Holder",
                      "member_id": "123"
                    }
                  }
                }
                """,
                expectedClaimPath: "vc.credentialSubject.member_id"
            ),
            (
                format: "dc+sd-jwt",
                title: "PID SD-JWT VC",
                credentialDataJSON: """
                {
                  "vct": "urn:eudi:pid:1",
                  "_sd": ["digest-1"],
                  "cnf": {"kid": "holder-key-1"},
                  "given_name": "Alice",
                  "family_name": "Tester",
                  "exp": 1894699800
                }
                """,
                expectedClaimPath: "cnf"
            ),
            (
                format: "vc+sd-jwt",
                title: "PID SD-JWT VC legacy alias",
                credentialDataJSON: """
                {
                  "vct": "eu.europa.ec.eudi.pid.1",
                  "_sd": [],
                  "given_name": "Ali",
                  "family_name": "Alias",
                  "iss": "https://issuer.example"
                }
                """,
                expectedClaimPath: "_sd"
            ),
            (
                format: "vc-sd_jwt",
                title: "Stored SD-JWT VC alias",
                credentialDataJSON: """
                {
                  "vct": "https://credentials.example/mobile-driving-licence",
                  "given_name": "Sam",
                  "family_name": "Stored",
                  "cnf": {"kid": "holder-key-2"}
                }
                """,
                expectedClaimPath: "cnf"
            ),
            (
                format: "mso_mdoc",
                title: "EUDI PID mdoc",
                credentialDataJSON: """
                {
                  "docType": "eu.europa.ec.eudi.pid.1",
                  "eu.europa.ec.eudi.pid.1": {
                    "given_name": "Anna",
                    "family_name": "Musterfrau",
                    "resident_state": "Vienna"
                  }
                }
                """,
                expectedClaimPath: "[\"eu.europa.ec.eudi.pid.1\"].resident_state"
            ),
            (
                format: "mso_mdoc",
                title: "ISO mDL",
                credentialDataJSON: """
                {
                  "docType": "org.iso.18013.5.1.mDL",
                  "org.iso.18013.5.1": {
                    "given_name": "Max",
                    "family_name": "Driver",
                    "document_number": "D1234567"
                  }
                }
                """,
                expectedClaimPath: "[\"org.iso.18013.5.1\"].document_number"
            )
        ]

        for credential in cases {
            let details = CredentialDisplayNormalizer.details(
                id: "cred-\(credential.format)-\(credential.title)",
                title: credential.title,
                issuer: "Example Issuer",
                subject: "did:key:holder",
                format: credential.format,
                addedAt: nil,
                credentialDataJSON: credential.credentialDataJSON
            )
            let claims = allHierarchyItems(details.groups.flatMap(\.items))

            XCTAssertTrue(claims.contains { $0.path.id == credential.expectedClaimPath }, credential.title)
            if ["jwt_vc", "jwt_vc_json", "jwt_vc_json-ld", "ldp_vc"].contains(credential.format) {
                XCTAssertFalse(details.groups.flatMap(\.items).contains { ["vc", "credentialSubject", "vc.credentialSubject"].contains($0.path.id) }, credential.title)
            }
        }
    }

    func testClassifiesW3CSubjectClaimsByDisplayedClaimInsteadOfOuterWrapper() throws {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "Person credential",
            issuer: "did:web:issuer.example",
            subject: "did:key:holder",
            format: "jwt_vc_json",
            addedAt: nil,
            credentialDataJSON: """
            {
              "@context": ["https://www.w3.org/2018/credentials/v1"],
              "type": ["VerifiableCredential", "PersonCredential"],
              "issuer": "did:web:issuer.example",
              "credentialSubject": {
                "given_name": "Ada",
                "family_name": "Lovelace",
                "resident_country": "AT",
                "employee_id": "E-123"
              },
              "proof": {
                "type": "DataIntegrityProof",
                "cryptosuite": "eddsa-rdfc-2022"
              }
            }
            """
        )

        let personal = try XCTUnwrap(details.groups.first { $0.title == "Personal details" })
        XCTAssertEqual(personal.items.first { $0.path.id == "credentialSubject.given_name" }?.value, .text("Ada"))
        XCTAssertEqual(personal.items.first { $0.path.id == "credentialSubject.family_name" }?.value, .text("Lovelace"))

        let address = try XCTUnwrap(details.groups.first { $0.title == "Address" })
        XCTAssertEqual(address.items.first { $0.path.id == "credentialSubject.resident_country" }?.value, .text("AT"))

        let credentialData = try XCTUnwrap(details.groups.first { $0.title == "Credential data" })
        XCTAssertEqual(credentialData.items.first { $0.path.id == "credentialSubject.employee_id" }?.value, .text("E-123"))

        let technical = try XCTUnwrap(details.groups.first { $0.title == "Credential metadata" })
        XCTAssertTrue(technical.items.contains { $0.path.id == "[\"@context\"]" })
        XCTAssertTrue(technical.items.contains { $0.path.id == "type" })
        XCTAssertTrue(technical.items.contains { $0.path.id == "issuer" })
        XCTAssertTrue(allHierarchyItems(technical.items).contains { $0.path.id == "proof.type" })
    }

    func testClassifiesJWTVCEnvelopeTechnicalContainersLikeUnwrappedW3CCredentials() throws {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "Person credential",
            issuer: "did:web:issuer.example",
            subject: "did:key:holder",
            format: "jwt_vc_json",
            addedAt: nil,
            credentialDataJSON: """
            {
              "iss": "did:web:issuer.example",
              "sub": "did:key:holder",
              "vc": {
                "@context": ["https://www.w3.org/2018/credentials/v1"],
                "type": ["VerifiableCredential", "PersonCredential"],
                "credentialSubject": {
                  "given_name": "Ada",
                  "family_name": "Lovelace",
                  "resident_country": "AT",
                  "employee_id": "E-123"
                },
                "credentialStatus": {
                  "id": "https://issuer.example/status/1",
                  "type": "StatusList2021Entry"
                }
              }
            }
            """
        )

        let personal = try XCTUnwrap(details.groups.first { $0.title == "Personal details" })
        XCTAssertEqual(personal.items.first { $0.path.id == "vc.credentialSubject.given_name" }?.value, .text("Ada"))
        XCTAssertEqual(personal.items.first { $0.path.id == "vc.credentialSubject.family_name" }?.value, .text("Lovelace"))

        let address = try XCTUnwrap(details.groups.first { $0.title == "Address" })
        XCTAssertEqual(address.items.first { $0.path.id == "vc.credentialSubject.resident_country" }?.value, .text("AT"))

        let credentialData = try XCTUnwrap(details.groups.first { $0.title == "Credential data" })
        XCTAssertEqual(credentialData.items.first { $0.path.id == "vc.credentialSubject.employee_id" }?.value, .text("E-123"))

        let technical = try XCTUnwrap(details.groups.first { $0.title == "Credential metadata" })
        XCTAssertTrue(technical.items.contains { $0.path.id == "iss" })
        XCTAssertTrue(technical.items.contains { $0.path.id == "sub" })
        XCTAssertTrue(technical.items.contains { $0.path.id == "vc.type" })
        XCTAssertTrue(technical.items.contains { $0.path.id == "vc[\"@context\"]" })
        XCTAssertEqual(
            technical.items.first { $0.path.id == "vc.credentialStatus" }?.value,
            .text("StatusList2021Entry - https://issuer.example/status/1")
        )
    }

    func testDetailsRetainDeferredByteArrayImage() {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "mso_mdoc",
            issuer: nil,
            subject: nil,
            format: "mso_mdoc",
            addedAt: nil,
            credentialDataJSON: #"{"portrait":{"elementValue":\#(syntheticPNGByteArrayJSON())}}"#
        )

        guard let portrait = details.groups.flatMap(\.items).first(where: { $0.path.id == "portrait.elementValue" }),
              case .deferredImage = portrait.value,
              case .image(_, let data, let mimeType, _) = portrait.value.resolvedImage else {
            return XCTFail("Expected the claim to retain an unresolved image")
        }
        XCTAssertEqual(data, syntheticPNGData)
        XCTAssertEqual(mimeType, "image/png")
    }

    func testUsesDetectedImageTypeInsteadOfDeclaredDataURLType() throws {
        let encodedJSON = try XCTUnwrap(#"{"purpose":"age proof"}"#.data(using: .utf8)?.base64EncodedString())
        let encodedText = try XCTUnwrap("Hello, wallet".data(using: .utf8)?.base64EncodedString())
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "vc+sd-jwt",
            issuer: nil,
            subject: nil,
            format: "vc+sd-jwt",
            addedAt: nil,
            credentialDataJSON: """
            {
              "json_note": "data:image/png;base64,\(encodedJSON)",
              "plain_note": "data:image/webp;base64,\(encodedText)",
              "portrait": "data:image/png;base64,\(Self.validPNGBase64)"
            }
            """
        )

        let claims = allHierarchyItems(details.groups.flatMap(\.items))
        XCTAssertEqual(claims.first { $0.path.id == "json_note.purpose" }?.value, .text("age proof"))
        XCTAssertEqual(claims.first { $0.path.id == "plain_note" }?.value, .decodedText("Hello, wallet"))
        guard case .image(_, _, let mimeType, _) = claims.first(where: { $0.path.id == "portrait" })?.value.resolvedImage else {
            return XCTFail("Expected valid PNG data URI to render as an image")
        }
        XCTAssertEqual(mimeType, "image/png")
    }

    func testRendersArbitraryDataImageClaimsForSDJWTAndW3CCredentialsUsingDetectedMimeType() {
        for format in ["vc+sd-jwt", "dc+sd-jwt", "jwt_vc", "jwt_vc", "jwt_vc_json", "jwt_vc_json-ld", "ldp_vc"] {
            let details = CredentialDisplayNormalizer.details(
                id: "cred-1",
                title: format,
                issuer: nil,
                subject: nil,
                format: format,
                addedAt: nil,
                credentialDataJSON: #"""
                {
                  "verification_artifact": "data:image/jpeg;base64,\#(Self.validJPEGBase64)",
                  "resident_address": {
                    "visual_proof": "data:image/jpeg;base64,\#(Self.validPNGBase64)"
                  }
                }
                """#
            )

            let claim = details.groups
                .flatMap(\.items)
                .first(where: { $0.path.id == "verification_artifact" })
            XCTAssertEqual(claim?.label, "Verification artifact")
            guard case .image(_, let data, let mimeType, _) = claim?.value.resolvedImage else {
                XCTFail("Expected a valid data image claim to render for \(format)")
                continue
            }
            XCTAssertEqual(mimeType, "image/jpeg")
            XCTAssertEqual(data, Self.validJPEGData)

            guard case .image(_, _, let nestedMimeType, _) = allHierarchyItems(details.groups.flatMap(\.items))
                .first(where: { $0.path.id == "resident_address.visual_proof" })?.value.resolvedImage else {
                XCTFail("Expected a nested data image claim to render for \(format)")
                continue
            }
            XCTAssertEqual(nestedMimeType, "image/png")
        }
    }

    func testExplicitNonImageSchemaAndUnsupportedPayloadsDoNotRenderAsImages() throws {
        let svg = try XCTUnwrap(
            #"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 32 32"><circle cx="16" cy="16" r="12"/></svg>"#
                .data(using: .utf8)?.base64EncodedString()
        )
        let dataImage = "data:image/png;base64,\(Self.syntheticPNGBase64)"
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "vc+sd-jwt",
            issuer: nil,
            subject: nil,
            format: "vc+sd-jwt",
            addedAt: nil,
            credentialDataJSON: """
            {
              "given_name": "\(dataImage)",
              "invalid_image": "data:image/png;base64,not-base64!",
              "unsupported_image": "data:image/svg+xml;base64,\(svg)",
              "non_image_data_url": "data:text/plain;base64,\(Self.syntheticPNGBase64)",
              "plain_base64": "\(Self.syntheticPNGBase64)"
            }
            """
        )

        let claims = allHierarchyItems(details.groups.flatMap(\.items))
        for path in ["given_name", "invalid_image", "unsupported_image", "non_image_data_url", "plain_base64"] {
            guard let value = claims.first(where: { $0.path.id == path })?.value else {
                XCTFail("Missing claim at \(path)")
                continue
            }
            switch value {
            case .image, .deferredImage:
                XCTFail("Unexpected image rendering at \(path)")
            default:
                break
            }
        }
        let invalidImage = claims.first { $0.path.id == "invalid_image" }
        XCTAssertEqual(invalidImage?.value, .text(CredentialDisplayText.imageUnavailable))
        XCTAssertTrue(invalidImage?.rawValue?.contains("not-base64!") == true)
    }

    func testTruncatedImageSignaturesDisplayUnavailableValue() {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "vc+sd-jwt",
            issuer: nil,
            subject: nil,
            format: "vc+sd-jwt",
            addedAt: nil,
            credentialDataJSON: """
            {
              "truncated_png": "data:image/png;base64,\(Self.syntheticPNGBase64)",
              "truncated_jpeg": "data:image/jpeg;base64,\(Self.syntheticJPEGBase64)"
            }
            """
        )

        for claim in details.groups.flatMap(\.items) {
            XCTAssertEqual(claim.value.resolvedImage, .text(CredentialDisplayText.imageUnavailable))
        }
    }

    func testOversizedDataImageDisplaysUnavailableValueWithoutDecoding() {
        var oversizedPNG = Self.validPNGData
        oversizedPNG.append(Data(count: Self.oversizedImageByteCount - oversizedPNG.count))
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "vc+sd-jwt",
            issuer: nil,
            subject: nil,
            format: "vc+sd-jwt",
            addedAt: nil,
            credentialDataJSON: #"{"visual_proof":"data:image/png;base64,\#(oversizedPNG.base64EncodedString())"}"#
        )

        guard let claim = details.groups.flatMap(\.items).first else {
            return XCTFail("Missing oversized image claim")
        }
        XCTAssertEqual(claim.value.resolvedImage, .text(CredentialDisplayText.imageUnavailable))
        XCTAssertTrue(claim.rawValue?.contains("data:image/png;base64,") == true)
    }

    func testRendersArbitraryDataImageRequestedDisclosure() throws {
        let option = try PresentationCredentialOption(
            queryID: "pid", credential: .init(id: "credential-1", format: "dc+sd-jwt", credentialDataJSON: "{}", issuer: "https://issuer.example", subject: nil, label: "PID"),
            disclosures: [
                PresentationDisclosure(
                    path: #"["$","verification_artifact"]"#,
                    valueJSON: #""data:image/png;base64,\#(Self.validPNGBase64)""#,
                    disposition: .selectable,
                    name: "verification_artifact"
                )
            ]
        )

        let value = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true).groups.first?.items.first?.value
        guard case .image(_, _, let mimeType, _) = value?.resolvedImage else {
            return XCTFail("Expected the requested data image disclosure to render")
        }
        XCTAssertEqual(mimeType, "image/png")
    }

    func testSharingReviewShowsReadableRequestedDisclosures() throws {
        let option = try PresentationCredentialOption(
            queryID: "pid", credential: .init(id: "credential-1", format: "dc+sd-jwt", credentialDataJSON: """
            {
              "given_name": "Alice",
              "family_name": "Tester"
            }
            """, issuer: "https://issuer.example", subject: "did:key:holder", label: "PID"),
            disclosures: [
                PresentationDisclosure(
                    path: #"["$","given_name"]"#,
                    valueJSON: #""Alice""#,
                    disposition: .requiredSelective,
                    name: "given_name",
                    displayValue: "Alice"
                ),
                PresentationDisclosure(
                    path: #"["eu.europa.ec.eudi.pid.1","portrait"]"#,
                    valueJSON: syntheticPNGByteArrayJSON(),
                    disposition: .selectable,
                    name: "portrait"
                )
            ]
        )

        let details = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true)

        let requested = try XCTUnwrap(details.groups.first)
        XCTAssertEqual(requested.title, "Requested disclosures")
        XCTAssertEqual(requested.items.map(\.label), ["Given name", "Portrait"])
        XCTAssertEqual(requested.items.map(\.path.id), ["disclosures[0].given_name", "disclosures[1].portrait"])
        XCTAssertEqual(requested.items.first?.value, .text("Alice"))
        guard case .image(_, _, let mimeType, let byteCount) = requested.items.last?.value.resolvedImage else {
            return XCTFail("Expected requested portrait disclosure to render as an image")
        }
        XCTAssertEqual(mimeType, "image/png")
        XCTAssertEqual(byteCount, syntheticPNGData.count)

        XCTAssertEqual(details.groups.count, 1)
        XCTAssertEqual(details.id, option.selection.id)
    }

    func testSharingReviewShowsNoGroupsWhenThereAreNoPreviewDisclosures() throws {
        let option = try PresentationCredentialOption(
            queryID: "pid", credential: .init(id: "credential-1", format: "dc+sd-jwt", credentialDataJSON: """
            {
              "given_name": "Alice"
            }
            """, issuer: nil, subject: nil, label: "PID"),
            disclosures: []
        )

        let details = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true)

        XCTAssertTrue(details.groups.isEmpty)
    }

    func testPresentationCredentialOptionSurfacesStoredCardArt() throws {
        let option = try PresentationCredentialOption(
            queryID: "pid", credential: .init(id: "credential-1", format: "dc+sd-jwt", credentialDataJSON: #"{"given_name":"Ada"}"#, issuer: "https://issuer.example", subject: "did:key:holder", label: "PID", metadataJSON: """
            {
              "credentialDisplay": [
                {
                  "name": "Personal ID",
                  "background_image": { "uri": "https://issuer.example/pid-bg.png" }
                }
              ]
            }
            """)
        )

        let details = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: false)

        XCTAssertEqual(details.cardSummary.backgroundImageURI, "https://issuer.example/pid-bg.png")
        XCTAssertEqual(details.cardSummary.title, "Personal ID")
    }

    func testPresentationOptionUsesStoredLabelWhenMetadataAndPayloadHaveNoTitle() throws {
        let option = try PresentationCredentialOption(
            queryID: "pid", credential: .init(id: "credential-1", format: "mso_mdoc", credentialDataJSON: #"{"given_name":"Ada"}"#, issuer: nil, subject: nil, label: "Personal ID")
        )

        let details = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: false)
        XCTAssertEqual(details.cardSummary.title, "Personal ID")
    }

    func testRecognizesMdocSignatureImageBytes() throws {
        let details = CredentialDisplayNormalizer.details(
            id: "credential-1",
            title: "Mobile driving licence",
            issuer: nil,
            subject: nil,
            format: "mso_mdoc",
            addedAt: nil,
            credentialDataJSON: """
            {
              "org.iso.18013.5.1": {
                "signature_usual_mark": {
                  "elementValue": \(syntheticPNGByteArrayJSON())
                }
              }
            }
            """
        )

        let signature = try XCTUnwrap(
            details.groups
                .flatMap(\.items)
                .first { $0.path.id == "[\"org.iso.18013.5.1\"].signature_usual_mark.elementValue" }
        )
        XCTAssertEqual(signature.label, "Signature or usual mark")
        guard case .image = signature.value.resolvedImage else {
            return XCTFail("Expected signature_usual_mark to use the image display path")
        }
    }

    func testRecognizesStandardMdocBiometricImageBytes() throws {
        let imageBytes = syntheticPNGByteArrayJSON()
        let details = CredentialDisplayNormalizer.details(
            id: "credential-1",
            title: "Mobile driving licence",
            issuer: nil,
            subject: nil,
            format: "mso_mdoc",
            addedAt: nil,
            credentialDataJSON: """
            {
              "org.iso.18013.5.1": {
                "biometric_template_face": \(imageBytes),
                "biometric_template_finger": \(imageBytes),
                "biometric_template_signature_sign": \(imageBytes),
                "biometric_template_iris": \(imageBytes)
              }
            }
            """
        )
        let claims = Dictionary(
            uniqueKeysWithValues: details.groups.flatMap(\.items).map { ($0.path.id, $0) }
        )

        for elementIdentifier in [
            "biometric_template_face",
            "biometric_template_finger",
            "biometric_template_signature_sign",
            "biometric_template_iris"
        ] {
            let claim = try XCTUnwrap(claims["[\"org.iso.18013.5.1\"].\(elementIdentifier)"])
            guard case .image = claim.value.resolvedImage else {
                return XCTFail("Expected \(elementIdentifier) to use the image display path")
            }
        }
    }

    func testListPreviewIsBoundedAndReportsTheOriginalCount() {
        let preview = DisplayListPreview(
            values: (0..<30).map { .number("item \($0)") }
        )

        XCTAssertEqual(preview.values.count, 25)
        XCTAssertEqual(preview.values.last, .number("item 24"))
        XCTAssertEqual(preview.overflowLabel, "Showing first 25 of 30 items")
    }

    func testBuildsCredentialInfoGroupFromWalletSummaryFields() throws {
        let addedAt = try XCTUnwrap(Self.isoDateFormatter.date(from: "2026-07-09T12:00:00Z"))
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "PID",
            issuer: "Example Issuer",
            subject: "did:key:holder",
            format: "vc+sd-jwt",
            addedAt: addedAt,
            credentialDataJSON: "{}"
        )

        let systemInfo = try XCTUnwrap(details.systemInfoGroup)
        XCTAssertEqual(systemInfo.title, "About this credential")
        XCTAssertFalse(systemInfo.initiallyExpanded)
        XCTAssertEqual(systemInfo.items.map(\.path.id), [
            "system.added",
            "system.id",
            "system.format",
            "system.issuer",
            "system.subject"
        ])
        XCTAssertEqual(systemInfo.items.map(\.label), [
            "Added",
            "Credential ID",
            "Format",
            "Issuer",
            "Subject"
        ])
        XCTAssertEqual(systemInfo.items.map(\.value), [
            .instant(WalletInstant(addedAt)),
            .text("cred-1"),
            .text("vc+sd-jwt"),
            .text("Example Issuer"),
            .text("did:key:holder")
        ])
    }

    func testLeavesMalformedCredentialJSONWithoutDisplayGroups() {
        let details = CredentialDisplayNormalizer.details(
            id: "cred-1",
            title: "Broken credential",
            issuer: nil,
            subject: nil,
            format: "jwt_vc_json",
            addedAt: nil,
            credentialDataJSON: "{not-json"
        )

        XCTAssertTrue(details.groups.isEmpty)
    }

    func testTransactionDataGroupsRenderProfileAndDetailsReadably() throws {
        let request = try PresentationRequest(
            clientID: "https://verifier.example",
            requestAuthentication: .unauthenticated,
            nonce: "nonce-1",
            responseEncryption: .notRequired,
            transactionData: [
                try PresentationTransactionData(
                    type: "org.waltid.transaction-data.payment-authorization",
                    displayName: "Payment Authorization",
                    credentialQueryIDs: ["pid", "payment"],
                    supportedFields: ["merchant_name", "amount", "currency"],
                    rawJSON: """
                    {
                      "type": "org.waltid.transaction-data.payment-authorization",
                      "credential_ids": ["pid", "payment"],
                      "merchant_name": "ACME Corp",
                      "amount": "42.00",
                      "currency": "EUR"
                    }
                    """,
                    detailsJSON: """
                    {
                      "merchant_name": "ACME Corp",
                      "amount": "42.00",
                      "currency": "EUR"
                    }
                    """
                )
            ]
        )

        let payment = try XCTUnwrap(CredentialDisplayNormalizer.transactionDataGroups(for: request).single)
        let valuesByLabel = Dictionary(uniqueKeysWithValues: payment.items.map { item in
            (item.label, item.textValue ?? item.rawValue ?? "")
        })

        XCTAssertEqual(payment.title, "Payment Authorization")
        XCTAssertEqual(Array(payment.items.prefix(3).map(\.label)), ["Merchant name", "Amount", "Currency"])
        XCTAssertEqual(valuesByLabel["Type"], "org.waltid.transaction-data.payment-authorization")
        XCTAssertEqual(valuesByLabel["Credential queries"], "pid, payment")
        XCTAssertEqual(valuesByLabel["Merchant name"], "ACME Corp")
        XCTAssertEqual(valuesByLabel["Amount"], "42.00")
        XCTAssertEqual(valuesByLabel["Currency"], "EUR")
    }

    func testParsesStoredIssuerDisplayFromMetadataJSON() {
        let display = StoredCredentialMetadataParser.issuerDisplay(
            from: """
            {
              "issuerDisplay": [
                {
                  "name": "Government Issuer",
                  "locale": "en-US",
                  "logo": { "uri": "https://issuer.example/logo.png", "alt_text": "Gov logo" }
                }
              ]
            }
            """
        )

        XCTAssertEqual(display?.name, "Government Issuer")
        XCTAssertEqual(display?.logoURI, "https://issuer.example/logo.png")
        XCTAssertEqual(display?.logoAltText, "Gov logo")
    }

    func testCredentialDetailsSurfacesIssuerDisplayFromCredentialMetadata() {
        let credential = Credential(
            id: "cred-1",
            format: "vc+sd-jwt",
            credentialDataJSON: #"{"given_name":"Ada"}"#,
            issuer: "https://issuer.example",
            subject: "did:key:holder",
            label: "PID",
            addedAt: nil,
            metadataJSON: """
            {
              "issuerDisplay": [
                { "name": "Demo Issuer", "logo": { "uri": "https://issuer.example/logo.png" } }
              ]
            }
            """
        )

        let details = CredentialDisplayNormalizer.details(for: credential)
        XCTAssertEqual(details.issuerDisplay?.name, "Demo Issuer")
        XCTAssertEqual(details.issuerDisplay?.logoURI, "https://issuer.example/logo.png")
        XCTAssertEqual(details.cardSummary.issuer, "Demo Issuer")
    }

    func testParsesStoredCredentialDisplayFromMetadataJSON() {
        let display = StoredCredentialMetadataParser.credentialDisplay(
            from: """
            {
              "credentialDisplay": [
                {
                  "name": "Personal ID",
                  "locale": "en-US",
                  "logo": { "uri": "https://issuer.example/pid.png", "alt_text": "PID logo" },
                  "background_color": "#12107c",
                  "background_image": { "uri": "https://issuer.example/pid-bg.png" },
                  "text_color": "#FFFFFF"
                }
              ]
            }
            """
        )

        XCTAssertEqual(display?.name, "Personal ID")
        XCTAssertEqual(display?.logoURI, "https://issuer.example/pid.png")
        XCTAssertEqual(display?.logoAltText, "PID logo")
        XCTAssertEqual(display?.backgroundColor, "#12107c")
        XCTAssertEqual(display?.backgroundImageURI, "https://issuer.example/pid-bg.png")
        XCTAssertEqual(display?.textColor, "#FFFFFF")
    }

    func testCredentialDetailsSurfacesCredentialDisplayOnCardSummary() {
        let credential = Credential(
            id: "cred-1",
            format: "vc+sd-jwt",
            credentialDataJSON: #"{"given_name":"Ada"}"#,
            issuer: "https://issuer.example",
            subject: "did:key:holder",
            label: "PID",
            addedAt: nil,
            metadataJSON: """
            {
              "issuerDisplay": [
                { "name": "Demo Issuer", "logo": { "uri": "https://issuer.example/logo.png" } }
              ],
              "credentialDisplay": [
                {
                  "name": "Personal ID",
                  "logo": { "uri": "https://issuer.example/pid.png", "alt_text": "PID logo" },
                  "background_color": "#12107c",
                  "text_color": "#FFFFFF"
                }
              ]
            }
            """
        )

        let details = CredentialDisplayNormalizer.details(for: credential)
        XCTAssertEqual(details.credentialDisplay?.name, "Personal ID")
        XCTAssertEqual(details.cardSummary.backgroundColor, "#12107c")
        XCTAssertEqual(details.cardSummary.logoURI, "https://issuer.example/pid.png")
        XCTAssertEqual(details.cardSummary.logoAltText, "PID logo")
        XCTAssertEqual(details.cardSummary.title, "Personal ID")
        let storedCard = CredentialCardSummary.stored(from: credential)
        XCTAssertEqual(storedCard.title, details.cardSummary.title)
        XCTAssertEqual(storedCard.backgroundColor, details.cardSummary.backgroundColor)
        XCTAssertEqual(storedCard.backgroundImageURI, details.cardSummary.backgroundImageURI)
        XCTAssertEqual(storedCard.textColor, details.cardSummary.textColor)
        XCTAssertEqual(storedCard.logoURI, details.cardSummary.logoURI)
        XCTAssertEqual(storedCard.logoAltText, details.cardSummary.logoAltText)
    }

    private func syntheticPNGByteArrayJSON() -> String {
        "[" + syntheticPNGData.map { String($0) }.joined(separator: ",") + "]"
    }

    private var syntheticPNGData: Data {
        Self.syntheticPNGBytes
    }

    private static let syntheticPNGBytes = Data([
        0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    ])
    private static let syntheticJPEGData = Data([
        0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46,
    ])
    private static let syntheticPNGBase64 = syntheticPNGBytes.base64EncodedString()
    private static let syntheticJPEGBase64 = syntheticJPEGData.base64EncodedString()
    private static let validPNGData = fixtureData(named: "synthetic-signature", extension: "png")
    private static let validJPEGData = fixtureData(named: "synthetic-verification-document", extension: "jpg")
    private static let validPNGBase64 = validPNGData.base64EncodedString()
    private static let validJPEGBase64 = validJPEGData.base64EncodedString()
    private static let oversizedImageByteCount = 2_000_001

    private static func fixtureData(named name: String, extension fileExtension: String) -> Data {
        guard let url = Bundle(for: CredentialDisplayNormalizerTests.self)
            .url(forResource: name, withExtension: fileExtension) else {
            preconditionFailure("Missing synthetic image fixture: \(name).\(fileExtension)")
        }
        do {
            return try Data(contentsOf: url)
        } catch {
            preconditionFailure("Cannot load synthetic image fixture: \(error)")
        }
    }

    private static let isoDateFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.calendar = Calendar(identifier: .gregorian)
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateFormat = "yyyy-MM-dd'T'HH:mm:ss'Z'"
        return formatter
    }()
}

private extension ClaimItem {
    var textValue: String? {
        if case .text(let value) = self.value {
            return value
        }
        return nil
    }
}

private extension Collection {
    var single: Element? {
        count == 1 ? first : nil
    }
}

private extension DisplayValue {
    var resolvedImage: DisplayValue {
        if case .deferredImage(let source) = self { return source.resolve() }
        return self
    }
}
