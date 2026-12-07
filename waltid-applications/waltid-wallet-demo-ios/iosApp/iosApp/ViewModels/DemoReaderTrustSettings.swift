import Foundation
import WalletSDK

protocol DemoReaderTrustSettingsPersistence: AnyObject, Sendable {
    func loadEncodedSettings() throws -> String?
    func saveEncodedSettings(_ encoded: String) throws
}

final class UserDefaultsDemoReaderTrustSettingsPersistence: DemoReaderTrustSettingsPersistence, @unchecked Sendable {
    private let defaults: UserDefaults?

    init(appGroupIdentifier: String) {
        defaults = UserDefaults(suiteName: appGroupIdentifier)
    }

    func loadEncodedSettings() throws -> String? {
        guard let defaults else { throw DemoReaderTrustSettingsPersistenceError.appGroupUnavailable }
        guard let value = defaults.object(forKey: Self.settingsKey) else { return nil }
        guard let encoded = value as? String else { throw DemoReaderTrustSettingsPersistenceError.invalidRecord }
        return encoded
    }

    func saveEncodedSettings(_ encoded: String) throws {
        guard let defaults else { throw DemoReaderTrustSettingsPersistenceError.appGroupUnavailable }
        defaults.set(encoded, forKey: Self.settingsKey)
    }

    static let settingsKey = "id.walt.walletdemo.sharing.readerTrustSettings"
}

final class InMemoryDemoReaderTrustSettingsPersistence: DemoReaderTrustSettingsPersistence, @unchecked Sendable {
    private let lock = NSLock()
    private var stored: String?
    var encodedSettings: String? {
        get { lock.lock(); defer { lock.unlock() }; return stored }
        set { lock.lock(); defer { lock.unlock() }; stored = newValue }
    }

    init(settings: ProximityReaderTrustSettings? = nil) {
        stored = try? settings.map(ProximityReaderTrustSettingsCodec.encode)
    }

    func loadEncodedSettings() throws -> String? { encodedSettings }

    func saveEncodedSettings(_ encoded: String) throws {
        encodedSettings = encoded
    }
}

enum DemoReaderTrustSettingsPersistenceError: LocalizedError {
    case appGroupUnavailable, invalidRecord, staleSettings

    var errorDescription: String? {
        switch self {
        case .appGroupUnavailable: "Reader Authentication settings cannot access the wallet App Group"
        case .invalidRecord: "Stored Reader Authentication settings could not be read."
        case .staleSettings: "Reader settings changed. Reload and review again."
        }
    }
}

// Serialize read/compare/write across demo controllers in this process.
private let readerSettingsWriteLock = NSLock()

private extension DemoReaderTrustSettingsPersistence {
    func readSettings() throws -> ProximityReaderTrustSettings {
        try loadEncodedSettings().map(ProximityReaderTrustSettingsCodec.decode) ?? ProximityReaderTrustSettings()
    }

    func save(_ settings: ProximityReaderTrustSettings, replacing expected: ProximityReaderTrustSettings?) throws {
        readerSettingsWriteLock.lock()
        defer { readerSettingsWriteLock.unlock() }
        if let expected {
            let current: ProximityReaderTrustSettings
            do { current = try readSettings() }
            catch is CancellationError { throw CancellationError() }
            catch { throw DemoReaderTrustSettingsPersistenceError.staleSettings }
            guard current == expected else { throw DemoReaderTrustSettingsPersistenceError.staleSettings }
        }
        try saveEncodedSettings(ProximityReaderTrustSettingsCodec.encode(settings))
    }
}

enum ReaderTrustImportFileSelection: Equatable {
    case cancelled
    case selected(sourceName: String, data: Data)
}

enum ReaderTrustImportFileLoader {
    static func loadOffMain(_ result: Result<[URL], Error>) async throws -> ReaderTrustImportFileSelection {
        let selected = try await Task.detached { try load(result) }.value
        try Task.checkCancellation()
        return selected
    }

    static func load(
        _ result: Result<[URL], Error>
    ) throws -> ReaderTrustImportFileSelection {
        let urls: [URL]
        do {
            urls = try result.get()
        } catch {
            if error is CancellationError ||
                (error as? CocoaError)?.code == .userCancelled {
                return .cancelled
            }
            throw error
        }

        guard urls.count == 1, let url = urls.first else {
            throw ReaderTrustFileImportError.selectOneFile
        }
        let accessGranted = url.startAccessingSecurityScopedResource()
        defer { if accessGranted { url.stopAccessingSecurityScopedResource() } }
        let fileSize = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize
        if let fileSize, fileSize > ProximityReaderTrustSettingsCodec.maximumImportBytes {
            throw ReaderTrustFileImportError.fileTooLarge
        }
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        let data = try handle.read(upToCount: ProximityReaderTrustSettingsCodec.maximumImportBytes + 1) ?? Data()
        guard data.count <= ProximityReaderTrustSettingsCodec.maximumImportBytes else {
            throw ReaderTrustFileImportError.fileTooLarge
        }
        return .selected(sourceName: url.lastPathComponent, data: data)
    }
}

enum ReaderTrustFileImportError: LocalizedError {
    case selectOneFile
    case fileTooLarge

    var errorDescription: String? {
        switch self {
        case .selectOneFile: return "Select one Reader Authentication file"
        case .fileTooLarge: return "The imported file exceeds 1 MiB"
        }
    }
}

@MainActor
final class DemoReaderTrustSettingsController: ObservableObject {
    @Published private(set) var settings: ProximityReaderTrustSettings
    @Published private(set) var pendingImport: ProximityReaderTrustImportPreview?
    @Published private(set) var importInProgress = false
    @Published private(set) var errorMessage: String?

    private enum Load { case loading, ready, recoveryRequired }
    @Published private var load: Load = .loading
    var loading: Bool { load == .loading }
    var needsRecovery: Bool { load == .recoveryRequired }
    private let persistence: any DemoReaderTrustSettingsPersistence
    private var loadTask: Task<Void, Never>?
    private var saveTask: Task<Void, Never>?
    private var importGeneration = 0
    private var pendingWrites = 0

    init(persistence: any DemoReaderTrustSettingsPersistence) {
        self.persistence = persistence
        settings = ProximityReaderTrustSettings()
        loadSettings()
    }

    private func loadSettings() {
        load = .loading
        errorMessage = nil
        loadTask = Task { [weak self, persistence] in
            do {
                let settings = try await Task.detached { try persistence.readSettings() }.value
                try Task.checkCancellation()
                self?.settings = settings
                self?.load = .ready
            } catch {
                self?.load = .recoveryRequired
                if !(error is CancellationError) {
                    self?.errorMessage = "Stored Reader Authentication settings could not be loaded."
                }
            }
        }
    }

    func reload() {
        guard needsRecovery, pendingWrites == 0 else { return }
        loadSettings()
    }

    /// A dismissed error does not make fallback values available to a new session.
    func sessionSnapshot() throws -> ProximityReaderTrustSettings {
        guard load == .ready, pendingWrites == 0 else {
            throw WalletError.invalidInput("Check Reader authentication in Settings before starting nearby sharing.")
        }
        return settings
    }

    func awaitPendingOperations() async {
        await loadTask?.value
        await saveTask?.value
    }

    func setReaderPolicy(_ policy: ProximityStoredReaderPolicy) {
        persist { $0.updatingReaderPolicy(policy) }
    }

    func prepareImport(sourceName: String, data: Data) async {
        guard !importInProgress, load == .ready else { return }
        importGeneration += 1
        let generation = importGeneration
        importInProgress = true
        pendingImport = nil
        errorMessage = nil
        defer { if generation == importGeneration { importInProgress = false } }
        do {
            let preview = try await ProximityReaderTrustSettingsCodec.prepareImport(
                sourceName: sourceName,
                data: data,
                existing: settings
            )
            try Task.checkCancellation()
            guard generation == importGeneration else { return }
            pendingImport = preview
        } catch is CancellationError {
            return
        } catch {
            if generation == importGeneration { errorMessage = error.localizedDescription }
        }
    }

    func confirmImport() {
        guard let pendingImport else { return }
        guard !importInProgress else { return }
        persist { _ in pendingImport.resultingSettings }
    }

    func cancelImport() {
        importGeneration += 1
        if importInProgress != (pendingWrites > 0) { importInProgress = pendingWrites > 0 }
        if pendingImport != nil { pendingImport = nil }
    }

    func removeReaderAuthority(id: String) {
        persist { $0.removingReaderTrustAnchor(id: id) }
    }

    func removeRICALProvider(id: String) {
        persist { $0.removingRICALProvider(id: id) }
    }

    func reset() {
        cancelImport()
        persist(reset: true) { _ in ProximityReaderTrustSettings() }
    }

    func dismissError() {
        if errorMessage != nil { errorMessage = nil }
    }

    func reportImportError(_ message: String) {
        importInProgress = pendingWrites > 0
        pendingImport = nil
        errorMessage = message
    }

    private func persist(reset: Bool = false, _ update: @escaping (ProximityReaderTrustSettings) -> ProximityReaderTrustSettings) {
        guard reset || !needsRecovery else { return }
        cancelImport()
        pendingWrites += 1
        importInProgress = true
        let previous = saveTask
        saveTask = Task { [weak self, loadTask] in
            await loadTask?.value
            await previous?.value
            guard let self else { return }
            defer {
                pendingWrites -= 1
                importInProgress = pendingWrites > 0
            }
            guard reset || !needsRecovery else { return }
            let expected = reset ? nil : settings
            let newSettings = update(settings)
            do {
                let persistence = persistence
                try await Task.detached { try persistence.save(newSettings, replacing: expected) }.value
                settings = newSettings
                load = .ready
                pendingImport = nil
                errorMessage = nil
            } catch DemoReaderTrustSettingsPersistenceError.staleSettings {
                load = .recoveryRequired
                errorMessage = DemoReaderTrustSettingsPersistenceError.staleSettings.localizedDescription
            } catch {
                if !(error is CancellationError) {
                    errorMessage = "Reader Authentication settings could not be saved: \(error.localizedDescription)"
                }
            }
        }
    }
}
