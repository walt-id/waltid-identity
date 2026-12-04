import Foundation
import WalletDemoIdentityDocumentSupport
import WalletSDK

struct DemoWalletProvider: Codable, Equatable, Sendable {
    let name: String
    let origin: String
    let service: String
    var id: String { "\(origin)/v2/\(service)/wallet-provider-api" }

    init?(name: String, origin: String, service: String) {
        let name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let origin = origin.trimmingCharacters(in: .whitespacesAndNewlines)
        let service = service.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty, name.count <= 100, name.rangeOfCharacter(from: .controlCharacters) == nil,
              let url = URLComponents(string: origin), let host = url.host, !host.isEmpty,
              url.scheme == "https" || (url.scheme == "http" && ["localhost", "127.0.0.1", "[::1]", "::1"].contains(host)),
              url.path.isEmpty || url.path == "/", !origin.contains(where: { "@?#%\\".contains($0) || $0.isWhitespace }),
              url.url != nil, service.count <= 255,
              service.range(of: #"^[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+){2}$"#, options: .regularExpression) != nil else { return nil }
        self.name = name
        self.origin = origin.hasSuffix("/") ? String(origin.dropLast()) : origin
        self.service = service
    }

    static func validSession(_ value: String) -> Bool {
        value.isEmpty || (value.count <= 8192 && value.range(of: #"^[a-zA-Z0-9._~+/-]+=*$"#, options: .regularExpression) != nil)
    }
}

enum DemoProviderChoice: Codable, Equatable, Sendable {
    case none
    case preset(String)
    case custom(DemoWalletProvider)

    var id: String? {
        switch self {
        case .none: nil
        case .preset(let id): id
        case .custom(let provider): provider.id
        }
    }
}

/// Only public routing state goes into preferences. The SDK calls connection() off the UI actor.
struct DemoProviderStore: Sendable {
    private enum Record: Codable {
        case editing(DemoProviderChoice), staged(DemoProviderChoice), active(DemoProviderChoice)
    }

    let walletID: String
    let preset: DemoWalletProvider?
    let invalidPreset: Bool
    private let sessions = WalletProviderSessions(service: "id.walt.wallet.native.provider-session")
    private var key: String { "wallet-provider-choice:\(walletID)" }
    private struct Session: Codable {
        let destination: String
        let token: String
    }
    private var record: Record? {
        UserDefaults.standard.data(forKey: key).flatMap { try? JSONDecoder().decode(Record.self, from: $0) }
    }
    var hasRecord: Bool { UserDefaults.standard.object(forKey: key) != nil }

    init(walletID: String, settings: (String) -> String = {
        ProcessInfo.processInfo.environment[$0] ?? UserDefaults.standard.string(forKey: $0) ?? ""
    }) {
        self.walletID = walletID
        let name = settings("WALLET_PROVIDER_DISPLAY_NAME")
        let origin = settings("WALLET_PROVIDER_BASE_URL")
        let service = settings("WALLET_PROVIDER_SERVICE_PATH")
        preset = DemoWalletProvider(name: name, origin: origin, service: service)
        invalidPreset = preset == nil && [name, origin, service].contains { !$0.isEmpty }
    }

    // A confirmed provider belongs to the wallet even when its signing key needs repair.
    var isSettingUp: Bool {
        switch record {
        case .editing, .staged: true
        case .active: false
        case nil: UserDefaults.standard.string(forKey: key) == "pending"
        }
    }

    var choice: DemoProviderChoice? {
        switch record {
        case .active(let choice), .staged(let choice), .editing(let choice): choice
        default: nil
        }
    }

    func provider(for choice: DemoProviderChoice) -> DemoWalletProvider? {
        switch choice {
        case .none: nil
        case .preset(let id): preset?.id == id ? preset : nil
        case .custom(let p): DemoWalletProvider(name: p.name, origin: p.origin, service: p.service)
        }
    }

    var selected: DemoWalletProvider? { choice.flatMap(provider) }
    var needsRepair: Bool {
        guard hasRecord else { return false }
        guard case .active(let choice) = record else { return true }
        return choice != .none && selected == nil
    }

    private func save(_ value: Record) throws {
        UserDefaults.standard.set(try JSONEncoder().encode(value), forKey: key)
    }

    func beginSetup() {
        // A marker distinguishes interrupted setup from a pre-existing wallet with no choice.
        if !hasRecord { UserDefaults.standard.set("pending", forKey: key) }
    }

    func edit(_ choice: DemoProviderChoice) throws {
        try save(.editing(choice))
        try removeSession()
    }

    func stage(_ choice: DemoProviderChoice, token: String) throws {
        guard choice == .none || provider(for: choice) != nil else {
            throw WalletError.invalidInput("Choose an available Wallet Provider.")
        }
        try edit(choice)
        if let provider = provider(for: choice) { try updateSession(provider, token: token) }
        try save(.staged(choice))
    }

    func discardStagedSession() throws {
        guard case .staged(let choice) = record else { return }
        try removeSession()
        try save(.editing(choice))
    }

    func finishSetup() throws {
        if case .staged(let choice) = record { try save(.active(choice)) }
    }

    func updateSession(_ provider: DemoWalletProvider, token: String) throws {
        let value = token.trimmingCharacters(in: .whitespacesAndNewlines)
        let data = try JSONEncoder().encode(Session(destination: provider.id, token: value))
        guard DemoWalletProvider.validSession(value),
              sessions.save(walletID, value.isEmpty ? nil : String(decoding: data, as: UTF8.self)) else {
            throw WalletError.invalidInput("Could not save the Wallet Provider session. Check the token and try again.")
        }
    }

    private func removeSession() throws {
        if !sessions.save(walletID, nil) {
            throw WalletError.invalidInput("Could not remove the Wallet Provider session.")
        }
    }

    func clear() throws {
        try removeSession()
        UserDefaults.standard.removeObject(forKey: key)
    }

    func connection() throws -> WalletProviderConnection? {
        guard case .active(let choice) = record else {
            throw WalletError.invalidInput("Complete Wallet Provider setup in the wallet app.")
        }
        guard choice != .none else { return nil }
        guard let provider = provider(for: choice) else {
            throw WalletError.invalidInput("Open Settings → Wallet Provider to confirm the destination.")
        }
        return WalletProviderConnection(baseURL: provider.origin, servicePath: provider.service) {
            guard let value = sessions.load(walletID) else {
                throw WalletError.invalidInput("Could not read the Wallet Provider session.")
            }
            if value.isEmpty { return nil }
            let session = try JSONDecoder().decode(Session.self, from: Data(value.utf8))
            return session.destination == provider.id ? session.token : nil
        }
    }
}
