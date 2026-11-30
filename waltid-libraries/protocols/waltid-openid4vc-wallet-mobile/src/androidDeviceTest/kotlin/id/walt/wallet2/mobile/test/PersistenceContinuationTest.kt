package id.walt.wallet2.mobile.test

import androidx.test.platform.app.InstrumentationRegistry
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.persistence.consumer.AndroidHostStore
import id.walt.wallet2.handlers.WalletIssuanceContinuationStatus
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.open
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.identity.SigningIdentityOperationResult
import id.walt.wallet2.mobile.identity.WalletKeyAuthorization
import id.walt.wallet2.mobile.issuance.*
import id.walt.wallet2.mobile.persistence.*
import id.walt.wallet2.persistence.encryption.AndroidDatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.stores.DriverFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.net.URL
import kotlin.test.*
import kotlin.uuid.Uuid

/** Interrupt the browser callback, deferred delivery and the final credential write independently. */
class PersistenceContinuationTest {
    @Test fun hostManagedCheckpointSurvivesRestart() = journey(host = true, afterSave = false)
    @Test fun sqlCipherCheckpointSurvivesRestart() = journey(host = false, afterSave = false)
    @Test fun hostManagedCommittedCredentialSurvivesLostAcknowledgement() = journey(host = true, afterSave = true)
    @Test fun sqlCipherSavedCredentialSurvivesInterruptedCleanup() = journey(host = false, afterSave = true)

    private fun journey(host: Boolean, afterSave: Boolean) = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Run with the local controlled issuer", arguments.getString("migrationFixture") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val origin = "http://localhost:" + (arguments.getString("migrationPort") ?: "18740")
        fun request(url: String) = URL(url).openConnection().apply { connectTimeout = 5000; readTimeout = 5000 }
            .getInputStream().bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject }
        fun deliveries() = request("$origin/counts").getValue("deferredDeliveries").jsonPrimitive.int
        val previous = System.getProperty("walt.ssrf.allowLoopback")
        System.setProperty("walt.ssrf.allowLoopback", "true")
        val walletId = "continuation-" + Uuid.random()
        val name = "wallet_$walletId"
        var interrupt = true
        val disk = AndroidHostStore(context)
        val faultStore = HostWalletStore { id ->
            val connection = disk.open(id)
            object : HostWalletConnection by connection {
                override suspend fun commit(conditions: List<WalletRecordCondition>, changes: List<WalletRecordChange>): Boolean {
                    if (interrupt && changes.any { it.key.collection == "credentials" && it.value != null }) {
                        if (afterSave && !connection.commit(conditions, changes)) return false
                        throw HostWalletStorageException(HostWalletStorageFailure.UNAVAILABLE)
                    }
                    return connection.commit(conditions, changes)
                }
            }
        }

        val config = WalletConfiguration(walletId = walletId,
            persistence = if (host) WalletPersistence.hostManaged(faultStore) else WalletPersistence(),
            keyAuthorization = WalletKeyAuthorization(KeyUseAuthorizationPolicy.None))
        var wallet = Wallet.open(context, config)
        suspend fun reopen() { wallet.close(); wallet = Wallet.open(context, config) }
        fun sqlFault(enabled: Boolean) {
            if (host) return
            val key = requireNotNull(AndroidDatabaseEncryptionKeyProvider(context).readExistingKey(walletId, name))
            val driver = DriverFactory(context).createEncryptedDriver(name, key, true, walletId)
            try {
                val query = when {
                    !enabled -> "DROP TRIGGER fail_stage"
                    afterSave -> "CREATE TRIGGER fail_stage BEFORE DELETE ON issuance_session_records WHEN EXISTS " +
                        "(SELECT 1 FROM credentials) BEGIN SELECT RAISE(FAIL,'fixture'); END"
                    else -> "CREATE TRIGGER fail_stage BEFORE INSERT ON credentials BEGIN SELECT RAISE(FAIL,'fixture'); END"
                }
                driver.execute(null, query, 0)
            } finally { driver.close() }
        }
        try {
            val initial = deliveries()
            assertIs<SigningIdentityOperationResult.Active>(wallet.signingIdentity.initialize())
            val offer = request("$origin/persistence/offer").getValue("credentialOffer").jsonPrimitive.content
            val session = assertIs<IssuanceSession.AuthorizationCode>(wallet.startIssuance(IssuanceRequest(CredentialOfferInput.Uri(offer))))
            val browser = session.beginAuthorization(IssuanceClientRegistration("persistence-qa", "wallet1876://callback"))
            val callback = request(browser.request.url).getValue("callback").jsonPrimitive.content
            reopen()
            val result = assertIs<WalletIssuanceOutcome.Deferred>(wallet.completeAuthorization(browser.id, callback))
            val handle = DeferredIssuanceId(result.credentials.single().id)
            reopen()
            assertEquals(handle.value, wallet.listDeferredIssuance().single().id)
            delay(1100)
            sqlFault(true)
            val interrupted = wallet.resumeDeferredIssuance(handle)
            assertFalse(interrupted is WalletIssuanceOutcome.Stored)
            assertEquals(initial + 1, deliveries())
            assertEquals(if (afterSave) 1 else 0, wallet.credentials().size)
            assertEquals(WalletIssuanceContinuationStatus.AWAITING_LOCAL_SAVE, wallet.listDeferredIssuance().single().status)
            sqlFault(false)
            interrupt = false
            reopen()
            val saved = assertIs<WalletIssuanceOutcome.Stored>(wallet.resumeDeferredIssuance(handle)).credentialIds.single()
            reopen()
            assertEquals(saved, wallet.credentialsPage().single().id)
            assertTrue(wallet.listDeferredIssuance().isEmpty())
            assertEquals(initial + 1, deliveries())
        } finally {
            interrupt = false
            if (previous == null) System.clearProperty("walt.ssrf.allowLoopback") else System.setProperty("walt.ssrf.allowLoopback", previous)
            wallet.deleteLocalData()
        }
    }
}
