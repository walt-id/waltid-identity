package id.walt.wallet2.data

import id.waltid.openid4vci.wallet.credential.CredentialIssuanceTarget
import id.walt.errors.ClientRequestException
import id.walt.crypto.keys.DirectSerializedKey
import id.walt.crypto.keys.Key
import id.walt.wallet2.issuance.CredentialReceiptTrust
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key as Crypto2Key
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.inferKeySpec
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.serialization.BinaryData
import id.walt.wallet2.status.WalletCredentialStatusService
import id.walt.wallet2.handlers.WalletIssuanceHandler
import id.walt.wallet2.handlers.KeyAttestationProvider
import id.walt.wallet2.handlers.WalletPresentationHandler
import id.walt.wallet2.handlers.WalletIssuanceSessionService
import id.walt.wallet2.handlers.WalletIssuanceSessionState
import id.walt.wallet2.trust.IssuerNotTrustedException
import id.walt.wallet2.trust.WalletIssuanceTrust
import kotlin.coroutines.cancellation.CancellationException
import io.ktor.client.HttpClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import id.walt.wallet2.status.WalletCredentialRead

/**
 * Represents a wallet instance composed of its storage backends.
 *
 * Use this shared engine when the host owns stores and protocol state. Android and iOS apps
 * usually start with the [mobile wallet](https://docs.walt.id/community-stack/mobile-wallet/getting-started),
 * which manages local storage, review and signing across operations.
 *
 * @constructor Choose ordered stores and any static fallbacks. Keep key-store order stable once
 * credentials have been bound. The host owns the stores.
 */
@OptIn(ExperimentalVersionOverloading::class)
data class Wallet(
    /** Stable identifier of this wallet within the host. */
    val id: String,

    /**
     * Key stores for this wallet. Keys are looked up across all stores in order;
     * the first match wins. Maps to KeyManagementServiceReference dependencies
     * in the Enterprise.
     */
    val keyStores: List<WalletKeyStore> = emptyList(),

    /**
     * DID store for this wallet. Null means no DID management.
     * Maps to DidStoreServiceReference dependency in the Enterprise.
     */
    val didStore: WalletDidStore? = null,

    /**
     * Credential stores for this wallet. New credentials are written to the
     * first store. ID lookup takes the first match. Listing merges all stores concurrently.
     * Maps to CredentialStoreServiceReference dependencies in the Enterprise.
     */
    val credentialStores: List<WalletCredentialStore> = emptyList(),

    /**
     * Fallback key when no keyStores are configured or no match is found.
     * Mirrors WalletServiceConfiguration.staticKey in the Enterprise.
     */
    val staticKey: Key? = null,

    /**
     * Fallback DID when didStore is null or empty.
     * Mirrors WalletServiceConfiguration.staticDid in the Enterprise.
     */
    val staticDid: String? = null,

    /**
     * ID of the preferred default key. When non-null, [defaultKey] returns this key
     * instead of the first key across the stores.
     */
    val defaultKeyId: String? = null,

    /**
     * Preferred DID under [HolderDidPolicy.WalletDefault].
     */
    val defaultDidId: String? = null,

    /** Controls holder selection for issuance and presentation, independently of DID storage. */
    @IntroducedAt("2") // Second constructor signature. Keep the published constructor and copy overloads.
    val holderDidPolicy: HolderDidPolicy = HolderDidPolicy.WalletDefault,

    /** Records wallet-owned outcomes independently of subscribers to the progress stream. */
    @IntroducedAt("3")
    val history: id.walt.wallet2.history.WalletHistoryWriter? = null,
) {
    // Shared handlers can reconstruct a wallet for each call. A long-lived mobile handle
    // instead owns its previews, even when another handle opens the same storage.
    private var instancePreviews = false
    private val previewScope = lazy {
        if (instancePreviews) "instance:${kotlin.uuid.Uuid.random()}" else "wallet:$id"
    }
    internal val presentationScope: String by previewScope

    /** Bind previews to this open instance. Configure before the first presentation operation. */
    fun isolatePresentationPreviews(): Wallet = apply {
        check(!previewScope.isInitialized()) { "Presentation ownership is already in use" }
        instancePreviews = true
    }

    private val credentialStatusMutex = Mutex()
    private var statusService: WalletCredentialStatusService? = null
    private var statusServiceFactory: ((Wallet) -> WalletCredentialStatusService)? = null

    /**
     * Set a factory once, before concurrent use or the first status read. It must return a service for
     * this wallet. Choose its HTTP client, authorizers and trust identity there. End status work with
     * [awaitCredentialStatusServiceClose] before releasing storage or a caller-owned client.
     */
    fun configureCredentialStatusService(create: (Wallet) -> WalletCredentialStatusService): Wallet = apply {
        check(statusService == null && statusServiceFactory == null) { "Status service is already configured" }
        statusServiceFactory = create
    }

    /**
     * Attach an already configured [service] before use. It must belong to this exact wallet and cannot
     * replace an active service. The wallet uses it for reads, reviews and shutdown.
     */
    fun attachCredentialStatusService(service: WalletCredentialStatusService): Wallet = apply {
        require(service.wallet === this) { "Status service belongs to a different wallet instance" }
        check(statusService == null || statusService === service) { "Status service is already configured" }
        statusService = service
    }

    /**
     * Get this wallet’s shared service, creating it on first access. The default uses built-in checks and
     * treats restored evidence as historical. Obtaining the service does not contact an issuer.
     */
    suspend fun credentialStatuses(): WalletCredentialStatusService = credentialStatusMutex.withLock {
        statusService ?: (statusServiceFactory?.invoke(this) ?: WalletCredentialStatusService(this)).also { statusService = it }
    }

    /** Cancels status work and observation without initializing an unused status service. */
    fun closeCredentialStatusService() { statusService?.close() }

    /** Cancel and join owned status work. Also finish caller-owned reads before closing their storage. */
    suspend fun awaitCredentialStatusServiceClose() { statusService?.closeAndJoin() }

    /** Signal existing observers after an external store write. They reread asynchronously without issuer requests. */
    fun notifyCredentialStatusInventoryChanged() { statusService?.notifyCredentialInventoryChanged() }

    /** Read full credentials in store order with locally evaluated observations. Storage failures propagate. */
    suspend fun readCredentialsWithStatus(): List<WalletCredentialRead> =
        credentialStatuses().readCredentials()

    /** Read the first matching local record with its status. Returns null on a miss and propagates read failures. */
    suspend fun readCredentialWithStatus(id: String): WalletCredentialRead? =
        credentialStatuses().readCredential(id)

    private var resolvedStaticCrypto2Key: Crypto2Key? = null
    private sealed interface KeyAttestationSource {
        data class Fixed(val provider: KeyAttestationProvider) : KeyAttestationSource
        data class Routed(val resolver: id.walt.wallet2.handlers.KeyAttestationProviderResolver) : KeyAttestationSource
    }

    private var keyAttestationSource: KeyAttestationSource? = null
    private var issuanceSessionState: WalletIssuanceSessionState? = null
    private var issuanceSessionService: WalletIssuanceSessionService? = null
    private val issuanceSessionMutex = Mutex()

    /** Attaches shared private state before issuance starts; engines keep their current wallet. */
    fun attachIssuanceSessionState(state: WalletIssuanceSessionState): Wallet = apply {
        require(state.walletId == id) { "Issuance state belongs to a different wallet" }
        check(issuanceSessionService == null || issuanceSessionState === state) {
            "Cannot replace issuance state after issuance starts"
        }
        issuanceSessionState = state
    }

    private fun issuanceState() = issuanceSessionState ?: WalletIssuanceSessionState(id).also { issuanceSessionState = it }

    internal suspend fun authorizationBindings() = issuanceSessionMutex.withLock { issuanceState().authorizationBindings }

    internal suspend fun clientAttestationChallenges(issuer: String, clientId: String, key: Crypto2Key, flowId: String):
            id.waltid.openid4vci.wallet.attestation.ClientAttestationChallengeContext {
        val publicKey = requireNotNull(key.capabilities.publicKeyExporter).exportPublicKey().toPublicJwk(key.spec)
        val state = issuanceSessionMutex.withLock { issuanceState() }
        return state.challengeContext(issuer, clientId, Jwk.sha256Thumbprint(publicKey), flowId = flowId)
    }

    internal suspend fun removeClientAttestationFlow(flowId: String) {
        issuanceSessionState?.removeChallengeFlow(flowId)
    }

    /** Shared retained engine for full REST issuance and opaque deferred handles. */
    suspend fun issuanceSessions(httpClient: HttpClient? = null): WalletIssuanceSessionService = issuanceSessionMutex.withLock {
        issuanceSessionService ?: WalletIssuanceSessionService(this, runtimeState = issuanceState(), httpClient = httpClient)
            .also { issuanceSessionService = it }
    }

    /** Optional policy applied to credential receipt and platform registration. */
    var receiptTrust: CredentialReceiptTrust? = null
        private set

    /**
     * Pins issuer keys for receipt and registration. If [attachIssuanceTrust] also requires a registry
     * decision, both checks must pass at receipt. Reattach the policy after restoring a wallet.
     */
    fun attachReceiptTrust(policy: CredentialReceiptTrust?): Wallet = apply { receiptTrust = policy }

    /** Session-specific storage for an issuance linked to a durable wallet operation. */
    interface IssuanceDelivery {
        /** Bind the first grant and return the targets still owed to this operation on later grants. */
        fun outstandingTargets(granted: Set<CredentialIssuanceTarget>): Set<CredentialIssuanceTarget>
        /** Reject the entire response before staging or replaying it. */
        suspend fun validate(entries: List<StoredCredential>)
        /** Confirm writes even when a later holder deletion removed the card. */
        suspend fun committedIds(deliveryId: String): Set<String>
        /** Persist a validated entry and checkpoint the operation before returning. */
        suspend fun store(deliveryId: String, entry: StoredCredential, completes: CredentialIssuanceTarget?)
    }

    internal var issuanceDelivery: (String) -> IssuanceDelivery? = { null }
        private set

    /** Resolve linked deliveries from the actual session, independently of editable metadata. */
    fun attachIssuanceDelivery(resolve: (String) -> IssuanceDelivery?): Wallet = apply {
        issuanceDelivery = resolve
    }

    /** Attach a runtime wallet-provider service without persisting it in the wallet model. */
    fun attachKeyAttestationProvider(provider: KeyAttestationProvider): Wallet = apply {
        keyAttestationSource = KeyAttestationSource.Fixed(provider)
    }

    /** The fixed provider, when configured through [attachKeyAttestationProvider]. */
    fun attachedKeyAttestationProvider(): KeyAttestationProvider? =
        (keyAttestationSource as? KeyAttestationSource.Fixed)?.provider

    /** Replaces the runtime provider with issuer-specific resolution. Reattach after recreation. */
    fun attachKeyAttestationProviderResolver(resolver: id.walt.wallet2.handlers.KeyAttestationProviderResolver): Wallet = apply {
        keyAttestationSource = KeyAttestationSource.Routed(resolver)
    }

    internal fun hasKeyAttestationProvider(): Boolean = keyAttestationSource != null
    internal fun hasKeyAttestationResolver(): Boolean = keyAttestationSource is KeyAttestationSource.Routed

    private var issuanceTrustResolver: (suspend () -> WalletIssuanceTrust?)? = null

    /**
     * Checks the issuer of every credential received through OpenID4VCI before any of it is stored, see
     * [WalletIssuanceTrust]. [resolver] runs once per credential response, so its configuration can change
     * at runtime; return null to skip only the registry check. A resolver that throws rejects the response.
     * Runtime only, like the other attachments: reattach after recreation.
     */
    fun attachIssuanceTrust(resolver: suspend () -> WalletIssuanceTrust?): Wallet = apply {
        issuanceTrustResolver = resolver
    }

    /** Checks every received credential against the fixed [trust]. */
    fun attachIssuanceTrust(trust: WalletIssuanceTrust): Wallet = attachIssuanceTrust { trust }

    internal suspend fun issuanceTrust(): WalletIssuanceTrust? {
        val resolver = issuanceTrustResolver ?: return null
        return try {
            resolver()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IssuerNotTrustedException(
                "Issuer trust configuration could not be resolved", cause = e, trustSourceUnavailable = true,
            )
        }
    }

    internal suspend fun keyAttestationProviderFor(credentialIssuer: String): KeyAttestationProvider? =
        when (val source = keyAttestationSource) {
            is KeyAttestationSource.Fixed -> source.provider
            is KeyAttestationSource.Routed -> source.resolver.resolve(credentialIssuer)
            null -> null
        }

    // ---------------------------------------------------------------------------
    // Aggregate helpers
    // ---------------------------------------------------------------------------

    /** Finds a key by ID across all key stores; returns the first match. */
    suspend fun findKey(keyId: String): Key? =
        keyStores.firstNotNullOfOrNull { it.getKey(keyId) }

    /**
     * Resolves the key to use for signing, following this priority:
     * 1. [inlineKey] - supplied directly by the caller (takes precedence over everything)
     * 2. [keyId] - looked up in all key stores
     * 3. [defaultKey] - the wallet's configured default key
     *
     * Returns null only when no key is available at all. Extracted here to eliminate the
     * identical `resolveKey` private functions that existed in both [WalletIssuanceHandler]
     * and [WalletPresentationHandler].
     */
    suspend fun resolveKey(inlineKey: DirectSerializedKey? = null, keyId: String? = null): Key? = when {
        inlineKey != null -> inlineKey.key
        keyId != null -> findKey(keyId) ?: throw ClientRequestException("Key '$keyId' not found in any wallet key store")
        else -> defaultKey()
    }

    /** Finds a crypto2 key by ID across all key stores, then the static-key sidecar. */
    suspend fun findCrypto2Key(keyId: String, usages: Set<KeyUsage> = emptySet()): Crypto2Key? =
        keyStores.firstNotNullOfOrNull { it.getCrypto2Key(keyId, usages) }
            ?: resolvedStaticCrypto2Key?.takeIf { it.id.value == keyId }?.also { key ->
                require(usages.all(key.usages::contains)) { "Wallet crypto2 static key does not permit requested usages" }
            }

    /** An explicit ID must resolve or this call throws. Without an ID, returns the default key for the requested usages, possibly null. */
    suspend fun resolveCrypto2Key(
        keyId: String? = null,
        usages: Set<KeyUsage> = emptySet(),
    ): Crypto2Key? = when {
        keyId != null -> findCrypto2Key(keyId, usages)
            ?: throw ClientRequestException("Crypto2 key '$keyId' not found in any wallet key store")
        else -> defaultCrypto2Key(usages)
    }

    /**
     * Returns the default key.
     * If [defaultKeyId] is set, that key is returned (looked up across all stores).
     * Falls back to the first key across all stores, then to [staticKey].
     */
    suspend fun defaultKey(): Key? =
        defaultKeyId?.let { findKey(it) }
            ?: keyStores.firstNotNullOfOrNull { it.getDefaultKey() }
            ?: staticKey

    /** Tries the configured default ID, each store default in order, then the attached static key. Returns null if absent. Usage and provider errors propagate. */
    suspend fun defaultCrypto2Key(usages: Set<KeyUsage> = emptySet()): Crypto2Key? =
        defaultKeyId?.let { findCrypto2Key(it, usages) }
            ?: keyStores.firstNotNullOfOrNull { it.getDefaultCrypto2Key(usages) }
            ?: resolvedStaticCrypto2Key?.also { key ->
                require(usages.all(key.usages::contains)) { "Wallet crypto2 static key does not permit requested usages" }
            }

    /** Attaches a validated runtime crypto2 counterpart without changing the published constructor. */
    suspend fun attachStaticCrypto2Key(key: Crypto2Key): Wallet = apply {
        val legacyKey = requireNotNull(staticKey) { "A crypto2 static key requires serialized legacy key material" }
        val legacyPublicJwk = EncodedKey.Jwk(
            BinaryData(Json.encodeToString(legacyKey.getPublicKey().exportJWKObject()).encodeToByteArray()),
            privateMaterial = false,
        )
        val crypto2PublicJwk = requireNotNull(key.capabilities.publicKeyExporter) {
            "Wallet crypto2 static key does not export public material"
        }.exportPublicKey().toPublicJwk(key.spec)
        val expectedUsages = if (legacyKey.hasPrivateKey) {
            setOf(KeyUsage.SIGN, KeyUsage.VERIFY)
        } else {
            setOf(KeyUsage.VERIFY)
        }
        require(key.id.value == legacyKey.getKeyId()) { "Wallet crypto2 static key ID does not match the legacy key" }
        require(key.spec == legacyPublicJwk.inferKeySpec()) {
            "Wallet crypto2 static key specification does not match the legacy key"
        }
        require(key.usages == expectedUsages) { "Wallet crypto2 static key usages do not match the legacy key" }
        require(Jwk.sha256Thumbprint(legacyPublicJwk) == Jwk.sha256Thumbprint(crypto2PublicJwk)) {
            "Wallet crypto2 static key public material does not match the legacy key"
        }
        resolvedStaticCrypto2Key = key
    }

    /** Returns the attached runtime sidecar without exposing it as a serializable bean property. */
    fun attachedStaticCrypto2Key(): Crypto2Key? = resolvedStaticCrypto2Key

    /** Lists all keys across all key stores, in store order. */
    suspend fun listAllKeys(): List<WalletKeyInfo> {
        val storeKeys = keyStores.flatMap { it.listKeys().toList() }
        // Include the static key if present and not already represented in a store.
        val staticKeyInfo = staticKey?.let {
            val keyId = it.getKeyId()
            if (storeKeys.none { k -> k.keyId == keyId })
                WalletKeyInfo(keyId = keyId, keyType = it.keyType.name)
            else null
        }
        return if (staticKeyInfo != null) storeKeys + staticKeyInfo else storeKeys
    }

    /**
     * Merges the configured stores concurrently. Each store keeps its own emission order, but
     * entries from a later store can arrive first. Duplicate IDs remain in the stream. Use
     * [findCredential] when store precedence matters. No configured stores yields an empty flow.
     */
    suspend fun streamAllCredentials(): Flow<StoredCredential> =
        // Keep cancellation from the single store in the collector's coroutine. A cancelled
        // merge child can otherwise look like a successfully completed, empty inventory.
        credentialStores.singleOrNull()?.listCredentials() ?: credentialStores.map { it.listCredentials() }.merge()

    /** Returns the first match in configured store order, or null if no store has the ID. */
    suspend fun findCredential(id: String): StoredCredential? =
        credentialStores.firstNotNullOfOrNull { it.getCredential(id) }

    /**
     * Adds a credential to the primary (first) credential store.
     * Throws if no credential stores are configured.
     */
    suspend fun addCredential(entry: StoredCredential) {
        val store = credentialStores.firstOrNull()
            ?: error("Wallet '$id' has no credential stores configured")
        store.addCredential(entry)
        notifyCredentialStatusInventoryChanged()
    }

    /**
     * Returns the DID eligible for automatic selection under [holderDidPolicy].
     * An opt-in wallet must never fall back to the first stored DID.
     */
    suspend fun defaultDid(): String? =
        when (val policy = holderDidPolicy) {
            HolderDidPolicy.WalletDefault -> defaultDidId ?: didStore?.getDefaultDid() ?: staticDid
            is HolderDidPolicy.OptIn -> policy.activeDid?.invoke()
        }
}

internal suspend fun Wallet.resolveKeyMaterial(
    keyId: String?,
    crypto2Usages: Set<KeyUsage>,
): WalletKeyStoreEntry? {
    val preferredKeyId = keyId ?: defaultKeyId
    if (preferredKeyId != null) {
        keyStores.forEachIndexed { index, store ->
            store.getKeyMaterial(preferredKeyId, crypto2Usages)?.let { material ->
                requireMatchingKeyMaterial(material.legacyKey, material.crypto2Key)
                return material.copy(keyReference = walletStoreKeyReference(index, material.keyId))
            }
        }
        staticKey?.takeIf { it.getKeyId() == preferredKeyId }
            ?.let { return staticKeyMaterial(crypto2Usages) }
        if (keyId != null) return null
    }
    keyStores.forEachIndexed { index, store ->
        store.getDefaultKeyMaterial(crypto2Usages)?.let { material ->
            requireMatchingKeyMaterial(material.legacyKey, material.crypto2Key)
            return material.copy(keyReference = walletStoreKeyReference(index, material.keyId))
        }
    }
    return staticKeyMaterial(crypto2Usages)
}

private suspend fun Wallet.staticKeyMaterial(usages: Set<KeyUsage>): WalletKeyStoreEntry? = staticKey?.let { legacyKey ->
    val crypto2Key = attachedStaticCrypto2Key()?.also { key ->
        require(usages.all(key.usages::contains)) { "Wallet crypto2 static key does not permit requested usages" }
    }
    val keyId = legacyKey.getKeyId()
    WalletKeyStoreEntry(keyId, legacyKey, crypto2Key, staticWalletKeyReference(keyId))
}

private suspend fun requireMatchingKeyMaterial(legacyKey: Key?, crypto2Key: Crypto2Key?) {
    if (legacyKey == null || crypto2Key == null) return
    val legacyJwk = EncodedKey.Jwk(
        BinaryData(Json.encodeToString(legacyKey.getPublicKey().exportJWKObject()).encodeToByteArray()),
        privateMaterial = false,
    )
    val crypto2Jwk = requireNotNull(crypto2Key.capabilities.publicKeyExporter) {
        "Wallet crypto2 key does not export public material"
    }.exportPublicKey().toPublicJwk(crypto2Key.spec)
    require(Jwk.sha256Thumbprint(legacyJwk) == Jwk.sha256Thumbprint(crypto2Jwk)) {
        "Wallet legacy and crypto2 key material do not match"
    }
}
