package id.walt.wallet2.mobile

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock

/** FileChannel locks are process-scoped. Local handles share a single descriptor per wallet. */
internal class AndroidStorageFence private constructor(private val file: File, private val entry: Entry) : BuiltInStorageFence {
    private class Entry(val channel: FileChannel, var lock: FileLock, var users: Int = 1, var exclusive: Boolean = false)
    private var closed = false

    override fun reserve() = synchronized(entries) {
        check(!closed)
        if (entry.exclusive) return@synchronized
        if (entry.users != 1) busy()
        val admission = entry.channel.tryLock(0, 1, false) ?: busy()
        admission.use {
            entry.lock.release()
            val write = entry.channel.tryLock(1, 1, false)
            if (write == null) {
                entry.lock = entry.channel.lock(1, 1, true)
                busy()
            }
            entry.lock = write
            entry.exclusive = true
        }
    }

    override fun stage(): Int {
        val byte = ByteBuffer.allocate(1)
        return if (entry.channel.read(byte, 0) < 0) 0 else byte.get(0).toInt()
    }

    override fun share() = synchronized(entries) {
        if (entry.exclusive) {
            val admission = entry.channel.lock(0, 1, false)
            admission.use {
                entry.lock.release()
                entry.lock = entry.channel.lock(1, 1, true)
                entry.exclusive = false
            }
        }
    }

    override fun stage(value: Int) {
        check(entry.exclusive && !closed)
        check(entry.channel.write(ByteBuffer.wrap(byteArrayOf(value.toByte())), 0) == 1)
        entry.channel.force(true)
    }

    override fun close() = synchronized(entries) {
        if (!closed && --entry.users == 0) {
            entries.remove(file)
            entry.channel.close()
        }
        closed = true
    }

    companion object {
        private val entries = mutableMapOf<File, Entry>()
        private fun busy(): Nothing = throw WalletStorageInUseException("Wallet storage is in use")

        fun open(context: Context, name: String): AndroidStorageFence = synchronized(entries) {
            require(name.none { it == '/' || it == '\\' || it == '\u0000' })
            val file = File(context.noBackupFilesDir, "$name.lease").canonicalFile
            entries[file]?.let { entry ->
                if (entry.exclusive) busy()
                entry.users++
                return@synchronized AndroidStorageFence(file, entry)
            }
            val channel = RandomAccessFile(file, "rw").channel
            try {
                val admission = channel.tryLock(0, 1, false) ?: busy()
                admission.use {
                    val entry = Entry(channel, channel.tryLock(1, 1, true) ?: busy())
                    entries[file] = entry
                    AndroidStorageFence(file, entry)
                }
            } catch (failure: Throwable) {
                channel.close()
                throw failure
            }
        }
    }
}
