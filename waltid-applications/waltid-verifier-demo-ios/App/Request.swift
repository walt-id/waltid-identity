import Foundation
import VerifierSDK

enum Preset: String, CaseIterable {
    case age = "Age 18+"
    case licence = "Driving licence"
    case euPid = "EU PID"

    var request: Request {
        switch self {
        case .age: return Request()
        case .licence: return .licence
        case .euPid: return .euPid
        }
    }

    var summary: String {
        switch self {
        case .age: return "Check whether the holder is 18 or older."
        case .licence: return "Given name, family name and optional portrait."
        case .euPid: return "Given name and family name."
        }
    }
}

struct Field: Identifiable {
    let id = UUID()
    var namespace = "org.iso.18013.5.1"
    var name: String
    var required = true
    var retain = false
}

struct Request: Identifiable {
    let id = UUID()
    var type = "org.iso.18013.5.1.mDL"
    var fields = [Field(name: "age_over_18")]

    static var euPid: Request {
        let type = "eu.europa.ec.eudi.pid.1"
        return Request(type: type, fields: [
            Field(namespace: type, name: "given_name"),
            Field(namespace: type, name: "family_name")
        ])
    }

    static var licence: Request {
        Request(fields: [Field(name: "given_name"), Field(name: "family_name"), Field(name: "portrait", required: false)])
    }

    func document() throws -> RequestedDocument {
        let type = type.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !type.isEmpty, !fields.isEmpty else { throw VerifierError.invalidConfiguration }
        var seen = Set<[String]>()
        let elements = try fields.map { field -> RequestedElement in
            let namespace = field.namespace.trimmingCharacters(in: .whitespacesAndNewlines)
            let name = field.name.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !namespace.isEmpty, !name.isEmpty, seen.insert([namespace, name]).inserted else {
                throw VerifierError.invalidConfiguration
            }
            return RequestedElement(namespace: namespace, name: name, required: field.required, intentToRetain: field.retain)
        }
        return RequestedDocument(docType: type, elements: elements)
    }
}

func documents(_ requests: [Request]) throws -> [RequestedDocument] {
    let documents = try requests.map { try $0.document() }
    guard !documents.isEmpty, Set(documents.map(\.docType)).count == documents.count else {
        throw VerifierError.invalidConfiguration
    }
    return documents
}

func certificates(_ input: String) throws -> [Data] {
    var text = input.trimmingCharacters(in: .whitespacesAndNewlines)
    let begin = "-----BEGIN CERTIFICATE-----"
    var result = [Data]()
    while !text.isEmpty {
        guard text.hasPrefix(begin), let end = text.range(of: "-----END CERTIFICATE-----") else {
            throw VerifierError.invalidConfiguration
        }
        let body = text[..<end.lowerBound].dropFirst(begin.count).filter { !$0.isWhitespace }
        guard let data = Data(base64Encoded: String(body)), !data.isEmpty else { throw VerifierError.invalidConfiguration }
        result.append(data)
        text = text[end.upperBound...].trimmingCharacters(in: .whitespacesAndNewlines)
    }
    return result
}

/// An explicitly enabled bundle must load completely. Custom roots are additive.
func issuerRoots(useBundled: Bool, bundle: String?, custom: String) throws -> [Data] {
    var roots = [Data]()
    if useBundled {
        guard let bundle else { throw VerifierError.invalidConfiguration }
        roots = try certificates(bundle)
        guard !roots.isEmpty else { throw VerifierError.invalidConfiguration }
    }
    return try roots + certificates(custom)
}
