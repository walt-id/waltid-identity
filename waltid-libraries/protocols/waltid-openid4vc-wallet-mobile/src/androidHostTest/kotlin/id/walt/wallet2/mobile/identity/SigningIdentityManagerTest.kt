package id.walt.wallet2.mobile.identity

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.wallet2.handlers.WalletIssuanceErrorCode
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.mobile.issuance.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.*
import id.walt.crypto2.keys.*
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.KeyUseAuthorizationSupport
import id.walt.crypto2.keys.KeyUseAuthorizationUnsupportedReason
import id.walt.crypto2.keys.ManagedKey
import id.walt.crypto2.keys.StoredKey
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.crypto2.serialization.StoredKeyCodec
import id.walt.did.dids.Crypto2DidService
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.WalletStorageInUseException
import id.walt.wallet2.mobile.openSqlDelightWallet
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistrationResult
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.RegistryEntry
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialsConfiguration
import id.walt.wallet2.mobile.digitalcredentials.UnavailableCredentialRegistry
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.keys.*
import id.walt.wallet2.persistence.stores.SqlDelightKeyStore
import kotlin.test.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest

class SigningIdentityManagerTest {
    @Test fun `secondary holder keys cannot strand an uninitialized wallet`() = runTest {
        Fixture().use { fixture ->
            suspend fun allocate() = fixture.wallet.createIssuanceHolderKeys(
                1, keyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.None,
            )
            val premature = runCatching { allocate() }
            val manager = fixture.reopen().signingIdentity
            assertIs<SigningIdentityState.Absent>(manager.state())
            assertIs<IllegalStateException>(premature.exceptionOrNull())

            fixture.provider.failStore = true
            val option = assertIs<SigningIdentityCreationOptions.Available>(
                manager.creationOptions(SigningIdentityIntent.Recoverable)
            ).recommended
            val pending = assertIs<SigningIdentityOperationResult.Pending>(manager.create(option))
            assertFailsWith<IllegalStateException> { allocate() }
            manager.cancelPending(pending.identityId)
            val active = assertIs<SigningIdentityOperationResult.Active>(manager.initialize()).identity
            assertNotEquals(active.keyId, allocate().single().keyId)
            assertEquals(active, assertIs<SigningIdentityState.Active>(fixture.reopen().signingIdentity.state()).identity)
        }
    }

    @Test fun `a second handle cannot cancel or resume a running backup`() = runTest {
        for (lostReceipt in listOf(false, true)) Fixture().use { fixture ->
            val accepted = CompletableDeferred<String>()
            val release = CompletableDeferred<Unit>()
            fixture.provider.afterStore = { id ->
                accepted.complete(id)
                release.await()
                check(!lostReceipt)
            }
            val first = fixture.wallet.signingIdentity
            val other = fixture.reopen().signingIdentity
            val option = assertIs<SigningIdentityCreationOptions.Available>(
                first.creationOptions(SigningIdentityIntent.Recoverable)
            ).recommended
            val operation = async { first.create(option) }
            val id = accepted.await()
            try {
                assertEquals(id, assertIs<SigningIdentityState.Pending>(other.state()).identityId)
                assertFailsWith<WalletStorageInUseException> { other.cancelPending(id) }
                assertFailsWith<WalletStorageInUseException> { other.resumePending(id) }
            } finally {
                release.complete(Unit)
            }
            val result = operation.await()
            val active = if (lostReceipt) {
                assertEquals(id, assertIs<SigningIdentityOperationResult.Pending>(result).identityId)
                other.cancelPending(id)
                assertIs<SigningIdentityOperationResult.Active>(other.initialize()).identity.also {
                    assertNotEquals(id, it.id)
                }
            } else {
                assertIs<SigningIdentityOperationResult.Active>(result).identity.also { assertEquals(id, it.id) }
            }
            val reopened = fixture.reopen().signingIdentity
            assertEquals(active, assertIs<SigningIdentityState.Active>(reopened.state()).identity)
            val binding = fixture.queries.selectActiveIdentity("default").executeAsOne()
            assertEquals(active.did, binding.did)
            assertEquals(active.keyId, binding.key_id)
            assertEquals(id, reopened.discoverRecovery().candidates.single().reference.recordId)
        }
    }

    @Test fun `unavailable provider reason survives alongside a usable recovery route`() = runTest {
        val cloud = MemoryRecovery("cloud").apply { available = false }
        val transfer = MemoryRecovery("transfer")
        Fixture(SigningIdentityConfiguration(recoveryProviders = listOf(cloud, transfer),
            authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None))).use { fixture ->
            val statuses = fixture.wallet.signingIdentity.recoveryProviderStatuses()
            assertEquals(listOf("cloud", "transfer"), statuses.map { it.id })
            assertEquals(IdentityProviderFailure.TemporarilyUnavailable, assertIs<RecoveryAvailability.Unavailable>(statuses[0].availability).reason)
            assertIs<RecoveryAvailability.Available>(statuses[1].availability)
            val options = assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable))
            assertTrue((listOf(options.recommended) + options.alternatives).all { it.providerId == "transfer" })
            assertEquals(SigningIdentityFailure.ProviderUnavailable, fixture.wallet.signingIdentity.discoverRecovery().failures.single().reason)
            cloud.available = true
            assertTrue(fixture.wallet.signingIdentity.recoveryProviderStatuses().all { it.availability is RecoveryAvailability.Available })
        }
    }

    @Test fun `provider service failure is isolated and redacted but cancellation propagates`() = runTest {
        val broken = MemoryRecovery("broken").apply { availabilityFailure = IllegalStateException("private service details") }
        val available = MemoryRecovery("available")
        Fixture(SigningIdentityConfiguration(recoveryProviders = listOf(broken, available),
            authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None))).use { fixture ->
            val status = fixture.wallet.signingIdentity.recoveryProviderStatuses().first()
            assertEquals(IdentityProviderFailure.TemporarilyUnavailable,
                assertIs<RecoveryAvailability.Unavailable>(status.availability).reason)
            assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable))
            broken.availabilityFailure = CancellationException("cancelled")
            assertFailsWith<CancellationException> { fixture.wallet.signingIdentity.recoveryProviderStatuses() }
        }
    }

    @Test fun `activation and reopening publish the registry outside the identity lock`() = runTest {
        lateinit var current: Wallet
        var notifications = 0
        Fixture(onRegistryChanged = {
            assertIs<SigningIdentityState.Active>(current.signingIdentity.state())
            notifications++
        }).use { fixture ->
            current = fixture.wallet
            val original = assertIs<SigningIdentityOperationResult.Active>(current.signingIdentity.initialize()).identity
            assertEquals(1, notifications)
            current = fixture.reopen()
            assertEquals(original, assertIs<SigningIdentityOperationResult.Active>(current.signingIdentity.initialize()).identity)
            assertEquals(2, notifications)
        }
    }

    @Test fun `pending setup is not published until resumed and recovery publishes its destination`() = runTest {
        var sourceNotifications = 0
        Fixture(onRegistryChanged = { sourceNotifications++ }).use { source ->
            source.provider.failStore = true
            val option = assertIs<SigningIdentityCreationOptions.Available>(source.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            val pending = assertIs<SigningIdentityOperationResult.Pending>(source.wallet.signingIdentity.create(option))
            assertEquals(0, sourceNotifications)
            source.provider.failStore = false
            val original = assertIs<SigningIdentityOperationResult.Active>(source.wallet.signingIdentity.resumePending(pending.identityId)).identity
            assertEquals(1, sourceNotifications)
            val backup = recordJson.decodeFromString<RecoveryRecord>(source.provider.records.getValue(original.id).decodeToString())
            assertEquals(2, backup.version)
            assertNull(backup.did)
            assertFailsWith<IllegalArgumentException> { backup.copy(version = 1).privateKey() }
            var destinationNotifications = 0
            Fixture(provider = source.provider, onRegistryChanged = { destinationNotifications++ }).use { destination ->
                val restore = destination.wallet.signingIdentity.restorationOptions(destination.wallet.signingIdentity.discoverRecovery().candidates.single()).single()
                val restored = assertIs<SigningIdentityOperationResult.Active>(destination.wallet.signingIdentity.restore(restore)).identity
                assertEquals(original.publicJwk, restored.publicJwk)
                assertNull(restored.did)
                assertEquals(1, destinationNotifications)
            }
        }
    }

    @Test fun `an explicit issuance key is checked for ownership without requiring an active identity`() = runTest {
        Fixture().use { fixture ->
            val wallet = fixture.wallet
            assertIs<SigningIdentityState.Absent>(wallet.signingIdentity.state())
            val request = MobileWalletIssuanceRequest(MobileWalletCredentialOffer.InlineJson("{}"))
            val missingDefault = assertFailsWith<IllegalStateException> { wallet.startIssuance(request) }
            assertEquals("The wallet requires an active signing identity", missingDefault.message)
            val missingOwnedKey = assertFailsWith<WalletSigningKeyUnavailableException> {
                wallet.startIssuance(request.copy(keyId = "missing"))
            }
            assertEquals("No holder key is available for credential issuance", missingOwnedKey.message)
        }
    }

    @Test fun `registration and host notification failures do not undo an active identity`() = runTest {
        val registry = object : CredentialRegistry {
            override val capabilities = UnavailableCredentialRegistry.capabilities
            override suspend fun replace(registryId: String, records: List<RegistryEntry>): CredentialRegistrationResult =
                error("Registry unavailable")
        }
        Fixture(registry = registry, onRegistryChanged = { error("Host notification failed") }).use { fixture ->
            val identity = assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.initialize()).identity
            assertEquals(identity, assertIs<SigningIdentityState.Active>(fixture.wallet.signingIdentity.state()).identity)
            assertEquals(false, fixture.wallet.digitalCredentialRegistration.value?.available)
            assertEquals("Registry unavailable", fixture.wallet.digitalCredentialRegistration.value?.reason)
        }
    }

    @Test fun `cancelled submission preserves accepted backup and resumes the same key after restart`() = runTest {
        Fixture().use { fixture ->
            fixture.provider.cancelAfterStore = true
            val option = assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            assertFailsWith<CancellationException> { fixture.wallet.signingIdentity.create(option) }
            val pending = assertIs<SigningIdentityState.Pending>(fixture.reopen().signingIdentity.state())
            val retry = assertIs<SigningIdentityPendingAction.RetryBackup>(pending.action)
            assertEquals(IdentityBackupReference(fixture.provider.id, pending.identityId), retry.reference)
            assertEquals(option.recoveryAvailability, retry.availability)
            assertNull(retry.reason)
            val accepted = fixture.provider.records.getValue(pending.identityId).copyOf()
            val keyId = fixture.queries.selectAll().executeAsList().single().key_id
            fixture.provider.cancelAfterStore = false
            fixture.provider.accessPolicy = "different-access"
            fixture.provider.afterStore = { fail("Changed protection must block resubmission") }
            val blocked = assertIs<SigningIdentityOperationResult.Pending>(fixture.reopen().signingIdentity.resumePending(pending.identityId))
            assertEquals(SigningIdentityFailure.StaleOption, assertIs<SigningIdentityPendingAction.RetryBackup>(blocked.action).reason)
            fixture.provider.accessPolicy = null
            fixture.provider.afterStore = {}
            val active = assertIs<SigningIdentityOperationResult.Active>(fixture.reopen().signingIdentity.resumePending(pending.identityId)).identity
            assertEquals(keyId, active.keyId)
            assertTrue(accepted.contentEquals(fixture.provider.records.getValue(active.id)), "Retry changed the recovery record")
            assertEquals(1, fixture.queries.selectAll().executeAsList().size)
        }
    }

    @Test fun `missing unavailable and cancelled retrieval cannot create a destination key`() = runTest {
        Fixture().use { source ->
            val original = assertIs<SigningIdentityOperationResult.Active>(source.wallet.signingIdentity.create(
                assertIs<SigningIdentityCreationOptions.Available>(source.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended)).identity
            Fixture(provider = source.provider).use { destination ->
                val candidate = destination.wallet.signingIdentity.discoverRecovery().candidates.single()
                val option = destination.wallet.signingIdentity.restorationOptions(candidate).single()
                val record = source.provider.records.remove(original.id)!!
                assertEquals(SigningIdentityFailure.RecoveryRecordMissing,
                    assertFailsWith<SigningIdentityException> { destination.wallet.signingIdentity.restorationOptions(candidate) }.reason)
                assertEquals(SigningIdentityFailure.RecoveryRecordMissing,
                    assertIs<SigningIdentityOperationResult.Failed>(destination.wallet.signingIdentity.restore(option)).reason)
                source.provider.records[original.id] = record
                source.provider.available = false
                assertEquals(SigningIdentityFailure.ProviderUnavailable,
                    assertIs<SigningIdentityOperationResult.Failed>(destination.wallet.signingIdentity.restore(option)).reason)
                source.provider.available = true
                source.provider.retrieveFailure = IdentityProviderFailure.InteractionRequired
                assertEquals(SigningIdentityFailure.ProviderInteractionRequired,
                    assertIs<SigningIdentityOperationResult.Failed>(destination.wallet.signingIdentity.restore(option)).reason)
                source.provider.retrieveFailure = null
                source.provider.cancelBeforeReturningRecord = true
                val cancelled = async { destination.wallet.signingIdentity.restore(option) }
                cancelled.join()
                assertTrue(cancelled.isCancelled)
                source.provider.cancelBeforeReturningRecord = false
                source.provider.cancelRetrieve = true
                assertFailsWith<CancellationException> { destination.wallet.signingIdentity.restore(option) }
                assertEquals(SigningIdentityState.Absent, destination.reopen().signingIdentity.state())
                assertTrue(destination.queries.selectAll().executeAsList().isEmpty())
                source.provider.cancelRetrieve = false
                val restarted = destination.reopen()
                val retry = restarted.signingIdentity.restorationOptions(restarted.signingIdentity.discoverRecovery().candidates.single()).single()
                assertEquals(original.publicJwk, assertIs<SigningIdentityOperationResult.Active>(restarted.signingIdentity.restore(retry)).identity.publicJwk)
            }
        }
    }

    @Test fun `restart cleans interrupted restoration before allowing an explicit retry`() = runTest {
        Fixture().use { source ->
            val original = assertIs<SigningIdentityOperationResult.Active>(source.wallet.signingIdentity.create(
                assertIs<SigningIdentityCreationOptions.Available>(source.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended)).identity
            Fixture(provider = source.provider).use { destination ->
                val option = destination.wallet.signingIdentity.restorationOptions(destination.wallet.signingIdentity.discoverRecovery().candidates.single()).single()
                assertIs<SigningIdentityOperationResult.Active>(destination.wallet.signingIdentity.restore(option))
                // Emulate process death after key import/journaling but before active binding was committed.
                val stored = recordJson.decodeFromString<IdentityRecord>(destination.queries.selectIdentityRecord("default").executeAsOne().payload)
                destination.queries.putIdentityRecord("default", IdentityPhase.Preparing.name,
                    recordJson.encodeToString(stored.copy(phase = IdentityPhase.Preparing)))
                val restarted = destination.reopen()
                val pending = assertIs<SigningIdentityState.Pending>(restarted.signingIdentity.state())
                assertEquals(SigningIdentityPendingAction.CleanUp, pending.action)
                assertEquals(SigningIdentityOperationResult.CleanedUp, restarted.signingIdentity.resumePending(original.id))
                assertEquals(SigningIdentityState.Absent, restarted.signingIdentity.state())
                assertTrue(destination.queries.selectAll().executeAsList().isEmpty())
                assertNotNull(source.provider.records[original.id])
                val retry = restarted.signingIdentity.restorationOptions(restarted.signingIdentity.discoverRecovery().candidates.single()).single()
                assertEquals(original.publicJwk, assertIs<SigningIdentityOperationResult.Active>(restarted.signingIdentity.restore(retry)).identity.publicJwk)
            }
        }
    }
    @Test fun `default configuration does not expose recoverable or unauthenticated software options`() = runTest {
        Fixture(SigningIdentityConfiguration()).use { fixture ->
            assertIs<SigningIdentityCreationOptions.Unavailable>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable))
            assertIs<SigningIdentityCreationOptions.Unavailable>(fixture.wallet.signingIdentity.creationOptions())
            assertTrue(fixture.provider.records.isEmpty())
        }
    }

    @Test fun `software creation persists explicit active binding and restarts`() = runTest {
        Fixture().use { fixture ->
            val options = assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions())
            assertEquals(SigningIdentityKeyStorage.EncryptedDatabase, options.recommended.storage)
            val created = assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.create(options.recommended)).identity
            assertNull(created.did)
            assertFalse(created.publicJwk.contains("\"d\""))
            assertEquals(created.keyId, fixture.queries.selectActiveIdentity("default").executeAsOne().key_id)
            assertEquals(created, assertIs<SigningIdentityState.Active>(fixture.reopen().signingIdentity.state()).identity)
            assertIs<SigningIdentityOperationResult.Failed>(fixture.wallet.signingIdentity.create(options.recommended))
        }
    }

    @Test fun `reopen rejects a changed active association or a DID belonging to another key`() = runTest {
        Fixture().use { fixture ->
            val identity = assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.initialize()).identity
            val other = LegacyRecoveryDerivation.derive(ByteArray(32), "other").toPublicJwk(identitySpec)
            val did = "did:jwk:" + recoveryBase64.encode(other.data.toByteArray())
            fixture.queries.setActiveIdentity("default", identity.id, identity.keyId, did)
            assertIs<SigningIdentityState.Unavailable>(fixture.reopen().signingIdentity.state())
            val journal = SigningIdentityJournal("default", fixture.queries)
            journal.write(requireNotNull(journal.read()).copy(identity = identity.copy(did = did)))
            assertIs<SigningIdentityState.Unavailable>(fixture.reopen().signingIdentity.state())
        }
    }

    @Test fun `backup failure remains pending across restart and retry activates the original identity`() = runTest {
        Fixture().use { fixture ->
            fixture.provider.failStore = true
            val option = assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            val pending = assertIs<SigningIdentityOperationResult.Pending>(fixture.wallet.signingIdentity.create(option))
            assertNull(fixture.queries.selectActiveIdentity("default").executeAsOneOrNull())
            assertNull(SqlDelightKeyStore(NoNative, fixture.queries, "default").getDefaultCrypto2Key())
            val restarted = fixture.reopen()
            assertEquals(pending.identityId, assertIs<SigningIdentityState.Pending>(restarted.signingIdentity.state()).identityId)
            fixture.provider.failStore = false
            val active = assertIs<SigningIdentityOperationResult.Active>(restarted.signingIdentity.resumePending(pending.identityId))
            assertEquals(pending.identityId, active.identity.id)
            assertEquals(1, fixture.queries.selectAll().executeAsList().size)
            assertEquals(RecoveryReceipt.AcceptedLocally, assertIs<SigningIdentityRecoveryState.Submitted>(active.identity.recovery).receipt)
        }
    }

    @Test fun `key-only recovery preserves the key without adding a DID even when creation opts in`() = runTest {
        Fixture().use { original ->
            val option = assertIs<SigningIdentityCreationOptions.Available>(original.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            val expected = assertIs<SigningIdentityOperationResult.Active>(original.wallet.signingIdentity.create(option)).identity
            val config = SigningIdentityConfiguration(recoveryProviders = listOf(original.provider),
                authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None), enableHolderDid = true)
            Fixture(config, original.provider).use { destination ->
                val candidate = destination.wallet.signingIdentity.discoverRecovery().candidates.single()
                val restore = destination.wallet.signingIdentity.restorationOptions(candidate).single()
                val restored = assertIs<SigningIdentityOperationResult.Active>(destination.wallet.signingIdentity.restore(restore)).identity
                assertNull(restore.did)
                assertEquals(expected.keyId, restore.keyId)
                assertNull(restored.did)
                assertTrue(destination.queries.selectAllDids().executeAsList().isEmpty())
                assertEquals(restored, assertIs<SigningIdentityOperationResult.Active>(destination.reopen().signingIdentity.initialize()).identity)
                assertEquals(expected.publicJwk, restored.publicJwk)
                assertEquals(expected.keyId, restored.keyId)
                assertEquals(expected.id, restored.id)
            }
        }
    }

    @Test fun `options cannot cross wallet instances and provider changes invalidate creation`() = runTest {
        Fixture().use { fixture ->
            val option = assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            assertEquals(SigningIdentityFailure.StaleOption, assertIs<SigningIdentityOperationResult.Failed>(fixture.reopen().signingIdentity.create(option)).reason)
            fixture.provider.available = false
            assertEquals(SigningIdentityFailure.ProviderUnavailable, assertIs<SigningIdentityOperationResult.Failed>(fixture.wallet.signingIdentity.create(option)).reason)
            assertTrue(fixture.queries.selectAll().executeAsList().isEmpty())
        }
    }

    @Test fun `device-bound host policy prevents enabling backup for exportable software keys`() = runTest {
        Fixture(configuration = SigningIdentityConfiguration(authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None),
            policy = SigningIdentityKeyPolicy.BackupAndCustodyDisabled)).use { fixture ->
            val option = assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions()).recommended
            val created = assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.create(option)).identity
            assertTrue(fixture.wallet.signingIdentity.backupOptions(created.id).isEmpty())
            assertIs<SigningIdentityCreationOptions.Unavailable>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable))
        }
    }

    @Test fun `enabling backup for an existing software identity exports its original private key`() = runTest {
        Fixture().use { fixture ->
            val created = assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.create(
                assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions()).recommended)).identity
            val result = assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.backup(
                fixture.wallet.signingIdentity.backupOptions(created.id).single()))
            assertEquals(created.did, result.identity.did)
            val record = recordJson.decodeFromString<RecoveryRecord>(fixture.provider.records.values.single().decodeToString())
            assertIs<RecoverySecret.Exported>(record.secret)
            Fixture(provider = fixture.provider).use { destination ->
                val option = destination.wallet.signingIdentity.restorationOptions(destination.wallet.signingIdentity.discoverRecovery().candidates.single()).single()
                assertEquals(created.publicJwk, assertIs<SigningIdentityOperationResult.Active>(destination.wallet.signingIdentity.restore(option)).identity.publicJwk)
            }
        }
    }

    @Test fun `corrupted or changed recovery record cannot create a destination key`() = runTest {
        Fixture().use { original ->
            val created = assertIs<SigningIdentityOperationResult.Active>(original.wallet.signingIdentity.create(
                assertIs<SigningIdentityCreationOptions.Available>(original.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended)).identity
            Fixture(provider = original.provider).use { destination ->
                val candidate = destination.wallet.signingIdentity.discoverRecovery().candidates.single()
                val option = destination.wallet.signingIdentity.restorationOptions(candidate).single()
                original.provider.records[created.id] = "{}".encodeToByteArray()
                assertEquals(SigningIdentityFailure.InvalidRecoveryRecord, assertFailsWith<SigningIdentityException> { destination.wallet.signingIdentity.restorationOptions(candidate) }.reason)
                assertEquals(SigningIdentityFailure.StaleOption, assertIs<SigningIdentityOperationResult.Failed>(destination.wallet.signingIdentity.restore(option)).reason)
                assertTrue(destination.queries.selectAll().executeAsList().isEmpty())
            }
        }
    }

    @Test fun `local recovery retention and provider deletion have separate effects`() = runTest {
        val provider = MemoryRecovery()
        Fixture(SigningIdentityConfiguration(recoveryProviders = listOf(provider),
            authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None),
            localRecoveryMaterial = LocalRecoveryMaterialRetention.DiscardAfterConfirmation), provider).use { fixture ->
            val option = assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            val created = assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.create(option)).identity
            val record = recordJson.decodeFromString<IdentityRecord>(fixture.queries.selectIdentityRecord("default").executeAsOne().payload)
            assertNull(record.recovery)
            assertEquals(1, provider.records.size)
            val originalRecovery = provider.records.getValue(created.id).copyOf()
            assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.backup(
                fixture.wallet.signingIdentity.backupOptions(created.id).single()))
            assertContentEquals(originalRecovery, provider.records.getValue(created.id))
            assertEquals(RecoveryReceipt.ConfirmedByProvider, fixture.wallet.signingIdentity.deleteRecovery(
                fixture.wallet.signingIdentity.discoverRecovery().candidates.single()))
            assertTrue(provider.records.isEmpty())
            val active = assertIs<SigningIdentityState.Active>(fixture.wallet.signingIdentity.state()).identity
            assertEquals(created.keyId, active.keyId)
            assertIs<SigningIdentityRecoveryState.RemovalRequested>(active.recovery)
            assertNotNull(SqlDelightKeyStore(NoNative, fixture.queries, "default").getDefaultKeyMaterial())
        }
    }

    @Test fun `missing identity association cannot silently replace an existing key`() = runTest {
        Fixture().use { fixture ->
            val created = assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.initialize()).identity
            fixture.queries.deleteIdentityRecord("default")
            assertEquals(SigningIdentityFailure.KeyUnavailable, assertIs<SigningIdentityState.Unavailable>(fixture.wallet.signingIdentity.state()).reason)
            assertIs<SigningIdentityOperationResult.Failed>(fixture.wallet.signingIdentity.initialize())
            assertEquals(created.keyId, fixture.queries.selectAll().executeAsList().single().key_id)
        }
    }

    @Test fun `pending default cannot be resolved by issuance key material path`() = runTest {
        Fixture().use { fixture ->
            fixture.provider.failStore = true
            val option = assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            assertIs<SigningIdentityOperationResult.Pending>(fixture.wallet.signingIdentity.create(option))
            assertNull(SqlDelightKeyStore(NoNative, fixture.queries, "default").getDefaultKeyMaterial())
        }
    }

    @Test fun `default initialization never selects a weaker authorization alternative`() = runTest {
        Fixture(SigningIdentityConfiguration(alternativeAuthorizations = listOf(KeyUseAuthorizationPolicy.None))).use { fixture ->
            assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions())
            assertEquals(SigningIdentityFailure.UnsupportedPolicy, assertIs<SigningIdentityOperationResult.Failed>(fixture.wallet.signingIdentity.initialize()).reason)
            assertTrue(fixture.queries.selectAll().executeAsList().isEmpty())
        }
    }

    @Test fun `cancel pending setup cleans local material and permits a new explicit attempt`() = runTest {
        Fixture().use { fixture ->
            fixture.provider.failStore = true
            val option = assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            val pending = assertIs<SigningIdentityOperationResult.Pending>(fixture.wallet.signingIdentity.create(option))
            assertEquals(IdentityBackupReference(fixture.provider.id, pending.identityId),
                fixture.wallet.signingIdentity.cancelPending(pending.identityId))
            assertNull(fixture.wallet.signingIdentity.cancelPending(pending.identityId))
            assertEquals(SigningIdentityState.Absent, fixture.wallet.signingIdentity.state())
            assertTrue(fixture.queries.selectAll().executeAsList().isEmpty())
        }
    }

    @Test fun `wrong record identifier private public metadata and wrong derivation are rejected before native import`() = runTest {
        Fixture().use { source ->
            val identity = assertIs<SigningIdentityOperationResult.Active>(source.wallet.signingIdentity.create(
                assertIs<SigningIdentityCreationOptions.Available>(source.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended)).identity
            val original = recordJson.decodeFromString<RecoveryRecord>(source.provider.records.getValue(identity.id).decodeToString())
            assertIs<RecoverySecret.Exported>(original.secret)
            val other = LegacyRecoveryDerivation.derive(ByteArray(32), "other").toPublicJwk(identitySpec)
            val invalid = listOf(
                original.copy(did = "did:jwk:" + recoveryBase64.encode(other.data.toByteArray())),
                original.copy(identityId = "different-record"),
                original.copy(publicJwk = original.publicJwk.dropLast(1) + ",\"d\":\"secret\"}"),
                original.copy(secret = RecoverySecret.Derived(recoveryBase64.encode(ByteArray(32)), "different-domain")),
                original.copy(format = "unknown-format"),
                original.copy(version = 3),
            )
            Fixture(provider = source.provider).use { destination ->
                val candidate = destination.wallet.signingIdentity.discoverRecovery().candidates.single()
                for (record in invalid) {
                    source.provider.records[identity.id] = record.encode()
                    assertEquals(SigningIdentityFailure.InvalidRecoveryRecord, assertFailsWith<SigningIdentityException> { destination.wallet.signingIdentity.restorationOptions(candidate) }.reason)
                    assertTrue(destination.queries.selectAll().executeAsList().isEmpty())
                }
            }
        }
    }

    @Test fun `provider acknowledgement without exact readback never activates an identity`() = runTest {
        Fixture().use { fixture ->
            fixture.provider.corruptReadback = true
            val result = fixture.wallet.signingIdentity.create(
                assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended)
            val pending = assertIs<SigningIdentityOperationResult.Pending>(result)
            assertEquals(SigningIdentityFailure.ProviderConflict, assertIs<SigningIdentityPendingAction.RetryBackup>(pending.action).reason)
            assertNull(fixture.queries.selectActiveIdentity("default").executeAsOneOrNull())
            fixture.provider.corruptReadback = false
            assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.resumePending(pending.identityId))
        }
    }

    @Test fun `pending setup must not activate after its local key disappears`() = runTest {
        Fixture().use { f ->
            f.provider.failStore = true
            val option = assertIs<SigningIdentityCreationOptions.Available>(f.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            val pending = assertIs<SigningIdentityOperationResult.Pending>(f.wallet.signingIdentity.create(option))
            val keyId = f.queries.selectAll().executeAsList().single().key_id
            assertTrue(SqlDelightKeyStore(NoNative, f.queries, "default").removeKey(keyId))
            f.provider.failStore = false
            val restarted = f.reopen()
            val result = restarted.signingIdentity.resumePending(pending.identityId)
            assertFalse(result is SigningIdentityOperationResult.Active, "Activated missing key: $result; actual state=${restarted.signingIdentity.state()}")
        }
    }
    @Test fun `pending setup must respect newly configured device-bound policy before upload`() = runTest {
        Fixture().use { f ->
            f.provider.failStore = true
            val option = assertIs<SigningIdentityCreationOptions.Available>(f.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            val pending = assertIs<SigningIdentityOperationResult.Pending>(f.wallet.signingIdentity.create(option))
            f.provider.failStore = false
            val restarted = f.reopen(SigningIdentityConfiguration(recoveryProviders = listOf(f.provider),
                authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None), policy = SigningIdentityKeyPolicy.BackupAndCustodyDisabled))
            restarted.signingIdentity.resumePending(pending.identityId)
            assertTrue(f.provider.records.isEmpty(), "Uploaded a secret after the host prohibited backup")
        }
    }
    @Test fun `local only providers stay readable but cannot receive a backup requiring confirmation`() = runTest {
        val provider = MemoryRecovery()
        val config = SigningIdentityConfiguration(
            recoveryProviders = listOf(provider),
            authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None),
            recoveryConfirmation = RecoveryConfirmation.ProviderConfirmation,
        )
        Fixture(config, provider).use { fixture ->
            val manager = fixture.wallet.signingIdentity
            val available = assertIs<RecoveryAvailability.Available>(manager.recoveryProviderStatuses().single().availability)
            assertEquals(RecoveryConfirmation.LocalAcceptance, available.maximumConfirmation)
            assertIs<SigningIdentityCreationOptions.Unavailable>(manager.creationOptions(SigningIdentityIntent.Recoverable))
            val identity = assertIs<SigningIdentityOperationResult.Active>(manager.initialize()).identity
            assertTrue(manager.backupOptions(identity.id).isEmpty())
            assertTrue(provider.records.isEmpty())
        }
    }

    @Test fun `required provider confirmation survives restart and retains recovery until confirmed`() = runTest {
        val provider = MemoryRecovery().apply { maximumConfirmation = RecoveryConfirmation.ProviderConfirmation }
        val configuration = SigningIdentityConfiguration(recoveryProviders = listOf(provider),
            authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None),
            recoveryConfirmation = RecoveryConfirmation.ProviderConfirmation,
            localRecoveryMaterial = LocalRecoveryMaterialRetention.DiscardAfterConfirmation)
        Fixture(configuration, provider).use { fixture ->
            val option = assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            val pending = assertIs<SigningIdentityOperationResult.Pending>(fixture.wallet.signingIdentity.create(option))
            assertNull(fixture.queries.selectActiveIdentity("default").executeAsOneOrNull())
            val restarted = fixture.reopen(configuration.copy(recoveryConfirmation = RecoveryConfirmation.LocalAcceptance))
            assertIs<SigningIdentityOperationResult.Pending>(restarted.signingIdentity.resumePending(pending.identityId))
            provider.receipt = RecoveryReceipt.ConfirmedByProvider
            val active = assertIs<SigningIdentityOperationResult.Active>(restarted.signingIdentity.resumePending(pending.identityId))
            assertEquals(pending.identityId, active.identity.id)
            assertEquals(RecoveryReceipt.ConfirmedByProvider, assertIs<SigningIdentityRecoveryState.Submitted>(active.identity.recovery).receipt)
            provider.receipt = RecoveryReceipt.AcceptedLocally
            val backup = restarted.signingIdentity.backupOptions(active.identity.id).single()
            assertIs<SigningIdentityOperationResult.Failed>(restarted.signingIdentity.backup(backup))
        }
    }

    @Test fun `restore activates without uploading and retains recovery until the stronger minimum is met`() = runTest {
        for (strictAtSource in listOf(true, false)) {
            val source = MemoryRecovery("source").apply {
                if (strictAtSource) maximumConfirmation = RecoveryConfirmation.ProviderConfirmation
            }
            val target = MemoryRecovery("target").apply { maximumConfirmation = RecoveryConfirmation.ProviderConfirmation }
            val config = SigningIdentityConfiguration(
                recoveryProviders = listOf(source),
                authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None),
                recoveryConfirmation = if (strictAtSource) RecoveryConfirmation.ProviderConfirmation else RecoveryConfirmation.LocalAcceptance,
                localRecoveryMaterial = LocalRecoveryMaterialRetention.DiscardAfterConfirmation,
            )
            Fixture(config, source).use { fixture ->
                val manager = fixture.wallet.signingIdentity
                val option = assertIs<SigningIdentityCreationOptions.Available>(
                    manager.creationOptions(SigningIdentityIntent.Recoverable)
                ).recommended
                val setup = manager.create(option)
                if (strictAtSource) manager.cancelPending(assertIs<SigningIdentityOperationResult.Pending>(setup).identityId)
                else assertIs<SigningIdentityOperationResult.Active>(setup)

                val destination = config.copy(
                    recoveryProviders = listOf(source, target),
                    recoveryConfirmation = if (strictAtSource) RecoveryConfirmation.LocalAcceptance else RecoveryConfirmation.ProviderConfirmation,
                )
                // Reuse the cancelled installation in the first case. In the second, restore on a fresh one.
                val fresh = if (strictAtSource) null else Fixture(destination, source)
                try {
                    val store = fresh ?: fixture
                    fun saved() = recordJson.decodeFromString<IdentityRecord>(store.queries.selectIdentityRecord("default").executeAsOne().payload)
                    source.maximumConfirmation = RecoveryConfirmation.LocalAcceptance
                    var uploads = 0
                    source.afterStore = { uploads++ }
                    val restoring = store.reopen(destination).signingIdentity
                    val candidate = restoring.discoverRecovery().candidates.single()
                    val result = restoring.restore(restoring.restorationOptions(candidate).single())
                    val restored = assertIs<SigningIdentityOperationResult.Active>(result).identity
                    assertIs<SigningIdentityRecoveryState.Recovered>(restored.recovery)
                    assertEquals(0, uploads)
                    assertTrue(target.records.isEmpty())
                    assertNotNull(saved().recovery)

                    val reopened = store.reopen(destination.copy(recoveryConfirmation = RecoveryConfirmation.LocalAcceptance)).signingIdentity
                    assertEquals(restored, assertIs<SigningIdentityState.Active>(reopened.state()).identity)
                    val backup = reopened.backupOptions(restored.id).single()
                    assertEquals(target.id, backup.providerId)
                    val waiting = assertIs<SigningIdentityOperationResult.Failed>(reopened.backup(backup))
                    assertEquals(SigningIdentityFailure.ProviderConfirmationPending, waiting.reason)
                    assertNotNull(saved().recovery)
                    target.receipt = RecoveryReceipt.ConfirmedByProvider
                    val confirmed = assertIs<SigningIdentityOperationResult.Active>(reopened.backup(backup)).identity
                    assertEquals(target.receipt, assertIs<SigningIdentityRecoveryState.Submitted>(confirmed.recovery).receipt)
                    assertNull(saved().recovery)
                    val copy = recordJson.decodeFromString<RecoveryRecord>(target.records.getValue(restored.id).decodeToString())
                    assertEquals(RecoveryConfirmation.ProviderConfirmation, copy.constraints.confirmation)

                    // A return to the original destination must use its original bytes, even if
                    // this installation now needs a stronger receipt before discarding its copy.
                    source.maximumConfirmation = RecoveryConfirmation.ProviderConfirmation
                    source.receipt = RecoveryReceipt.ConfirmedByProvider
                    val originalBytes = source.records.getValue(restored.id).copyOf()
                    val again = reopened.backupOptions(restored.id).single { it.providerId == source.id }
                    assertIs<SigningIdentityOperationResult.Active>(reopened.backup(again))
                    assertContentEquals(originalBytes, source.records.getValue(restored.id))
                } finally {
                    fresh?.close()
                }
            }
        }
    }

    @Test fun `restoration preserves recorded minimums instead of weakening them to destination defaults`() = runTest {
        Fixture().use { source ->
            val option = assertIs<SigningIdentityCreationOptions.Available>(source.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            val original = assertIs<SigningIdentityOperationResult.Active>(source.wallet.signingIdentity.create(option)).identity
            val bytes = source.provider.records.getValue(original.id)
            val record = recordJson.decodeFromString<RecoveryRecord>(bytes.decodeToString())
            assertEquals(SigningIdentityKeyStorage.EncryptedDatabase, record.constraints.storage)
            assertEquals(KeyUseAuthorizationPolicy.None, record.constraints.authorization)
            for (restricted in listOf(
                record.constraints.copy(storage = SigningIdentityKeyStorage.HardwareBacked),
                record.constraints.copy(authorization = KeyUseAuthorizationPolicy.BiometricCurrentSet),
            )) {
                source.provider.records[original.id] = record.copy(constraints = restricted).encode()
                Fixture(provider = source.provider).use { destination ->
                    val candidate = destination.wallet.signingIdentity.discoverRecovery().candidates.single()
                    assertEquals(SigningIdentityFailure.UnsupportedPolicy, assertFailsWith<SigningIdentityException> { destination.wallet.signingIdentity.restorationOptions(candidate) }.reason)
                    assertTrue(destination.queries.selectAll().executeAsList().isEmpty())
                }
            }
        }
    }

    @Test fun `provider failures remain actionable after restarting pending setup`() = runTest {
        val cases = mapOf(
            IdentityProviderFailure.TemporarilyUnavailable to SigningIdentityFailure.ProviderUnavailable,
            IdentityProviderFailure.InteractionRequired to SigningIdentityFailure.ProviderInteractionRequired,
            IdentityProviderFailure.Rejected to SigningIdentityFailure.ProviderRejected,
            IdentityProviderFailure.Conflict to SigningIdentityFailure.ProviderConflict,
            IdentityProviderFailure.ConfirmationPending to SigningIdentityFailure.ProviderConfirmationPending,
        )
        for ((cause, expected) in cases) Fixture().use { fixture ->
            fixture.provider.failure = cause
            val option = assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            val pending = assertIs<SigningIdentityOperationResult.Pending>(fixture.wallet.signingIdentity.create(option))
            assertEquals(expected, assertIs<SigningIdentityPendingAction.RetryBackup>(pending.action).reason)
            val restarted = assertIs<SigningIdentityState.Pending>(fixture.reopen().signingIdentity.state())
            assertEquals(expected, assertIs<SigningIdentityPendingAction.RetryBackup>(restarted.action).reason)
            assertNull(fixture.queries.selectActiveIdentity("default").executeAsOneOrNull())
            fixture.provider.failure = null
            assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.resumePending(pending.identityId))
        }
    }

    @Test fun `same labels select exact destinations and interrupted copies remain visible after restart`() = runTest {
        val first = MemoryRecovery("first")
        val second = MemoryRecovery("second")
        val unused = MemoryCustodian("tenant-one")
        val selected = MemoryCustodian("tenant-two")
        val config = SigningIdentityConfiguration(recoveryProviders = listOf(first, second), keyCustodians = listOf(unused, selected),
            authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None))
        Fixture(config).use { fixture ->
            val manager = fixture.wallet.signingIdentity
            val options = assertIs<SigningIdentityCreationOptions.Available>(manager.creationOptions(SigningIdentityIntent.Recoverable))
            val choice = (listOf(options.recommended) + options.alternatives).single { it.providerId == second.id }
            assertEquals(options.recommended.recoveryProviderName, choice.recoveryProviderName)
            assertTrue(first.records.isEmpty() && second.records.isEmpty())
            val original = assertIs<SigningIdentityOperationResult.Active>(manager.create(choice)).identity
            assertTrue(first.records.isEmpty())
            assertTrue(original.id in second.records)

            val backup = manager.backupOptions(original.id).single { it.providerId == first.id }
            first.cancelDuringAvailability = true
            val cancelled = async { manager.backup(backup) }
            cancelled.join()
            assertTrue(cancelled.isCancelled)
            assertTrue(first.records.isEmpty())
            assertEquals(original, assertIs<SigningIdentityState.Active>(manager.state()).identity)

            first.cancelDuringAvailability = false
            first.cancelAfterStore = true
            assertFailsWith<CancellationException> { manager.backup(backup) }
            assertTrue(original.id in first.records)
            val restarted = fixture.reopen().signingIdentity
            val uncertain = assertIs<SigningIdentityState.Active>(restarted.state()).identity
            assertEquals(IdentityBackupReference(first.id, original.id),
                assertIs<SigningIdentityRecoveryState.SubmissionUncertain>(uncertain.recovery).reference)
            assertEquals(original.recovery, uncertain.earlierRecovery.single())
            first.cancelAfterStore = false
            val retry = restarted.backupOptions(original.id).single { it.providerId == first.id }
            assertIs<SigningIdentityOperationResult.Active>(restarted.backup(retry))
            val older = restarted.discoverRecovery().candidates.single { it.reference.providerId == second.id }
            restarted.deleteRecovery(older)
            assertTrue(second.records.isEmpty())
            assertTrue(original.id in first.records)

            val custody = restarted.custodyOptions(original.id).single { it.custodianId == selected.id }
            assertEquals(0, selected.imports)
            selected.interrupt = true
            assertFailsWith<CancellationException> { restarted.copyToCustody(custody) }
            assertEquals(0, unused.imports)
            assertEquals(1, selected.imports)
            val reopened = fixture.reopen().signingIdentity
            val missingReply = assertIs<SigningIdentityState.Active>(reopened.state()).identity
            assertEquals(original.publicJwk, missingReply.publicJwk)
            assertEquals(listOf(selected.id), missingReply.unverifiedCustodianIds)
            assertTrue(missingReply.custody.isEmpty())
            assertEquals(older.reference, assertIs<SigningIdentityRecoveryState.RemovalRequested>(missingReply.recovery).reference)
            assertEquals(first.id, assertIs<SigningIdentityRecoveryState.Submitted>(missingReply.earlierRecovery.first()).reference.providerId)
            selected.interrupt = false
            val repeated = reopened.custodyOptions(original.id).single { it.custodianId == selected.id }
            val verified = assertIs<SigningIdentityCustodyResult.Imported>(reopened.copyToCustody(repeated))
            val active = assertIs<SigningIdentityState.Active>(manager.state()).identity
            assertTrue(active.unverifiedCustodianIds.isEmpty())
            assertEquals(listOf(verified.reference), active.custody)
            assertEquals("kms/${original.keyId}", verified.reference.keyReference)
        }
    }

    @Test fun `identity choices report enrollment while general preflight checks the requested policy`() = runTest {
        val native = object : PlatformManagedKeyProvider by NoNative {
            override suspend fun preflight(requirements: WalletKeyRequirements) =
                if (requirements.authorizationPolicy == KeyUseAuthorizationPolicy.None)
                    KeyUseAuthorizationSupport.Supported(KeyUseAuthorizationPolicy.None)
                else KeyUseAuthorizationSupport.Unsupported(KeyUseAuthorizationUnsupportedReason.BiometricNotEnrolled)
        }
        val config = SigningIdentityConfiguration(
            policy = SigningIdentityKeyPolicy.HardwareGenerated,
            authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.BiometricCurrentSet),
        )
        Fixture(config, native = native, walletPolicy = KeyUseAuthorizationPolicy.None).use { fixture ->
            assertIs<KeyUseAuthorizationSupport.Supported>(fixture.wallet.keyUseAuthorizationPreflight())
            val manager = fixture.wallet.signingIdentity
            assertEquals(listOf(SigningIdentityFailure.BiometricNotEnrolled),
                assertIs<SigningIdentityCreationOptions.Unavailable>(manager.creationOptions()).reasons)
            assertEquals(SigningIdentityFailure.BiometricNotEnrolled,
                assertIs<SigningIdentityOperationResult.Failed>(manager.initialize()).reason)
            assertEquals(SigningIdentityState.Absent, manager.state())
        }
        val hardwareOnly = config.copy(authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None))
        Fixture(hardwareOnly).use { fixture ->
            val unavailable = assertIs<SigningIdentityCreationOptions.Unavailable>(fixture.wallet.signingIdentity.creationOptions())
            assertEquals(listOf(SigningIdentityFailure.UnsupportedPolicy), unavailable.reasons)
        }
    }

    @Test fun `custody preserves local identity and recovery state and persists one verified reference`() = runTest {
        val custodian = MemoryCustodian()
        Fixture(SigningIdentityConfiguration(keyCustodians = listOf(custodian),
            authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None))).use { fixture ->
            val original = assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.initialize()).identity
            val option = fixture.wallet.signingIdentity.custodyOptions(original.id).single()
            repeat(2) { assertIs<SigningIdentityCustodyResult.Imported>(fixture.wallet.signingIdentity.copyToCustody(option)) }
            val active = assertIs<SigningIdentityState.Active>(fixture.reopen().signingIdentity.state()).identity
            assertEquals(original.did, active.did)
            assertEquals(original.publicJwk, active.publicJwk)
            assertEquals(original.recovery, active.recovery)
            assertEquals(listOf(IdentityCustodyReference(custodian.id, "kms/${original.keyId}")), active.custody)
            assertNotNull(SqlDelightKeyStore(NoNative, fixture.queries, "default").getDefaultKeyMaterial())
            assertEquals(2, custodian.imports)
            assertTrue(custodian.privateJwk!!.contains("\"d\""))
            assertEquals(SigningIdentityFailure.StaleOption,
                assertIs<SigningIdentityCustodyResult.Failed>(fixture.reopen().signingIdentity.copyToCustody(option)).reason)
        }
    }

    @Test fun `custody conflicts never record verified custody and restricted identities never offer export`() = runTest {
        val custodian = MemoryCustodian()
        val config = SigningIdentityConfiguration(keyCustodians = listOf(custodian),
            authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None))
        Fixture(config).use { fixture ->
            val original = assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.initialize()).identity
            Fixture().use { other ->
                custodian.returnedJwk = assertIs<SigningIdentityOperationResult.Active>(other.wallet.signingIdentity.initialize()).identity.publicJwk
            }
            val option = fixture.wallet.signingIdentity.custodyOptions(original.id).single()
            assertEquals(SigningIdentityFailure.ProviderConflict,
                assertIs<SigningIdentityCustodyResult.Failed>(fixture.wallet.signingIdentity.copyToCustody(option)).reason)
            assertTrue(assertIs<SigningIdentityState.Active>(fixture.wallet.signingIdentity.state()).identity.custody.isEmpty())
            val restricted = fixture.reopen(config.copy(policy = SigningIdentityKeyPolicy.BackupAndCustodyDisabled))
            assertTrue(restricted.signingIdentity.custodyOptions(original.id).isEmpty())
        }
        Fixture(config.copy(policy = SigningIdentityKeyPolicy.BackupAndCustodyDisabled)).use { fixture ->
            val original = assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.initialize()).identity
            assertTrue(fixture.wallet.signingIdentity.custodyOptions(original.id).isEmpty())
            assertTrue(fixture.reopen(config).signingIdentity.custodyOptions(original.id).isEmpty())
        }
    }

    @Test fun `issuance restrictions require retained identity policy and reject a different key`() = runTest {
        for (policy in listOf(SigningIdentityKeyPolicy.GeneralPurpose, SigningIdentityKeyPolicy.BackupAndCustodyDisabled)) {
            Fixture(SigningIdentityConfiguration(policy = policy,
                authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None))).use { fixture ->
                val identity = assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.initialize()).identity
                val reopened = fixture.reopen().signingIdentity
                reopened.requireKeyPolicy(identity.keyId, SigningIdentityKeyPolicy.GeneralPurpose)
                if (policy == SigningIdentityKeyPolicy.BackupAndCustodyDisabled) reopened.requireKeyPolicy(identity.keyId, policy)
                else assertFailsWith<IllegalArgumentException> { reopened.requireKeyPolicy(identity.keyId, SigningIdentityKeyPolicy.BackupAndCustodyDisabled) }
                assertFailsWith<IllegalArgumentException> { reopened.requireKeyPolicy(identity.keyId, SigningIdentityKeyPolicy.HardwareGenerated) }
                assertFailsWith<IllegalArgumentException> { reopened.requireKeyPolicy("different", SigningIdentityKeyPolicy.BackupAndCustodyDisabled) }
            }
        }
    }


    @Test fun `restricted issuance checks every holder before either grant and after reopening`() = runTest {
        val requests = mutableListOf<String>()
        var proofKey: JsonObject? = null
        val issuer = "https://issuer.example"
        val http = HttpClient(MockEngine) {
            engine { addHandler { request ->
                val body = when (val path = request.url.encodedPath) {
                    "/.well-known/openid-credential-issuer" -> """{"credential_issuer":"$issuer","credential_endpoint":"$issuer/credential",
                        "deferred_credential_endpoint":"$issuer/deferred","credential_configurations_supported":{"identity":{"format":"dc+sd-jwt",
                        "vct":"identity","cryptographic_binding_methods_supported":["jwk"],"proof_types_supported":{"jwt":{"proof_signing_alg_values_supported":["ES256"]}}}}}"""
                    "/.well-known/oauth-authorization-server" -> """{"issuer":"$issuer","token_endpoint":"$issuer/token","authorization_endpoint":"$issuer/authorize",
                        "response_types_supported":["code"],"authorization_details_types_supported":["openid_credential"]}"""
                    "/token" -> {
                        requests += path
                        """{"access_token":"access","token_type":"Bearer"}"""
                    }
                    "/credential" -> {
                        requests += path
                        val content = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                        val proofs = Json.parseToJsonElement(content).jsonObject.getValue("proofs").jsonObject
                        val jwt = proofs.getValue("jwt").jsonArray.single().jsonPrimitive.content
                        proofKey = CompactJws.decodeUnverified(jwt).protectedHeader.getValue("jwk").jsonObject
                        return@addHandler respond("""{"transaction_id":"pending","interval":5}""", HttpStatusCode.Accepted,
                            headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                    else -> error("Unexpected path $path")
                }
                respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            } }
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
        val policy = SigningIdentityKeyPolicy.BackupAndCustodyDisabled
        val config = SigningIdentityConfiguration(policy = policy,
            authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None))
        Fixture(config, issuanceHttpClient = http).use { fixture ->
            val identity = assertIs<SigningIdentityOperationResult.Active>(fixture.wallet.signingIdentity.initialize()).identity
            val other = fixture.wallet.createIssuanceHolderKeys(1, keyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.None)
            suspend fun review(browser: Boolean): IssuanceSession {
                val grants = if (browser) """{"authorization_code":{}}"""
                    else """{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"once"}}"""
                val input = CredentialOfferInput.InlineJson("""{"credential_issuer":"$issuer","credential_configuration_ids":["identity"],"grants":$grants}""")
                val id = fixture.wallet.startIssuance(IssuanceRequest(input, keyPolicy = policy)).id
                return assertNotNull(fixture.reopen().resumeIssuance(id))
            }
            for (holders in listOf(IssuanceHolders.Existing(other), IssuanceHolders.NewKeys(1))) {
                val selected = listOf(IssuanceCredentialSelection("identity", holders))
                val pre = assertIs<IssuanceSession.PreAuthorized>(review(false))
                val failure = assertIs<WalletIssuanceOutcome.Failed>(pre.accept(credentials = selected, clientId = "wallet"))
                assertEquals(WalletIssuanceErrorCode.INVALID_INPUT, failure.error.code)
                val browser = assertIs<IssuanceSession.AuthorizationCode>(review(true))
                assertFailsWith<IllegalArgumentException> {
                    browser.beginAuthorization(IssuanceClientRegistration("wallet", "wallet://callback"), selected)
                }
                assertTrue(requests.isEmpty())
            }
            val pre = assertIs<IssuanceSession.PreAuthorized>(review(false))
            val outcome = pre.accept(clientId = "wallet")
            assertEquals(listOf("/token", "/credential"), requests)
            assertIs<WalletIssuanceOutcome.Deferred>(outcome, outcome.toString())
            val expected = Json.parseToJsonElement(identity.publicJwk).jsonObject
            for (field in listOf("kty", "crv", "x", "y")) assertEquals(expected.getValue(field), assertNotNull(proofKey)[field])

            val browser = assertIs<IssuanceSession.AuthorizationCode>(review(true))
            val authorization = browser.beginAuthorization(IssuanceClientRegistration("wallet", "wallet://callback"),
                listOf(IssuanceCredentialSelection("identity", IssuanceHolders.Existing(listOf(IssuanceHolderBinding(identity.keyId))))))
            // The signing key remains available, but the current journal no longer supports the restriction.
            val record = recordJson.decodeFromString<IdentityRecord>(fixture.queries.selectIdentityRecord("default").executeAsOne().payload)
            fixture.queries.putIdentityRecord("default", record.phase.name,
                recordJson.encodeToString(record.copy(policy = SigningIdentityKeyPolicy.GeneralPurpose)))
            val callback = "wallet://callback?code=valid&state=${authorization.request.state}&iss=$issuer"
            val blocked = assertIs<WalletIssuanceOutcome.Failed>(fixture.reopen().completeAuthorization(authorization.id, callback))
            assertEquals(WalletIssuanceErrorCode.CRYPTO, blocked.error.code)
            assertEquals(listOf("/token", "/credential"), requests)
        }
        http.close()
    }

    @Test fun `discovery survives one provider list outage`() = runTest {
        val broken = MemoryRecovery("broken").apply { listFailure = IdentityProviderFailure.TemporarilyUnavailable }
        val healthy = MemoryRecovery("healthy")
        healthy.records["recoverable-identity"] = byteArrayOf(1)
        Fixture(SigningIdentityConfiguration(recoveryProviders = listOf(broken, healthy),
            authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None))).use { fixture ->
            val discovery = fixture.wallet.signingIdentity.discoverRecovery()
            assertEquals(listOf("healthy"), discovery.candidates.map { it.reference.providerId })
            assertEquals(listOf(SigningIdentityRecoveryProviderFailure("broken", broken.displayName, SigningIdentityFailure.ProviderUnavailable, "The recovery service could not be reached. Try again.")), discovery.failures)
            broken.availabilityFailure = CancellationException("cancelled")
            assertFailsWith<CancellationException> { fixture.wallet.signingIdentity.discoverRecovery() }
        }
    }

    @Test fun `execution availability errors are safe and do not activate a key`() = runTest {
        Fixture().use { fixture ->
            val manager = fixture.wallet.signingIdentity
            val option = assertIs<SigningIdentityCreationOptions.Available>(manager.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            fixture.provider.availabilityFailure = IllegalStateException("private details")
            assertEquals(SigningIdentityFailure.ProviderUnavailable, assertIs<SigningIdentityOperationResult.Failed>(manager.create(option)).reason)
            assertEquals(SigningIdentityState.Absent, manager.state())
            fixture.provider.availabilityFailure = null
            val identity = assertIs<SigningIdentityOperationResult.Active>(manager.create(option)).identity
            val backup = manager.backupOptions(identity.id).single()
            fixture.provider.availabilityFailure = IllegalStateException("private details")
            assertEquals(SigningIdentityFailure.ProviderUnavailable, assertIs<SigningIdentityOperationResult.Failed>(manager.backup(backup)).reason)
            assertEquals(identity, assertIs<SigningIdentityState.Active>(manager.state()).identity)
        }
    }

    @Test fun `candidate retrieval failures are typed and cancellation propagates`() = runTest {
        Fixture().use { fixture ->
            val manager = fixture.wallet.signingIdentity
            manager.create(assertIs<SigningIdentityCreationOptions.Available>(manager.creationOptions(SigningIdentityIntent.Recoverable)).recommended)
            val candidate = manager.discoverRecovery().candidates.single()
            fixture.provider.retrieveFailure = IdentityProviderFailure.InteractionRequired
            assertEquals(SigningIdentityFailure.ProviderInteractionRequired,
                assertFailsWith<SigningIdentityException> { manager.restorationOptions(candidate) }.reason)
            val other = fixture.reopen().signingIdentity
            assertEquals(SigningIdentityFailure.StaleOption, assertFailsWith<SigningIdentityException> { other.restorationOptions(candidate) }.reason)
            assertEquals(SigningIdentityFailure.StaleOption, assertFailsWith<SigningIdentityException> { other.deleteRecovery(candidate) }.reason)
            fixture.provider.deleteFailure = IdentityProviderException(IdentityProviderFailure.Conflict)
            assertEquals(SigningIdentityFailure.ProviderConflict, assertFailsWith<SigningIdentityException> { manager.deleteRecovery(candidate) }.reason)
            fixture.provider.deleteFailure = IllegalStateException("PRIVATE_DELETE_MARKER")
            val failure = assertFailsWith<SigningIdentityException> { manager.deleteRecovery(candidate) }
            assertEquals(SigningIdentityFailure.ProviderUnavailable, failure.reason)
            assertFalse(failure.stackTraceToString().contains("PRIVATE_DELETE_MARKER"))
            val active = assertIs<SigningIdentityState.Active>(other.state()).identity
            assertNull(assertIs<SigningIdentityRecoveryState.RemovalRequested>(active.recovery).receipt)
            assertIs<SigningIdentityRecoveryState.Submitted>(active.earlierRecovery.first())
            fixture.provider.deleteFailure = CancellationException()
            assertFailsWith<CancellationException> { manager.deleteRecovery(candidate) }
            fixture.provider.retrieveFailure = null
            fixture.provider.cancelRetrieve = true
            assertFailsWith<CancellationException> { manager.restorationOptions(candidate) }
        }
    }

    @Test fun `initialize preserves pending failure after restart`() = runTest {
        Fixture().use { fixture ->
            fixture.provider.failure = IdentityProviderFailure.InteractionRequired
            val option = assertIs<SigningIdentityCreationOptions.Available>(fixture.wallet.signingIdentity.creationOptions(SigningIdentityIntent.Recoverable)).recommended
            val created = assertIs<SigningIdentityOperationResult.Pending>(fixture.wallet.signingIdentity.create(option))
            val reopened = assertIs<SigningIdentityOperationResult.Pending>(fixture.reopen().signingIdentity.initialize())
            for (pending in listOf(created, reopened)) {
                assertEquals(SigningIdentityFailure.ProviderInteractionRequired,
                    assertIs<SigningIdentityPendingAction.RetryBackup>(pending.action).reason)
            }
        }
    }

    @Test fun `legacy derived backups restore and pending retries retain original bytes`() = runTest {
        Fixture().use { source ->
            val id = "legacy-fixture"
            val keyId = "legacy-key"
            val seed = ByteArray(32) { it.toByte() }
            val material = LegacyRecoveryDerivation.derive(seed, id)
            val publicJwk = material.toPublicJwk(identitySpec).data.toByteArray().decodeToString()
            val did = "did:jwk:" + recoveryBase64.encode(publicJwk.encodeToByteArray())
            val reference = IdentityBackupReference(source.provider.id, id)
            val recovery = RecoveryRecord(identityId = id, keyId = keyId, did = did, publicJwk = publicJwk,
                secret = RecoverySecret.Derived(recoveryBase64.encode(seed), id),
                constraints = RecoveryConstraints(SigningIdentityKeyStorage.EncryptedDatabase, KeyUseAuthorizationPolicy.None, RecoveryConfirmation.LocalAcceptance))
            val identity = SigningIdentity(id, keyId, did, publicJwk, SigningIdentityKeyStorage.EncryptedDatabase,
                KeyUseAuthorizationPolicy.None, PlatformKeyFacts(KeyOrigin.IMPORTED, KeySecurityLevel.SOFTWARE, KeyProtectionLevel.SOFTWARE))
            val pending = IdentityRecord(id = id, keyId = keyId, phase = IdentityPhase.AwaitingBackup,
                storage = identity.storage, requirements = WalletKeyRequirements(identitySpec, identityUsages),
                policy = SigningIdentityKeyPolicy.GeneralPurpose, identity = identity, recovery = recovery,
                backup = reference, recoveryAvailability = source.provider.availability() as RecoveryAvailability.Available)
            val originalBytes = recovery.encode()
            source.provider.records[id] = originalBytes.copyOf()
            source.queries.insert(keyId, 0, StoredKeyCodec.encodeToString(
                StoredKey.Software(StoredKey.CURRENT_VERSION, KeyId(keyId), identitySpec, identityUsages, material)))
            source.queries.insertDid(did, "{}")
            source.queries.putIdentityRecord("default", pending.phase.name, recordJson.encodeToString(pending))
            assertEquals(did, assertIs<SigningIdentityOperationResult.Active>(source.reopen().signingIdentity.resumePending(id)).identity.did)
            assertContentEquals(originalBytes, source.provider.records.getValue(id))
            Fixture(provider = source.provider).use { destination ->
                val manager = destination.wallet.signingIdentity
                val option = manager.restorationOptions(manager.discoverRecovery().candidates.single()).single()
                val restored = assertIs<SigningIdentityOperationResult.Active>(manager.restore(option)).identity
                assertEquals(did, restored.did)
                assertEquals(publicJwk, restored.publicJwk)
                assertEquals(keyId, restored.keyId)
            }
        }
    }

    @Test fun `only missing or permanently invalidated native material permits repair`() = runTest {
        for (outcome in NativeFixture.Outcome.entries) {
            val native = NativeFixture()
            val provider = MemoryRecovery()
            val custodian = MemoryCustodian()
            val config = SigningIdentityConfiguration(recoveryProviders = listOf(provider), keyCustodians = listOf(custodian),
                authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None))
            Fixture(config, provider, native = native).use { fixture ->
                val manager = fixture.wallet.signingIdentity
                val choices = assertIs<SigningIdentityCreationOptions.Available>(manager.creationOptions(SigningIdentityIntent.Recoverable))
                val selected = (listOf(choices.recommended) + choices.alternatives).single { it.storage == SigningIdentityKeyStorage.NativeStorage }
                val original = assertIs<SigningIdentityOperationResult.Active>(manager.create(selected)).identity
                assertIs<RecoverySecret.Exported>(recordJson.decodeFromString<RecoveryRecord>(fixture.provider.records.getValue(original.id).decodeToString()).secret)
                assertEquals(1, fixture.queries.selectAll().executeAsList().size, "Native creation must not retain an operational software key")
                val restore = manager.restorationOptions(manager.discoverRecovery().candidates.single()).single { it.storage == selected.storage }
                val imported = assertIs<SigningIdentityCustodyResult.Imported>(manager.copyToCustody(manager.custodyOptions(original.id).single()))
                native.outcome = outcome
                val result = manager.restore(restore)
                if (outcome == NativeFixture.Outcome.Missing || outcome == NativeFixture.Outcome.Invalidated) {
                    assertEquals(original.publicJwk, assertIs<SigningIdentityOperationResult.Active>(result).identity.publicJwk)
                    assertEquals(2, native.imports)
                    val repaired = assertIs<SigningIdentityState.Active>(fixture.reopen().signingIdentity.state()).identity
                    assertEquals(listOf(imported.reference), repaired.custody)
                    assertEquals(original.recovery, repaired.earlierRecovery.single())
                    assertEquals(1, custodian.imports)
                } else {
                    assertIs<SigningIdentityOperationResult.Failed>(result)
                    assertEquals(1, native.imports)
                }
            }
        }
    }

    @Test fun `erasure removes unreadable and healthy DID documents together`() = runTest {
        Fixture().use { fixture ->
            fixture.queries.insertDid("did:example:healthy", "{}")
            fixture.queries.insertDid("did:example:broken", "{")
            fixture.wallet.deleteLocalData()
            assertTrue(fixture.queries.selectAllDids().executeAsList().isEmpty())
        }
    }

    @Test fun `erasure removes a native key created before its descriptor could be saved`() = runTest {
        val native = NativeFixture()
        Fixture(native = native).use { fixture ->
            val manager = fixture.wallet.signingIdentity
            val options = assertIs<SigningIdentityCreationOptions.Available>(manager.creationOptions(SigningIdentityIntent.Recoverable))
            val option = (listOf(options.recommended) + options.alternatives).single { it.storage == SigningIdentityKeyStorage.NativeStorage }
            assertIs<SigningIdentityOperationResult.Active>(manager.create(option))
            // Reproduce a stop between platform import and persisting the key descriptor.
            val active = recordJson.decodeFromString<IdentityRecord>(fixture.queries.selectIdentityRecord("default").executeAsOne().payload)
            val preparing = active.copy(phase = IdentityPhase.Preparing, identity = null, recovery = null)
            fixture.queries.deleteByKeyId(active.keyId)
            fixture.queries.putIdentityRecord("default", preparing.phase.name, recordJson.encodeToString(preparing))
            assertTrue(native.contains(preparing.nativeAlias))
            fixture.wallet.deleteLocalData()
            assertFalse(native.contains(preparing.nativeAlias))
        }
    }

    @Test fun `failed native repair rolls back the original journal and descriptor atomically`() = runTest {
        val native = NativeFixture()
        Fixture(native = native).use { fixture ->
            val manager = fixture.wallet.signingIdentity
            val choices = assertIs<SigningIdentityCreationOptions.Available>(manager.creationOptions(SigningIdentityIntent.Recoverable))
            val selected = (listOf(choices.recommended) + choices.alternatives).single { it.storage == SigningIdentityKeyStorage.NativeStorage }
            val identity = assertIs<SigningIdentityOperationResult.Active>(manager.create(selected)).identity
            val originalRecord = fixture.queries.selectIdentityRecord("default").executeAsOne().payload
            val originalKey = fixture.queries.selectByKeyId(identity.keyId).executeAsOne().stored_key
            val restore = manager.restorationOptions(manager.discoverRecovery().candidates.single()).single { it.storage == selected.storage }
            native.outcome = NativeFixture.Outcome.Invalidated
            native.failImport = true
            assertIs<SigningIdentityOperationResult.Failed>(manager.restore(restore))
            assertEquals(originalRecord, fixture.queries.selectIdentityRecord("default").executeAsOne().payload)
            assertEquals(originalKey, fixture.queries.selectByKeyId(identity.keyId).executeAsOne().stored_key)
            assertEquals(identity.id, fixture.queries.selectActiveIdentity("default").executeAsOne().identity_id)
            native.failImport = false
            assertEquals(identity.publicJwk, assertIs<SigningIdentityOperationResult.Active>(manager.restore(restore)).identity.publicJwk)
        }
    }

    @Test fun `malformed journal phases and nested rollback predecessors cannot be adopted`() = runTest {
        Fixture(native = NativeFixture()).use { fixture ->
            val manager = fixture.wallet.signingIdentity
            val choices = assertIs<SigningIdentityCreationOptions.Available>(manager.creationOptions(SigningIdentityIntent.Recoverable))
            manager.create((listOf(choices.recommended) + choices.alternatives).single { it.storage == SigningIdentityKeyStorage.NativeStorage })
            val original = fixture.queries.selectIdentityRecord("default").executeAsOne()
            val record = recordJson.decodeFromString<IdentityRecord>(original.payload)
            assertFailsWith<IllegalArgumentException> { record.copy(identity = null) }
            assertFailsWith<IllegalArgumentException> { record.copy(phase = IdentityPhase.AwaitingBackup, recovery = null) }
            assertFailsWith<IllegalArgumentException> { record.copy(phase = IdentityPhase.AwaitingBackup, backup = null) }
            assertFailsWith<IllegalArgumentException> { record.copy(phase = IdentityPhase.AwaitingBackup, recoveryAvailability = null) }
            val key = StoredKeyCodec.decodeFromString(fixture.queries.selectByKeyId(record.keyId).executeAsOne().stored_key) as StoredKey.Managed
            val preparation = record.copy(phase = IdentityPhase.Preparing, previous = record, previousKey = key)
            assertFailsWith<IllegalArgumentException> { preparation.copy(previous = preparation) }
            fixture.queries.putIdentityRecord("default", IdentityPhase.Preparing.name, original.payload)
            assertFailsWith<IllegalArgumentException> { fixture.reopen().signingIdentity.state() }
            assertNull(fixture.queries.selectActiveIdentity("default").executeAsOneOrNull())
        }
    }

    private class NativeFixture : PlatformManagedKeyProvider {
        enum class Outcome { Available, Missing, Invalidated, TemporarilyUnavailable }
        var outcome = Outcome.Available
        var failImport = false
        var imports = 0
        private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        private val handles = mutableMapOf<String, ManagedKey>()
        fun contains(alias: String) = alias in handles
        override suspend fun preflight(requirements: WalletKeyRequirements): KeyUseAuthorizationSupport =
            if (requirements.authorizationPolicy == KeyUseAuthorizationPolicy.None && requirements.protection == WalletKeyProtection.NativeStorage)
                KeyUseAuthorizationSupport.Supported(KeyUseAuthorizationPolicy.None)
            else KeyUseAuthorizationSupport.Unsupported(KeyUseAuthorizationUnsupportedReason.UnsupportedCombination)
        override fun supportsPrivateKeyImport(requirements: WalletKeyRequirements) = requirements.protection == WalletKeyProtection.NativeStorage
        override suspend fun generateManagedKey(request: WalletKeyCreationRequest): ManagedKey = error("This fixture tests imports")
        override suspend fun importManagedKey(request: WalletKeyCreationRequest, material: EncodedKey.Jwk): ManagedKey {
            check(!failImport) { "Fixture import failure" }
            imports++
            val key = runtime.restore(StoredKey.Software(StoredKey.CURRENT_VERSION, request.id, identitySpec, identityUsages, material))
            val descriptor = StoredKey.Managed(StoredKey.CURRENT_VERSION, request.id, identitySpec, identityUsages,
                ProviderId("fixture"), 1, BinaryData(request.nativeAlias.encodeToByteArray()))
            val managed = object : ManagedKey {
                override val storedKey = descriptor
                override val capabilities = key.capabilities
            }
            handles[request.nativeAlias] = managed
            outcome = Outcome.Available
            return managed
        }
        override suspend fun keyFacts(stored: StoredKey.Managed) = PlatformKeyFacts(KeyOrigin.IMPORTED, KeySecurityLevel.SOFTWARE, KeyProtectionLevel.SOFTWARE)
        override fun keyUseAuthorizationPolicy(stored: StoredKey.Managed) = KeyUseAuthorizationPolicy.None
        override suspend fun restoreManagedKey(stored: StoredKey.Managed): PlatformManagedKeyRestoration = when (outcome) {
            Outcome.Available -> PlatformManagedKeyRestoration.Restored(handles.getValue(stored.providerData.toByteArray().decodeToString()), KeyUseAuthorizationPolicy.None)
            Outcome.Missing -> PlatformManagedKeyRestoration.Missing(KeyUseAuthorizationPolicy.None)
            Outcome.Invalidated -> PlatformManagedKeyRestoration.Invalidated(KeyUseAuthorizationPolicy.None)
            Outcome.TemporarilyUnavailable -> throw KeyUseAuthorizationException(KeyUseAuthorizationFailure.ProtectedKeyUnavailable, "Temporarily unavailable")
        }
        override suspend fun deleteUncommittedKey(request: WalletKeyCreationRequest, imported: Boolean) { handles.remove(request.nativeAlias) }
        override suspend fun deleteManagedKey(stored: StoredKey.Managed) { handles.remove(stored.providerData.toByteArray().decodeToString()) }
    }

    private class MemoryCustodian(override val id: String = "test-custodian") : IdentityKeyCustodian {
        var interrupt = false
        override val displayName = "Test custodian"
        var imports = 0
        var privateJwk: String? = null
        var returnedJwk: String? = null
        override suspend fun importKey(identity: SigningIdentity, privateKey: EncodedKey.Jwk): IdentityCustodyReceipt {
            imports++
            privateJwk = privateKey.data.toByteArray().decodeToString()
            if (interrupt) throw CancellationException("Interrupted after import")
            return IdentityCustodyReceipt("kms/${identity.keyId}", returnedJwk ?: identity.publicJwk)
        }
    }

    private class Fixture(
        configuration: SigningIdentityConfiguration? = null,
        val provider: MemoryRecovery = MemoryRecovery(),
        registry: CredentialRegistry = UnavailableCredentialRegistry,
        private val native: PlatformManagedKeyProvider = NoNative,
        private val issuanceHttpClient: HttpClient? = null,
        walletPolicy: KeyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.BiometricCurrentSet,
        onRegistryChanged: suspend () -> Unit = {},
    ) : AutoCloseable {
        private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        private val db = WalletPersistenceDatabase(driver)
        val queries = db.walletPersistenceQueries
        private val config = WalletConfiguration(
            keyAuthorization = WalletKeyAuthorization(policy = walletPolicy),
            signingIdentity = configuration ?: SigningIdentityConfiguration(
            recoveryProviders = listOf(provider), authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None)),
            digitalCredentials = DigitalCredentialsConfiguration(
                registry = registry,
                onRegistrationChanged = onRegistryChanged,
            ),
        )
        init { WalletPersistenceDatabase.Schema.create(driver) }
        val wallet = reopen()
        fun reopen(signingIdentity: SigningIdentityConfiguration = config.signingIdentity) = openSqlDelightWallet(
            config = config.copy(signingIdentity = signingIdentity),
            db = db,
            issuanceHttpClient = issuanceHttpClient,
            keyProvider = native,
            didService = Crypto2DidService,
            deleteLocalPersistence = {},
        )
        override fun close() { driver.close() }
    }

    private class MemoryRecovery(override val id: String = "test-memory") : IdentityRecoveryProvider {
        override val displayName = "Test-only memory provider"
        val records = mutableMapOf<String, ByteArray>()
        var corruptReadback = false
        var failure: IdentityProviderFailure? = null
        var accessPolicy: String? = null
        var maximumConfirmation = RecoveryConfirmation.LocalAcceptance
        var receipt = RecoveryReceipt.AcceptedLocally
        var failStore = false
        var available = true
        var availabilityFailure: Exception? = null
        var afterStore: suspend (String) -> Unit = {}
        var cancelDuringAvailability = false
        var cancelAfterStore = false
        var cancelRetrieve = false
        var cancelBeforeReturningRecord = false
        var retrieveFailure: IdentityProviderFailure? = null
        override suspend fun availability(): RecoveryAvailability {
            availabilityFailure?.let { throw it }
            if (cancelDuringAvailability) currentCoroutineContext().cancel()
            return if (available) RecoveryAvailability.Available(RecoveryProtection.ApplicationEncrypted, RecoveryScope.Custom, maximumConfirmation, accessPolicy)
                else RecoveryAvailability.Unavailable(IdentityProviderFailure.TemporarilyUnavailable)
        }
        var listFailure: IdentityProviderFailure? = null
        override suspend fun list(): List<String> {
            listFailure?.let { throw IdentityProviderException(it) }
            return records.keys.toList()
        }
        override suspend fun store(recordId: String, record: IdentityRecoveryData): RecoveryReceipt {
            failure?.let { throw IdentityProviderException(it) }
            check(!failStore)
            val bytes = record.copyBytes()
            check(records[recordId]?.contentEquals(bytes) != false)
            records[recordId] = bytes
            afterStore(recordId)
            if (cancelAfterStore) throw CancellationException("Interrupted after provider acceptance")
            return receipt
        }
        override suspend fun retrieve(recordId: String): IdentityRecoveryData? {
            retrieveFailure?.let { throw IdentityProviderException(it) }
            if (cancelRetrieve) throw CancellationException("Interrupted retrieval")
            if (cancelBeforeReturningRecord) currentCoroutineContext().cancel()
            return records[recordId]?.let { IdentityRecoveryData(if (corruptReadback) "corrupt".encodeToByteArray() else it) }
        }
        var deleteFailure: Exception? = null
        override suspend fun delete(recordId: String): RecoveryReceipt {
            deleteFailure?.let { throw it }
            records.remove(recordId)
            return RecoveryReceipt.ConfirmedByProvider
        }
    }

    private object NoNative : PlatformManagedKeyProvider {
        override suspend fun preflight(requirements: WalletKeyRequirements) =
            KeyUseAuthorizationSupport.Unsupported(KeyUseAuthorizationUnsupportedReason.UnsupportedCombination)
        override suspend fun generateManagedKey(request: WalletKeyCreationRequest): ManagedKey = error("Unavailable")
        override fun keyUseAuthorizationPolicy(stored: StoredKey.Managed): KeyUseAuthorizationPolicy = error("Unavailable")
        override suspend fun restoreManagedKey(stored: StoredKey.Managed): PlatformManagedKeyRestoration = error("Unavailable")
        override suspend fun deleteManagedKey(stored: StoredKey.Managed): Unit = error("Unavailable")
    }
}
