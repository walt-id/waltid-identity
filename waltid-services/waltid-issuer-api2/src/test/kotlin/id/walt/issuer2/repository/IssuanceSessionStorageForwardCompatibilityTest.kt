package id.walt.issuer2.repository

import id.walt.crypto.keys.KeySerialization
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.issuer2.domain.IssuanceSession
import id.walt.issuer2.domain.IssuanceSessionStatus
import id.walt.issuer2.repository.fixtures.PreBatchIssuanceSession
import id.walt.openid4vci.offers.AuthenticationMethod
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/** A node must read sessions that a newer version stored with fields it does not know yet. */
class IssuanceSessionStorageForwardCompatibilityTest {

    @Test
    fun decodesSessionsWithUnknownTopLevelAndNestedKeys() = runTest {
        val session = currentSession()
        val stored = Json.encodeToJsonElement(IssuanceSession.serializer(), session).jsonObject
        val requests = stored.getValue("issuanceRequests").jsonArray
        val newer = JsonObject(
            stored + mapOf(
                "fieldFromNewerVersion" to JsonPrimitive("ignored"),
                "issuanceRequests" to JsonArray(
                    requests.map { JsonObject(it.jsonObject + ("nestedFieldFromNewerVersion" to buildJsonObject { put("a", 1) })) },
                ),
            ),
        )

        assertEquals(session, IssuanceSessionStorageCodec.decode(newer.toString()))
    }

    private suspend fun currentSession(): IssuanceSession {
        val legacy = PreBatchIssuanceSession(
            sessionId = "forward-compatible-session",
            profileId = "profile",
            authenticationMethod = AuthenticationMethod.PRE_AUTHORIZED,
            credentialConfigurationId = "configuration",
            issuerKey = KeySerialization.serializeKeyToJson(JWKKey.generate(KeyType.secp256r1)).jsonObject,
            credentialData = buildJsonObject { put("given_name", "Stored") },
            expiresAt = Instant.DISTANT_FUTURE,
            status = IssuanceSessionStatus.ACTIVE,
        )
        return IssuanceSessionStorageCodec.decode(Json.encodeToString(PreBatchIssuanceSession.serializer(), legacy))
    }
}
