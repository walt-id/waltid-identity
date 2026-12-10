package id.walt.issuer2.repository.openid4vci

import id.walt.openid4vci.repository.authorization.AuthorizationCodeConsumption
import id.walt.openid4vci.repository.authorization.AuthorizationGrantBinding
import id.walt.openid4vci.repository.authorization.AuthorizationGrantRepository
import id.walt.commons.testing.checkAuthorizationGrantStorage
import id.walt.openid4vci.DefaultSession
import id.walt.openid4vci.dpop.DPoPBinding
import id.walt.openid4vci.pkce.PkceBinding
import id.walt.openid4vci.repository.authorization.DefaultAuthorizationCodeRecord
import id.walt.openid4vci.repository.authorization.DuplicateCodeException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
            repository.save(record)
            assertEquals(binding, repository.invalidatePendingCode(AuthorizationGrantRepository.grantId(record.code))?.pkceBinding)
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
            repository.save(record)
            assertEquals(binding, repository.invalidatePendingCode(AuthorizationGrantRepository.grantId(record.code))?.dpopBinding)

            val encoded = Json.encodeToJsonElement(DefaultAuthorizationCodeRecord.serializer(), record).jsonObject
            assertEquals(record, Json.decodeFromJsonElement(DefaultAuthorizationCodeRecord.serializer(), encoded))
            assertNull(Json.decodeFromJsonElement(
                DefaultAuthorizationCodeRecord.serializer(), JsonObject(encoded - "dpopBinding"),
            ).dpopBinding)
        }
    }

    @Test
    fun saveRejectsDuplicateAndConsumeIsOneTime() = runTest {
        val repository = ConfiguredAuthorizationCodeRepository()
        val record = testRecord()

        repository.save(record)

        assertFailsWith<DuplicateCodeException> {
            repository.save(record)
        }

        val id = AuthorizationGrantRepository.grantId(record.code)
        val binding = AuthorizationGrantBinding(record.clientId, record.redirectUri, null, null, null)
        assertEquals(AuthorizationCodeConsumption.Claimed(record), repository.consume(id, binding))
        assertEquals(AuthorizationCodeConsumption.AlreadyUsed, repository.consume(id, binding))
    }

    @Test
    fun concurrentPendingInvalidationReturnsRecordOnce() = runTest {
        val repository = ConfiguredAuthorizationCodeRepository()
        val record = testRecord()

        repository.save(record)

        val results = (1..20)
            .map { async(Dispatchers.Default) { repository.invalidatePendingCode(AuthorizationGrantRepository.grantId(record.code)) } }
            .awaitAll()

        assertEquals(1, results.count { it != null })
        assertEquals(record, results.filterNotNull().single())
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
