package id.walt.persistence.consumer

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.os.UserManager
import android.database.sqlite.SQLiteDatabase.CREATE_IF_NECESSARY
import android.database.sqlite.SQLiteDatabase.OPEN_READWRITE
import id.walt.wallet2.mobile.persistence.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.security.MessageDigest

internal fun Context.persistence(): WalletPersistence = WalletPersistence.hostManaged(AndroidHostStore(applicationContext))

/** Synthetic fixture data uses credential-encrypted private app storage and is excluded from backup. */
internal class AndroidHostStore(private val context: Context) : HostWalletStore {
    override suspend fun open(walletId: String): HostWalletConnection = withContext(Dispatchers.IO) {
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) {
            throw HostWalletStorageException(HostWalletStorageFailure.LOCKED)
        }
        val directory = File(context.noBackupFilesDir, "host-wallets")
        check(directory.mkdirs() || directory.isDirectory)
        val name = MessageDigest.getInstance("SHA-256").digest(walletId.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        val database = File(directory, "$name.sqlite")
        val lease = WalletLease.open(File(directory, "$name.lock"))
        try {
            // Android's default corruption handler can delete a database on open.
            val db = SQLiteDatabase.openDatabase(database.path, null, OPEN_READWRITE or CREATE_IF_NECESSARY,
                { throw HostWalletStorageException(HostWalletStorageFailure.CORRUPT) })
            try {
                db.execSQL("PRAGMA synchronous=FULL")
                db.execSQL("CREATE TABLE IF NOT EXISTS records (collection TEXT NOT NULL, id TEXT NOT NULL, " +
                    "version TEXT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(collection,id)) WITHOUT ROWID")
                Connection(db, database, lease)
            } catch (failure: Throwable) {
                db.close()
                throw failure
            }
        } catch (failure: Throwable) {
            lease.close()
            if (failure is SQLiteDatabaseCorruptException) throw HostWalletStorageException(HostWalletStorageFailure.CORRUPT, failure)
            throw failure
        }
    }

    private class Connection(
        private val db: SQLiteDatabase,
        private val file: File,
        private val lease: WalletLease,
    ) : HostWalletConnection {
        private val mutex = Mutex()
        private var closed = false
        private var reserved = false
        private var erased = false

        private suspend fun <T> access(block: () -> T): T = withContext(Dispatchers.IO) {
            mutex.withLock {
                check(!closed && !erased) { "Host wallet is closed" }
                block()
            }
        }

        private fun readOne(key: WalletRecordKey): WalletRecord? =
            db.rawQuery("SELECT version,payload FROM records WHERE collection=? AND id=?",
                arrayOf(key.collection, key.id)).use { rows ->
                if (rows.moveToFirst()) WalletRecord(key, WalletRecordValue(rows.getString(0), rows.getString(1))) else null
            }

        override suspend fun read(keys: List<WalletRecordKey>): List<WalletRecord> = access {
            db.beginTransactionNonExclusive()
            try { keys.mapNotNull(::readOne).also { db.setTransactionSuccessful() } }
            finally { db.endTransaction() }
        }

        override suspend fun page(collection: String, afterId: String?, limit: Int): List<WalletRecord> = access {
            require(limit > 0)
            val predicate = if (afterId == null) "" else " AND id>?"
            val args = listOfNotNull(collection, afterId, limit.toString()).toTypedArray()
            db.rawQuery("SELECT id,version,payload FROM records WHERE collection=?$predicate ORDER BY id LIMIT ?", args).use { rows ->
                buildList {
                    while (rows.moveToNext()) add(WalletRecord(WalletRecordKey(collection, rows.getString(0)),
                        WalletRecordValue(rows.getString(1), rows.getString(2))))
                }
            }
        }

        override suspend fun commit(conditions: List<WalletRecordCondition>, changes: List<WalletRecordChange>): Boolean {
            val caller = currentCoroutineContext()
            return access {
                db.beginTransactionNonExclusive()
                try {
                    if (conditions.any { readOne(it.key)?.value?.version != it.version }) return@access false
                    for (change in changes) {
                        caller.ensureActive()
                        val key = change.key
                        val replacement = change.value
                        if (replacement == null) {
                            db.delete("records", "collection=? AND id=?", arrayOf(key.collection, key.id))
                        } else {
                            val values = ContentValues().apply {
                                put("collection", key.collection)
                                put("id", key.id)
                                put("version", replacement.version)
                                put("payload", replacement.payload)
                            }
                            db.replaceOrThrow("records", null, values)
                        }
                    }
                    caller.ensureActive()
                    db.setTransactionSuccessful()
                    true
                } finally { db.endTransaction() }
            }
        }

        override suspend fun reserveErasure(): Unit = access {
            if (!reserved) {
                lease.reserve()
                reserved = true
            }
        }

        override suspend fun erase(): Unit = withContext(Dispatchers.IO) {
            mutex.withLock {
                check(reserved && !closed)
                if (!erased) {
                    db.close()
                    check(!file.exists() || SQLiteDatabase.deleteDatabase(file)) { "Host wallet erasure failed" }
                    erased = true
                }
            }
        }

        override suspend fun close(): Unit = withContext(Dispatchers.IO) {
            mutex.withLock {
                if (!closed) {
                    try { if (db.isOpen) db.close() } finally { lease.close(); closed = true }
                }
            }
        }
    }
}

/** One operating-system read lock per JVM and wallet. The admission byte serializes lock upgrades. */
private class WalletLease private constructor(private val file: File, private val entry: Entry) {
    private class Entry(val channel: FileChannel, var lock: FileLock, var users: Int = 1, var exclusive: Boolean = false)

    fun reserve() = synchronized(entries) {
        if (entry.users != 1) throw HostWalletStorageException(HostWalletStorageFailure.IN_USE)
        val admission = entry.channel.tryLock(0, 1, false) ?: throw HostWalletStorageException(HostWalletStorageFailure.IN_USE)
        admission.use {
            entry.lock.release()
            val exclusive = entry.channel.tryLock(1, 1, false)
            if (exclusive == null) {
                entry.lock = entry.channel.lock(1, 1, true)
                throw HostWalletStorageException(HostWalletStorageFailure.IN_USE)
            }
            entry.lock = exclusive
            entry.exclusive = true
        }
    }

    fun close() = synchronized(entries) {
        if (--entry.users == 0) {
            entries.remove(file)
            entry.channel.close()
        }
    }

    companion object {
        private val entries = mutableMapOf<File, Entry>()

        fun open(file: File): WalletLease = synchronized(entries) {
            entries[file]?.let { entry ->
                if (entry.exclusive) throw HostWalletStorageException(HostWalletStorageFailure.IN_USE)
                entry.users++
                return@synchronized WalletLease(file, entry)
            }
            val channel = RandomAccessFile(file, "rw").channel
            try {
                val admission = channel.tryLock(0, 1, false) ?: throw HostWalletStorageException(HostWalletStorageFailure.IN_USE)
                admission.use {
                    val read = channel.tryLock(1, 1, true) ?: throw HostWalletStorageException(HostWalletStorageFailure.IN_USE)
                    val entry = Entry(channel, read)
                    entries[file] = entry
                    WalletLease(file, entry)
                }
            } catch (failure: Throwable) {
                channel.close()
                throw failure
            }
        }
    }
}
