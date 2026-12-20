package id.walt.wallet2.mobile.identity

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.random.CryptographyRandom
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyOrigin
import id.walt.crypto2.keys.KeyProtectionLevel
import id.walt.crypto2.keys.KeySecurityLevel
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.KeyUseAuthorizationSupport
import id.walt.crypto2.keys.toAuthorizationFailure
import id.walt.crypto2.keys.PlatformKeyConfiguration
import id.walt.crypto2.keys.PlatformKeyFacts
import id.walt.crypto2.keys.StorableKey
import id.walt.crypto2.keys.StoredKey
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.keys.toSpkiDer
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.did.dids.Crypto2DidService
import id.walt.did.dids.registrar.dids.DidJwkCreateOptions
import id.walt.wallet2.data.WalletDidEntry
import id.walt.wallet2.data.WalletDidStore
import id.walt.wallet2.mobile.WalletLifecycle
import id.walt.wallet2.mobile.WalletStorageInUseException
import id.walt.wallet2.mobile.WalletWriter
import id.walt.wallet2.persistence.db.WalletPersistenceQueries
import id.walt.wallet2.persistence.keys.KeyUseAuthorizationPrompt
import id.walt.wallet2.persistence.keys.PlatformManagedKeyProvider
import id.walt.wallet2.persistence.keys.PlatformManagedKeyRestoration
import id.walt.wallet2.persistence.keys.WalletKeyCreationRequest
import id.walt.wallet2.persistence.keys.WalletKeyProtection
import id.walt.wallet2.persistence.keys.WalletKeyRequirements
import id.walt.wallet2.persistence.stores.SqlDelightKeyStore
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * Owns one wallet's active signing identity. Creation and recovery use complete SDK-issued options.
 * Native/backup prerequisites are revalidated at execution. The encrypted database journals interrupted
 * operations. A failed backup submission leaves the new identity inactive.
 * Successful activation and initialization refresh the wallet's platform credential registration.
 *
 * Only one handle can change the identity or erase its storage at a time. A competing handle throws
 * [WalletStorageInUseException]. It can still read [state]. A pending state can belong to a running
 * operation. Wait for it to finish before deciding to resume or cancel. After interruption, read
 * [state] again. Keep setup and recovery in the foreground. Provider callbacks must return before
 * calling this manager again. See the [backup and recovery guide](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery).
 */
public class SigningIdentityManager internal constructor(
    walletId: String,
    private val configuration: SigningIdentityConfiguration,
    private val defaultAuthorization: KeyUseAuthorizationPolicy,
    private val prompt: KeyUseAuthorizationPrompt,
    private val keys: SqlDelightKeyStore,
    private val dids: WalletDidStore,
    private val native: PlatformManagedKeyProvider,
    queries: WalletPersistenceQueries,
    private val didService: Crypto2DidService,
    private val onActive: suspend () -> Unit,
    private val lifecycle: WalletLifecycle,
    private val writer: WalletWriter,
) {
    /**
     * Checks P-256 identity options. Platform checks may create a temporary probe key. Defaults request neither recovery nor
     * attestation. Request recoverable options before setup if the same key must survive device loss.
     * Show the chosen protection and exact provider ID before passing an option to [create] on this
     * manager. Even the recommended option can be an explicitly allowed alternative. Never silently
     * downgrade. On failure, check the typed reasons and [recoveryProviderStatuses].
     */
    public suspend fun creationOptions(intent: SigningIdentityIntent = SigningIdentityIntent.WithoutRecovery,
        attestation: SigningIdentityAttestationRequest = SigningIdentityAttestationRequest.None): SigningIdentityCreationOptions = withIdentity {
        choices(intent, attestation)
    }

    /** Read this before [initialize]. Reopen after interruption and review any pending action, earlier
     * recovery observations and unverified custody destinations before authorizing another transfer. */
    public suspend fun state(): SigningIdentityState = withIdentity { currentState() }
    /**
     * Reopens an active identity. If none exists, creates one with the configured authorization,
     * without recovery or attestation. Pending and unavailable states prevent automatic replacement.
     * Creation can prompt for a possession proof. Read [state] first and offer [discoverRecovery] to
     * returning holders. Use [creationOptions] before creating if the holder needs backup or another
     * protection. A healthy identity cannot be replaced by selecting a different backup.
     */
    public suspend fun initialize(): SigningIdentityOperationResult = lifecycle.use {
        when (val state = state()) {
            is SigningIdentityState.Active -> SigningIdentityOperationResult.Active(state.identity).notifyActive()
            is SigningIdentityState.Pending -> SigningIdentityOperationResult.Pending(state.identityId, state.action)
            is SigningIdentityState.Unavailable -> failed(state.reason)
            SigningIdentityState.Absent -> when (val options = withIdentity {
                choices(SigningIdentityIntent.WithoutRecovery, SigningIdentityAttestationRequest.None, listOf(authorization))
            }) {
                is SigningIdentityCreationOptions.Available -> create(options.recommended)
                is SigningIdentityCreationOptions.Unavailable -> failed(options.reasons.firstOrNull { it != SigningIdentityFailure.UnsupportedPolicy }
                    ?: SigningIdentityFailure.UnsupportedPolicy)
            }
        }
    }

    /**
     * Creates a P-256 key for an empty wallet and a `did:jwk` only if configured. Use a current [option] from
     * [creationOptions]. A recoverable option sends the signing secret to the selected provider and
     * checks its receipt and stored bytes before activation. Proving possession can prompt. Inspect [state] after interruption.
     * A pending result can be resumed or cancelled using its identity ID.
     */
    public suspend fun create(option: SigningIdentityCreationOption): SigningIdentityOperationResult = updateIdentity {
        if (option.owner !== owner) return@updateIdentity failed(SigningIdentityFailure.StaleOption)
        val valid = try { valid(option) }
        catch (cause: CancellationException) { throw cause }
        catch (cause: IdentityProviderException) { return@updateIdentity failed(recoveryProviderFailure(cause)) }
        catch (cause: Exception) { return@updateIdentity failed(signingIdentityFailure(cause)) }
        if (!valid) return@updateIdentity failed(SigningIdentityFailure.StaleOption)
        if (currentState() !is SigningIdentityState.Absent) return@updateIdentity failed(SigningIdentityFailure.ExistingIdentity)
        val id = IDENTITY_ID_PREFIX + Uuid.random()
        val keyId = "wallet_identity_${Uuid.random()}"
        val material = try {
            if (option.recoverable) {
                // Ephemeral generation: only the selected destination becomes an operational wallet key.
                val generated = software.generateSoftwareKey(GenerateSoftwareKeyRequest(KeyId(keyId), identitySpec, identityUsages))
                requireNotNull(generated.capabilities.privateKeyExporter).exportPrivateKey() as EncodedKey.Jwk
            } else null
        } catch (cause: CancellationException) { throw cause }
        catch (cause: Exception) { return@updateIdentity failed(signingIdentityFailure(cause)) }
        val preparing = IdentityRecord(
            id = id, keyId = keyId, nativeAlias = "$keyId.identity.${Uuid.random()}", phase = IdentityPhase.Preparing, storage = option.storage,
            requirements = requirements(option.storage, option.authorization, option.attestation), policy = configuration.policy,
            backup = option.providerId?.let { IdentityBackupReference(it, id) },
            recoveryAvailability = option.recoveryAvailability, recoveryConfirmation = configuration.recoveryConfirmation,
        )
        currentCoroutineContext().ensureActive()
        journal.reserve(preparing)
        try {
            val key = createKey(preparing, material)
            val registered = if (configuration.enableHolderDid) {
                WalletDidSupport.ensureInitialized()
                didService.registerByKey("jwk", key, DidJwkCreateOptions())
            } else null
            val publicJwk = publicJwk(key)
            val recovery = material?.let { RecoveryRecord(
                identityId = id, keyId = keyId, did = registered?.did, publicJwk = publicJwk,
                privateJwk = it.data.toByteArray().decodeToString(),
                constraints = configuration.recoveryConstraints(preparing),
            ) }
            val identity = describe(preparing, registered?.did, publicJwk, key)
            proveOriginalKey(key, publicJwk)
            val prepared = preparing.prepared(identity, recovery)
            journal.write(prepared)
            registered?.let { dids.addDid(WalletDidEntry(it.did, it.didDocument.toJsonObject())) }
            finish(prepared)
        } catch (cause: Throwable) {
            // Once backup submission can have happened, retain the journal for idempotent retry.
            if (journal.read()?.phase == IdentityPhase.Preparing) cleanup(journal.read() ?: preparing, material != null, cause)
            if (cause is CancellationException) throw cause
            failed(signingIdentityFailure(cause))
        }
    }

    /**
     * Uses the pending ID from [state]. Retries an outstanding backup against the same provider,
     * returns an already active identity, or cleans up an interrupted key preparation. After cleanup
     * expect [SigningIdentityOperationResult.CleanedUp] and check [state] before creating another identity.
     * A retry can prompt for a signature and send the same secret again. Confirm the destination in
     * [SigningIdentityPendingAction.RetryBackup] first. If its route has changed, no upload takes place.
     */
    public suspend fun resumePending(identityId: String): SigningIdentityOperationResult = updateIdentity {
        val record = journal.read()?.takeIf { it.id == identityId } ?: return@updateIdentity failed(SigningIdentityFailure.StaleOption)
        when (record.phase) {
            IdentityPhase.Active -> when (val state = currentState()) {
                is SigningIdentityState.Active -> SigningIdentityOperationResult.Active(state.identity)
                else -> failed(SigningIdentityFailure.KeyUnavailable)
            }
            IdentityPhase.AwaitingBackup -> {
                if (!permitsRecovery(record)) return@updateIdentity failed(SigningIdentityFailure.UnsupportedPolicy)
                val key = liveKey(record) ?: return@updateIdentity failed(SigningIdentityFailure.KeyUnavailable)
                try { proveOriginalKey(key, requireNotNull(record.identity).publicJwk) }
                catch (cause: CancellationException) { throw cause }
                catch (cause: Exception) { return@updateIdentity failed(signingIdentityFailure(cause)) }
                finish(record)
            }
            IdentityPhase.Preparing -> {
                cleanup(record, record.backup != null, null)
                SigningIdentityOperationResult.CleanedUp
            }
        }
    }

    /**
     * Removes pending local state for the matching identity. A missing local record has no effect.
     * Save the pending destination before calling. Local cancellation forgets the setup and cannot
     * remove a provider copy. Use [discoverRecovery] and separately confirm [deleteRecovery].
     *
     * @return The destination that may have received a submission, or null if there was no pending
     * submission. Retain it if the provider is unreachable. A repeated cancellation returns null.
     * @throws IllegalArgumentException if the recorded identity differs or is already active.
     */
    public suspend fun cancelPending(identityId: String): IdentityBackupReference? = writeIdentity {
        val record = journal.read() ?: return@writeIdentity null
        require(record.id == identityId && record.phase != IdentityPhase.Active) { "No matching pending identity" }
        cleanup(record, imported = record.backup != null, cause = null)
        record.backup.takeIf { record.phase == IdentityPhase.AwaitingBackup }
    }

    /**
     * Lists currently available destinations for the active identity. Backup requires permission
     * under its policy and a recoverable secret, a registered source for a previous backup or an
     * exportable signing key. An empty list means there is no current option. Inspect
     * [recoveryProviderStatuses] for unmet provider prerequisites.
     */
    public suspend fun backupOptions(identityId: String): List<SigningIdentityBackupOption> = withIdentity {
        val record = journal.read()?.takeIf { it.id == identityId && it.phase == IdentityPhase.Active } ?: return@withIdentity emptyList()
        if (!permitsRecovery(record) || liveKey(record) == null) return@withIdentity emptyList()
        val recoverable = record.recovery != null || record.backup?.providerId in providers ||
            keys.getCrypto2Key(record.keyId)?.capabilities?.privateKeyExporter != null
        if (!recoverable) return@withIdentity emptyList()
        availableProviders(configuration.requiredConfirmation(record)).map { (provider, availability) ->
            SigningIdentityBackupOption(owner, identityId, provider.displayName, provider.id, availability)
        }
    }

    /**
     * Sends a copy of the existing signing secret to the destination selected from [backupOptions].
     * The wallet reads it back and checks the configured confirmation threshold before recording
     * success. Inspect the receipt for delivery scope. Failure or cancellation can leave a provider
     * copy. A retained secret can be sent without another key prompt. Confirm the account by provider ID.
     * Reopen and inspect [SigningIdentity.recovery] and [SigningIdentity.earlierRecovery] after interruption.
     * Reconcile with [discoverRecovery] before retrying the same destination.
     */
    public suspend fun backup(option: SigningIdentityBackupOption): SigningIdentityOperationResult = writeIdentity {
        if (option.owner !== owner) return@writeIdentity failed(SigningIdentityFailure.StaleOption)
        val record = journal.read()?.takeIf { it.id == option.identityId && it.phase == IdentityPhase.Active }
            ?: return@writeIdentity failed(SigningIdentityFailure.StaleOption)
        if (record.policy != SigningIdentityKeyPolicy.GeneralPurpose || configuration.policy != SigningIdentityKeyPolicy.GeneralPurpose)
            return@writeIdentity failed(SigningIdentityFailure.UnsupportedPolicy)
        if (liveKey(record) == null) return@writeIdentity failed(SigningIdentityFailure.KeyUnavailable)
        val provider = providers[option.providerId] ?: return@writeIdentity failed(SigningIdentityFailure.ProviderUnavailable)
        val identity = requireNotNull(record.identity)
        val reference = IdentityBackupReference(option.providerId, identity.id)
        try {
            val required = configuration.requiredConfirmation(record)
            if (provider.id != option.providerId || !option.recoveryAvailability.supports(required) ||
                requireAvailable(provider) != option.recoveryAvailability) return@writeIdentity failed(SigningIdentityFailure.StaleOption)
            val original = recoveryRecord(record) ?: return@writeIdentity failed(SigningIdentityFailure.UnsupportedPolicy)
            // Retry with the same bytes even after switching destinations or tightening the local minimum.
            val encodedMinimum = record.backupConfirmations[reference.providerId] ?: required
            val recovery = original.copy(constraints = original.constraints.copy(confirmation = encodedMinimum))
            val attempt = record.copy(recoveryConfirmation = required,
                backupConfirmations = record.backupConfirmations + (reference.providerId to encodedMinimum))
            currentCoroutineContext().ensureActive()
            journal.write(attempt.copy(identity = identity.observed(SigningIdentityRecoveryState.SubmissionUncertain(reference))))
            val receipt = submit(provider, reference.recordId, recovery, attempt)
            val updated = identity.observed(SigningIdentityRecoveryState.Submitted(reference, receipt))
            journal.write(attempt.copy(identity = updated, recovery = retained(recovery), backup = reference,
                recoveryAvailability = option.recoveryAvailability))
            SigningIdentityOperationResult.Active(updated)
        } catch (cause: CancellationException) { throw cause }
        catch (cause: Exception) { failed(recoveryProviderFailure(cause)) }
    }

    /** Offers registered custody destinations only when the current policy permits private-key export. */
    public suspend fun custodyOptions(identityId: String): List<SigningIdentityCustodyOption> = withIdentity {
        val record = journal.read()?.takeIf { it.id == identityId && it.phase == IdentityPhase.Active }
            ?: return@withIdentity emptyList()
        if (!permitsRecovery(record) || liveKey(record) == null) return@withIdentity emptyList()
        if (record.recovery == null && record.backup?.providerId !in providers &&
            keys.getCrypto2Key(record.keyId)?.capabilities?.privateKeyExporter == null) return@withIdentity emptyList()
        custodians.values.map { SigningIdentityCustodyOption(owner, record.id, it.displayName, it.id) }
    }

    /**
     * Sends the private signing key to a destination chosen from [custodyOptions]. The local key stays
     * active. The manager checks the returned public key before recording custody. An interrupted
     * import can leave a copy at the destination, even without another key prompt. Confirm [SigningIdentityCustodyOption.custodianId]
     * before sending. After interruption, inspect [SigningIdentity.unverifiedCustodianIds] and compare
     * the destination key at the original logical ID with the identity's public key before any retry.
     */
    public suspend fun copyToCustody(option: SigningIdentityCustodyOption): SigningIdentityCustodyResult = writeIdentity {
        val record = journal.read()?.takeIf { it.id == option.identityId && it.phase == IdentityPhase.Active }
        if (option.owner !== owner || record == null) return@writeIdentity SigningIdentityCustodyResult.Failed(SigningIdentityFailure.StaleOption)
        if (!permitsRecovery(record)) return@writeIdentity SigningIdentityCustodyResult.Failed(SigningIdentityFailure.UnsupportedPolicy)
        val key = liveKey(record) ?: return@writeIdentity SigningIdentityCustodyResult.Failed(SigningIdentityFailure.KeyUnavailable)
        val custodian = custodians[option.custodianId]
            ?: return@writeIdentity SigningIdentityCustodyResult.Failed(SigningIdentityFailure.StaleOption)
        try {
            val recovery = recoveryRecord(record) ?: return@writeIdentity SigningIdentityCustodyResult.Failed(SigningIdentityFailure.UnsupportedPolicy)
            val identity = requireNotNull(record.identity)
            val material = recovery.privateKey()
            if (custodian.id != option.custodianId) return@writeIdentity SigningIdentityCustodyResult.Failed(SigningIdentityFailure.StaleOption)
            currentCoroutineContext().ensureActive()
            journal.write(record.copy(identity = identity.copy(
                unverifiedCustodianIds = (identity.unverifiedCustodianIds + option.custodianId).distinct())))
            currentCoroutineContext().ensureActive()
            val receipt = custodian.importKey(identity, material)
            requirePublicJwk(receipt.publicJwk)
            val observed = EncodedKey.Jwk(BinaryData(receipt.publicJwk.encodeToByteArray()), false).toSpkiDer(identitySpec)
            if (observed != key.capabilities.publicKeyExporter?.exportPublicKey()?.toSpkiDer(key.spec))
                return@writeIdentity SigningIdentityCustodyResult.Failed(SigningIdentityFailure.ProviderConflict)
            val reference = IdentityCustodyReference(option.custodianId, receipt.keyReference)
            journal.write(record.copy(identity = identity.copy(custody = (identity.custody + reference).distinct(),
                unverifiedCustodianIds = identity.unverifiedCustodianIds - option.custodianId)))
            SigningIdentityCustodyResult.Imported(reference)
        } catch (cause: CancellationException) { throw cause }
        catch (cause: Exception) { SigningIdentityCustodyResult.Failed(recoveryProviderFailure(cause)) }
    }

    /**
     * Returns references with current wallet record IDs. Preview backups stay outside discovery
     * and cannot be selected for restoration or deletion. Providers may read secret data to list IDs.
     * Android Block Store reads all records for this app before filtering by namespace. Authorize
     * that access before discovery. Check both candidates and failures. Validate a chosen record
     * with [restorationOptions] on this same manager.
     */
    public suspend fun discoverRecovery(): SigningIdentityRecoveryDiscovery = withIdentity {
        val candidates = mutableListOf<SigningIdentityRecoveryCandidate>()
        val failures = mutableListOf<SigningIdentityRecoveryProviderFailure>()
        for (provider in providers.values) {
            try {
                requireAvailable(provider)
                candidates += provider.list().filter(identityIdPattern::matches).distinct().map {
                    SigningIdentityRecoveryCandidate(owner, IdentityBackupReference(provider.id, it), provider.displayName)
                }
            } catch (cause: CancellationException) { throw cause }
            catch (cause: Exception) {
                val reason = recoveryProviderFailure(cause)
                val message = when (reason) {
                    SigningIdentityFailure.ProviderInteractionRequired -> "Unlock or sign in to this recovery provider, then retry."
                    SigningIdentityFailure.ProviderConflict -> "The provider contains conflicting recovery records."
                    SigningIdentityFailure.ProviderRejected -> "The provider rejected recovery discovery. Check its access settings."
                    else -> "The recovery service could not be reached. Try again."
                }
                failures += SigningIdentityRecoveryProviderFailure(provider.id, provider.displayName, reason, message)
            }
        }
        SigningIdentityRecoveryDiscovery(candidates, failures)
    }

    /**
     * Asks the owning provider to delete a candidate from [discoverRecovery]. Confirm this with the
     * holder first. Inspect the receipt for the provider's completion evidence. The local signing key
     * and copies outside the provider's control can remain. A lost reply leaves the outcome unknown.
     * Recheck [state] and [discoverRecovery] before retrying.
     *
     * @throws SigningIdentityException for a stale handle or redacted provider failure.
     */
    public suspend fun deleteRecovery(candidate: SigningIdentityRecoveryCandidate): RecoveryReceipt = writeIdentity {
        val provider = candidateProvider(candidate)
        val reference = candidate.reference
        val active = journal.read()?.takeIf { it.phase == IdentityPhase.Active && it.id == reference.recordId }
        fun recordDeletion(receipt: RecoveryReceipt?) {
            if (active != null) journal.write(active.copy(identity = requireNotNull(active.identity).observed(
                SigningIdentityRecoveryState.RemovalRequested(reference, receipt))))
        }
        currentCoroutineContext().ensureActive()
        recordDeletion(null)
        currentCoroutineContext().ensureActive()
        val receipt = try { provider.delete(reference.recordId) }
        catch (cause: CancellationException) { throw cause }
        catch (cause: Exception) { throw SigningIdentityException(recoveryProviderFailure(cause)) }
        recordDeletion(receipt)
        receipt
    }

    /**
     * Retrieves a signing secret and validates its key and any associated DID before returning compatible destinations.
     * The provider can require interaction. No signing key is installed. Obtain new handles after reopening.
     *
     * @throws SigningIdentityException Inspect its reason to distinguish a stale candidate, missing or
     * invalid record, provider failure and unsupported policy. Only [restore] checks whether this
     * wallet can accept or repair that identity at execution.
     */
    public suspend fun restorationOptions(candidate: SigningIdentityRecoveryCandidate): List<SigningIdentityRestorationOption> = withIdentity {
        val provider = candidateProvider(candidate)
        if (configuration.policy != SigningIdentityKeyPolicy.GeneralPurpose)
            throw SigningIdentityException(SigningIdentityFailure.UnsupportedPolicy)
        val bytes = try {
            requireAvailable(provider)
            provider.retrieve(candidate.reference.recordId)?.copyBytes()
        } catch (cause: CancellationException) { throw cause }
        catch (cause: Exception) { throw SigningIdentityException(recoveryProviderFailure(cause)) }
            ?: throw SigningIdentityException(SigningIdentityFailure.RecoveryRecordMissing)
        try {
            val record = try { decodeRecovery(bytes, candidate.reference.recordId) }
            catch (cause: CancellationException) { throw cause }
            catch (_: Exception) { throw SigningIdentityException(SigningIdentityFailure.InvalidRecoveryRecord) }
            val fingerprint = fingerprint(bytes)
            authorizations.flatMap { authorization ->
                supportedStorage(importing = true, authorization)
                    .filter { record.constraints.permits(it, authorization) }
                    .map { SigningIdentityRestorationOption(owner, record.keyId, record.did, it, authorization, candidate.reference, fingerprint) }
            }.ifEmpty { throw SigningIdentityException(SigningIdentityFailure.UnsupportedPolicy) }
        } finally { bytes.fill(0) }
    }

    /**
     * Restores the original signing key and any associated DID into an empty wallet or repairs that same identity
     * after a missing or permanently invalidated native key. Proving possession can prompt.
     * Credential records and other keys require separate storage. The manager retrieves
     * the backup again and rejects a changed record. On a stale option, repeat [restorationOptions].
     * A successful restore activates the verified key without writing to the provider. It does
     * not confirm remote backup. If provider confirmation is required, the encrypted wallet keeps
     * the additional recovery copy until a subsequent [backup] obtains that receipt, even under
     * [LocalRecoveryMaterialRetention.DiscardAfterConfirmation]. After interruption inspect [state].
     * See [Back Up and Restore](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery#back-up-and-restore).
     */
    public suspend fun restore(option: SigningIdentityRestorationOption): SigningIdentityOperationResult = updateIdentity {
        if (option.owner !== owner || configuration.policy != SigningIdentityKeyPolicy.GeneralPurpose ||
            option.authorization !in authorizations || option.storage !in supportedStorage(importing = true, option.authorization)) return@updateIdentity failed(SigningIdentityFailure.StaleOption)
        val provider = providers[option.reference.providerId] ?: return@updateIdentity failed(SigningIdentityFailure.ProviderUnavailable)
        val bytes = try {
            requireAvailable(provider)
            provider.retrieve(option.reference.recordId)?.copyBytes()
                ?: return@updateIdentity failed(SigningIdentityFailure.RecoveryRecordMissing)
        } catch (cause: CancellationException) { throw cause }
        catch (cause: Exception) { return@updateIdentity failed(recoveryProviderFailure(cause)) }
        try {
            if (!fingerprint(bytes).contentEquals(option.fingerprint)) return@updateIdentity failed(SigningIdentityFailure.StaleOption)
            val recovery = decodeRecovery(bytes, option.reference.recordId)
            if (!recovery.constraints.permits(option.storage, option.authorization)) return@updateIdentity failed(SigningIdentityFailure.UnsupportedPolicy)
            val previous = journal.read()
            val previousKey = previous?.let { repairableKey(it, recovery) }
            if (previous != null && previousKey == null) return@updateIdentity failed(SigningIdentityFailure.ExistingIdentity)
            if (previous == null && currentState() !is SigningIdentityState.Absent) return@updateIdentity failed(SigningIdentityFailure.ExistingIdentity)
            val preparing = IdentityRecord(id = recovery.identityId, keyId = recovery.keyId,
                nativeAlias = "${recovery.keyId}.identity.${Uuid.random()}",
                phase = IdentityPhase.Preparing, storage = option.storage, requirements = requirements(option.storage, option.authorization),
                policy = configuration.policy, recovery = recovery, backup = option.reference,
                recoveryConfirmation = recovery.constraints.confirmation,
                backupConfirmations = previous?.backupConfirmations.orEmpty() + (option.reference.providerId to recovery.constraints.confirmation),
                previous = previous, previousKey = previousKey)
            currentCoroutineContext().ensureActive()
            journal.reserve(preparing)
            try {
                if (previousKey != null) keys.removeKey(previousKey.id.value)
                val key = createKey(preparing, recovery.privateKey())
                proveOriginalKey(key, recovery.publicJwk)
                val prior = previous?.identity
                val identity = describe(preparing, recovery.did, recovery.publicJwk, key).copy(
                    recovery = prior?.recovery ?: SigningIdentityRecoveryState.Disabled,
                    earlierRecovery = prior?.earlierRecovery.orEmpty(),
                    custody = prior?.custody.orEmpty(),
                    unverifiedCustodianIds = prior?.unverifiedCustodianIds.orEmpty(),
                ).observed(SigningIdentityRecoveryState.Recovered(option.reference))
                val prepared = preparing.prepared(identity)
                journal.write(prepared)
                recovery.did?.let { dids.addDid(WalletDidEntry(it, didService.resolve(it).getOrThrow())) }
                activate(prepared)
            } catch (cause: Throwable) {
                cleanup(journal.read() ?: preparing, imported = true, cause)
                if (cause is CancellationException) throw cause
                failed(signingIdentityFailure(cause))
            }
        } catch (cause: CancellationException) { throw cause }
        catch (_: Exception) { failed(SigningIdentityFailure.InvalidRecoveryRecord) }
        finally { bytes.fill(0) }
    }

    /** Reports each configured recovery provider, including its unmet prerequisites. */
    public suspend fun recoveryProviderStatuses(): List<IdentityRecoveryProviderStatus> = lifecycle.use {
        providers.values.map { provider ->
            IdentityRecoveryProviderStatus(provider.id, provider.displayName, providerAvailability(provider))
        }
    }

    // Without an active journal, secondary keys look like an interrupted or unowned identity.
    internal suspend fun <T> withActiveIdentity(block: suspend (SigningIdentity) -> T): T = writeIdentity {
        val active = currentState() as? SigningIdentityState.Active
            ?: error("Initialize or restore the signing identity before creating additional holder keys")
        block(active.identity)
    }

    /** Credential bindings inherit the identity's retained restriction. A recoverable identity cannot
     * acquire a backup/custody restriction merely because a later issuance request asks for it. */
    internal suspend fun requireKeyPolicy(keyId: String, policy: SigningIdentityKeyPolicy): Unit = mutex.withLock {
        if (policy == SigningIdentityKeyPolicy.GeneralPurpose) return@withLock
        val record = journal.read()
        require(record != null && record.keyId == keyId && record.phase == IdentityPhase.Active && liveKey(record) != null) {
            "The selected holder key is not an active managed identity"
        }
        require(record.policy == policy || record.policy == SigningIdentityKeyPolicy.HardwareGenerated) {
            "The selected identity does not satisfy the required holder-key policy"
        }
        require(record.backup == null && record.recovery == null && record.identity?.custody.orEmpty().isEmpty() &&
            record.identity?.unverifiedCustodianIds.orEmpty().isEmpty() && record.identity?.recovery == SigningIdentityRecoveryState.Disabled &&
            record.identity.earlierRecovery.isEmpty()) {
            "The required holder-key policy prohibits external private-key copies"
        }
    }

    private val journal = SigningIdentityJournal(walletId, queries)

    private val owner = Any()

    private val mutex = Mutex()

    private suspend inline fun <T> withIdentity(block: () -> T): T =
        lifecycle.use {
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                block()
            }
        }

    private suspend inline fun <T> writeIdentity(block: () -> T): T =
        withIdentity { writer.acquire().use { block() } }

    private suspend inline fun updateIdentity(block: () -> SigningIdentityOperationResult): SigningIdentityOperationResult =
        lifecycle.use {
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                writer.acquire().use { block() }
            }.notifyActive()
        }

    private val software = CryptoRuntime(defaultSoftwareKeyProviders())

    private val providers = configuration.recoveryProviders.associateBy { it.id }

    private val custodians = configuration.keyCustodians.associateBy { it.id }

    private val authorization: KeyUseAuthorizationPolicy get() = when (val value = configuration.authorization) {
        SigningIdentityAuthorization.WalletDefault -> defaultAuthorization
        is SigningIdentityAuthorization.Explicit -> value.policy
    }

    private val authorizations: List<KeyUseAuthorizationPolicy>
        get() = (listOf(authorization) + configuration.alternativeAuthorizations).distinct()

    private suspend fun recoveryRecord(record: IdentityRecord): RecoveryRecord? {
        val identity = requireNotNull(record.identity)
        val source = record.backup?.let { providers[it.providerId] }
        val existing = if (record.recovery == null) source?.retrieve(record.backup.recordId)?.copyBytes() else null
        return record.recovery ?: existing?.let { bytes ->
            try {
                decodeRecovery(bytes, identity.id).also {
                    require(it.keyId == identity.keyId && it.did == identity.did && it.publicJwk == identity.publicJwk) {
                        "Recovery record belongs to another identity"
                    }
                }
            } finally { bytes.fill(0) }
        } ?: run {
            val key = keys.getCrypto2Key(identity.keyId) ?: return null
            val exported = key.capabilities.privateKeyExporter?.exportPrivateKey() as? EncodedKey.Jwk
                ?: return null
            RecoveryRecord(identityId = identity.id, keyId = identity.keyId, did = identity.did,
                publicJwk = identity.publicJwk, privateJwk = exported.data.toByteArray().decodeToString(),
                constraints = configuration.recoveryConstraints(record))
                .also {
                    val bytes = it.encode()
                    try { decodeRecovery(bytes, identity.id) } finally { bytes.fill(0) }
                }
        }
    }

    // Publish only committed identities, after releasing the identity mutex so host callbacks may read state.
    private suspend fun SigningIdentityOperationResult.notifyActive(): SigningIdentityOperationResult = also {
        if (this is SigningIdentityOperationResult.Active) onActive()
    }

    private suspend fun choices(
        intent: SigningIdentityIntent,
        attestation: SigningIdentityAttestationRequest,
        policies: List<KeyUseAuthorizationPolicy> = authorizations,
    ): SigningIdentityCreationOptions {
        val recovering = intent == SigningIdentityIntent.Recoverable
        if (recovering && configuration.policy != SigningIdentityKeyPolicy.GeneralPurpose)
            return SigningIdentityCreationOptions.Unavailable(listOf(SigningIdentityFailure.UnsupportedPolicy))
        val available = if (recovering) availableProviders(configuration.recoveryConfirmation) else emptyList()
        if (recovering && available.isEmpty())
            return SigningIdentityCreationOptions.Unavailable(listOf(SigningIdentityFailure.ProviderUnavailable))
        val blockers = linkedSetOf<SigningIdentityFailure>()
        val options = policies.flatMap { authorization ->
            val storage = supportedStorage(recovering, authorization, attestation, blockers)
            if (recovering) available.flatMap { (provider, availability) ->
                storage.map { SigningIdentityCreationOption(owner, it, authorization, provider.displayName, provider.id, availability, attestation) }
            } else storage.map { SigningIdentityCreationOption(owner, it, authorization, null, null, null, attestation) }
        }
        return options.firstOrNull()?.let { SigningIdentityCreationOptions.Available(it, options.drop(1)) }
            ?: SigningIdentityCreationOptions.Unavailable(blockers.toList().ifEmpty { listOf(SigningIdentityFailure.UnsupportedPolicy) })
    }

    private suspend fun supportedStorage(
        importing: Boolean,
        authorization: KeyUseAuthorizationPolicy,
        attestation: SigningIdentityAttestationRequest = SigningIdentityAttestationRequest.None,
        blockers: MutableSet<SigningIdentityFailure>? = null,
    ): List<SigningIdentityKeyStorage> = SigningIdentityKeyStorage.entries.filter { storage ->
        if (attestation is SigningIdentityAttestationRequest.Native && (importing || storage != SigningIdentityKeyStorage.HardwareBacked)) false
        else if (configuration.policy == SigningIdentityKeyPolicy.HardwareGenerated && (importing || storage != SigningIdentityKeyStorage.HardwareBacked)) false
        else if (storage == SigningIdentityKeyStorage.EncryptedDatabase) authorization == KeyUseAuthorizationPolicy.None
        else if (!configuration.permitsNativeSigning()) false
        else requirements(storage, authorization, attestation).let { required ->
            when (val support = native.preflight(required)) {
                is KeyUseAuthorizationSupport.Supported -> !importing || native.supportsPrivateKeyImport(required)
                is KeyUseAuthorizationSupport.Unsupported -> {
                    blockers?.add(support.reason.toAuthorizationFailure().toIdentityFailure())
                    false
                }
            }
        }
    }

    private fun requirements(
        storage: SigningIdentityKeyStorage,
        authorization: KeyUseAuthorizationPolicy = this.authorization,
        attestation: SigningIdentityAttestationRequest = SigningIdentityAttestationRequest.None,
    ): WalletKeyRequirements = WalletKeyRequirements(
        spec = identitySpec,
        usages = identityUsages,
        authorizationPolicy = authorization,
        protection = when (storage) {
            SigningIdentityKeyStorage.HardwareBacked -> WalletKeyProtection.HardwareRequired
            SigningIdentityKeyStorage.NativeStorage -> WalletKeyProtection.NativeStorage
            SigningIdentityKeyStorage.EncryptedDatabase -> WalletKeyProtection.PlatformDefault
        },
        platform = when (storage) {
            SigningIdentityKeyStorage.EncryptedDatabase -> PlatformKeyConfiguration.Default
            else -> configuration.platform
        },
        attestationChallenge = (attestation as? SigningIdentityAttestationRequest.Native)?.challenge,
    )

    private suspend fun valid(option: SigningIdentityCreationOption): Boolean =
        option.authorization in authorizations && option.storage in supportedStorage(option.recoverable, option.authorization, option.attestation) &&
            (!option.recoverable || (configuration.policy == SigningIdentityKeyPolicy.GeneralPurpose &&
                providers[option.providerId]?.takeIf { it.id == option.providerId }?.let { requireAvailable(it) } == option.recoveryAvailability))

    private fun candidateProvider(candidate: SigningIdentityRecoveryCandidate): IdentityRecoveryProvider =
        providers[candidate.reference.providerId]?.takeIf { candidate.owner === owner && it.id == candidate.reference.providerId }
            ?: throw SigningIdentityException(SigningIdentityFailure.StaleOption)

    private suspend fun requireAvailable(provider: IdentityRecoveryProvider): RecoveryAvailability.Available =
        when (val availability = providerAvailability(provider)) {
            is RecoveryAvailability.Available -> availability
            is RecoveryAvailability.Unavailable -> throw IdentityProviderException(availability.reason)
        }

    private suspend fun providerAvailability(provider: IdentityRecoveryProvider): RecoveryAvailability = try {
        provider.availability()
    } catch (cause: CancellationException) { throw cause }
    catch (cause: IdentityProviderException) { RecoveryAvailability.Unavailable(cause.failure) }
    catch (_: Exception) { RecoveryAvailability.Unavailable(IdentityProviderFailure.TemporarilyUnavailable) }

    private suspend fun availableProviders(required: RecoveryConfirmation): List<Pair<IdentityRecoveryProvider, RecoveryAvailability.Available>> =
        recoveryProviderStatuses().mapNotNull { status ->
            val available = status.availability as? RecoveryAvailability.Available ?: return@mapNotNull null
            if (available.supports(required)) providers.getValue(status.id) to available else null
        }

    private suspend fun createKey(record: IdentityRecord, material: EncodedKey.Jwk?): Key {
        val request = WalletKeyCreationRequest(KeyId(record.keyId), record.requirements, prompt, record.nativeAlias)
        return if (record.storage == SigningIdentityKeyStorage.EncryptedDatabase) {
            if (material == null) keys.generateSoftwareKey(request)
            else keys.importSoftwareKey(softwareDescriptor(record.keyId, material))
        } else {
            val key = if (material == null) native.generateManagedKey(request) else native.importManagedKey(request, material)
            keys.addCrypto2Key(key)
            key
        }
    }

    private suspend fun describe(record: IdentityRecord, did: String?, publicJwk: String, key: Key): SigningIdentity {
        val stored = (key as StorableKey).storedKey
        val facts = facts(stored).let { observed ->
            if (stored is StoredKey.Software && record.phase == IdentityPhase.Preparing) observed.copy(origin =
                if (record.backup == null) KeyOrigin.GENERATED else KeyOrigin.IMPORTED)
            else observed
        }
        check(record.storage != SigningIdentityKeyStorage.HardwareBacked || facts.protection == KeyProtectionLevel.HARDWARE)
        check(record.policy != SigningIdentityKeyPolicy.HardwareGenerated ||
            (facts.origin == KeyOrigin.GENERATED && facts.protection == KeyProtectionLevel.HARDWARE))
        return SigningIdentity(record.id, record.keyId, did, publicJwk, record.storage,
            record.requirements.authorizationPolicy, facts)
    }

    private suspend fun facts(stored: StoredKey): PlatformKeyFacts = when (stored) {
        is StoredKey.Managed -> native.keyFacts(stored)
        is StoredKey.Software -> PlatformKeyFacts(securityLevel = KeySecurityLevel.SOFTWARE, protection = KeyProtectionLevel.SOFTWARE)
    }

    private fun permitsRecovery(record: IdentityRecord): Boolean =
        configuration.policy == SigningIdentityKeyPolicy.GeneralPurpose && record.policy == SigningIdentityKeyPolicy.GeneralPurpose

    private suspend fun liveKey(record: IdentityRecord): Key? = try {
        keys.getCrypto2Key(record.keyId)?.takeIf { key ->
            val identity = record.identity ?: return@takeIf false
            val expected = identity.publicJwk
            requirePublicJwk(expected)
            val publicKey = key.capabilities.publicKeyExporter?.exportPublicKey() ?: return@takeIf false
            publicKey.toSpkiDer(key.spec) == EncodedKey.Jwk(BinaryData(expected.encodeToByteArray()), false).toSpkiDer(identitySpec) &&
                (identity.did == null || matchesDid(identity.did, expected))
        }
    } catch (cause: CancellationException) { throw cause }
    catch (_: Exception) { null }

    private fun IdentityRecord.pendingAction(): SigningIdentityPendingAction = when (phase) {
        IdentityPhase.Preparing -> SigningIdentityPendingAction.CleanUp
        IdentityPhase.AwaitingBackup -> SigningIdentityPendingAction.RetryBackup(
            requireNotNull(backup), requireNotNull(recoveryAvailability), configuration.requiredConfirmation(this), pendingReason)
        IdentityPhase.Active -> error("Active identities have no pending setup")
    }

    private suspend fun finish(record: IdentityRecord): SigningIdentityOperationResult {
        val reference = record.backup ?: return activate(record)
        if (!permitsRecovery(record)) return failed(SigningIdentityFailure.UnsupportedPolicy)
        val pending = record.awaitingBackup(null).copy(recoveryConfirmation = configuration.requiredConfirmation(record))
        journal.write(pending)
        fun blocked(reason: SigningIdentityFailure): SigningIdentityOperationResult.Pending {
            val blocked = pending.copy(pendingReason = reason)
            journal.write(blocked)
            return SigningIdentityOperationResult.Pending(record.id, blocked.pendingAction())
        }
        val provider = providers[reference.providerId] ?: return blocked(SigningIdentityFailure.ProviderUnavailable)
        return try {
            if (provider.id != reference.providerId || requireAvailable(provider) != record.recoveryAvailability)
                return blocked(SigningIdentityFailure.StaleOption)
            if (!record.recoveryAvailability.supports(pending.recoveryConfirmation))
                return blocked(SigningIdentityFailure.UnsupportedPolicy)
            val recovery = requireNotNull(record.recovery)
            val receipt = submit(provider, reference.recordId, recovery, pending)
            activate(pending.copy(identity = requireNotNull(record.identity).observed(
                SigningIdentityRecoveryState.Submitted(reference, receipt)),
                backupConfirmations = mapOf(reference.providerId to recovery.constraints.confirmation)))
        } catch (cause: CancellationException) { throw cause }
        catch (cause: Exception) { blocked(recoveryProviderFailure(cause)) }
    }

    // Keep distinct observations in recency order. A later operation cannot revoke an earlier copy.
    private fun SigningIdentity.observed(next: SigningIdentityRecoveryState): SigningIdentity = copy(
        recovery = next,
        earlierRecovery = (listOf(recovery) + earlierRecovery)
            .filter { it != SigningIdentityRecoveryState.Disabled && it != next }.distinct(),
    )

    private suspend fun submit(provider: IdentityRecoveryProvider, id: String, recovery: RecoveryRecord, record: IdentityRecord): RecoveryReceipt {
        val expected = recovery.encode()
        try {
            currentCoroutineContext().ensureActive()
            val receipt = provider.store(id, IdentityRecoveryData(expected))
            currentCoroutineContext().ensureActive()
            val returned = provider.retrieve(id)?.copyBytes()
            try {
                if (returned == null) throw IdentityProviderException(IdentityProviderFailure.TemporarilyUnavailable)
                if (!returned.contentEquals(expected)) throw IdentityProviderException(IdentityProviderFailure.Conflict)
            } finally { returned?.fill(0) }
            if (configuration.requiredConfirmation(record) == RecoveryConfirmation.ProviderConfirmation) {
                if (receipt != RecoveryReceipt.ConfirmedByProvider) throw IdentityProviderException(IdentityProviderFailure.ConfirmationPending)
            }
            return receipt
        } finally { expected.fill(0) }
    }

    private fun activate(record: IdentityRecord): SigningIdentityOperationResult.Active {
        val required = configuration.requiredConfirmation(record)
        // Restoring proves local possession. Only a successful backup can supply a provider receipt.
        val needsReceipt = record.identity?.recovery is SigningIdentityRecoveryState.Recovered &&
            required == RecoveryConfirmation.ProviderConfirmation
        val recovery = if (needsReceipt) record.recovery else retained(record.recovery)
        return SigningIdentityOperationResult.Active(journal.activate(record, recovery, required))
    }

    private suspend fun currentState(): SigningIdentityState {
        val record = journal.read()
        if (record == null) {
            val didEntries = dids.listDids().toList()
            val keyEntries = keys.listKeys().toList()
            if (didEntries.isEmpty() && keyEntries.isEmpty()) return SigningIdentityState.Absent
            return SigningIdentityState.Unavailable(null, SigningIdentityFailure.KeyUnavailable)
        }
        if (record.phase != IdentityPhase.Active) return SigningIdentityState.Pending(record.id, record.pendingAction())
        return try {
            val identity = requireNotNull(record.identity)
            if (journal.isActive(identity) && liveKey(record) != null) SigningIdentityState.Active(identity)
            else SigningIdentityState.Unavailable(record.id, SigningIdentityFailure.KeyUnavailable)
        } catch (cause: CancellationException) { throw cause }
        catch (_: Exception) { SigningIdentityState.Unavailable(record.id, SigningIdentityFailure.KeyUnavailable) }
    }

    private fun retained(record: RecoveryRecord?): RecoveryRecord? =
        record.takeIf { configuration.localRecoveryMaterial == LocalRecoveryMaterialRetention.Retain }

    private suspend fun decodeRecovery(bytes: ByteArray, recordId: String): RecoveryRecord {
        require(bytes.size in 1..IdentityRecoveryData.MAX_BYTES)
        val record = recordJson.decodeFromString<RecoveryRecord>(bytes.decodeToString(throwOnInvalidSequence = true))
        require(record.identityId == recordId) { "Recovery record identifier mismatch" }
        requirePublicJwk(record.publicJwk)
        software.restore(softwareDescriptor(record.keyId, record.privateKey()))
        require(record.did == null || matchesDid(record.did, record.publicJwk)) { "Recovery DID does not identify the original public key" }
        return record
    }

    private suspend fun matchesDid(did: String, publicJwk: String, spec: KeySpec = identitySpec): Boolean {
        if (!did.startsWith("did:jwk:") && !did.startsWith("did:key:")) return false
        requirePublicJwk(publicJwk)
        if (did.startsWith("did:jwk:")) {
            val base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
            requirePublicJwk(base64.decode(did.removePrefix("did:jwk:")).decodeToString())
        }
        WalletDidSupport.ensureInitialized()
        val expected = EncodedKey.Jwk(BinaryData(publicJwk.encodeToByteArray()), false).toSpkiDer(spec)
        return didService.resolveToKeys(did).getOrThrow().any { key ->
            key.capabilities.publicKeyExporter?.exportPublicKey()?.toSpkiDer(key.spec) == expected
        }
    }

    private fun requirePublicJwk(value: String) {
        val jwk = recordJson.parseToJsonElement(value) as? JsonObject
            ?: error("Expected a public JWK")
        require(jwk.keys.none { it in setOf("d", "p", "q", "dp", "dq", "qi", "oth", "k") }) {
            "Private members are forbidden in public identity metadata"
        }
    }

    private suspend fun proveOriginalKey(key: Key, publicJwk: String) {
        val public = software.restore(StoredKey.Software(StoredKey.CURRENT_VERSION, KeyId("identity-proof"), identitySpec,
            setOf(KeyUsage.VERIFY), EncodedKey.Jwk(BinaryData(publicJwk.encodeToByteArray()), false)))
        val challenge = CryptographyRandom.nextBytes(32)
        try {
            val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256)
            val signature = requireNotNull(key.capabilities.signer).sign(challenge, algorithm)
            check(requireNotNull(public.capabilities.verifier).verify(challenge, signature, algorithm))
        } finally { challenge.fill(0) }
    }

    // Erasure owns the wallet writer and has already closed admission to ordinary operations.
    internal suspend fun removePendingKeyForErase() {
        val record = journal.read()?.takeUnless { it.phase == IdentityPhase.Active } ?: return
        removePreparedKey(record, imported = record.backup != null)
    }

    private suspend fun removePreparedKey(record: IdentityRecord, imported: Boolean) {
        // An interrupted repair can still have the predecessor's descriptor under the same ID.
        val stored = keys.storedKey(record.keyId)
        if (stored != null && stored != record.previousKey) {
            keys.removeKey(record.keyId)
        } else if (record.storage != SigningIdentityKeyStorage.EncryptedDatabase) {
            val request = WalletKeyCreationRequest(KeyId(record.keyId), record.requirements, prompt, record.nativeAlias)
            native.deleteUncommittedKey(request, imported)
        }
    }

    private suspend fun cleanup(record: IdentityRecord, imported: Boolean, cause: Throwable?) = withContext(NonCancellable) {
        try {
            removePreparedKey(record, imported)
            if (record.previous == null) record.identity?.did?.let { dids.removeDid(it) }
            journal.rollback(record)
        } catch (cleanupFailure: Throwable) {
            if (cause != null) cause.addSuppressed(cleanupFailure) else throw cleanupFailure
        }
    }

    private suspend fun repairableKey(record: IdentityRecord, recovery: RecoveryRecord): StoredKey.Managed? {
        val identity = record.identity ?: return null
        if (record.phase != IdentityPhase.Active || record.policy != SigningIdentityKeyPolicy.GeneralPurpose ||
            record.id != recovery.identityId || record.keyId != recovery.keyId || identity.did != recovery.did ||
            identity.publicJwk != recovery.publicJwk) return null
        val stored = keys.storedKey(record.keyId) as? StoredKey.Managed ?: return null
        return try {
            when (native.restoreManagedKey(stored)) {
                is PlatformManagedKeyRestoration.Missing, is PlatformManagedKeyRestoration.Invalidated -> stored
                is PlatformManagedKeyRestoration.Restored -> null
            }
        } catch (cause: CancellationException) { throw cause }
        catch (_: Exception) { null }
    }

    private fun softwareDescriptor(id: String, material: EncodedKey.Jwk) =
        StoredKey.Software(StoredKey.CURRENT_VERSION, KeyId(id), identitySpec, identityUsages, material)
    private suspend fun publicJwk(key: Key): String = requireNotNull(key.capabilities.publicKeyExporter)
        .exportPublicKey().toPublicJwk(key.spec).data.toByteArray().decodeToString()
    private suspend fun fingerprint(bytes: ByteArray): ByteArray = CryptographyProvider.Default.get(SHA256).hasher().hash(bytes)
    private fun failed(reason: SigningIdentityFailure) = SigningIdentityOperationResult.Failed(reason)

}
