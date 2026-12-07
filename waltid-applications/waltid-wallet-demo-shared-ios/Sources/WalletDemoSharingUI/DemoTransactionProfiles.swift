import Foundation
import WalletSDK

/// Discovery can enable only contracts bundled with both demos. It cannot supply validation or labels.
public func demoTransactionProfiles(advertised: Set<String>) throws -> [WalletTransactionDataProfile] {
    guard let url = Bundle.module.url(forResource: "TransactionProfiles", withExtension: "json"),
          let schemas = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: [String: Any]] else {
        throw WalletError.invalidInput("The demo transaction definitions are unavailable.")
    }
    return try advertised.sorted().compactMap { type in
        if type == "urn:eudi:sca:payment:1" { return .payment(allowMdoc: true) }
        guard let schema = schemas[type] else { return nil }
        let json = try JSONSerialization.data(withJSONObject: schema)
        return .custom(type: type, detailsSchemaJSON: String(decoding: json, as: UTF8.self),
                       displayName: schema["title"] as? String)
    }
}
