package id.walt.issuer2.repository.openid4vci

import id.walt.commons.testing.checkAuthorizationGrantStorage
import id.walt.openid4vci.DefaultSession
import id.walt.openid4vci.dpop.DPoPBinding
import id.walt.openid4vci.pkce.PkceBinding
import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.openid4vci.repository.authorization.DefaultAuthorizationCodeRecord
import id.walt.openid4vci.repository.authorization.DuplicateCodeException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

class ConfiguredAuthorizationCodeRepositoryTest {

    @Test
    fun concurrentGrantTransitions() = runTest {
        ConfiguredAuthorizationCodeRepository().use { store -> checkAuthorizationGrantStorage(store, store) }
    }

    @Test
    fun pkceBindingSurvivesStorageRoundTrip() = runTest {
        val repository = ConfiguredAuthorizationCodeRepository()
        for (binding in listOf(PkceBinding.NotUsed,
            PkceBinding.Challenge("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", "S256"))) {
            val record = testRecord().copy(pkceBinding = binding)
            repository.save(AuthorizationGrant(record))
            assertEquals(binding, repository.get(AuthorizationGrant.idFor(record.code))?.record?.pkceBinding)
        }
    }

    @Test
    fun dpopBindingSurvivesRepositoryAndJsonRoundTrips() = runTest {
        val repository = ConfiguredAuthorizationCodeRepository()
        for (binding in listOf(
            DPoPBinding.Unbound,
            DPoPBinding.Bound("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"),
        )) {
            val record = testRecord().copy(dpopBinding = binding)
            repository.save(AuthorizationGrant(record))
            assertEquals(binding, repository.get(AuthorizationGrant.idFor(record.code))?.record?.dpopBinding)

            val encoded = Json.encodeToJsonElement(DefaultAuthorizationCodeRecord.serializer(), record).jsonObject
            assertEquals(record, Json.decodeFromJsonElement(DefaultAuthorizationCodeRecord.serializer(), encoded))
            assertNull(Json.decodeFromJsonElement(
                DefaultAuthorizationCodeRecord.serializer(), JsonObject(encoded - "dpopBinding"),
            ).dpopBinding)
        }
    }

    @Test
    fun previouslyStoredActiveGrantKeepsItsIdAndWireFormat() {
        val original = testRecord()
        val id = AuthorizationGrant.idFor(original.code)
        val spent = original.copy(code = id, pkceBinding = null)
        val stored = buildJsonObject {
            put("record", Json.encodeToJsonElement(DefaultAuthorizationCodeRecord.serializer(), spent))
            put("revision", 2)
            put("state", "ACTIVE")
            put("binding", buildJsonObject {
                put("clientId", original.clientId)
                put("redirectUri", original.redirectUri)
                put("verifierDigest", JsonNull)
                put("dpopThumbprint", "wallet-key")
                put("attestationThumbprint", JsonNull)
            })
            put("retainUntil", (spent.expiresAt + 5.minutes).toString())
        }
        val grant = Json.decodeFromJsonElement(AuthorizationGrant.serializer(), stored)
        assertEquals(id, grant.id)
        assertFalse(grant.codeActive)
        assertEquals(stored, Json.encodeToJsonElement(AuthorizationGrant.serializer(), grant))
    }

    @Test
    fun saveRejectsDuplicateWithoutOverwritingOriginal() = runTest {
        ConfiguredAuthorizationCodeRepository().use { repository ->
            val record = testRecord()
            repository.save(AuthorizationGrant(record))
            assertFailsWith<DuplicateCodeException> { repository.save(AuthorizationGrant(record.copy(clientId = "other-wallet"))) }
            assertEquals(record, repository.get(AuthorizationGrant.idFor(record.code))?.record)
        }
    }

    private fun testRecord() = DefaultAuthorizationCodeRecord(
        pkceBinding = PkceBinding.NotUsed,
        dpopBinding = DPoPBinding.Unbound,
        issuedAt = kotlin.time.Clock.System.now(),
        code = java.util.UUID.randomUUID().toString(),
        clientId = "wallet-client",
        redirectUri = "https://wallet.example/callback",
        grantedScopes = setOf("openid"),
        grantedAudience = setOf("issuer2"),
        session = DefaultSession(subject = "subject"),
        expiresAt = Clock.System.now().plus(5.minutes),
    )
}
