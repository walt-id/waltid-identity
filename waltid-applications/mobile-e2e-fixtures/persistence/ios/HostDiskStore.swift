import CryptoKit
import Darwin
import Foundation
import SQLite3
import WalletSDK

/// A disk-backed Swift integrator. The containing app controls the directory and file-protection class.
struct HostDiskStore: HostWalletStore {
    let directory: URL

    func open(walletID: String) async throws -> any HostWalletConnection {
        try Task.checkCancellation()
        let hash = SHA256.hash(data: Data(walletID.utf8)).map { String(format: "%02x", $0) }.joined()
        return try DiskConnection(directory: directory, name: hash)
    }
}

private enum StoreError {
    static let busy = HostWalletStorageError.inUse
    static let closed = HostWalletStorageError.unavailable
    static let corrupt = HostWalletStorageError.corrupt
    static var unavailable: HostWalletStorageError {
        errno == EACCES || errno == EPERM ? .locked : .unavailable
    }

    static func sqlite(_ code: Int32) -> HostWalletStorageError {
        switch code & 255 {
        case SQLITE_CORRUPT, SQLITE_NOTADB: return .corrupt
        case SQLITE_BUSY, SQLITE_LOCKED: return .inUse
        case SQLITE_PERM, SQLITE_AUTH: return .locked
        case SQLITE_CANTOPEN: return unavailable
        default: return .unavailable
        }
    }
}

/// Each connection is an actor. SQLite coordinates commits across independent actors and processes.
private actor DiskConnection: HostWalletConnection {
    private let file: URL
    private let admission: Int32
    private let lease: Int32
    private var database: OpaquePointer?
    private var exclusive = false
    private var closed = false
    private var erased = false

    init(directory: URL, name: String) throws {
        let manager = FileManager.default
        #if os(iOS)
        try manager.createDirectory(at: directory, withIntermediateDirectories: true,
                                    attributes: [.protectionKey: FileProtectionType.complete])
        #else
        try manager.createDirectory(at: directory, withIntermediateDirectories: true,
                                    attributes: [.posixPermissions: 0o700])
        #endif
        var protectedDirectory = directory
        var policy = URLResourceValues()
        policy.isExcludedFromBackup = true
        try protectedDirectory.setResourceValues(policy)
        file = directory.appendingPathComponent(name + ".sqlite")
        admission = Darwin.open(directory.appendingPathComponent(name + ".admission").path, O_RDWR | O_CREAT, 0o600)
        guard admission >= 0 else { throw StoreError.unavailable }
        lease = Darwin.open(directory.appendingPathComponent(name + ".lease").path, O_RDWR | O_CREAT, 0o600)
        guard lease >= 0 else { Darwin.close(admission); throw StoreError.unavailable }
        do {
            guard flock(admission, LOCK_EX | LOCK_NB) == 0 else { throw StoreError.busy }
            defer { flock(admission, LOCK_UN) }
            guard flock(lease, LOCK_SH | LOCK_NB) == 0 else { throw StoreError.busy }
            var db: OpaquePointer?
            let status = sqlite3_open_v2(file.path, &db, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX, nil)
            guard status == SQLITE_OK, let db else {
                sqlite3_close(db)
                throw StoreError.sqlite(status)
            }
            do {
                sqlite3_busy_timeout(db, 5000)
                try execute(db, "PRAGMA synchronous=FULL")
                try execute(db, "CREATE TABLE IF NOT EXISTS records (collection TEXT NOT NULL, id TEXT NOT NULL, " +
                                 "version TEXT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(collection,id)) WITHOUT ROWID")
                database = db
            } catch {
                sqlite3_close(db)
                throw error
            }
        } catch {
            Darwin.close(lease)
            Darwin.close(admission)
            throw error
        }
    }

    private func db() throws -> OpaquePointer {
        guard !closed, let database else { throw StoreError.closed }
        return database
    }

    private func transaction<T>(_ begin: String, _ block: (OpaquePointer) throws -> T) throws -> T {
        let db = try db()
        try Task.checkCancellation()
        try execute(db, begin)
        do {
            let result = try block(db)
            try Task.checkCancellation()
            try execute(db, "COMMIT")
            return result
        } catch {
            try? execute(db, "ROLLBACK")
            throw error
        }
    }

    private func record(_ key: WalletRecordKey, in db: OpaquePointer) throws -> WalletRecord? {
        try statement(db, "SELECT version,payload FROM records WHERE collection=? AND id=?", [key.collection, key.id]) { row in
            switch sqlite3_step(row) {
            case SQLITE_DONE: return nil
            case SQLITE_ROW:
                return try WalletRecord(key: key, value: WalletRecordValue(version: column(row, 0), payload: column(row, 1)))
            case let code: throw StoreError.sqlite(code)
            }
        }
    }

    func read(_ keys: [WalletRecordKey]) async throws -> [WalletRecord] {
        try transaction("BEGIN") { db in try keys.compactMap { try record($0, in: db) } }
    }

    func page(collection: String, afterID: String?, limit: Int) async throws -> [WalletRecord] {
        guard limit > 0 else { throw StoreError.corrupt }
        let predicate = afterID == nil ? "" : " AND id>?"
        let args = [collection] + (afterID.map { [$0] } ?? []) + [String(limit)]
        return try statement(db(), "SELECT id,version,payload FROM records WHERE collection=?\(predicate) ORDER BY id LIMIT ?", args) { row in
            var result: [WalletRecord] = []
            while true {
                try Task.checkCancellation()
                switch sqlite3_step(row) {
                case SQLITE_DONE: return result
                case SQLITE_ROW:
                    result.append(try WalletRecord(key: WalletRecordKey(collection: collection, id: column(row, 0)),
                                                   value: WalletRecordValue(version: column(row, 1), payload: column(row, 2))))
                case let code: throw StoreError.sqlite(code)
                }
            }
        }
    }

    func commit(conditions: [WalletRecordCondition], changes: [WalletRecordChange]) async throws -> Bool {
        try transaction("BEGIN IMMEDIATE") { db in
            for condition in conditions {
                if try record(condition.key, in: db)?.value.version != condition.version { return false }
            }
            for change in changes {
                try Task.checkCancellation()
                let key = [change.key.collection, change.key.id]
                if let value = change.value {
                    try execute(db, "INSERT OR REPLACE INTO records(collection,id,version,payload) VALUES(?,?,?,?)",
                                key + [value.version, value.payload])
                } else {
                    try execute(db, "DELETE FROM records WHERE collection=? AND id=?", key)
                }
            }
            return true
        }
    }

    func reserveErasure() async throws {
        _ = try db()
        if exclusive { return }
        guard flock(admission, LOCK_EX | LOCK_NB) == 0 else { throw StoreError.busy }
        defer { flock(admission, LOCK_UN) }
        guard flock(lease, LOCK_EX | LOCK_NB) == 0 else {
            guard flock(lease, LOCK_SH) == 0 else { throw StoreError.unavailable }
            throw StoreError.busy
        }
        exclusive = true
    }

    func erase() async throws {
        guard exclusive, !closed else { throw StoreError.busy }
        if erased { return }
        if let database {
            guard sqlite3_close(database) == SQLITE_OK else { throw StoreError.busy }
            self.database = nil
        }
        for suffix in ["-journal", "-shm", "-wal", ""] {
            let path = file.path + suffix
            if unlink(path) != 0 && errno != ENOENT { throw StoreError.unavailable }
        }
        erased = true
    }

    func close() async throws {
        if closed { return }
        if let database {
            guard sqlite3_close(database) == SQLITE_OK else { throw StoreError.busy }
            self.database = nil
        }
        Darwin.close(lease)
        Darwin.close(admission)
        closed = true
    }
}

private func statement<T>(_ db: OpaquePointer, _ sql: String, _ args: [String],
                          _ body: (OpaquePointer) throws -> T) throws -> T {
    var query: OpaquePointer?
    let prepared = sqlite3_prepare_v2(db, sql, -1, &query, nil)
    guard prepared == SQLITE_OK, let query else { throw StoreError.sqlite(prepared) }
    defer { sqlite3_finalize(query) }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    for (index, argument) in args.enumerated() {
        let bound = sqlite3_bind_text(query, Int32(index + 1), argument, Int32(argument.utf8.count), transient)
        guard bound == SQLITE_OK else { throw StoreError.sqlite(bound) }
    }
    return try body(query)
}

private func execute(_ db: OpaquePointer, _ sql: String, _ args: [String] = []) throws {
    try statement(db, sql, args) { query in
        let code = sqlite3_step(query)
        guard code == SQLITE_DONE || code == SQLITE_ROW else { throw StoreError.sqlite(code) }
    }
}

private func column(_ query: OpaquePointer, _ index: Int32) throws -> String {
    guard let text = sqlite3_column_text(query, index),
          let value = String(bytes: UnsafeBufferPointer(start: text, count: Int(sqlite3_column_bytes(query, index))),
                             encoding: .utf8) else { throw StoreError.corrupt }
    return value
}
