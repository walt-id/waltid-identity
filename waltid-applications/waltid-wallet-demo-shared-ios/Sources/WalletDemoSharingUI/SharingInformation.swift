import Foundation
import WalletSDK

extension PresentationDisclosure {
    /// Keep a namespace distinct from an element even when either name contains periods.
    var annexCElement: String? {
        guard intentToRetain != nil else { return nil }
        let pair = disclosurePathComponents(path, format: "mso_mdoc")
        return pair.count == 2 ? pair.joined(separator: " / ") : name ?? path
    }
}

struct SharingInformationField: Identifiable {
    let item: ClaimItem
    let annexCElement: String?
    let included: Bool
    let alwaysIncluded: Bool
    let optionalSelections: Set<PresentationDisclosureSelection>
    let path: [ClaimPathExpression.Segment]
    var id: [ClaimPathExpression.Segment] { path }
}

struct SharingInformationGroup: Identifiable {
    let options: [PresentationCredentialOption]
    let details: CredentialDetails
    let fields: [SharingInformationField]
    var id: String { options[0].credential.id }
}

extension SharingReviewModel {
    /// A display union only. SDK validation and submission retain each query's selection.
    func informationToShare(selection: SharingSelection, details: [CredentialDetails]) -> [SharingInformationGroup] {
        let options = credentialOptions.filter { selection.credentials.contains($0.selection) }
        var order: [String] = []
        var grouped: [String: [PresentationCredentialOption]] = [:]
        for option in options {
            if grouped[option.credential.id] == nil { order.append(option.credential.id) }
            grouped[option.credential.id, default: []].append(option)
        }
        return order.compactMap { id in
            guard let options = grouped[id], let first = options.first,
                  let source = details.first(where: { $0.id == first.selection.id }) else { return nil }
            let fields = options.flatMap { option in
                informationFields(option: option, details: details.first(where: { $0.id == option.selection.id }) ?? source,
                    disclosures: selection.disclosures)
            }
            var paths: [[ClaimPathExpression.Segment]] = []
            var byPath: [[ClaimPathExpression.Segment]: [SharingInformationField]] = [:]
            for field in fields {
                if byPath[field.path] == nil { paths.append(field.path) }
                byPath[field.path, default: []].append(field)
            }
            let merged = paths.compactMap { path -> SharingInformationField? in
                guard let fields = byPath[path], let first = fields.first else { return nil }
                let fixed = fields.contains { $0.alwaysIncluded || ($0.included && $0.optionalSelections.isEmpty) }
                return SharingInformationField(item: first.item, annexCElement: first.annexCElement, included: fields.contains { $0.included },
                    alwaysIncluded: fields.contains { $0.alwaysIncluded },
                    optionalSelections: fixed ? [] : Set(fields.flatMap { $0.optionalSelections }), path: first.path)
            }.sorted { ($0.item.displayOrder ?? .max) < ($1.item.displayOrder ?? .max) }
            return SharingInformationGroup(options: options, details: source, fields: merged)
        }
    }
}

func informationFields(option: PresentationCredentialOption, details: CredentialDetails,
                       disclosures: Set<PresentationDisclosureSelection>) -> [SharingInformationField] {
    let items = details.groups.first { $0.id == "requested" }?.items ?? []
    return option.disclosures.enumerated().compactMap { index, disclosure in
        guard items.indices.contains(index) else { return nil }
        let item = items[index]
        let path = disclosurePathExpression(disclosure.path, format: option.credential.format).segments
        if !disclosure.requested && isCredentialSummaryClaim(path, format: option.credential.format) { return nil }
        let key = PresentationDisclosureSelection(queryID: option.queryID, credentialID: option.credential.id, path: disclosure.path)
        return SharingInformationField(item: item, annexCElement: disclosure.annexCElement,
            included: !disclosure.selectivelyDisclosable || disclosure.required || disclosures.contains(key),
            alwaysIncluded: !disclosure.requested,
            optionalSelections: disclosure.selectable ? [key] : [],
            path: path)
    }
}

/// Only issuer/type metadata already represented by the selector may be summarized away.
/// Technical grouping does not make identifiers or custom nested claims safe to omit.
func isCredentialSummaryClaim(_ path: [ClaimPathExpression.Segment], format: String) -> Bool {
    let keys = path.compactMap { if case .key(let value) = $0 { return value }; return nil }
    guard keys.count == path.count else { return false }
    switch format {
    case "dc+sd-jwt", "vc+sd-jwt": return keys == ["iss"] || keys == ["vct"]
    case "jwt_vc", "jwt_vc_json", "jwt_vc_json-ld":
        return keys == ["iss"] || keys == ["vc", "issuer"] || keys == ["vc", "type"]
    case "ldp_vc": return keys == ["issuer"] || keys == ["type"]
    default: return false
    }
}
