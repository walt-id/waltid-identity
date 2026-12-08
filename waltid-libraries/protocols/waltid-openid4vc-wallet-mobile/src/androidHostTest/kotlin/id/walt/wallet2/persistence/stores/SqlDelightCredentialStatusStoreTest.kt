package id.walt.wallet2.persistence.stores

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import id.walt.credentials.CredentialParser
import id.walt.credentials.examples.MdocsExamples
import id.walt.credentials.status.CredentialStatus
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.status.CredentialStatusInput
import id.walt.wallet2.status.CredentialStatusStoredRecord
import id.walt.wallet2.status.PersistedCredentialStatus
import id.walt.wallet2.status.statusFingerprint
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class SqlDelightCredentialStatusStoreTest {
    @Test
    fun snapshotReplacementAndDeletionRejectStaleUpdates() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            WalletPersistenceDatabase.Schema.create(driver)
            val store = SqlDelightCredentialStore(WalletPersistenceDatabase(driver).walletPersistenceQueries)
            val credential = StoredCredential("resident", CredentialParser.detectAndParse(MdocsExamples.mdocsExampleBase64Url).second)
            store.addCredential(credential)
            val at = Instant.fromEpochSeconds(1_800_000_000)
            val snapshot = PersistedCredentialStatus(credentialFingerprint = credential.statusFingerprint(), trustPolicyId = "test-v1",
                metadata = Json.decodeFromString(CredentialStatus.serializer(), """{"type":"references","entries":[{"type":"mso","referenceId":"ref","check":{"type":"observed","observation":{"value":"REVOKED","checkedAt":"$at","freshUntil":"$at"}}}]}"""))
            val original = CredentialStatusStoredRecord("first", snapshot)
            assertTrue(store.compareAndSetCredentialStatus(credential, null, original))
            assertEquals(original, store.readCredentialStatusRecord("resident"))
            assertNull(assertIs<CredentialStatusInput.Signed>(store.readStatusInput("resident")).notice)
            val cleared = CredentialStatusStoredRecord("cleared", null)
            assertFalse(store.compareAndSetCredentialStatus(credential, null, CredentialStatusStoredRecord("stale", snapshot)))
            assertTrue(store.compareAndSetCredentialStatus(credential, original, cleared))
            assertNull(store.readCredentialStatus(credential.id))
            assertFalse(store.compareAndSetCredentialStatus(credential, null, CredentialStatusStoredRecord("aba", snapshot)))
            assertFalse(store.compareAndSetCredentialStatus(credential, original, CredentialStatusStoredRecord("old", snapshot)))
            assertTrue(store.compareAndSetCredentialStatus(credential, cleared, CredentialStatusStoredRecord("restored", snapshot)))
            assertEquals(snapshot, SqlDelightCredentialStore(WalletPersistenceDatabase(driver).walletPersistenceQueries).readCredentialStatus("resident"))
            assertTrue(store.removeCredential("resident"))
            assertNull(store.readCredentialStatus("resident"))
            assertFalse(store.compareAndSetCredentialStatus(credential, null, CredentialStatusStoredRecord("first", snapshot)))
        } finally { driver.close() }
    }
}
