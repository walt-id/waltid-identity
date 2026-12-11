package id.walt.wallet2.mobile.identity

import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.PlatformKeyFacts
import id.walt.wallet2.persistence.keys.WalletKeyRequirements
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** Synthetic records pin the private journal and portable recovery formats independently. */
class IdentityRecordCompatibilityTest {
    @Test fun `journal phases and portable records match their fixtures`() {
        val reference = IdentityBackupReference("fixture-provider", "walt2-297ba2ff-106c-4066-8ca0-f55d76b549ad")
        val recovery = RecoveryRecord(identityId = reference.recordId, keyId = "fixture-key", did = "did:jwk:fixture",
            publicJwk = "{}", privateJwk = "{}",
            constraints = RecoveryConstraints(SigningIdentityKeyStorage.HardwareBacked, KeyUseAuthorizationPolicy.None, RecoveryConfirmation.LocalAcceptance))
        val identity = SigningIdentity(reference.recordId, recovery.keyId, recovery.did, recovery.publicJwk,
            SigningIdentityKeyStorage.HardwareBacked, KeyUseAuthorizationPolicy.None, PlatformKeyFacts(),
            SigningIdentityRecoveryState.Submitted(reference, RecoveryReceipt.AcceptedLocally))
        val route = RecoveryAvailability.Available(RecoveryProtection.ApplicationEncrypted, RecoveryScope.Custom)
        val preparing = IdentityRecord(id = reference.recordId, keyId = recovery.keyId, phase = IdentityPhase.Preparing,
            storage = SigningIdentityKeyStorage.HardwareBacked, requirements = WalletKeyRequirements(identitySpec, identityUsages),
            policy = SigningIdentityKeyPolicy.BackupAndCustodyDisabled)
        assertFailsWith<IllegalArgumentException> { preparing.copy(id = "297ba2ff-106c-4066-8ca0-f55d76b549ad") }
        assertFalse(recovery.copy(privateJwk = "private-marker").toString().contains("private-marker"))
        val records = mapOf(
            "preparing" to recordJson.encodeToString(preparing),
            "awaiting-backup" to recordJson.encodeToString(preparing.copy(phase = IdentityPhase.AwaitingBackup,
                policy = SigningIdentityKeyPolicy.GeneralPurpose, identity = identity.copy(recovery = SigningIdentityRecoveryState.Disabled),
                recovery = recovery, backup = reference, recoveryAvailability = route, pendingReason = SigningIdentityFailure.ProviderInteractionRequired)),
            "active-submitted" to recordJson.encodeToString(preparing.copy(phase = IdentityPhase.Active,
                policy = SigningIdentityKeyPolicy.GeneralPurpose, identity = identity, recovery = recovery, backup = reference,
                recoveryAvailability = route, backupConfirmations = mapOf(reference.providerId to recovery.constraints.confirmation))),
            "exported-recovery" to recordJson.encodeToString(recovery),
        )
        records.forEach { (name, actual) ->
            val expected = checkNotNull(javaClass.getResource("/identity-records/$name.json")).readText().trimEnd()
            assertEquals(expected, actual, name)
            if (name.endsWith("recovery")) assertEquals(expected, recordJson.encodeToString(recordJson.decodeFromString<RecoveryRecord>(expected)))
            else assertEquals(expected, recordJson.encodeToString(recordJson.decodeFromString<IdentityRecord>(expected)))
        }
    }
}
