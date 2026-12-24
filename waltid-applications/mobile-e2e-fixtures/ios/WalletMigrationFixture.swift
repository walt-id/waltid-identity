import Foundation

/// The ordinary simulator suites read a public Android export. A live run exchanges fresh files with Kotlin.
struct WalletMigrationFixture {
    let document: Data
    let passphrase: String
    let profiles: Data
    private let liveIssuer: URL?

    static func load(for testClass: AnyClass) async throws -> Self {
        let environment = ProcessInfo.processInfo.environment
        let liveIssuer: URL?
        let data: Data
        if environment["WALLET_MIGRATION_INTEROP"] == "1" {
            guard let issuer = URL(string: environment["WALLET_MIGRATION_INTEROP_URL"] ?? "http://127.0.0.1:18740") else {
                throw URLError(.badURL)
            }
            let (body, response) = try await URLSession.shared.data(from: issuer.appendingPathComponent("interop/reference"))
            guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw URLError(.badServerResponse) }
            liveIssuer = issuer
            data = body
        } else {
            guard let url = Bundle(for: testClass).url(forResource: "wallet-migration-reference", withExtension: "json") else {
                throw CocoaError(.fileNoSuchFile)
            }
            liveIssuer = nil
            data = try Data(contentsOf: url)
        }
        guard let fixture = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let compact = fixture["document"] as? String,
              let passphrase = fixture["passphrase"] as? String,
              let profiles = fixture["profiles"] as? [[String: Any]] else {
            throw CocoaError(.fileReadCorruptFile)
        }
        return try Self(document: Data(compact.utf8), passphrase: passphrase,
                        profiles: JSONSerialization.data(withJSONObject: profiles), liveIssuer: liveIssuer)
    }

    func shareSwiftExport(at url: URL) async throws {
        guard let liveIssuer else { return }
        var request = URLRequest(url: liveIssuer.appendingPathComponent("interop/swift"))
        request.httpMethod = "POST"
        let (_, response) = try await URLSession.shared.upload(for: request, fromFile: url)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw URLError(.badServerResponse) }
    }
}
