package id.walt.wallet2.persistence.stores

import id.walt.crypto.keys.Key
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.KeyEncodingFormat
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.KeyUseAuthorizationException
import id.walt.crypto2.keys.KeyUseAuthorizationFailure
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.KeyUseAuthorizationSupport
import id.walt.crypto2.keys.KeyUseAuthorizationUnsupportedReason
import id.walt.crypto2.keys.ManagedKey
import id.walt.crypto2.keys.PlatformKeyConfiguration
import id.walt.crypto2.keys.StorableKey
import id.walt.crypto2.keys.StoredKey
import id.walt.crypto2.keys.toAuthorizationFailure
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.providers.CryptoOperation
import id.walt.crypto2.providers.CryptoRequirement
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.StoredKeyCodec
import id.walt.wallet2.data.WalletKeyInfo
import id.walt.wallet2.data.WalletKeyStore
import id.walt.wallet2.data.WalletKeyStoreEntry
import id.walt.wallet2.data.WalletKeyUsageUnsupportedException
import id.walt.wallet2.data.WalletPublicKeyMaterial
import id.walt.wallet2.persistence.keys.PlatformManagedKeyProvider
import id.walt.wallet2.persistence.keys.PlatformManagedKeyRestoration
import id.walt.wallet2.persistence.keys.PolicyAwareWalletKeyStore
import id.walt.wallet2.persistence.keys.WalletKeyCreationRequest
import id.walt.wallet2.persistence.keys.WalletKeyProtection
import id.walt.wallet2.persistence.keys.WalletKeyRequirements
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import id.walt.crypto2.keys.Key as StoredKeyMaterial

/**
 * Wallet signing-key operations shared by the encrypted database and the host-backed wallet.
 *
 * Every row persists the versioned [StoredKey] descriptor required to restore the key. Managed keys retain private
 * material in the native platform store; software keys retain their encoded material in the descriptor. This is a
 * descriptor store. Platform key-use and authorization rules apply on every backend.
 */
public abstract class WalletSigningKeyStore(
    private val managedKeyProvider: PlatformManagedKeyProvider,
) : PolicyAwareWalletKeyStore {
    /** Loads the provider descriptor for this wallet-local key. */
    protected abstract suspend fun descriptor(id: String): String?
    /** Iterates wallet-local key IDs and provider descriptors. */
    protected abstract fun descriptors(): Flow<Pair<String, String>>
    /** Writes the complete, validated descriptor durably. */
    protected abstract suspend fun saveDescriptor(id: String, value: String)
    /** Removes the descriptor after platform deletion. */
    protected abstract suspend fun deleteDescriptor(id: String)
    /** Returns the selected key only when the identity is active. */
    protected abstract suspend fun activeKeyId(): String?

    /** Legacy key material is not supported by the mobile store. */
    override suspend fun getKey(keyId: String): Key? = null

    /** Restores a persisted storable key with the requested usages. */
    override suspend fun getCrypto2Key(keyId: String, usages: Set<KeyUsage>): StoredKeyMaterial? =
        descriptor(keyId)?.let { value ->
            restoreStoredKey(decodeStoredKey(keyId, value)).also { key ->
                key?.let { restored ->
                    if (!usages.all(restored.usages::contains)) {
                        throw WalletKeyUsageUnsupportedException("Mobile key does not permit requested usages")
                    }
                }
            }
        }

    /** Reads only the descriptor's public material; no operational key is restored or authorized. */
    override suspend fun getPublicKeyMaterial(keyId: String): WalletPublicKeyMaterial? =
        descriptor(keyId)?.let { value ->
            when (val stored = decodeStoredKey(keyId, value)) {
                is StoredKey.Software -> stored.material.toPublicJwk(stored.spec)
                is StoredKey.Managed -> stored.publicKey?.toPublicJwk(stored.spec)
            }?.let(::WalletPublicKeyMaterial)
        }

    /** Restores a persisted key as a wallet key-store entry. */
    override suspend fun getKeyMaterial(keyId: String, usages: Set<KeyUsage>): WalletKeyStoreEntry? =
        getCrypto2Key(keyId, usages)?.let { WalletKeyStoreEntry(keyId, legacyKey = null, crypto2Key = it) }

    /** Lists the identifiers and specifications of all persisted keys. */
    override suspend fun listKeys(): Flow<WalletKeyInfo> = flow {
        descriptors().collect { (keyId, value) ->
            val stored = decodeStoredKey(keyId, value)
            emit(WalletKeyInfo(keyId = stored.id.value, keyType = stored.spec.toString()))
        }
    }

    override suspend fun keyUseAuthorizationPolicy(keyId: String): KeyUseAuthorizationPolicy? =
        descriptor(keyId)?.let { value ->
            when (val stored = decodeStoredKey(keyId, value)) {
                is StoredKey.Managed -> managedKeyProvider.keyUseAuthorizationPolicy(stored)
                is StoredKey.Software -> KeyUseAuthorizationPolicy.None
            }
        }

    /** Legacy keys must be converted to a storable key before they are persisted. */
    override suspend fun addKey(key: Key): String =
        throw UnsupportedOperationException("Mobile key storage supports storable keys only")

    /** Checks whether the wallet can satisfy the request using a managed key or an allowed software key. */
    public suspend fun preflight(requirements: WalletKeyRequirements): KeyUseAuthorizationSupport =
        managedKeyProvider.preflight(requirements).let { managedSupport ->
            if (managedSupport is KeyUseAuthorizationSupport.Supported) {
                managedSupport
            } else if (!requirements.permitsSoftwareStorage()) {
                managedSupport
            } else if (supportsSoftware(requirements)) {
                KeyUseAuthorizationSupport.Supported(requirements.authorizationPolicy)
            } else {
                KeyUseAuthorizationSupport.Unsupported(
                    KeyUseAuthorizationUnsupportedReason.UnsupportedCombination,
                )
            }
        }

    /** Generates and persists either a software or managed Crypto2 key. */
    public suspend fun generateKey(request: WalletKeyCreationRequest): StoredKeyMaterial {
        require(descriptor(request.id.value) == null) {
            "Mobile key already exists: ${request.id.value}"
        }
        val managedSupport = managedKeyProvider.preflight(request.requirements)
        val key = when (managedSupport) {
            is KeyUseAuthorizationSupport.Supported ->
                managedKeyProvider.generateManagedKey(request)

            is KeyUseAuthorizationSupport.Unsupported -> {
                if (!request.requirements.permitsSoftwareStorage()) {
                    throw KeyUseAuthorizationException(
                        failure = managedSupport.reason.toAuthorizationFailure(),
                        message = "The platform cannot satisfy the signing-key requirements for ${request.requirements.spec}",
                    )
                }
                if (!supportsSoftware(request.requirements)) {
                    throw KeyUseAuthorizationException(
                        failure = KeyUseAuthorizationFailure.UnsupportedCombination,
                        message = "The wallet cannot satisfy ${request.requirements.spec} with ${request.requirements.usages}",
                    )
                }
                softwareRuntime.generateSoftwareKey(
                    GenerateSoftwareKeyRequest(
                        id = request.id,
                        spec = request.requirements.spec,
                        usages = request.requirements.usages,
                    )
                )
            }
        }
        try {
            addCrypto2Key(key)
        } catch (cause: Throwable) {
            if (key is ManagedKey) {
                try {
                    withContext(NonCancellable) {
                        // A durable commit may have succeeded before its acknowledgement failed.
                        if (descriptor(request.id.value) == null) managedKeyProvider.deleteManagedKey(key.storedKey)
                    }
                } catch (cleanupFailure: Throwable) {
                    cause.addSuppressed(cleanupFailure)
                }
            }
            throw cause
        }
        return key
    }

    /** Creates a software key only when the request can be fulfilled without native protection or attestation. */
    public suspend fun generateSoftwareKey(request: WalletKeyCreationRequest): StoredKeyMaterial {
        require(request.requirements.permitsSoftwareStorage()) {
            "Software storage cannot satisfy the requested native key requirements"
        }
        return softwareRuntime.generateSoftwareKey(GenerateSoftwareKeyRequest(
            request.id, request.requirements.spec, request.requirements.usages,
        )).also { addCrypto2Key(it) }
    }

    /** Validates and persists an explicitly supplied software key. */
    public suspend fun importSoftwareKey(stored: StoredKey.Software): StoredKeyMaterial =
        softwareRuntime.restore(stored).also { addCrypto2Key(it) }

    /** Returns a validated descriptor to trusted identity/recovery services. It can contain private material. */
    public suspend fun readStoredKey(keyId: String): StoredKey? = descriptor(keyId)?.let {
        decodeStoredKey(keyId, it)
    }

    /** An established identity controls default-key selection, including when its key is missing. */
    override suspend fun getDefaultCrypto2Key(usages: Set<KeyUsage>): StoredKeyMaterial? {
        val id = activeKeyId() ?: return null
        return getCrypto2Key(id, usages)
    }

    /** Keeps issuance/presentation key resolution on the same active identity as default-key lookup. */
    override suspend fun getDefaultKeyMaterial(usages: Set<KeyUsage>): WalletKeyStoreEntry? =
        getDefaultCrypto2Key(usages)?.let { WalletKeyStoreEntry(it.id.value, null, it) }

    /** Persists a versioned descriptor without exporting it through the legacy key API. */
    override suspend fun addCrypto2Key(key: StoredKeyMaterial): String {
        val stored = (key as? StorableKey)?.storedKey
            ?: throw IllegalArgumentException("Mobile key persistence requires a storable key")
        require(key.id == stored.id && key.spec == stored.spec && key.usages == stored.usages) {
            "Key properties do not match the stored descriptor"
        }
        requireNotNull(restoreStoredKey(stored)) { "Stored key is unavailable: ${stored.id.value}" }

        saveDescriptor(stored.id.value, StoredKeyCodec.encodeToString(stored))
        return stored.id.value
    }

    /** Removes a persisted key and any managed native key material it owns. */
    override suspend fun removeKey(keyId: String): Boolean {
        val value = descriptor(keyId) ?: return false
        when (val stored = decodeStoredKey(keyId, value)) {
            is StoredKey.Managed -> managedKeyProvider.deleteManagedKey(stored)
            is StoredKey.Software -> Unit
        }
        deleteDescriptor(keyId)
        return true
    }

    private val softwareRuntime = CryptoRuntime(defaultSoftwareKeyProviders())

    private fun WalletKeyRequirements.permitsSoftwareStorage(): Boolean =
        authorizationPolicy == KeyUseAuthorizationPolicy.None &&
            protection == WalletKeyProtection.PlatformDefault &&
            platform == PlatformKeyConfiguration.Default &&
            attestationChallenge == null

    private fun supportsSoftware(requirements: WalletKeyRequirements): Boolean = runCatching {
        softwareRuntime.resolveSoftwareProvider(
            CryptoRequirement(
                operation = CryptoOperation.GENERATE_KEY,
                spec = requirements.spec,
                usages = requirements.usages,
                keyEncoding = KeyEncodingFormat.JWK,
            )
        )
    }.isSuccess

    protected fun decodeStoredKey(keyId: String, serialized: String): StoredKey = try {
        StoredKeyCodec.decodeFromString(serialized).also { stored ->
            require(stored.id == KeyId(keyId)) { "Stored key ID does not match mobile key reference" }
            require(stored.usages.isNotEmpty()) { "Stored key usages cannot be empty" }
        }
    } catch (cause: KeyUseAuthorizationException) {
        throw cause
    } catch (cause: Throwable) {
        throw KeyUseAuthorizationException(
            KeyUseAuthorizationFailure.InvalidStoredKeyMetadata,
            "Stored mobile key descriptor is invalid",
            cause,
        )
    }

    private suspend fun restoreStoredKey(stored: StoredKey): StoredKeyMaterial? = when (stored) {
        is StoredKey.Managed -> {
            val restoration = managedKeyProvider.restoreManagedKey(stored)
            when (restoration) {
                is PlatformManagedKeyRestoration.Invalidated,
                is PlatformManagedKeyRestoration.Missing -> {
                    if (restoration.authorizationPolicy !is KeyUseAuthorizationPolicy.None) {
                        throw KeyUseAuthorizationException(
                            KeyUseAuthorizationFailure.ProtectedKeyUnavailable,
                            "Protected mobile key '${stored.id.value}' is unavailable",
                        )
                    }
                    null
                }

                is PlatformManagedKeyRestoration.Restored -> restoration.key
            }
        }
        is StoredKey.Software -> try {
            softwareRuntime.restore(stored)
        } catch (cause: Throwable) {
            throw KeyUseAuthorizationException(
                KeyUseAuthorizationFailure.InvalidStoredKeyMetadata,
                "Stored software key descriptor is invalid",
                cause,
            )
        }
    }.also { key ->
        if (key != null) {
            try {
                require(key.id == stored.id) { "Restored key ID does not match its stored descriptor" }
                require(key.spec == stored.spec) { "Restored key specification does not match its stored descriptor" }
                require(key.usages == stored.usages) { "Restored key usages do not match its stored descriptor" }
            } catch (cause: Throwable) {
                throw KeyUseAuthorizationException(
                    KeyUseAuthorizationFailure.InvalidStoredKeyMetadata,
                    "Restored key does not match its stored descriptor",
                    cause,
                )
            }
        }
    }

}
