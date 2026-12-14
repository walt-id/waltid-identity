package id.walt.wallet2.mobile.identity

import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.toSpkiDer
import id.walt.crypto2.serialization.BinaryData
import id.walt.wallet2.persistence.keys.WalletKeyRequirements
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal val identitySpec = KeySpec.Ec(EcCurve.P256)
internal val identityUsages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY)
internal val recordJson = Json { encodeDefaults = true }

// Discovery can offer deletion before reading a secret. Keep preview UUIDs outside this namespace.
internal const val IDENTITY_ID_PREFIX = "walt3-"
internal val identityIdPattern = Regex("${IDENTITY_ID_PREFIX}[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

/** Private, encrypted-database journal. Never exported as a backup or returned to app UI. */
@Serializable
internal data class IdentityRecord(
    val version: Int = 1,
    val id: String,
    val keyId: String,
    val nativeAlias: String = keyId,
    val phase: IdentityPhase,
    val storage: SigningIdentityKeyStorage,
    val requirements: WalletKeyRequirements,
    val policy: SigningIdentityKeyPolicy,
    val identity: SigningIdentity? = null,
    val recovery: RecoveryRecord? = null,
    val backup: IdentityBackupReference? = null,
    val recoveryAvailability: RecoveryAvailability.Available? = null,
    val recoveryConfirmation: RecoveryConfirmation = RecoveryConfirmation.LocalAcceptance,
    val pendingReason: SigningIdentityFailure? = null,
    // Original portable minimum for each destination, including writes whose reply was lost.
    val backupConfirmations: Map<String, RecoveryConfirmation> = emptyMap(),
    val previous: IdentityRecord? = null,
    val previousKey: id.walt.crypto2.keys.StoredKey.Managed? = null,
) {
    init { validate() }

    fun validate() {
        require(version == 1 && identityIdPattern.matches(id) && keyId.isNotBlank() && nativeAlias.isNotBlank()) { "Invalid identity journal header" }
        if (phase != IdentityPhase.Preparing) requireNotNull(identity) { "Established journal phase requires identity metadata" }
        if (phase == IdentityPhase.AwaitingBackup) {
            requireNotNull(backup) { "Pending backup requires a destination" }
            requireNotNull(recoveryAvailability) { "Pending backup requires the reviewed destination protection" }
            requireNotNull(recovery) { "Pending backup requires its original record" }
        }
        identity?.let { require(it.id == id && it.keyId == keyId && it.storage == storage) { "Journal identity mismatch" } }
        recovery?.let {
            require(it.identityId == id && it.keyId == keyId) { "Journal recovery mismatch" }
            identity?.let { identity -> require(it.did == identity.did && it.publicJwk == identity.publicJwk) { "Journal key binding mismatch" } }
        }
        backup?.let {
            require(it.recordId == id) { "Journal backup identifier mismatch" }
            require(phase != IdentityPhase.Active || it.providerId in backupConfirmations) {
                "Active backup requires its original confirmation threshold"
            }
        }
        require((previous == null) == (previousKey == null)) { "Rollback requires both the previous identity and descriptor" }
        previous?.let {
            require(phase == IdentityPhase.Preparing && it.phase == IdentityPhase.Active && it.previous == null && it.previousKey == null) {
                "Rollback predecessor must be a single active record"
            }
            require(it.id == id && it.keyId == keyId && previousKey?.id?.value == keyId) { "Rollback identity mismatch" }
        }
    }

    fun prepared(identity: SigningIdentity, recovery: RecoveryRecord? = this.recovery): IdentityRecord {
        check(phase == IdentityPhase.Preparing)
        return copy(identity = identity, recovery = recovery)
    }

    fun awaitingBackup(reason: SigningIdentityFailure?): IdentityRecord {
        check(phase == IdentityPhase.Preparing || phase == IdentityPhase.AwaitingBackup)
        return copy(phase = IdentityPhase.AwaitingBackup, pendingReason = reason)
    }

    fun activated(recovery: RecoveryRecord?, confirmation: RecoveryConfirmation): IdentityRecord =
        copy(phase = IdentityPhase.Active, recovery = recovery, recoveryConfirmation = confirmation, pendingReason = null, previous = null, previousKey = null)
}

@Serializable
internal enum class IdentityPhase { Preparing, AwaitingBackup, Active }

/** Portable record contains only identity recovery material, never wallet data or database keys. */
@Serializable
internal data class RecoveryRecord(
    @Required val format: String = "id.walt.identity-recovery",
    @Required val version: Int = 3,
    val identityId: String,
    val keyId: String,
    val did: String?,
    val publicJwk: String,
    val privateJwk: String,
    val constraints: RecoveryConstraints,
) {
    init {
        require(format == "id.walt.identity-recovery") { "Unsupported recovery format" }
        require(version == 3) { "Unsupported recovery version" }
        require(identityIdPattern.matches(identityId) && keyId.length in 1..256)
        require(did == null || (did.length in 1..2048 && (did.startsWith("did:jwk:") || did.startsWith("did:key:"))))
    }

    override fun toString(): String = "RecoveryRecord(redacted)"

    fun encode(): ByteArray = recordJson.encodeToString(this).encodeToByteArray().also {
        require(it.size in 1..IdentityRecoveryData.MAX_BYTES)
    }

    suspend fun privateKey(): EncodedKey.Jwk {
        val material = EncodedKey.Jwk(BinaryData(privateJwk.encodeToByteArray()), true)
        val expected = EncodedKey.Jwk(BinaryData(publicJwk.encodeToByteArray()), false).toSpkiDer(identitySpec)
        require(material.toSpkiDer(identitySpec) == expected) { "Recovery public key does not match its secret" }
        return material
    }
}

/** Portable minimums, independent of the original device's alias, access group or attestation. */
@Serializable
internal data class RecoveryConstraints(
    val storage: SigningIdentityKeyStorage,
    val authorization: KeyUseAuthorizationPolicy,
    val confirmation: RecoveryConfirmation,
) {
    fun permits(storage: SigningIdentityKeyStorage, authorization: KeyUseAuthorizationPolicy): Boolean =
        authorization == this.authorization && when (this.storage) {
            SigningIdentityKeyStorage.HardwareBacked -> storage == SigningIdentityKeyStorage.HardwareBacked
            SigningIdentityKeyStorage.NativeStorage -> storage != SigningIdentityKeyStorage.EncryptedDatabase
            SigningIdentityKeyStorage.EncryptedDatabase -> true
        }
}
