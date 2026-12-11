@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package id.walt.wallet2.recovery.keychain

import id.walt.wallet2.mobile.identity.IdentityRecoveryData
import id.walt.wallet2.mobile.identity.IdentityRecoveryProvider
import id.walt.wallet2.mobile.identity.RecoveryAvailability
import id.walt.wallet2.mobile.identity.RecoveryProtection
import id.walt.wallet2.mobile.identity.RecoveryReceipt
import id.walt.wallet2.mobile.identity.RecoveryScope
import id.walt.wallet2.mobile.identity.IdentityProviderFailure
import id.walt.wallet2.mobile.identity.IdentityProviderException
import kotlinx.cinterop.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.CoreFoundation.*
import platform.Foundation.*
import platform.Security.*

/** Only accessibility classes compatible with synchronizable Keychain items are offered. */
public enum class SynchronizableKeychainAccessibility {
    /** Recovery material is available while the device is unlocked. */
    WhenUnlocked,
    /** Also permits background access after the first unlock following a restart. */
    AfterFirstUnlock,
}

/**
 * Opt-in iOS recovery provider using synchronizable generic-password items, never Enclave keys.
 * Keychain accepts local writes even when iCloud Keychain is disabled. Public APIs do not expose
 * per-item cloud delivery or deletion completion. This provider reports local acceptance only.
 *
 * @param namespace Stable account or app namespace of 1–64 ASCII letters, digits, dots, hyphens or underscores.
 * @param accessGroup Exact entitled Keychain group, including its prefix. Every lookup and deletion stays in this group.
 * @param accessibility When the device permits reads. Reusing an ID with different accessibility is a conflict.
 */
public class KeychainIdentityRecovery(
    private val namespace: String,
    private val accessGroup: String,
    private val accessibility: SynchronizableKeychainAccessibility = SynchronizableKeychainAccessibility.WhenUnlocked,
) : IdentityRecoveryProvider {
    init {
        require(namespace.matches(Regex("[A-Za-z0-9._-]{1,64}"))) { "Invalid recovery namespace" }
        require(accessGroup.isNotEmpty() && accessGroup.none { it.isWhitespace() || it == '*' }) {
            "Specify one entitled Keychain access group"
        }
    }
    /** Persisted provider identifier derived from the group and namespace. Keep it stable across installations. */
    override val id: String = "keychain:$accessGroup:$namespace"
    /** Label for the recovery settings screen. Use [id] to match saved records. */
    override val displayName: String = "iCloud Keychain recovery"
    private val service = "id.walt.wallet.identity.recovery.$namespace"
    private val accessible = when (accessibility) {
        SynchronizableKeychainAccessibility.WhenUnlocked -> kSecAttrAccessibleWhenUnlocked
        SynchronizableKeychainAccessibility.AfterFirstUnlock -> kSecAttrAccessibleAfterFirstUnlock
    }
    private val mutex = Mutex()

    /** Checks whether this process can query synchronizable items. A successful check gives no assurance that another device has synchronized. */
    override suspend fun availability(): RecoveryAvailability = withContext(Dispatchers.Default) {
        query().use { query ->
            query.put(kSecUseAuthenticationUI, kSecUseAuthenticationUIFail)
            when (val status = SecItemCopyMatching(query.ref, null)) {
                errSecSuccess, errSecItemNotFound -> RecoveryAvailability.Available(
                    RecoveryProtection.OperatingSystemEndToEnd, RecoveryScope.Cloud,
                    accessPolicy = when (accessibility) {
                        SynchronizableKeychainAccessibility.WhenUnlocked -> "whenUnlocked"
                        SynchronizableKeychainAccessibility.AfterFirstUnlock -> "afterFirstUnlock"
                    })
                else -> RecoveryAvailability.Unavailable(failure(status).failure)
            }
        }
    }

    /** Lists locally visible record IDs for the configured Keychain service. Refresh after synchronization. */
    override suspend fun list(): List<String> = mutex.withLock { withContext(Dispatchers.Default) {
        query().use { query ->
            query.put(kSecReturnAttributes, kCFBooleanTrue)
            query.put(kSecMatchLimit, kSecMatchLimitAll)
            memScoped {
                val result = alloc<CFTypeRefVar>(); result.value = null
                when (val status = SecItemCopyMatching(query.ref, result.ptr)) {
                    errSecItemNotFound -> emptyList()
                    errSecSuccess -> {
                        val array = requireNotNull(result.value) as CFArrayRef
                        try {
                            (0 until CFArrayGetCount(array)).map { index ->
                                val item = requireNotNull(CFArrayGetValueAtIndex(array, index)) as CFDictionaryRef
                                val account = requireNotNull(CFDictionaryGetValue(item, kSecAttrAccount))
                                CFBridgingRelease(CFRetain(account)) as String
                            }
                        } finally { CFRelease(array) }
                    }
                    else -> throw failure(status)
                }
            }
        }
    } }

    /**
     * Adds [record] under [recordId] with the configured accessibility. An identical existing value is accepted.
     * A different value or accessibility class is a conflict. The receipt confirms local acceptance only.
     */
    override suspend fun store(recordId: String, record: IdentityRecoveryData): RecoveryReceipt = mutex.withLock {
        withContext(Dispatchers.Default) {
            val bytes = record.copyBytes()
            try {
                query(recordId).use { query ->
                    query.put(kSecAttrAccessible, accessible)
                    query.putRetained(kSecValueData, bytes.toNSData())
                    when (val status = SecItemAdd(query.ref, null)) {
                        errSecSuccess -> Unit
                        errSecDuplicateItem -> {
                            val existing = read(recordId, matchAccessibility = true)
                                ?: throw IdentityProviderException(IdentityProviderFailure.Conflict)
                            try { if (!existing.contentEquals(bytes)) throw IdentityProviderException(IdentityProviderFailure.Conflict) }
                            finally { existing.fill(0) }
                        }
                        else -> throw failure(status)
                    }
                }
                RecoveryReceipt.AcceptedLocally
            } finally { bytes.fill(0) }
        }
    }

    /** Returns the locally available secret for [recordId], or null if absent. A locked or inaccessible item can fail the read. */
    override suspend fun retrieve(recordId: String): IdentityRecoveryData? = mutex.withLock {
        withContext(Dispatchers.Default) {
            val bytes = read(recordId) ?: return@withContext null
            try { IdentityRecoveryData(bytes) } finally { bytes.fill(0) }
        }
    }

    /** Removes [recordId] if present. The receipt confirms the local operation. Other devices may still hold a copy. */
    override suspend fun delete(recordId: String): RecoveryReceipt = mutex.withLock { withContext(Dispatchers.Default) {
        query(recordId).use { query ->
            val status = SecItemDelete(query.ref)
            if (status != errSecSuccess && status != errSecItemNotFound) throw failure(status)
        }
        RecoveryReceipt.AcceptedLocally
    } }

    private fun read(recordId: String, matchAccessibility: Boolean = false): ByteArray? = query(recordId).use { query ->
        if (matchAccessibility) query.put(kSecAttrAccessible, accessible)
        query.put(kSecReturnData, kCFBooleanTrue)
        query.put(kSecMatchLimit, kSecMatchLimitOne)
        memScoped {
            val result = alloc<CFTypeRefVar>(); result.value = null
            when (val status = SecItemCopyMatching(query.ref, result.ptr)) {
                errSecItemNotFound -> null
                errSecSuccess -> {
                    val data = requireNotNull(result.value) as CFDataRef
                    try {
                        val size = CFDataGetLength(data).toInt()
                        require(size in 1..IdentityRecoveryData.MAX_BYTES) { "Invalid recovery record size" }
                        requireNotNull(CFDataGetBytePtr(data)).readBytes(size)
                    } finally { CFRelease(data) }
                }
                else -> throw failure(status)
            }
        }
    }

    private fun failure(status: Int) = IdentityProviderException(when (status) {
        errSecInteractionNotAllowed, errSecAuthFailed, errSecUserCanceled -> IdentityProviderFailure.InteractionRequired
        errSecMissingEntitlement, errSecParam -> IdentityProviderFailure.Rejected
        errSecDuplicateItem -> IdentityProviderFailure.Conflict
        else -> IdentityProviderFailure.TemporarilyUnavailable
    })

    private fun query(recordId: String? = null): Dictionary = Dictionary().apply {
        put(kSecClass, kSecClassGenericPassword)
        putRetained(kSecAttrService, service)
        put(kSecAttrSynchronizable, kCFBooleanTrue)
        recordId?.let {
            require(it.matches(Regex("[A-Za-z0-9._-]{1,128}"))) { "Invalid recovery record ID" }
            putRetained(kSecAttrAccount, it)
        }
        putRetained(kSecAttrAccessGroup, accessGroup)
    }

    private class Dictionary : AutoCloseable {
        val ref = requireNotNull(CFDictionaryCreateMutable(kCFAllocatorDefault, 0,
            kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr))
        fun put(key: CFTypeRef?, value: CFTypeRef?) = CFDictionarySetValue(ref, key, value)
        fun putRetained(key: CFTypeRef?, value: Any) {
            val retained = requireNotNull(CFBridgingRetain(value))
            try { put(key, retained) } finally { CFRelease(retained) }
        }
        override fun close() = CFRelease(ref)
    }
    private fun ByteArray.toNSData(): NSData = usePinned { NSData.create(bytes = it.addressOf(0), length = size.toULong()) }
}
