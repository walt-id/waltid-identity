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
        let normalizedOrigin = origin.hasSuffix("/") ? String(origin.dropLast()) : origin
        let service = service.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty, name.count <= 100, name.rangeOfCharacter(from: .controlCharacters) == nil,
              let url = URLComponents(string: origin), let host = url.host, !host.isEmpty,
              url.scheme == "https" || (url.scheme == "http" && ["localhost", "127.0.0.1", "[::1]", "::1"].contains(host)),
              !normalizedOrigin.hasSuffix(":"),
              url.rangeOfPort == nil || (1...65535).contains(url.port ?? 0),
              url.path.isEmpty || url.path == "/", !origin.contains(where: { "@?#%\\".contains($0) || $0.isWhitespace }),
              url.url != nil, service.count <= 255,
              service.range(of: #"^[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+){2}$"#, options: .regularExpression) != nil else { return nil }
        self.name = name
        self.origin = normalizedOrigin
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

enum DemoProviderRepair: String, LocalizedError {
    case finishReset = "Open the wallet app to finish resetting the wallet."
    case completeSetup = "Complete Wallet Provider setup in the wallet app."
    case confirmDestination = "Open Settings → Wallet Provider to confirm the destination before receiving."
    case replaceSession = "Open Settings → Wallet Provider and enter a new session token."

    var errorDescription: String? { NSLocalizedString(rawValue, comment: "") }
}

/// Only public routing state goes into preferences. The SDK calls connection() off the UI actor.
struct DemoProviderStore: Sendable {
    private enum Record: Codable {
        case editing(DemoProviderChoice), staged(DemoProviderChoice), active(DemoProviderChoice)
    }

    let walletID: String
    let preset: DemoWalletProvider?
    let invalidPreset: Bool
    private static let sessions = WalletProviderSessions(service: "id.walt.wallet.native.provider-session.v1")
    private let saveSession: @Sendable (String, String?) -> Bool
    private var key: String { "wallet-provider-choice.v1:\(walletID)" }
    private struct Session: Codable {
        let destination: String
        let token: String
    }
    private var record: Record? {
        UserDefaults.standard.data(forKey: key).flatMap { try? JSONDecoder().decode(Record.self, from: $0) }
    }
    var hasRecord: Bool { UserDefaults.standard.object(forKey: key) != nil }

    // Keep the exact choice until deletion starts. Busy storage can refuse the reset.
    private var resetKey: String { "wallet-provider-reset.v1:\(walletID)" }
    var isResetting: Bool { UserDefaults.standard.bool(forKey: resetKey) }

    init(walletID: String, saveSession: @escaping @Sendable (String, String?) -> Bool = { sessions.save($0, $1) },
         settings: (String) -> String = {
        ProcessInfo.processInfo.environment[$0] ?? UserDefaults.standard.string(forKey: $0) ?? ""
    }) {
        self.walletID = walletID
        self.saveSession = saveSession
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
        guard !isResetting else { return false }
        guard case .active(let choice) = record else { return true }
        return choice != .none && selected == nil
    }

    private func save(_ value: Record) throws {
        try requireResetComplete()
        UserDefaults.standard.set(try JSONEncoder().encode(value), forKey: key)
    }

    func beginSetup() {
        // Keep interrupted setup distinct from a missing or damaged selection.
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
        try requireResetComplete()
        let value = token.trimmingCharacters(in: .whitespacesAndNewlines)
        let data = try JSONEncoder().encode(Session(destination: provider.id, token: value))
        guard DemoWalletProvider.validSession(value),
              saveSession(walletID, String(decoding: data, as: UTF8.self)) else {
            throw WalletError.invalidInput("Could not save the Wallet Provider session. Check the token and try again.")
        }
    }

    private func removeSession() throws {
        if !saveSession(walletID, nil) {
            throw WalletError.invalidInput("Could not remove the Wallet Provider session.")
        }
    }

    private func requireResetComplete() throws {
        if isResetting { throw WalletError.invalidInput("Finish resetting the wallet before using it.") }
    }

    func setResetting(_ resetting: Bool) throws {
        // Persist intent before deleting the wallet so a restart finishes interrupted cleanup.
        if resetting { UserDefaults.standard.set(true, forKey: resetKey) }
        else { UserDefaults.standard.removeObject(forKey: resetKey) }
        guard UserDefaults.standard.synchronize() else {
            throw WalletError.invalidInput("Could not save wallet reset progress.")
        }
    }

    func finishReset(clearPin: () throws -> Void) throws {
        guard isResetting else { throw WalletError.invalidInput("Start wallet reset before clearing settings.") }
        try removeSession()
        try clearPin()
        UserDefaults.standard.removeObject(forKey: key)
        try setResetting(false)
    }

    func connection() throws -> WalletProviderConfiguration? {
        if isResetting { throw DemoProviderRepair.finishReset }
        guard case .active(let choice) = record else {
            throw hasRecord && !isSettingUp ? DemoProviderRepair.confirmDestination : DemoProviderRepair.completeSetup
        }
        guard choice != .none else { return nil }
        guard let provider = provider(for: choice) else {
            throw DemoProviderRepair.confirmDestination
        }
        return WalletProviderConfiguration(baseURL: provider.origin, servicePath: provider.service) {
            if isResetting { throw DemoProviderRepair.finishReset }
            guard case .active(let current) = record, current == choice else { throw DemoProviderRepair.confirmDestination }
            // Only a deliberately saved empty token authorizes an anonymous request.
            guard let value = Self.sessions.load(walletID),
                  let session = try? JSONDecoder().decode(Session.self, from: Data(value.utf8)),
                  session.destination == provider.id, DemoWalletProvider.validSession(session.token) else {
                throw DemoProviderRepair.replaceSession
            }
            return session.token.isEmpty ? nil : session.token
        }
    }
}
