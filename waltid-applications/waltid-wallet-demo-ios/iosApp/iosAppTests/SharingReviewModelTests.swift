import Foundation
@testable import WalletDemoSharingUI
@testable import WalletSDK
import XCTest

/// What the shared sharing review says about a request, for each transport that can produce one.
///
/// Mapping tests rather than rendering tests: the review model decides which sections exist, what they
/// claim and which actions are offered, so it is where a transport could start describing a request as
/// something it is not.
final class SharingReviewModelTests: XCTestCase {
    func testEffectiveConsentUsesDetailsLocaleForTreeChoicesAndInclusionReasons() throws {
        let city = #""home_address"."city""#
        let option = try PresentationCredentialOption(
            queryID: "employee", credential: .init(id: "one", format: "dc+sd-jwt", issuer: nil, subject: nil, label: "Identity", metadataJSON: #"{"credentialClaims":[{"path":["home_address"],"display":[{"locale":"en","name":"Address"},{"locale":"de","name":"Anschrift"}]},{"path":["home_address","city"],"display":[{"locale":"en","name":"City"},{"locale":"de","name":"Wohnort"}]},{"path":["home_address","country"],"display":[{"locale":"en","name":"Country"},{"locale":"de","name":"Land"}]},{"path":["home_address","postal_code"],"display":[{"locale":"en","name":"Postal code"},{"locale":"de","name":"Postleitzahl"}]}]}"#),
            disclosures: [
                .init(path: city, valueJSON: #""Vienna""#, disposition: .requiredSelective, name: "City"),
                .init(path: #""home_address"."country""#, valueJSON: #""AT""#, disposition: .selectable, name: "Country"),
                .init(
                    path: #""home_address"."postal_code""#,
                    valueJSON: #""1010""#,
                    disposition: .selectable,
                    name: "Postal code"
                ),
            ]
        )
        let prepared = effectivePrepared(#"{"home_address":{"city":"Vienna","country":"AT"}}"#)
        // English is first in the issuer metadata; a regional German preference must override it.
        for (locale, labels) in [
            ("de-AT", ["Anschrift", "Wohnort", "Land", "Postleitzahl"]),
            ("en-US", ["Address", "City", "Country", "Postal code"]),
            ("fr", ["Address", "City", "Country", "Postal code"]),
        ] {
            let details = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true, preferredLocales: [locale])
            XCTAssertEqual(details.groups.first { $0.id == "requested" }?.items.map(\.label), Array(labels.dropFirst()))
            let review = try EffectivePresentationReview(prepared: prepared,
                model: .init(request: .init(requester: nil), credentialOptions: [option]),
                selection: .init(credentials: [option.selection]), preferredLocales: [locale])
            let address = try XCTUnwrap(review.contributions.first?.nodes.first)
            XCTAssertEqual(address.label, labels[0])
            XCTAssertEqual(address.children.map(\.label), Array(labels.dropFirst()))
            XCTAssertEqual(address.children[1].reason, "Shared with \(labels[1])")
            XCTAssertEqual(address.children[1].choice?.item.label, labels[2])
            XCTAssertEqual(address.children[1].choice?.forcedReason, "Shared with \(labels[1])")
            XCTAssertEqual(address.children[2].choice?.item.label, labels[3])
            XCTAssertTrue(address.children[2].contextOnly)
        }
    }

    func testEffectiveReviewKeepsSourceIndexesParentsAndOptionalObjectTypes() throws {
        let option = effectiveOption()
        let prepared = effectivePrepared(#"{"employment":{"department":"Engineering","job_title":"Engineer"},"certifications":[{"name":"Cloud security"}]}"#)
        let review = try effectiveReview(prepared, option)
        let nodes = try XCTUnwrap(review.contributions.first).nodes
        let always = nodes.sharingSection(always: true)
        let requested = nodes.sharingSection(always: false)
        let employment = try XCTUnwrap(always.first { $0.path == [.key("employment")] })
        XCTAssertEqual(employment.children.map(\.label), ["Department"])
        let requestedEmployment = try XCTUnwrap(requested.first { $0.path == [.key("employment")] })
        XCTAssertEqual(requestedEmployment.children.first { $0.label == "Job title" }?.reason, "Required")
        let salary = try XCTUnwrap(requestedEmployment.children.first { $0.label == "Salary" })
        XCTAssertEqual(salary.kind, .object)
        XCTAssertEqual(salary.choice?.status, "Not shared")
        XCTAssertEqual(salary.choice?.item.label, "Salary", "SDK field-name fallbacks must be humanized")
        XCTAssertTrue(salary.contextOnly)
        XCTAssertEqual(salary.children.map(\.value), [.number("0"), .bool(false), .null])
        let cert = try XCTUnwrap(requested.first { $0.path == [.key("certifications")] }?.children.first)
        XCTAssertEqual(cert.path, [.key("certifications"), .index(1)])
        XCTAssertEqual(cert.label, "Cloud security")
        XCTAssertEqual(cert.reason, "Required")
        XCTAssertNil(cert.children.first?.reason, "Children of a requested object must not be called extra sharing")
        XCTAssertFalse(nodes.flatMap { $0.children }.contains { $0.label == "Manager name" })
    }

    func testEffectiveConsentOrdersRootClaimsAfterOptionalInsertion() throws {
        let metadata = """
            {"credentialClaims":[
                {"path":["first"],"display":[{"name":"First"}]},
                {"path":["second"],"display":[{"name":"Second"}]}
            ]}
            """
        let option = try PresentationCredentialOption(queryID: "employee",
            credential: .init(id: "one", format: "dc+sd-jwt", issuer: nil, subject: nil, label: "Identity", metadataJSON: metadata),
            disclosures: [
                .init(path: "second", valueJSON: #""B""#, disposition: .requiredSelective, name: "Second"),
                .init(path: "first", valueJSON: #""A""#, disposition: .selectable, name: "First"),
            ])
        let optional = PresentationDisclosureSelection(queryID: "employee", credentialID: "one", path: "first")
        for selected in [false, true, false] {
            let claims = selected ? #"{"unranked_z":"Z","second":"B","unranked_a":"A","first":"A"}"#
                : #"{"unranked_z":"Z","second":"B","unranked_a":"A"}"#
            let keys = ["unranked_z", "second", "unranked_a"] + (selected ? ["first"] : [])
            let locations: [PresentationClaimLocation] = [
                .init(sourcePathJSON: "[]", receivedPathJSON: "[]", sharedBy: [], alwaysCarried: true),
            ] + keys.map { key in
                let path = "[\"\(key)\"]"
                let always = key.hasPrefix("unranked_")
                return .init(sourcePathJSON: path, receivedPathJSON: path,
                    sharedBy: always ? [] : [key], alwaysCarried: always)
            }
            let prepared = ReviewedPresentationClaims(credentials: [
                .init(queryID: "employee", credentialID: "one", format: "dc+sd-jwt",
                    claimsJSON: claims, wholeCredential: false, locations: locations),
            ])
            let nodes = try effectiveReview(prepared, option, disclosures: selected ? [optional] : []).contributions[0].nodes
            XCTAssertEqual(nodes.map(\.path), [[.key("first")], [.key("second")], [.key("unranked_z")], [.key("unranked_a")]])
            XCTAssertEqual(nodes.sharingSection(always: false).map(\.label), ["First", "Second"])
            XCTAssertEqual(nodes.sharingSection(always: true).map(\.path), [[.key("unranked_z")], [.key("unranked_a")]])
            let first = try XCTUnwrap(nodes.first { $0.path == [.key("first")] })
            XCTAssertEqual(first.choice?.selection, optional)
            XCTAssertEqual(first.choice?.selected, selected)
            XCTAssertEqual(first.contextOnly, !selected)
        }
    }

    func testRootClaimStaysInIssuerOrderWhenOnlyAnotherRequirementSharesIt() throws {
        let metadata = """
            {"credentialClaims":[
                {"path":["first"],"display":[{"name":"First"}]},
                {"path":["second"],"display":[{"name":"Second"}]}
            ]}
            """
        let optional = PresentationDisclosure(path: "second", valueJSON: #""B""#, disposition: .selectable, name: "Second")
        let required = PresentationDisclosure(path: "first", valueJSON: #""A""#, disposition: .requiredSelective, name: "First")
        func option(_ query: String, _ disclosures: [PresentationDisclosure]) throws -> PresentationCredentialOption {
            try .init(queryID: query,
                credential: .init(id: "one", format: "dc+sd-jwt", issuer: nil, subject: nil, label: "Identity", metadataJSON: metadata),
                disclosures: disclosures)
        }
        func contribution(_ query: String, _ claims: String, _ key: String? = nil) -> PresentationCredentialClaims {
            var locations: [PresentationClaimLocation] = [
                .init(sourcePathJSON: "[]", receivedPathJSON: "[]", sharedBy: [], alwaysCarried: true),
            ]
            if let key {
                let path = "[\"\(key)\"]"
                locations.append(.init(sourcePathJSON: path, receivedPathJSON: path, sharedBy: [key], alwaysCarried: false))
            }
            return .init(queryID: query, credentialID: "one", format: "dc+sd-jwt",
                claimsJSON: claims, wholeCredential: false, locations: locations)
        }
        let first = try option("a", [required, optional])
        let second = try option("b", [optional])
        let firstChoice = PresentationDisclosureSelection(queryID: "a", credentialID: "one", path: "second")
        let secondChoice = PresentationDisclosureSelection(queryID: "b", credentialID: "one", path: "second")
        let model = SharingReviewModel(request: .init(requester: nil), credentialOptions: [first, second])
        for sharedBySecond in [false, true, false] {
            let prepared = ReviewedPresentationClaims(credentials: [
                contribution("a", #"{"first":"A"}"#, "first"),
                sharedBySecond ? contribution("b", #"{"second":"B"}"#, "second") : contribution("b", "{}"),
            ])
            let review = try EffectivePresentationReview(prepared: prepared, model: model,
                selection: .init(credentials: [first.selection, second.selection], disclosures: sharedBySecond ? [secondChoice] : []))
            let firstContribution = try XCTUnwrap(review.contributions.first { $0.id == first.selection.id })
            let requested = firstContribution.nodes.sharingSection(always: false)
            XCTAssertEqual(requested.map(\.label), ["First", "Second"])
            XCTAssertTrue(firstContribution.detachedChoices.isEmpty)
            let statusRow = try XCTUnwrap(requested.first { $0.path == [.key("second")] })
            XCTAssertTrue(statusRow.contextOnly)
            XCTAssertEqual(statusRow.choice?.selection, firstChoice)
            XCTAssertEqual(statusRow.choice?.selected, false)
            XCTAssertEqual(statusRow.choice?.included, sharedBySecond)
            XCTAssertEqual(statusRow.choice?.status, sharedBySecond ? "Shared by another selected requirement" : "Not shared")
            if sharedBySecond {
                XCTAssertNil(statusRow.value)
                let secondContribution = try XCTUnwrap(review.contributions.first { $0.id == second.selection.id })
                XCTAssertEqual(secondContribution.nodes.first?.value, .text("B"))
            }
        }
    }

    func testMergedRequirementsRetainQuerySpecificChoicesInIssuerOrder() throws {
        let metadata = #"""
            {"credentialClaims":[{"path":["first"]},{"path":["second"]},{"path":["details","note"]}]}
            """#
        let first = PresentationDisclosure(path: "first", valueJSON: #""A""#, disposition: .requiredSelective, name: "First")
        let second = PresentationDisclosure(path: "second", valueJSON: #""B""#, disposition: .selectable, name: "Second")
        let note = PresentationDisclosure(path: #""details"."note""#, valueJSON: #""Withheld""#, disposition: .selectable, name: "Note")
        let requiredSecond = PresentationDisclosure(path: "second", valueJSON: #""B""#, disposition: .requiredSelective, name: "Second")
        func option(_ query: String, _ disclosures: [PresentationDisclosure]) throws -> PresentationCredentialOption {
            try .init(queryID: query,
                credential: .init(id: "one", format: "dc+sd-jwt", issuer: nil, subject: nil, label: "Identity", metadataJSON: metadata),
                disclosures: disclosures)
        }
        func contribution(_ query: String, key: String, claims: String) -> PresentationCredentialClaims {
            let path = "[\"\(key)\"]"
            return .init(queryID: query, credentialID: "one", format: "dc+sd-jwt", claimsJSON: claims,
                wholeCredential: false, locations: [
                    .init(sourcePathJSON: "[]", receivedPathJSON: "[]", sharedBy: [], alwaysCarried: true),
                    .init(sourcePathJSON: path, receivedPathJSON: path, sharedBy: [key], alwaysCarried: false),
                ])
        }
        let a = try option("a", [first, second, note])
        let b = try option("b", [first])
        let c = try option("c", [requiredSecond])
        let aClaims = contribution("a", key: "first", claims: #"{"first":"A"}"#)
        let bClaims = contribution("b", key: "first", claims: #"{"first":"A"}"#)
        let cClaims = contribution("c", key: "second", claims: #"{"second":"B"}"#)
        for (options, claims) in [([a, b, c], [aClaims, bClaims, cClaims]), ([b, a, c], [bClaims, aClaims, cClaims])] {
            let review = try EffectivePresentationReview(prepared: .init(credentials: claims),
                model: .init(request: .init(requester: nil), credentialOptions: options),
                selection: .init(credentials: Set(options.map(\.selection))))

            XCTAssertEqual(review.contributions.count, 2)
            let merged = try XCTUnwrap(review.contributions.first)
            let requested = merged.nodes.sharingSection(always: false)
            XCTAssertEqual(requested.map(\.path), [[.key("first")], [.key("second")], [.key("details")]])
            XCTAssertTrue(merged.detachedChoices.isEmpty)
            let status = try XCTUnwrap(requested.first { $0.path == [.key("second")] })
            XCTAssertTrue(status.contextOnly)
            XCTAssertNil(status.value)
            XCTAssertEqual(status.choice?.selection, .init(queryID: "a", credentialID: "one", path: "second"))
            XCTAssertEqual(status.choice?.selected, false)
            XCTAssertEqual(status.choice?.status, "Shared by another selected requirement")
            let noteRow = try XCTUnwrap(requested.first { $0.path == [.key("details")] }?.children.first)
            XCTAssertTrue(noteRow.contextOnly)
            XCTAssertEqual(noteRow.choice?.selection.queryID, "a")
            XCTAssertEqual(noteRow.choice?.status, "Not shared")
            let shared = try XCTUnwrap(review.contributions.first { $0.id == c.selection.id }?.nodes.first)
            XCTAssertFalse(shared.contextOnly)
            XCTAssertEqual(shared.value, .text("B"))
        }

        let overlappingOptions = [a, try option("b", [first, second]), c]
        let overlapping = try EffectivePresentationReview(prepared: .init(credentials: [aClaims, bClaims, cClaims]),
            model: .init(request: .init(requester: nil), credentialOptions: overlappingOptions),
            selection: .init(credentials: Set(overlappingOptions.map(\.selection))))
        XCTAssertEqual(overlapping.contributions.count, 3, "The same optional path must keep separate query controls")
        XCTAssertEqual(overlapping.contributions.compactMap { contribution in
            contribution.nodes.first { $0.path == [.key("second")] }?.choice?.selection.queryID
        }, ["a", "b"])
    }

    func testEffectiveReviewOptionalObjectRetainsItsShapeWhenSelectedAndDeselected() throws {
        let option = effectiveOption()
        let off = effectivePrepared(#"{"employment":{"job_title":"Engineer"}}"#)
        let on = effectivePrepared(#"{"employment":{"job_title":"Engineer","salary":{"amount":0,"eligible":false,"until":null}}}"#)
        let key = PresentationDisclosureSelection(queryID: "employee", credentialID: "one", path: #""employment"."salary""#)
        func salary(_ prepared: ReviewedPresentationClaims, selected: Bool) throws -> EffectiveClaimNode {
            let tree = try effectiveReview(prepared, option, disclosures: selected ? [key] : []).contributions[0].nodes.sharingSection(always: false)
            return try XCTUnwrap(tree.first { $0.label == "Employment" }?.children.first { $0.label == "Salary" })
        }
        let before = try salary(off, selected: false), included = try salary(on, selected: true), after = try salary(off, selected: false)
        XCTAssertEqual(before.path, included.path)
        XCTAssertEqual(before.kind, included.kind)
        XCTAssertEqual(before.children.map(\.value), included.children.map(\.value))
        XCTAssertEqual(included.choice?.status, "Shared")
        XCTAssertTrue(included.children.allSatisfy { $0.reason == nil })
        XCTAssertEqual(before, after)
    }

    func testCityShowsCollateralCountryWithoutInventingWithheldPostalCode() throws {
        let option = effectiveOption()
        let prepared = effectivePrepared(#"{"home_address":{"city":"Bengaluru","country":"IN"}}"#)
        let key = PresentationDisclosureSelection(queryID: "employee", credentialID: "one", path: #""home_address"."city""#)
        let nodes = try effectiveReview(prepared, option, disclosures: [key]).contributions[0].nodes.sharingSection(always: false)
        let address = try XCTUnwrap(nodes.first { $0.label == "Home address" })
        XCTAssertEqual(address.children.map(\.label), ["City", "Country"])
        XCTAssertEqual(address.children.first { $0.label == "Country" }?.reason, "Shared with City")
        XCTAssertEqual(address.children.first { $0.label == "City" }?.choice?.status, "Shared")
    }

    func testEffectiveReviewFailsClosedForMissingOrNonConcreteIdentityAndStaleCredentialSelection() throws {
        let option = effectiveOption()
        for locations in [[], [.init(sourcePathJSON: "[null]", receivedPathJSON: "[]", sharedBy: [], alwaysCarried: true)],
                          [.init(sourcePathJSON: "[]", receivedPathJSON: "[]", sharedBy: [], alwaysCarried: true)]] as [[PresentationClaimLocation]] {
            let prepared = ReviewedPresentationClaims(credentials: [.init(queryID: "employee", credentialID: "one",
                format: option.credential.format, claimsJSON: #"{"name":"Maya"}"#, wholeCredential: false, locations: locations)])
            XCTAssertThrowsError(try effectiveReview(prepared, option))
        }
        let model = SharingReviewModel(request: .init(requester: nil), credentialOptions: [option])
        XCTAssertThrowsError(try EffectivePresentationReview(prepared: effectivePrepared("{}"), model: model,
            selection: .init()))
        XCTAssertFalse(ClaimReviewState.loading().canConfirm)
        XCTAssertFalse(ClaimReviewState.failed("Unavailable").canConfirm)
    }

    func testSdkPathsPreserveQuotedKeysEmptyKeysAndTypedArraySegments() {
        XCTAssertEqual(ClaimPathExpression.sdkDisclosure(#""items".null."0"." ""#, format: "dc+sd-jwt").segments,
                       [.key("items"), .wildcard, .key("0"), .key(" ")])
        XCTAssertEqual(ClaimPathExpression.sdkDisclosure(#"["items",1,""]"#, format: "dc+sd-jwt").segments,
                       [.key("items"), .index(1), .key("")])
        XCTAssertNotEqual(ClaimPathExpression.sdkDisclosure(#""a.b".1"#, format: "dc+sd-jwt").segments,
                          ClaimPathExpression.sdkDisclosure(#""a"."b"."1""#, format: "dc+sd-jwt").segments)
    }

    func testOptionalArrayControlUsesIssuerMetadataAtItsOriginalIndex() throws {
        let base = effectiveOption()
        let option = try PresentationCredentialOption(
            queryID: base.queryID, credential: base.credential,
            disclosures: [.init(
                path: #""certifications".1"#,
                valueJSON: #"{"name":"Cloud security"}"#,
                disposition: .selectable,
                name: "SDK fallback"
            )]
        )
        let nodes = try effectiveReview(effectivePrepared("{}"), option).contributions[0].nodes.sharingSection(always: false)
        let candidate = try XCTUnwrap(nodes.first?.children.first)
        XCTAssertEqual(candidate.path, [.key("certifications"), .index(1)])
        XCTAssertEqual(candidate.label, "Cloud security")
        XCTAssertEqual(candidate.choice?.item.label, "Cloud security")
        XCTAssertEqual(candidate.choice?.status, "Not shared")
    }

    func testMdocRetentionAppearsOncePerElementAndKeepsDifferentRequestsSeparate() throws {
        let intents: [Bool?] = [true, false, nil]
        let options = try intents.indices.map { index in
            try PresentationCredentialOption(queryID: "query-\(index)",
                credential: .init(id: "card", format: "mso_mdoc", issuer: nil, subject: nil, label: "Identity"),
                disclosures: [.init(path: #""ns"."address""#, valueJSON: #"{"city":"Vienna"}"#, disposition: .requiredSelective)])
        }
        let contributions = zip(options, intents).map { option, intent in
            PresentationCredentialClaims(queryID: option.queryID, credentialID: "card", format: "mso_mdoc",
                claimsJSON: #"{"ns":{"address":{"city":"Vienna"}}}"#, wholeCredential: false,
                locations: ["[]", #"["ns"]"#, #"["ns","address"]"#, #"["ns","address","city"]"#].enumerated().map { index, path in
                    .init(sourcePathJSON: path, receivedPathJSON: path, sharedBy: index < 2 ? [] : [#""ns"."address""#],
                          alwaysCarried: false, intentToRetain: index < 2 ? nil : intent)
                })
        }
        let review = try EffectivePresentationReview(prepared: .init(credentials: contributions),
            model: .init(request: .init(requester: nil), credentialOptions: options),
            selection: .init(credentials: Set(options.map(\.selection))))
        let elements = try review.contributions.map { try XCTUnwrap($0.nodes.first?.children.first) }
        XCTAssertEqual(elements.map(\.retentionIntent), [.keep, .doNotKeep, .unspecified])
        XCTAssertEqual(elements.flatMap(\.children).map(\.retentionIntent), [nil, nil, nil])
        XCTAssertEqual(review.contributions.map(\.retentionIntents), [[.keep], [.doNotKeep], [.unspecified]])
    }

    func testEqualContributionsMergeOnlyWhenOriginalArrayIdentitiesAlsoMatch() throws {
        let base = effectiveOption()
        func option(_ query: String, index: Int) -> PresentationCredentialOption {
            try! PresentationCredentialOption(
                queryID: query, credential: base.credential,
                disclosures: [.init(
                    path: "\"certifications\".\(index)",
                    valueJSON: #"{"name":"Cloud security"}"#,
                    disposition: .requiredSelective,
                    name: "Certification"
                )]
            )
        }
        let raw = effectivePrepared(#"{"certifications":[{"name":"Cloud security"}]}"#).credentials[0]
        func contribution(_ query: String, index: Int) -> PresentationCredentialClaims {
            .init(queryID: query, credentialID: raw.credentialID, format: raw.format, claimsJSON: raw.claimsJSON,
                wholeCredential: false, locations: raw.locations.map {
                    .init(sourcePathJSON: $0.sourcePathJSON.replacingOccurrences(of: ",1", with: ",\(index)"),
                        receivedPathJSON: $0.receivedPathJSON,
                        sharedBy: $0.sharedBy.map { $0.replacingOccurrences(of: ".1", with: ".\(index)") }, alwaysCarried: $0.alwaysCarried)
                })
        }
        for index in [1, 2] {
            let options = [option("first", index: 1), option("second", index: index)]
            let model = SharingReviewModel(request: .init(requester: nil), credentialOptions: options)
            let review = try EffectivePresentationReview(prepared: .init(credentials: [
                contribution("first", index: 1), contribution("second", index: index)]), model: model,
                selection: .init(credentials: Set(options.map(\.selection))))
            XCTAssertEqual(review.groups.count, 1)
            XCTAssertEqual(review.contributions.count, index == 1 ? 1 : 2)
            if index == 2 {
                let sourcePaths = review.contributions.compactMap { $0.nodes.first?.children.first?.path }
                XCTAssertEqual(sourcePaths, [[.key("certifications"), .index(1)], [.key("certifications"), .index(2)]])
            }
        }
    }

    private func effectiveOption() -> PresentationCredentialOption {
        let disclosures: [PresentationDisclosure] = [
            .init(
                path: #""employment"."job_title""#,
                valueJSON: #""Engineer""#,
                disposition: .requiredSelective,
                name: "Job title"
            ),
            .init(
                path: #""certifications".1"#,
                valueJSON: #"{"name":"Cloud security"}"#,
                disposition: .requiredSelective,
                name: "Cloud security"
            ),
            .init(
                path: #""employment"."salary""#,
                valueJSON: #"{"amount":0,"eligible":false,"until":null}"#,
                disposition: .selectable,
                name: "salary"
            ),
            .init(path: #""home_address"."city""#, valueJSON: #""Bengaluru""#, disposition: .selectable, name: "City"),
        ]
        return try! PresentationCredentialOption(
            queryID: "employee", credential: .init(id: "one", format: "dc+sd-jwt", issuer: nil, subject: nil, label: "Employee", metadataJSON: #"{"credentialClaims":[{"path":["certifications",1],"display":[{"name":"Cloud security"}]}]}"#),
            disclosures: disclosures
        )
    }

    private func effectiveReview(_ prepared: ReviewedPresentationClaims, _ option: PresentationCredentialOption,
                                 disclosures: Set<PresentationDisclosureSelection> = []) throws -> EffectivePresentationReview {
        try .init(prepared: prepared, model: .init(request: .init(requester: nil), credentialOptions: [option]),
            selection: .init(credentials: [option.selection], disclosures: disclosures))
    }

    private func effectivePrepared(_ claims: String) -> ReviewedPresentationClaims {
        var locations: [PresentationClaimLocation] = []
        func encoded(_ path: [ClaimPathExpression.Segment]) -> String {
            let values: [Any] = path.map { switch $0 { case .key(let key): return key; case .index(let index): return index; case .wildcard: return NSNull() } }
            return String(data: try! JSONSerialization.data(withJSONObject: values), encoding: .utf8)!
        }
        func walk(_ value: CredentialDisplayJSONValue, received: [ClaimPathExpression.Segment]) {
            var source = received
            if source.count >= 2, source[0] == .key("certifications"), source[1] == .index(0) { source[1] = .index(1) }
            var causes: [String] = []
            if source.starts(with: [.key("certifications"), .index(1)]) { causes = [#""certifications".1"#] }
            if source.starts(with: [.key("employment"), .key("job_title")]) { causes = [#""employment"."job_title""#] }
            if source.starts(with: [.key("employment"), .key("salary")]) { causes = [#""employment"."salary""#] }
            if source.starts(with: [.key("home_address")]) { causes = [#""home_address"."city""#] }
            locations.append(.init(sourcePathJSON: encoded(source), receivedPathJSON: encoded(received), sharedBy: causes, alwaysCarried: causes.isEmpty))
            switch value {
            case .object(let fields): fields.forEach { walk($0.value, received: received + [.key($0.key)]) }
            case .array(let values): for (index, child) in values.enumerated() { walk(child, received: received + [.index(index)]) }
            default: break
            }
        }
        walk(CredentialDisplayJSONParser.parse(claims)!, received: [])
        return .init(credentials: [.init(queryID: "employee", credentialID: "one", format: "dc+sd-jwt",
            claimsJSON: claims, wholeCredential: false, locations: locations)])
    }



    func testPaymentScheduleAndMonetaryTermsKeepTheirGroupsAndIssuerPlacement() throws {
        let fixtures = try WalletVisualFixtures()
        let schedule: Set<[String]> = [["recurrence", "start_date"], ["recurrence", "end_date"],
            ["recurrence", "number"], ["recurrence", "frequency"]]
        let terms = Set(["amount_variable", "min_amount", "max_amount", "total_amount", "initial_amount", "initial_amount_number", "apr"]
            .map { ["recurrence", "mit_options", $0] })
        let consent = try fixtures.payment(recurring: true)
        let fields = try XCTUnwrap(PaymentReviewState.ready(consent).displays(transactions: []).first).fields
        XCTAssertEqual(Set(fields.filter { $0.group == .timing }.map(\.paymentPath)), schedule)
        XCTAssertEqual(Set(fields.filter { $0.group == .terms }.map(\.paymentPath)), terms)
        XCTAssertEqual(fields.map(\.placement), consent.fields.map(\.placement))
        XCTAssertEqual(fields.map(\.item.label), consent.fields.map(\.label))
        XCTAssertEqual(fields.map(\.item.rawValue), consent.fields.map { Optional($0.value) })
        let scheduled = try XCTUnwrap(PaymentReviewState.ready(fixtures.payment(recurring: false)).displays(transactions: []).first)
        XCTAssertEqual(scheduled.fields.filter { $0.group == .timing }.map(\.paymentPath), [["execution_date"]])
    }

    func testSoleRequiredMatchesHaveNoSelectionControlButAlternativesRemainSelectable() throws {
        let identity = option(queryID: "pid", credentialID: "one")
        let address = option(queryID: "address", credentialID: "two")
        let request = SharingRequest(requester: nil)
        XCTAssertFalse(SharingReviewModel(request: request, credentialOptions: [identity]).allowsCredentialSelection(identity))
        let both = SharingReviewModel(request: request, credentialOptions: [identity, address],
            credentialRequirements: [try .init(options: [["pid", "address"]])])
        XCTAssertFalse(both.allowsCredentialSelection(identity))
        XCTAssertFalse(both.allowsCredentialSelection(address))
        let either = SharingReviewModel(request: request, credentialOptions: [identity, address],
            credentialRequirements: [try .init(options: [["pid"], ["address"]])])
        XCTAssertTrue(either.allowsCredentialSelection(identity))
        XCTAssertTrue(either.allowsCredentialSelection(address))
        let alternatives = SharingReviewModel(request: request,
            credentialOptions: [identity, option(queryID: "pid", credentialID: "second-copy")])
        XCTAssertTrue(alternatives.allowsCredentialSelection(identity))
        XCTAssertTrue(alternatives.requiresQuery("pid"))
        let optional = SharingReviewModel(request: request, credentialOptions: alternatives.credentialOptions,
            credentialRequirements: [try .init(options: [["pid"]], required: false)])
        XCTAssertFalse(optional.requiresQuery("pid"))
        XCTAssertTrue(optional.initialSelection().credentials.isEmpty)
    }

    // MARK: - Requester identity

    func testNormalOpenIDReviewIsHeadedByVerifierMetadataAndNotByAVerifiedOrigin() throws {
        let review = try openIDPreview(
            verifierMetadata: VerifierMetadata(
                display: MetadataDisplay(name: "Example Verifier", locale: "en", logoURI: nil, logoAltText: nil),
                clientURI: "https://verifier.example",
                policyURI: "https://verifier.example/privacy",
                termsOfServiceURI: nil
            )
        ).sharingReview()

        XCTAssertEqual(review.request.requestEvidence, .init(authentication: .unauthenticated, metadataSource: .requester))
        let requester = try? XCTUnwrap(review.request.requester)
        XCTAssertEqual(requester?.display?.name, "Example Verifier")
        XCTAssertEqual(
            requester?.verifiedOrigin,
            nil,
            "A plain OpenID4VP request has no platform-verified origin, and claiming one would present a self-asserted client ID as authenticated"
        )
        XCTAssertEqual(
            requester?.details.map(\.label),
            ["Client URI", "Privacy policy", "Terms of service"]
        )
        XCTAssertEqual(requester?.details.first { $0.label == "Privacy policy" }?.linkURI, "https://verifier.example/privacy")
    }

    func testARequestWithoutVerifierMetadataStillNamesActualReplyRecipient() throws {
        let review = try openIDPreview(verifierMetadata: nil).sharingReview()

        XCTAssertEqual(review.request.requestEvidence, .init(authentication: .unauthenticated))
        XCTAssertEqual(review.request.replyDestination?.summary, "https://verifier.example")
        XCTAssertNil(
            review.request.requester,
            "An empty requester section would read as a named requester whose name happens to be missing"
        )
    }

    func testVerifierMetadataCarryingNothingUsableIsTreatedAsAbsent() throws {
        let review = try openIDPreview(
            verifierMetadata: VerifierMetadata(
                display: MetadataDisplay(name: "   ", locale: nil, logoURI: nil, logoAltText: nil),
                clientURI: nil,
                policyURI: nil,
                termsOfServiceURI: nil
            )
        ).sharingReview()

        XCTAssertNil(review.request.requester)
        XCTAssertEqual(review.request.requestEvidence, .init(authentication: .unauthenticated))
    }

    func testAnnexCReviewIsHeadedByTheVerifiedOriginTheWalletWillBindTheResponseTo() throws {
        let review = annexCPreview(verifiedOrigin: "https://reader.example").sharingReview()
        XCTAssertNil(review.request.requestEvidence)
        let requester = try? XCTUnwrap(review.request.requester)

        XCTAssertEqual(requester?.fallbackName, "https://reader.example")
        XCTAssertEqual(
            requester?.verifiedOrigin,
            "https://reader.example",
            "The origin is the only authenticated fact about an Annex C caller, so it must stay marked as verified"
        )
        XCTAssertNil(
            requester?.display,
            "Annex C carries no verifier display metadata, and inventing one would name a caller the request never named"
        )
    }

    func testTheReviewDoesNotReinterpretTheOriginTheKMPCanonicalizerReturned() throws {
        let review = annexCPreview(verifiedOrigin: "https://Reader.Example:443/").sharingReview()

        XCTAssertEqual(
            review.request.requester?.verifiedOrigin,
            "https://Reader.Example:443/",
            "Canonicalization belongs to the shared KMP layer; normalizing again here could disagree with what the verifier bound its request to"
        )
    }

    func testAnOriginThatHeadsTheRequesterSectionIsCaptionedAsVerifiedAndNotRepeated() throws {
        let requester = annexCPreview(verifiedOrigin: "https://reader.example").sharingReview().request.requester

        XCTAssertEqual(requester?.identityName, "https://reader.example")
        XCTAssertEqual(
            requester?.identityNameCaption,
            SharingRequester.verifiedOriginLabel,
            "An uncaptioned heading reads as one more self-asserted requester claim, and the origin is the only authenticated one"
        )
        XCTAssertEqual(
            requester?.detailRows.filter { $0.value?.isEmpty == false }.map(\.label),
            [],
            "The origin already heads the section, so a labelled row repeating it would read as a second, independent requester fact"
        )
    }

    func testAnOriginBesideSelfAssertedMetadataIsALabelledRowRatherThanACaption() {
        let requester = SharingRequester(
            display: MetadataDisplay(name: "Example Verifier", locale: "en", logoURI: nil, logoAltText: nil),
            fallbackName: "https://verifier.example",
            verifiedOrigin: "https://verifier.example",
            details: [SharingDetail(label: "Privacy policy", value: "https://verifier.example/privacy")]
        )

        XCTAssertEqual(requester.identityName, "Example Verifier")
        XCTAssertNil(
            requester.identityNameCaption,
            "The heading here is self-asserted metadata, and captioning it as verified would present it as authenticated"
        )
        XCTAssertEqual(
            requester.detailRows.map { [$0.label, $0.value ?? ""] },
            [
                [SharingRequester.verifiedOriginLabel, "https://verifier.example"],
                ["Privacy policy", "https://verifier.example/privacy"],
            ],
            "The origin stays visible under its own label: a review showing only the name a request asked to be called would hide the one verified fact"
        )
    }

    // MARK: - Reader trust

    func testAProtocolWithoutReaderAuthenticationGetsNoReaderTrustState() throws {
        XCTAssertNil(
            try openIDPreview().sharingReview().request.readerTrust,
            "OpenID4VP has no reader to be trusted or untrusted, so any state here would describe something the request does not contain"
        )
        XCTAssertNil(
            ReaderTrust.notApplicable.sharingReaderTrust(),
            "notApplicable is the absence of the concept, not a trust outcome"
        )
    }

    func testAnUnauthenticatedReaderIsReportedAsAnonymousRatherThanAsAFailure() throws {
        XCTAssertEqual(ReaderTrust.notAuthenticated.sharingReaderTrust(), .notAuthenticated)
        XCTAssertEqual(
            annexCPreview(readerTrust: .notAuthenticated).sharingReview().request.readerTrust,
            .notAuthenticated
        )
    }

    func testPendingReaderAuthenticationIsReportedAsStillToBeCheckedNotAsUntrusted() {
        XCTAssertEqual(
            ReaderTrust.pendingRawRequest.sharingReaderTrust(),
            .pendingVerification,
            "Apple withholding the raw request until consent is the normal two-stage flow, not a trust outcome"
        )
        XCTAssertNotEqual(ReaderTrust.pendingRawRequest.sharingReaderTrust(), .notAuthenticated)
    }

    func testAnUntrustedReaderCarriesTheTrustPolicyReasonRatherThanASignatureVerdict() throws {
        XCTAssertEqual(
            ReaderTrust.untrusted(reason: "No configured trust anchor").sharingReaderTrust(),
            .untrusted(reason: "No configured trust anchor")
        )
        XCTAssertEqual(
            annexCPreview(readerTrust: .untrusted(reason: "No configured trust anchor"))
                .sharingReview().request.readerTrust,
            .untrusted(reason: "No configured trust anchor")
        )
    }

    func testATrustedReaderCarriesTheIdentityTheWalletCanVouchFor() throws {
        XCTAssertEqual(
            ReaderTrust.trusted(certificateSubject: "CN=Reader").sharingReaderTrust(),
            .trusted(readerIdentity: "CN=Reader")
        )
        XCTAssertEqual(
            annexCPreview(readerTrust: .trusted(certificateSubject: "CN=Reader"))
                .sharingReview().request.readerTrust,
            .trusted(readerIdentity: "CN=Reader")
        )
    }

    func testEveryReaderTrustStateIsDistinctSoTheUserCanTellThemApart() {
        let states: [SharingReaderTrust?] = [
            ReaderTrust.notApplicable.sharingReaderTrust(),
            ReaderTrust.notAuthenticated.sharingReaderTrust(),
            ReaderTrust.pendingRawRequest.sharingReaderTrust(),
            ReaderTrust.untrusted(reason: "no anchor").sharingReaderTrust(),
            ReaderTrust.trusted(certificateSubject: "CN=Reader").sharingReaderTrust(),
        ]

        XCTAssertEqual(Set(states.map(String.init(describing:))).count, states.count)
    }

    // MARK: - Response protection

    func testAnUnencryptedOpenIDResponseIsReportedAsUnencryptedRatherThanAsUnknown() throws {
        XCTAssertEqual(try openIDPreview().sharingReview().request.responseProtection, SharingResponseProtection.none)
    }

    func testAnEncryptedOpenIDResponseReportsTheJWEAlgorithmsAndVerifierKey() throws {
        let review = try openIDPreview(
            responseEncryption: .required(
                ResponseEncryptionDetails(
                    keyManagementAlgorithm: "ECDH-ES",
                    contentEncryptionAlgorithm: "A128GCM",
                    verifierKeyID: "verifier-key-1",
                    verifierKeyThumbprint: "thumb-1"
                )
            )
        ).sharingReview()

        XCTAssertEqual(
            review.request.responseProtection,
            .encrypted(
                mechanism: .jwe,
                keyManagementAlgorithm: "ECDH-ES",
                contentEncryptionAlgorithm: "A128GCM",
                verifierKeyID: "verifier-key-1",
                verifierKeyThumbprint: "thumb-1"
            )
        )
        XCTAssertEqual(SharingEncryptionMechanism.jwe.displayName, "JWE encrypted response")
    }

    func testAnnexCReportsTheHPKESuiteISO180137MandatesRatherThanAskingWhetherEncryptionWasRequested() throws {
        let review = annexCPreview().sharingReview()

        XCTAssertEqual(
            review.request.responseProtection,
            .encrypted(
                mechanism: .annexCHPKE,
                keyManagementAlgorithm: "DHKEM(P-256, HKDF-SHA256)",
                contentEncryptionAlgorithm: "AES-128-GCM"
            )
        )
        XCTAssertEqual(SharingEncryptionMechanism.annexCHPKE.displayName, "ISO 18013-7 Annex C HPKE")
        XCTAssertNotEqual(review.request.responseProtection, SharingResponseProtection.none)
    }

    // MARK: - Transaction data and technical details

    func testTransactionDataIsGroupedForReviewOnTheNormalOpenIDPath() throws {
        let review = try openIDPreview(transactionData: [
            PresentationTransactionData(
                type: "urn:test:payment",
                displayName: "Payment authorization",
                credentialQueryIDs: ["pid"],
                rawJSON: #"{"type":"urn:test:payment","amount":"42.00 EUR"}"#,
                detailsJSON: #"{"amount":"42.00 EUR"}"#
            ),
        ]).sharingReview()

        XCTAssertEqual(
            review.request.transactionData.map(\.title),
            ["Payment authorization"],
            "The authorized transaction is headed by the profile's label, not by its transaction_data type"
        )
        let items = review.request.transactionData.flatMap(\.items)
        XCTAssertFalse(review.request.hasPaymentTransaction, "A payment-like label is not a supported payment type")
        XCTAssertTrue(
            items.contains { $0.value == .text("42.00 EUR") },
            "Transaction authorization must be reviewable as claims, not as a raw JSON dump"
        )
        XCTAssertTrue(
            items.contains { $0.value == .text("urn:test:payment") },
            "The transaction type stays visible, since the label is chosen by the wallet profile rather than by the request"
        )
    }

    func testPaymentDisplayUsesKnownTypesAndNeverSubstitutesForRequiredConsent() throws {
        for type in ["urn:eudi:sca:payment:1", "org.waltid.transaction-data.payment-authorization"] {
            let review = try openIDPreview(transactionData: [PresentationTransactionData(
                type: type, displayName: "Localized profile title", credentialQueryIDs: ["pid"],
                rawJSON: #"{"amount":"42.00","currency":"EUR","payee":{"name":"Store"}}"#,
                detailsJSON: #"{"amount":"42.00","currency":"EUR","payee":{"name":"Store"}}"#
            )]).sharingReview()
            XCTAssertTrue(review.request.hasPaymentTransaction)
            let transactions = review.request.transactionData
            let state: PaymentReviewState = type == "urn:eudi:sca:payment:1" ? .mdoc(unsigned: true) : .notRequired
            let display = try XCTUnwrap(state.displays(transactions: transactions).first)
            XCTAssertEqual(display.requiresUnsignedRequestWarning, state.unsigned)
            let values = display.fields.filter { $0.placement == .prominent }.map(\.item.value)
            XCTAssertEqual(values.count, 3)
            for value in ["42.00", "EUR", "Store"] { XCTAssertTrue(values.contains(.text(value))) }
            XCTAssertFalse(display.technical.contains { $0.pathComponents.dropFirst().first == "details" })
            if type == "urn:eudi:sca:payment:1" {
                XCTAssertTrue(PaymentReviewState.notRequired.displays(transactions: transactions).isEmpty)
                for state: PaymentReviewState in [.loading, .blocked("Missing issuer instructions")] {
                    XCTAssertTrue(state.displays(transactions: transactions).isEmpty)
                    XCTAssertFalse(state.canConfirm)
                }
                let consent = PaymentConsent(revision: "validated", locale: "en", title: "Review payment", securityHint: nil,
                    affirmativeAction: "Pay", denialAction: nil, requiresUnsignedRequestWarning: true, fields: [])
                XCTAssertEqual(PaymentReviewState.ready(consent).displays(transactions: transactions).map(\.id), ["validated"])
            }
        }
    }

    func testReviewedTransactionsKeepTheirSelectedCardsAndUseOnlyAuthenticatedPaymentInstructions() throws {
        let card = PresentationCredentialSelection(queryID: "pay", credentialID: "card")
        let address = PresentationCredentialSelection(queryID: "delivery", credentialID: "home")
        let consent = PaymentConsent(revision: "approved", locale: "en", title: "Review payment", securityHint: nil,
            affirmativeAction: "Pay", denialAction: nil, requiresUnsignedRequestWarning: true, fields: [])
        let transactions = CredentialDisplayNormalizer.reviewedTransactions([
            .init(type: "urn:example:delivery", displayName: "Delivery", authorizer: address,
                  detailsJSON: #"{"service":"post"}"#, payment: nil, isMdocPayment: false, requiresUnsignedRequestWarning: false),
            .init(type: "urn:eudi:sca:payment:1", displayName: "Payment", authorizer: card,
                  detailsJSON: #"{"payload":{"transaction_id":"omitted"}}"#, payment: consent,
                  isMdocPayment: false, requiresUnsignedRequestWarning: true),
        ])
        let groups = transactions.map(\.group)
        XCTAssertEqual(groups.compactMap(\.authorizer), [address, card])
        XCTAssertEqual(transactions.map(\.payment), [.notRequired, .ready(consent)])
        let legacy = ClaimGroup(id: "legacy", title: "Payment", items: [], transactionType: "org.waltid.transaction-data.payment-authorization")
        for (state, proof): (PaymentReviewState, PaymentSigningProof) in [(.ready(consent), .issuerInstructed), (.mdoc(unsigned: true), .mdoc)] {
            let displays = state.displays(transactions: [groups[1], legacy])
            XCTAssertEqual(displays.map(\.signingProof), [proof, nil])
            XCTAssertEqual(displays.map(\.requiresUnsignedRequestWarning), [true, false])
        }
        XCTAssertTrue(groups[0].items.contains { $0.value == .text("post") })
        XCTAssertFalse(groups[1].items.contains { $0.value == .text("omitted") })
        let advertised = try demoTransactionProfiles(advertised: ["urn:eudi:sca:payment:1", "urn:unknown"])
        XCTAssertEqual(advertised, [.payment(allowMdoc: true)])
    }

    func testCombinedPaymentActionUsesOneVisibleExactAmountAndFallsBackForAmbiguousTerms() throws {
        let amount = PaymentConsentField(label: "Amount", description: nil, value: "9007199254740993.010", placement: .prominent, path: ["amount"])
        let currency = PaymentConsentField(label: "Currency", description: nil, value: "EUR", placement: .main, path: ["currency"])
        let fields = [amount, currency]
        let payment = try paymentDisplay(fields)
        XCTAssertEqual(payment.amountAction(), "Pay €9007199254740993.010")
        for extra in [amount,
            .init(label: "Estimated", description: nil, value: "true", placement: .omitted, path: ["amount_estimated"]),
            .init(label: "Repeats", description: nil, value: "monthly", placement: .main, path: ["recurrence", "frequency"])] {
            XCTAssertNil(try paymentDisplay(fields + [extra]).amountAction())
        }
        let hidden = PaymentConsentField(label: "Currency", description: nil, value: "EUR", placement: .omitted, path: ["currency"])
        XCTAssertNil(try paymentDisplay([amount, hidden]).amountAction())
    }

    func testPaymentTimestampPathsPreserveTypedInstantsAndOriginalStrings() throws {
        let raw = "2026-10-25T02:30:00.123456789+02:00"
        let paths = [["date_time"], ["execution_date"], ["recurrence", "start_date"], ["recurrence", "end_date"]]
        let fields = paths.map { PaymentConsentField(label: "Issuer label", description: "Description", value: raw,
            placement: .main, path: $0) }
        let display = try paymentDisplay(fields)
        let expected = try XCTUnwrap(WalletInstant.parseTimestamp("2026-10-25T00:30:00.123456789Z"))
        for (index, field) in display.fields.enumerated() {
            XCTAssertEqual(field.item.value, .instant(expected))
            XCTAssertEqual(field.item.pathComponents, paths[index])
            XCTAssertEqual(field.item.rawValue, raw)
            XCTAssertEqual(field.item.label, "Issuer label")
            XCTAssertEqual(field.description, "Description")
            XCTAssertEqual(field.placement, .main)
        }
        XCTAssertTrue(fields.allSatisfy { $0.value == raw })
    }

    func testPaymentLabelsUnknownPathsAndUnsupportedTimestampTextStayVerbatim() throws {
        let date = "2026-10-25T00:30:00Z"
        let fields = [
            PaymentConsentField(label: "Execution date", description: nil, value: date, placement: .main),
            PaymentConsentField(label: "Issued at", description: nil, value: date, placement: .main, path: ["transaction_id"]),
        ] + ["2026-10-25", "2026-10-25T00:30:00", "2026-10-25T00:30:00.1234567891Z", "invalid"].map {
            PaymentConsentField(label: "Issuer label", description: nil, value: $0, placement: .details, path: ["execution_date"])
        }
        let display = try paymentDisplay(fields)
        XCTAssertEqual(display.fields.map(\.item.value), fields.map { .text($0.value) })
        XCTAssertEqual(display.fields.map(\.item.rawValue), fields.map(\.value))
    }

    private func paymentDisplay(_ fields: [PaymentConsentField]) throws -> PaymentDisplay {
        let consent = PaymentConsent(revision: "revision", locale: "en", title: nil, securityHint: nil,
            affirmativeAction: "Pay", denialAction: nil, requiresUnsignedRequestWarning: false, fields: fields)
        return try XCTUnwrap(PaymentReviewState.ready(consent).displays(transactions: []).first)
    }

    func testAnnexCHasNoTransactionDataAndNoOpenIDRequestParametersToShow() throws {
        let review = annexCPreview().sharingReview()

        XCTAssertNil(review.request.responseDestination)
        XCTAssertTrue(review.request.transactionData.isEmpty)
        XCTAssertEqual(
            review.request.technicalDetails.map(\.label),
            ["Requested documents"],
            "A client ID, state or response URI here would be values the Annex C request never carried"
        )
        XCTAssertEqual(
            review.request.technicalDetails.first?.value,
            "org.iso.18013.5.1.mDL",
            "Requested document types come from the parsed request the raw request must later match"
        )
    }

    func testOpenIDSeparatesTheReplyDestinationFromTechnicalDetails() throws {
        let review = try openIDPreview().sharingReview()

        XCTAssertEqual(review.request.responseDestination?.absoluteString, "https://verifier.example/response")
        XCTAssertEqual(
            review.request.technicalDetails.map(\.label),
            ["Client ID", "State", "Nonce"]
        )
        XCTAssertEqual(review.request.technicalDetails.first { $0.label == "State" }?.value, "state-123")
        XCTAssertEqual(review.request.technicalDetails.first { $0.label == "Nonce" }?.value, "nonce-456")
    }

    func testReplyDestinationKeepsSignificantPortsAndShowsAmbiguousOrDifferentAddressesInFull() throws {
        let website = try XCTUnwrap(URL(string: "https://VERIFIER.example:443/about"))
        let cases: [(address: String, summary: String, different: Bool)] = [
            ("https://verifier.example/report?session=a%2Fb", "https://verifier.example", false),
            ("https://verifier.example:7443/report?session=a%2Fb", "https://verifier.example:7443/report?session=a%2Fb", true),
            ("https://example.net:8443/path", "https://example.net:8443/path", true),
            ("http://verifier.example/path", "http://verifier.example/path", true),
            ("https://verifier.example@other.example/path", "https://verifier.example@other.example/path", false),
            ("https://127.1/send", "https://127.1/send", false),
            ("https://xn--bcher-kva.example/send", "https://xn--bcher-kva.example/send", false),
            ("https://verifier.example:0443/send", "https://verifier.example:0443/send", false),
        ]
        for item in cases {
            let address = try XCTUnwrap(URL(string: item.address))
            let destination = SharingReplyDestination(address: address, verifierWebsite: website)
            XCTAssertEqual(destination.address.absoluteString, item.address)
            XCTAssertEqual(destination.summary, item.summary)
            XCTAssertEqual(destination.differsFromVerifierWebsite, item.different)
        }
        let explicitPort = try XCTUnwrap(URL(string: "https://verifier.example:8443/response"))
        XCTAssertEqual(SharingReplyDestination(address: explicitPort, verifierWebsite: nil).summary, "https://verifier.example:8443")
    }

    func testARejectedRequestStillDescribesWhoAskedSoTheUserCanDecideWhetherToNotifyThem() throws {
        let request = try PartialPresentationRequest(
            clientID: "https://verifier.example",
            requestAuthentication: .authenticated(compactRequestObject: "private-request", algorithm: "ES256", keyID: nil, clientIdentificationMethod: .preRegistered),
            responseEncryption: .notRequired,
            responseURI: URL(string: "https://verifier.example/report?session=a%2Fb")!,
            verifierMetadata: VerifierMetadata(
                display: MetadataDisplay(name: "Example Verifier", locale: "en", logoURI: nil, logoAltText: nil),
                clientURI: nil,
                policyURI: nil,
                termsOfServiceURI: nil,
                fromRegistration: true
            )
        ).sharingRequest()

        XCTAssertEqual(request.requestEvidence, .init(authentication: .signatureVerified, metadataSource: .registration))
        XCTAssertEqual(request.requester?.display?.name, "Example Verifier")
        XCTAssertEqual(request.responseDestination?.absoluteString, "https://verifier.example/report?session=a%2Fb")
        XCTAssertEqual(request.technicalDetails.first { $0.label == "Client ID" }?.value, "https://verifier.example")
        XCTAssertTrue(request.transactionData.isEmpty)
        XCTAssertNil(request.readerTrust)
    }

    // MARK: - Credential requirements and disclosures

    func testAnnexCRequiresOneChoiceForEachMandatoryDocument() throws {
        let review = annexCPreview(
            documentTypes: ["org.iso.18013.5.1.mDL", "eu.europa.ec.eudi.pid.1"],
            credentialOptions: [
                option(queryID: "annexC.0", credentialID: "cred-mdl"),
                option(queryID: "annexC.0", credentialID: "cred-mdl-2"),
                option(queryID: "annexC.1", credentialID: "cred-pid"),
            ]
        ).sharingReview()

        XCTAssertEqual(
            review.credentialRequirements.map(\.options),
            [[["annexC.0"]], [["annexC.1"]]],
            "Both mandatory documents need a choice"
        )

        let opening = review.defaultCredentialSelection()
        XCTAssertEqual(Set(opening.map(\.queryID)), ["annexC.0", "annexC.1"])
        XCTAssertTrue(review.hasCompleteCredentialSelection(opening))
        XCTAssertFalse(
            review.hasCompleteCredentialSelection(opening.filter { $0.queryID == "annexC.0" }),
            "Share must stay unavailable while a requested document has no credential chosen"
        )
    }

    func testAnnexCOptionalDocumentCanBeAddedAndRemovedWithoutLosingTheRequiredChoice() {
        let review = annexCPreview(
            documentTypes: ["first", "second"],
            optional: [1],
            credentialOptions: [
                option(queryID: "annexC.0", credentialID: "required"),
                option(queryID: "annexC.1", credentialID: "optional"),
                option(queryID: "annexC.1", credentialID: "another"),
            ]
        ).sharingReview()
        let required = review.credentialOptions[0].selection
        let optional = review.credentialOptions[1].selection
        let opening = SharingSelection(credentials: review.defaultCredentialSelection())
        XCTAssertEqual(opening.credentials, [required])
        XCTAssertFalse(review.hasCompleteCredentialSelection([optional]))
        let both = review.toggling(credential: optional, in: opening)
        XCTAssertTrue(review.hasCompleteCredentialSelection(both.credentials))
        XCTAssertEqual(review.toggling(credential: optional, in: both).credentials, [required])

        let onlyOptional = annexCPreview(optional: [0]).sharingReview()
        let card = onlyOptional.credentialOptions[0]
        XCTAssertTrue(onlyOptional.defaultCredentialSelection().isEmpty)
        XCTAssertTrue(onlyOptional.allowsCredentialSelection(card))
        XCTAssertFalse(onlyOptional.hasCompleteCredentialSelection([]))
        XCTAssertTrue(onlyOptional.hasCompleteCredentialSelection([card.selection]))
    }

    func testAnnexCDisclosuresAreReviewedThroughTheNormalRequestedDisclosureVocabulary() throws {
        let review = annexCPreview(credentialOptions: [
            option(
                queryID: "annexC.0",
                credentialID: "cred-mdl",
                disclosures: [
                    PresentationDisclosure(
                        path: #"["org.iso.18013.5.1","family_name"]"#,
                        valueJSON: "\"Doe\"",
                        disposition: .requiredSelective,
                        name: "family_name",
                        displayValue: "Doe",
                        intentToRetain: false
                    ),
                ]
            ),
        ]).sharingReview()

        let details = CredentialDisplayNormalizer.sharingDetails(for: review.credentialOptions[0], includeDisclosures: true)
        let requested = details.groups.first { $0.title == CredentialDisplayVocabulary.requestedDisclosuresTitle }

        XCTAssertNotNil(
            requested,
            "Annex C elements must land in the same requested-disclosures group as any other request"
        )
        XCTAssertEqual(requested?.items.map(\.label), ["Family name"])
        XCTAssertFalse(
            review.credentialOptions[0].disclosures[0].selectable,
            "An Annex C element is requested outright, so presenting it as optional would misdescribe what sharing does"
        )
    }

    func testAlternativeSelectionStartsWithFirstChoiceAndChangesAsAUnit() throws {
        let source = option(queryID: "id", credentialID: "one")
        let city = PresentationDisclosure(path: "city", valueJSON: #""Vienna""#, disposition: .selectable, name: "City")
        let card = try PresentationCredentialOption(queryID: source.queryID, credential: source.credential,
            disclosures: source.disclosures + [city], disclosureChoices: [["$.given_name"], ["city"]])
        let review = SharingReviewModel(request: .init(requester: nil), credentialOptions: [card])
        let name = PresentationDisclosureSelection(queryID: "id", credentialID: "one", path: "$.given_name")
        let place = PresentationDisclosureSelection(queryID: "id", credentialID: "one", path: "city")
        let opening = review.initialSelection()
        XCTAssertEqual(opening.disclosures, [name])
        let changed = review.toggling(disclosures: [name, place], in: opening)
        XCTAssertEqual(changed.disclosures, [place])
    }

    func testDeselectingACredentialDropsTheDisclosuresApprovedForIt() throws {
        let review = try openIDPreview().sharingReview()
        let credential = review.credentialOptions[0].selection
        let disclosure = PresentationDisclosureSelection(
            queryID: credential.queryID,
            credentialID: credential.credentialID,
            path: "$.given_name"
        )

        let withDisclosure = review.toggling(
            disclosures: [disclosure],
            in: SharingSelection(credentials: [credential])
        )
        XCTAssertEqual(withDisclosure.disclosures, [disclosure])

        let deselected = review.toggling(credential: credential, in: withDisclosure)
        XCTAssertEqual(deselected.credentials, [])
        XCTAssertEqual(
            deselected.disclosures,
            [],
            "A disclosure approved for one credential must not travel with the request once that credential is gone"
        )
    }

    // MARK: - Action availability

    func testShareStaysUnavailableUntilTheRequestIsSatisfied() throws {
        let review = try openIDPreview().sharingReview()

        XCTAssertFalse(
            review.hasCompleteCredentialSelection([]),
            "Sharing nothing is not a way of answering a request"
        )
        XCTAssertTrue(review.hasCompleteCredentialSelection(review.defaultCredentialSelection()))
    }


    func testInformationChangesWithCredentialChoiceAndIsEmptyWithoutSelection() {
        let first = informationOption(id: "one", name: "Ada")
        let second = informationOption(id: "two", name: "Grace")
        let review = SharingReviewModel(request: SharingRequest(requester: nil), credentialOptions: [first, second])
        let details = [first, second].map { CredentialDisplayNormalizer.sharingDetails(for: $0, includeDisclosures: true) }
        XCTAssertEqual(review.informationToShare(selection: .init(credentials: [first.selection]), details: details)
            .first?.fields.first?.item.rawValue, #""Ada""#)
        XCTAssertEqual(review.informationToShare(selection: .init(credentials: [second.selection]), details: details)
            .first?.fields.first?.item.rawValue, #""Grace""#)
        XCTAssertTrue(review.informationToShare(selection: .init(credentials: []), details: details).isEmpty)
    }

    func testAnnexCShowsBothValuesAcrossDottedNamespaceAndElementNames() throws {
        let card = option(queryID: "mdl", credentialID: "one", disclosures: [
            .init(path: #"["org.example","person.name"]"#, valueJSON: #""Ada""#, disposition: .requiredSelective,
                  name: "person.name", displayValue: "Ada", intentToRetain: true),
            .init(path: #"["org.example.person","name"]"#, valueJSON: #""Grace""#, disposition: .requiredSelective,
                  name: "name", displayValue: "Grace", intentToRetain: false),
        ])
        let review = annexCPreview(credentialOptions: [card]).sharingReview()
        let details = CredentialDisplayNormalizer.sharingDetails(for: card, includeDisclosures: true)
        let groups = review.informationToShare(selection: .init(credentials: [card.selection]), details: [details])
        let fields = try XCTUnwrap(groups.first).fields
        XCTAssertEqual(fields.count, 2)
        XCTAssertEqual(fields.map(\.retention), [.keep, .doNotKeep])
        XCTAssertEqual(fields.first { $0.path == [.key("org.example"), .key("person.name")] }?.item.rawValue, #""Ada""#)
        XCTAssertEqual(fields.first { $0.path == [.key("org.example.person"), .key("name")] }?.item.rawValue, #""Grace""#)
    }

    func testRepeatedCredentialCombinesQueriesAndRequiredFieldsStayFixed() {
        let required = informationOption(query: "name", name: "Ada")
        let optional = informationOption(query: "optional", name: "Ada", replacing: [
            .init(
                path: "birth_date",
                valueJSON: #""1815-12-10""#,
                disposition: .requiredSelective,
                name: "birth_date",
                displayValue: "1815-12-10"
            ),
            .init(
                path: "$.given_name",
                valueJSON: #""Ada""#,
                disposition: .selectable,
                name: "given_name",
                displayValue: "Ada"
            ),
        ])
        let review = SharingReviewModel(request: SharingRequest(requester: nil), credentialOptions: [required, optional])
        let groups = review.informationToShare(selection: .init(credentials: [required.selection, optional.selection]),
            details: [required, optional].map { CredentialDisplayNormalizer.sharingDetails(for: $0, includeDisclosures: true) })
        XCTAssertEqual(groups.count, 1)
        XCTAssertEqual(groups.first?.options.count, 2)
        XCTAssertEqual(groups.first?.fields.count, 2)
        let name = groups.first?.fields.first { $0.item.pathComponents == ["given_name"] }
        XCTAssertEqual(name?.included, true)
        XCTAssertEqual(name?.optionalSelections.isEmpty, true)
    }

    func testAdditionalInformationIsVisibleWithoutUnrequestedProtocolMetadata() {
        let extra = PresentationDisclosure(
            path: "family_name",
            valueJSON: #""Lovelace""#,
            disposition: .additionalCleartext,
            name: "family_name",
            displayValue: "Lovelace"
        )
        let technical = PresentationDisclosure(
            path: "iss",
            valueJSON: #""Issuer""#,
            disposition: .additionalCleartext,
            name: "iss",
            displayValue: "Issuer"
        )
        let option = informationOption(name: "Ada", extra: [extra, technical])
        let details = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true)
        let fields = informationFields(option: option, details: details, disclosures: [])
        XCTAssertEqual(fields.count, 2)
        XCTAssertTrue(fields[1].included)
        XCTAssertTrue(fields[1].alwaysIncluded)

    }

    func testNestedAndLiteralKeysWithTheSameLeafAreNotMerged() {
        let options = [("nested", #"["address","name"]"#, "Vienna"), ("name", "name", "Ada"),
                       ("literal", #"["address.name"]"#, "Literal")].map { query, path, value in
            informationOption(query: query, name: value, replacing: [
                .init(
                    path: path,
                    valueJSON: "\"\(value)\"",
                    disposition: .requiredSelective,
                    name: "name",
                    displayValue: value
                )
            ])
        }
        let review = SharingReviewModel(request: SharingRequest(requester: nil), credentialOptions: options)
        let fields = review.informationToShare(selection: .init(credentials: Set(options.map(\.selection))),
            details: options.map { CredentialDisplayNormalizer.sharingDetails(for: $0, includeDisclosures: true) }).first?.fields ?? []
        XCTAssertEqual(fields.count, 3)
        XCTAssertEqual(Set(fields.map(\.id)).count, 3)
        let reversed = SharingReviewModel(request: review.request, credentialOptions: options.reversed())
            .informationToShare(selection: .init(credentials: Set(options.map(\.selection))),
                details: options.map { CredentialDisplayNormalizer.sharingDetails(for: $0, includeDisclosures: true) }).first?.fields ?? []
        XCTAssertEqual(Dictionary(uniqueKeysWithValues: fields.map { ($0.item.rawValue, $0.id) }),
            Dictionary(uniqueKeysWithValues: reversed.map { ($0.item.rawValue, $0.id) }))
        XCTAssertEqual(Set(fields.compactMap { $0.item.rawValue }), [#""Vienna""#, #""Ada""#, #""Literal""#])
    }

    func testOptionalValuesRemainVisibleWithoutSharingUntilSelected() {
        let option = informationOption(name: "Ada", required: false)
        let details = CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true)
        let field = informationFields(option: option, details: details, disclosures: [])[0]
        XCTAssertFalse(field.included)
        XCTAssertEqual(field.item.rawValue, #""Ada""#)
        XCTAssertTrue(informationFields(option: option, details: details, disclosures: field.optionalSelections)[0].included)
    }

    func testOptionalClearTextRequestedFieldIsNotPresentedAsAdditional() {
        let disclosure = PresentationDisclosure(
            path: "given_name",
            valueJSON: #""Ada""#,
            disposition: .optionalCleartext,
            name: "given_name",
            displayValue: "Ada"
        )
        let option = informationOption(name: "Ada", replacing: [disclosure])
        let field = informationFields(option: option, details: CredentialDisplayNormalizer.sharingDetails(for: option, includeDisclosures: true), disclosures: [])[0]
        XCTAssertTrue(field.included)
        XCTAssertFalse(field.alwaysIncluded)
    }

    private func informationOption(id: String = "one", query: String = "pid", name: String, required: Bool = true,
        extra: [PresentationDisclosure] = [], replacing: [PresentationDisclosure]? = nil) -> PresentationCredentialOption {
        try! PresentationCredentialOption(
            queryID: query, credential: .init(id: id, format: "dc+sd-jwt", issuer: "Issuer", subject: nil, label: "Identity"),
            disclosures: replacing ?? [.init(
                path: "given_name",
                valueJSON: "\"\(name)\"",
                disposition: required ? .requiredSelective : .selectable,
                name: "given_name",
                displayValue: name
            )] + extra
        )
    }

    // MARK: - Fixtures

    private func openIDPreview(
        verifierMetadata: VerifierMetadata? = VerifierMetadata(
            display: MetadataDisplay(name: "Example Verifier", locale: "en", logoURI: nil, logoAltText: nil),
            clientURI: nil,
            policyURI: nil,
            termsOfServiceURI: nil
        ),
        responseEncryption: PresentationResponseEncryption = .notRequired,
        transactionData: [PresentationTransactionData] = []
    ) throws -> PresentationPreview {
        try PresentationPreview(
            previewHandle: PresentationPreviewHandle(value: "preview"),
            request: PresentationRequest(
                clientID: "https://verifier.example",
                requestAuthentication: .unauthenticated,
                nonce: "nonce-456",
                responseEncryption: responseEncryption,
                responseURI: URL(string: "https://verifier.example/response")!,
                verifierMetadata: verifierMetadata,
                state: "state-123",
                transactionData: transactionData
            ),
            credentialOptions: [option(queryID: "pid", credentialID: "cred-1")],
            credentialRequirements: [PresentationCredentialRequirement(options: [["pid"]])]
        )
    }

    private func annexCPreview(
        verifiedOrigin: String = "https://reader.example",
        readerTrust: ReaderTrust = .pendingRawRequest,
        documentTypes: [String] = ["org.iso.18013.5.1.mDL"],
        optional: Set<Int> = [],
        credentialOptions: [PresentationCredentialOption]? = nil
    ) -> AnnexCPresentationPreview {
        AnnexCPresentationPreview(
            requestID: "request-1",
            verifiedOrigin: verifiedOrigin,
            parsedRequest: AnnexCParsedRequest(
                documents: documentTypes.enumerated().map { index, documentType in
                    AnnexCDocumentRequest(
                        documentType: documentType,
                        intentToRetain: ["org.iso.18013.5.1": ["family_name": false]], mandatory: !optional.contains(index)
                    )
                },
                readerCertificateChains: []
            ),
            credentialOptions: credentialOptions ?? [option(queryID: "annexC.0", credentialID: "cred-mdl")],
            credentialRequirements: documentTypes.indices.filter { !optional.contains($0) }.map { index in
                try! PresentationCredentialRequirement(options: [["annexC.\(index)"]])
            },
            readerTrust: readerTrust
        )
    }

    private func option(
        queryID: String,
        credentialID: String,
        disclosures: [PresentationDisclosure] = [
            PresentationDisclosure(
                path: "$.given_name",
                valueJSON: "\"Ada\"",
                disposition: .selectable,
                name: "given_name",
                displayValue: "Ada"
            ),
        ]
    ) -> PresentationCredentialOption {
        try! PresentationCredentialOption(
            queryID: queryID, credential: .init(id: credentialID, format: "mso_mdoc", issuer: "https://issuer.example", subject: "did:example:holder", label: "Mobile Driving Licence"),
            disclosures: disclosures
        )
    }
}
