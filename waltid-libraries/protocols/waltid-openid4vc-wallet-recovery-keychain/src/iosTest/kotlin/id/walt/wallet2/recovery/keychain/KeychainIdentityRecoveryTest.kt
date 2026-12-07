package id.walt.wallet2.recovery.keychain

import id.walt.wallet2.mobile.identity.*
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSProcessInfo
import kotlin.test.*
import kotlin.uuid.Uuid

/** The Swift adapter runs the same namespace, conflict, reload and deletion contract. */
class KeychainIdentityRecoveryTest {
    @Test fun compatibleAccessibilityClassesPreserveTheRecordContract() = runTest {
        // The qualification app is entitled to its bundle ID. Standalone test runners lack that entitlement.
        val group = "id.walt.wallet.recovery-tests"
        assertFailsWith<IllegalArgumentException> { KeychainIdentityRecovery("valid", "*") }
        for (accessibility in SynchronizableKeychainAccessibility.entries) {
            val namespace = "contract-${Uuid.random()}"
            val provider = KeychainIdentityRecovery(namespace, group, accessibility)
            val isolated = KeychainIdentityRecovery("other-${Uuid.random()}", group)
            val recordId = "record-1"
            val data = "synthetic-parity-fixture".encodeToByteArray()
            try {
                assertEquals("keychain:$group:$namespace", provider.id)
                val availability = provider.availability()
                if (NSProcessInfo.processInfo.arguments.contains("--require-keychain")) {
                    assertIs<RecoveryAvailability.Available>(availability, "Entitled-host qualification requires the real Keychain service")
                }
                if (availability is RecoveryAvailability.Unavailable) {
                    // Standalone simulator runners can lack the synchronization service. Verify that
                    // this is an explicit provider failure, never successful local/cloud submission.
                    assertTrue(availability.reason in setOf(IdentityProviderFailure.Rejected, IdentityProviderFailure.TemporarilyUnavailable, IdentityProviderFailure.InteractionRequired))
                    val failure = assertFailsWith<IdentityProviderException> {
                        provider.store(recordId, IdentityRecoveryData(data))
                    }.failure
                    assertTrue(failure in setOf(IdentityProviderFailure.Rejected, IdentityProviderFailure.TemporarilyUnavailable, IdentityProviderFailure.InteractionRequired))
                    continue
                }
                assertEquals(RecoveryReceipt.AcceptedLocally, provider.store(recordId, IdentityRecoveryData(data)))
                assertEquals(RecoveryReceipt.AcceptedLocally, provider.store(recordId, IdentityRecoveryData(data)))
                assertEquals(listOf(recordId), provider.list())
                assertNull(isolated.retrieve(recordId))
                val changed = KeychainIdentityRecovery(namespace, group,
                    SynchronizableKeychainAccessibility.entries.single { it != accessibility })
                assertEquals(provider.id, changed.id)
                assertNotEquals(assertIs<RecoveryAvailability.Available>(availability).accessPolicy,
                    assertIs<RecoveryAvailability.Available>(changed.availability()).accessPolicy)
                assertEquals(IdentityProviderFailure.Conflict, assertFailsWith<IdentityProviderException> {
                    changed.store(recordId, IdentityRecoveryData(data))
                }.failure)
                val reopened = KeychainIdentityRecovery(namespace, group, accessibility)
                assertContentEquals(data, reopened.retrieve(recordId)?.copyBytes())
                val conflict = assertFailsWith<IdentityProviderException> {
                    provider.store(recordId, IdentityRecoveryData(byteArrayOf(1)))
                }
                assertEquals(IdentityProviderFailure.Conflict, conflict.failure)
                assertContentEquals(data, reopened.retrieve(recordId)?.copyBytes())
                assertEquals(RecoveryReceipt.AcceptedLocally, provider.delete(recordId))
                assertEquals(RecoveryReceipt.AcceptedLocally, provider.delete(recordId))
                assertNull(reopened.retrieve(recordId))
            } finally { runCatching { provider.delete(recordId) } }
        }
    }
}
