package id.walt.wallet2.persistence.encryption

import id.walt.wallet2.persistence.stores.DriverFactory
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSBundle
import platform.Foundation.NSData
import platform.Foundation.create
import platform.LocalAuthentication.LAContext
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecRandomCopyBytes
import platform.Security.errSecDuplicateItem
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccessGroup
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitAll
import platform.Security.kSecRandomDefault
import platform.Security.kSecReturnData
import platform.Security.kSecReturnPersistentRef
import platform.Security.kSecUseAuthenticationContext
import platform.Security.kSecValueData
import platform.Security.kSecValuePersistentRef
import platform.posix.ENOENT
import platform.posix.memcpy
import platform.posix.posix_errno
import platform.posix.stat

/**
 * Stores one Keychain password per database in an app sandbox or shared App Group.
 * Sandbox keys use the app's default access group, which may itself be shared by entitlement.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal class IosDatabaseEncryptionKeyProvider(
    private val driverFactory: DriverFactory,
    private val accessGroup: String?,
) : DatabaseEncryptionKeyProvider {
    init {
        require((driverFactory.appGroupIdentifier == null) == (accessGroup == null) &&
            (accessGroup == null || accessGroup.isNotBlank())) { "Configure the App Group and Keychain access group together" }
    }

    /**
     * Returns the existing Keychain database key or creates and stores a new one.
     */
    public override suspend fun getOrCreateKey(walletId: String, databaseName: String): DatabaseEncryptionKey {
        val path = driverFactory.databasePath(walletId, databaseName)
        val existing = memScoped {
            when {
                stat(path, alloc<stat>().ptr) == 0 -> true
                posix_errno() == ENOENT -> false
                else -> throw WalletPersistenceException.DatabaseUnlockFailed(walletId)
            }
        }
        val keyId = keyId(databaseName)
        readKeyMaterial(walletId, keyId)?.let { material ->
            return DatabaseEncryptionKey(keyId = keyId, material = material)
        }

        rejectLegacyAccount(walletId, databaseName)
        if (existing) throw WalletPersistenceException.DatabaseKeyMissing(walletId)
        val material = generateKeyMaterial(walletId)
        return DatabaseEncryptionKey(keyId = keyId, material = storeKeyMaterial(walletId, keyId, material))
    }

    /** Reads the existing Keychain item with user interaction disabled. */
    public fun readExistingKey(walletId: String, databaseName: String): DatabaseEncryptionKey? {
        val keyId = keyId(databaseName)
        return readKeyMaterial(walletId, keyId, withoutInteraction = true)?.let { DatabaseEncryptionKey(keyId, it) }
    }

    /**
     * Removes the database key stored in iOS Keychain.
     */
    public override suspend fun deleteKey(walletId: String, databaseName: String) {
        val reference = matchingReference(walletId, keyId(databaseName), withoutInteraction = false)
            ?: return rejectLegacyAccount(walletId, databaseName)
        val query = referenceQuery(reference)
        try {
            val status = SecItemDelete(query.dictionary)
            if (status != errSecSuccess && status != errSecItemNotFound) {
                throw WalletPersistenceException.EncryptionConfigurationFailed(
                    walletId = walletId,
                    cause = IllegalStateException("Keychain delete failed with status $status"),
                )
            }
        } finally {
            query.release()
        }
    }

    // Older records omit the database container. Even a key that unlocks this file may own another.
    private fun rejectLegacyAccount(walletId: String, databaseName: String) {
        val query = keychainQuery("$KEYCHAIN_SERVICE:$walletId:$databaseName")
        query.add(kSecReturnPersistentRef, kCFBooleanTrue)
        require(match(walletId, query, withoutInteraction = true) == null) {
            "Wallet '$walletId' uses an earlier database key format. Keep the original installation and use a new wallet ID."
        }
    }

    private fun readKeyMaterial(walletId: String, keyId: String, withoutInteraction: Boolean = false): ByteArray? {
        val reference = matchingReference(walletId, keyId, withoutInteraction) ?: return null
        val query = referenceQuery(reference)
        query.add(kSecReturnData, kCFBooleanTrue)
        val data = match(walletId, query, withoutInteraction) as? NSData
        if (data == null || data.length != DATABASE_KEY_BYTES.toULong()) {
            throw WalletPersistenceException.DatabaseUnlockFailed(walletId)
        }
        return data.toByteArray()
    }

    // A sandbox query can see several entitled groups. Read or delete only one exact item.
    private fun matchingReference(walletId: String, keyId: String, withoutInteraction: Boolean): NSData? {
        val query = keychainQuery(keyId)
        query.add(kSecReturnPersistentRef, kCFBooleanTrue)
        query.add(kSecMatchLimit, kSecMatchLimitAll)
        val references = match(walletId, query, withoutInteraction) ?: return null
        return (references as? List<*>)?.singleOrNull() as? NSData
            ?: throw WalletPersistenceException.DatabaseUnlockFailed(walletId)
    }

    private fun referenceQuery(reference: NSData): RetainedDictionary =
        RetainedDictionary().apply { addRetained(kSecValuePersistentRef, reference) }

    private fun match(walletId: String, query: RetainedDictionary, withoutInteraction: Boolean): Any? = memScoped {
        val result = alloc<CFTypeRefVar>()
        try {
            if (withoutInteraction) {
                query.addRetained(kSecUseAuthenticationContext, LAContext().apply { interactionNotAllowed = true })
            }
            when (val status = SecItemCopyMatching(query.dictionary, result.ptr)) {
                errSecSuccess -> CFBridgingRelease(result.value)
                errSecItemNotFound -> null
                else -> throw WalletPersistenceException.DatabaseUnlockFailed(
                    walletId = walletId,
                    cause = IllegalStateException("Keychain read failed with status $status"),
                )
            }
        } finally {
            query.release()
        }
    }

    private fun storeKeyMaterial(walletId: String, keyId: String, material: ByteArray): ByteArray {
        val query = keychainQuery(keyId, valueData = material)
        try {
            when (val status = SecItemAdd(query.dictionary, null)) {
                errSecSuccess -> return material
                errSecDuplicateItem -> return readKeyMaterial(walletId, keyId)
                    ?: throw WalletPersistenceException.DatabaseUnlockFailed(
                        walletId = walletId,
                        cause = IllegalStateException("Keychain duplicate item could not be reread"),
                    )

                else -> throw WalletPersistenceException.EncryptionConfigurationFailed(
                    walletId = walletId,
                    cause = IllegalStateException("Keychain write failed with status $status"),
                )
            }
        } finally {
            query.release()
        }
    }

    private fun generateKeyMaterial(walletId: String): ByteArray {
        val material = ByteArray(DATABASE_KEY_BYTES)
        material.usePinned { pinned ->
            val status = SecRandomCopyBytes(kSecRandomDefault, material.size.toULong(), pinned.addressOf(0))
            if (status != errSecSuccess) {
                throw WalletPersistenceException.EncryptionConfigurationFailed(
                    walletId = walletId,
                    cause = IllegalStateException("Secure random failed with status $status"),
                )
            }
        }
        return material
    }

    private fun keychainQuery(
        keyId: String,
        valueData: ByteArray? = null,
    ): RetainedDictionary {
        val query = RetainedDictionary()
        query.add(kSecClass, kSecClassGenericPassword)
        query.addRetained(kSecAttrService, KEYCHAIN_SERVICE)
        query.addRetained(kSecAttrAccount, keyId)
        accessGroup?.let { query.addRetained(kSecAttrAccessGroup, it) }
        if (valueData != null) {
            query.add(kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
            query.addRetained(kSecValueData, valueData.toNSData())
        }
        return query
    }

    private fun keyId(databaseName: String): String {
        val owner = driverFactory.appGroupIdentifier?.let { "group:$it" }
            ?: "app:${checkNotNull(NSBundle.mainBundle.bundleIdentifier)}"
        return "$owner:$databaseName"
    }

    private fun ByteArray.toNSData(): NSData = usePinned { pinned ->
        NSData.create(bytes = pinned.addressOf(0), length = size.toULong())
    }

    private fun NSData.toByteArray(): ByteArray =
        ByteArray(length.toInt()).also { bytes ->
            bytes.usePinned { pinned ->
                memcpy(pinned.addressOf(0), this.bytes, length)
            }
        }

    private class RetainedDictionary {
        val dictionary = CFDictionaryCreateMutable(
            kCFAllocatorDefault,
            0,
            kCFTypeDictionaryKeyCallBacks.ptr,
            kCFTypeDictionaryValueCallBacks.ptr,
        )
        private val retainedValues = mutableListOf<CFTypeRef?>()

        fun add(key: CFTypeRef?, value: CFTypeRef?) {
            CFDictionaryAddValue(dictionary, key, value)
        }

        fun addRetained(key: CFTypeRef?, value: Any?) {
            val retained = CFBridgingRetain(value)
            retainedValues += retained
            CFDictionaryAddValue(dictionary, key, retained)
        }

        fun release() {
            retainedValues.forEach { CFBridgingRelease(it) }
            CFBridgingRelease(dictionary)
        }
    }

    private companion object {
        const val DATABASE_KEY_BYTES = 32
        const val KEYCHAIN_SERVICE = "id.walt.wallet.database-key"
    }
}
