package id.walt.wallet2.mobile.test

import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import id.walt.credentials.CredentialParser
import id.walt.credentials.status.CredentialStatus
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.handlers.WalletIssuanceSessionRecord
import id.walt.wallet2.handlers.WalletIssuanceSessionRecordKind
import id.walt.wallet2.mobile.identity.SigningIdentityOperationResult
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.AndroidDatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.stores.DriverFactory
import id.walt.wallet2.persistence.stores.SqlDelightCredentialStore
import id.walt.wallet2.persistence.stores.SqlDelightIssuanceSessionStore
import id.walt.wallet2.status.CredentialStatusStoredRecord
import id.walt.wallet2.status.PersistedCredentialStatus
import id.walt.wallet2.status.statusFingerprint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Run once with the previous SDK and again after install -r under the same app identity. */
class BuiltInUpgradeFixture {
    @Test
    fun seededWalletSurvivesUpgrade() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val phase = InstrumentationRegistry.getArguments().getString("walletUpgrade")
        require(phase == "seed" || phase == "verify")
        val ctx = instrumentation.targetContext
        val walletId = requireNotNull(InstrumentationRegistry.getArguments().getString("walletUpgradeID"))
        require(walletId.matches(Regex("disposable-upgrade-[a-z0-9-]+")))
        val witness = File(ctx.noBackupFilesDir, "$walletId-witness.json")
        if (phase == "verify") check(witness.isFile) { "Missing seeded installation" }
        val wallet = openUpgradeWallet(ctx, walletId)
        val identity = (wallet.signingIdentity.initialize() as SigningIdentityOperationResult.Active).identity
        val name = "wallet_${walletId}"
        val key = requireNotNull(AndroidDatabaseEncryptionKeyProvider(ctx).readExistingKey(walletId, name))
        val driver = DriverFactory(ctx).createEncryptedDriver(name, key, true, walletId)
        try {
            val database = WalletPersistenceDatabase(driver)
            val store = SqlDelightCredentialStore(database.walletPersistenceQueries)
            val sessions = SqlDelightIssuanceSessionStore(database.walletPersistenceQueries)
            val pending = WalletIssuanceSessionRecord("pending-fixture", "seed-session",
                WalletIssuanceSessionRecordKind.DEFERRED_CREDENTIAL, """{"fixture":"synthetic-continuation"}""", 1700000000000L)
            val id = "seed-credential"
            if (phase == "seed") {
                check(!witness.exists() && store.getCredential(id) == null)
                val issuer = JWKKey.generate(KeyType.secp256r1)
                val publicKey = issuer.getPublicKey().exportJWK()
                val issuerDid = "did:jwk:" + Base64.encodeToString(publicKey.encodeToByteArray(),
                    Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
                val claims = buildJsonObject {
                    put("iss", issuerDid)
                    put("sub", identity.did)
                    put("nbf", 1700000000)
                    put("vc", buildJsonObject {
                        put("@context", buildJsonArray { add("https://www.w3.org/2018/credentials/v1") })
                        put("type", buildJsonArray { add("VerifiableCredential"); add("SyntheticPass") })
                        put("issuer", issuerDid)
                        put("issuanceDate", "2023-11-14T22:13:20Z")
                        put("credentialSubject", buildJsonObject { put("id", identity.did); put("given_name", "Ada") })
                    })
                }
                val raw = issuer.signJws(claims.toString().encodeToByteArray())
                val credential = StoredCredential(id, CredentialParser.detectAndParse(raw).second, label = "Synthetic pass")
                store.addCredential(credential)
                val status = Json.decodeFromString(CredentialStatus.serializer(),
                    """{"type":"references","entries":[{"type":"mso","referenceId":"ref","check":{"type":"observed","observation":{"value":"REVOKED","checkedAt":"2026-11-01T00:00:00Z","freshUntil":"2027-11-01T00:00:00Z"}}}]}""")
                val evidence = CredentialStatusStoredRecord("seed-revision", PersistedCredentialStatus(
                    credentialFingerprint = credential.statusFingerprint(), trustPolicyId = "upgrade-fixture", metadata = status))
                assertTrue(store.compareAndSetCredentialStatus(credential, null, evidence))
                sessions.put(pending)
                witness.writeText(buildJsonObject {
                    put("did", identity.did)
                    put("keyId", identity.keyId)
                    put("issuerPublicKey", publicKey)
                    put("schema", WalletPersistenceDatabase.Schema.version)
                }.toString())
            } else {
                val saved = Json.parseToJsonElement(witness.readText()).jsonObject
                assertEquals(4, saved.getValue("schema").jsonPrimitive.int)
                assertEquals(5L, WalletPersistenceDatabase.Schema.version)
                assertEquals(saved.getValue("did").jsonPrimitive.content, identity.did)
                assertEquals(saved.getValue("keyId").jsonPrimitive.content, identity.keyId)
                val credential = requireNotNull(store.getCredential(id))
                val raw = requireNotNull(credential.credential.signed)
                val issuer = JWKKey.importJWK(saved.getValue("issuerPublicKey").jsonPrimitive.content).getOrThrow()
                val verified = issuer.verifyJws(raw).getOrThrow().jsonObject
                assertEquals(identity.did, verified.getValue("sub").jsonPrimitive.content)
                assertEquals("seed-revision", store.readCredentialStatusRecord(id)?.revision)
                assertEquals(pending, sessions.get(pending.id))
                assertEquals(listOf(id), wallet.credentials().map { it.id })
            }
        } finally {
            driver.close()
            wallet.close()
        }
        if (phase == "verify") {
            wallet.eraseUpgradeWallet()
            assertTrue(AndroidDatabaseEncryptionKeyProvider(ctx).readExistingKey(walletId, name) == null)
            check(witness.delete())
        }
    }
}
