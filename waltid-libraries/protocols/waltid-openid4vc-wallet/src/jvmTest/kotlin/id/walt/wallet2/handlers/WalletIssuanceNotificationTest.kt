package id.walt.wallet2.handlers

import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletCredentialStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import id.walt.wallet2.history.*
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WalletIssuanceNotificationTest {

    @Test
    fun preAuthorizedReceivePostsCredentialAcceptedAfterStorage() = runTest {
        val notifications = mutableListOf<String>()
        val client = issuanceClient(notifications)
        val history = RecordingHistory()
        val wallet = wallet(history = history)

        val result = WalletIssuanceHandler.receiveCredential(
            wallet = wallet,
            request = ReceiveCredentialRequest(offerJson = Json.parseToJsonElement(CREDENTIAL_OFFER).jsonObject),
            httpClient = client,
        )

        assertEquals(1, result.credentialIds.size)
        assertEquals("credential_accepted", notifications.single())
        val event = history.events.values.single()
        assertEquals(HistoryOutcome.Completed, event.facts.outcome)
        assertEquals(result.credentialIds, event.links.credentialIds)
        assertEquals(HistoryNotification.Delivered, event.facts.notification)
        assertEquals(mapOf("pid" to 1), event.facts.issuance?.selectedCopies)
        assertEquals(listOf("pid"), event.facts.issuance?.offered)
    }

    @Test
    fun failedIssuerNotificationKeepsTheSuccessfulSave() = runTest {
        val history = RecordingHistory()
        val notifications = mutableListOf<String>()
        val result = WalletIssuanceHandler.receiveCredential(
            wallet(history = history),
            ReceiveCredentialRequest(offerJson = Json.parseToJsonElement(CREDENTIAL_OFFER).jsonObject),
            httpClient = issuanceClient(notifications, notificationStatus = HttpStatusCode.ServiceUnavailable),
        )
        assertEquals("credential_accepted", notifications.single())
        val saved = history.events.values.single()
        assertEquals(result.credentialIds, saved.links.credentialIds)
        assertEquals(HistoryOutcome.Completed, saved.facts.outcome)
        assertEquals(HistoryNotification.Unconfirmed, saved.facts.notification)
        val rows = assertNotNull(history.get(saved.id)).details().sections.flatMap { it.rows }
        assertTrue(rows.any { it.label == "Issuer notification" && it.value == "Unconfirmed" })
    }

    @Test
    fun observerFailureAfterStorageStillPostsCredentialAccepted() = runTest {
        val notifications = mutableListOf<String>()
        val store = RecordingCredentialStore()
        val client = issuanceClient(notifications)

        val result = WalletIssuanceHandler.receiveCredentials(
            wallet = wallet(store),
            request = ReceiveCredentialRequest(offerJson = Json.parseToJsonElement(CREDENTIAL_OFFER).jsonObject),
            httpClient = client,
            onCredentialStored = { error("Accounting observer unavailable") },
        )

        assertEquals(CredentialIssuanceStage.OBSERVER, assertNotNull(result.failure).stage)
        assertEquals(listOf(store.listCredentials().toList().single().id), result.credentialIds)
        assertEquals(listOf("credential_accepted"), notifications)
    }

    @Test
    fun observerFailureMidBatchWaitsForResumedStorageBeforeReporting() = runTest {
        val notifications = mutableListOf<String>()
        val store = RecordingCredentialStore()
        val client = issuanceClient(notifications, credentialCount = 2)
        val wallet = wallet(store)
        val result = WalletIssuanceHandler.receiveCredentials(
            wallet = wallet,
            request = ReceiveCredentialRequest(offerJson = Json.parseToJsonElement(CREDENTIAL_OFFER).jsonObject),
            httpClient = client,
            onCredentialStored = { error("Accounting observer unavailable") },
        )
        assertEquals(CredentialIssuanceStage.OBSERVER, assertNotNull(result.failure).stage)
        assertEquals(1, store.listCredentials().toList().size)
        assertTrue(notifications.isEmpty())

        val handle = assertNotNull(result.storageOutcome).deferredCredentials.single()
        val resumed = assertIs<WalletIssuanceOutcome.Stored>(wallet.issuanceSessions(client).resumeDeferred(handle.id))
        assertEquals(store.listCredentials().toList().map { it.id }.toSet(), resumed.credentialIds.toSet())
        assertEquals(2, resumed.credentialIds.size)
        assertEquals(listOf("credential_accepted"), notifications)
    }

    @Test
    fun partialBatchPostsOneCredentialFailure() = runTest {
        val notifications = mutableListOf<String>()
        val client = issuanceClient(notifications, credentialCount = 2)
        val wallet = wallet(store = FailingSecondCredentialStore())

        assertFails {
            WalletIssuanceHandler.receiveCredential(
                wallet = wallet,
                request = ReceiveCredentialRequest(offerJson = Json.parseToJsonElement(CREDENTIAL_OFFER).jsonObject),
                httpClient = client,
            )
        }

        assertEquals(listOf("credential_failure"), notifications)
    }

    @Test
    fun authorizationCodeReceivePostsCredentialAccepted() = runTest {
        val notifications = mutableListOf<String>()
        val client = issuanceClient(notifications)
        val history = RecordingHistory()
        val wallet = wallet(history = history)

        val result = WalletIssuanceHandler.receiveCredentialAuthCode(
            wallet = wallet,
            request = ReceiveAuthorizedCredentialRequest(
                code = "authorization-code", codeVerifier = wallet.launchVerifier(client, ISSUER, "pid"),
                credentialIssuer = ISSUER,
                credentialEndpoint = Url("$ISSUER/credential"),
                credentialConfigurationId = "pid",
            ),
            httpClient = client,
        )

        assertEquals(1, result.credentialIds.size)
        assertEquals("credential_accepted", notifications.single())
        val event = history.events.values.single()
        assertEquals(HistoryOutcome.Completed, event.facts.outcome)
        assertEquals(result.credentialIds, event.links.credentialIds)
        val issuance = assertNotNull(event.facts.issuance)
        assertEquals(ISSUER, issuance.issuer)
        assertEquals(false, issuance.issuerMetadataSigned)
        assertTrue(issuance.offered.isEmpty())
        assertEquals(1, (client.engine as MockEngine).requestHistory.count { it.url.toString() == "$ISSUER/.well-known/openid-credential-issuer" })
    }

    @Test
    fun deferredPollPostsCredentialAcceptedWhenNotificationIdIsPresent() = runTest {
        val notifications = mutableListOf<String>()
        val client = issuanceClient(notifications)
        val history = RecordingHistory()
        val wallet = wallet(history = history)

        val stored = WalletIssuanceHandler.pollDeferredFlow(
            wallet = wallet,
            request = PollDeferredRequest(
                deferredCredentialEndpoint = Url("$ISSUER/deferred"),
                transactionId = "transaction-1",
                accessToken = "access-token",
                credentialIssuerBaseUrl = ISSUER,
                credentialConfigurationId = "pid",
            ),
            httpClient = client,
        ).toList()

        assertEquals(1, stored.size)
        assertEquals("credential_accepted", notifications.single())
        assertTrue(history.events.values.single().links.matches(stored.single()))
    }

    @Test
    fun deferredPollPresentsDpopAccessTokenAndProof() = runTest {
        val authorizations = mutableListOf<String?>()
        val proofs = mutableListOf<String?>()
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    when (request.url.toString()) {
                        "$ISSUER/.well-known/openid-credential-issuer" -> respondJson(ISSUER_METADATA)
                        "$ISSUER/.well-known/oauth-authorization-server" -> respondJson(AUTHORIZATION_SERVER_METADATA)
                        "$ISSUER/deferred", "$ISSUER/notification" -> {
                            authorizations += request.headers[HttpHeaders.Authorization]
                            proofs += request.headers["DPoP"]
                            if (request.url.toString().endsWith("/notification")) {
                                respond(content = "", status = HttpStatusCode.NoContent)
                            } else {
                                respondJson(credentialResponse(signedCredential()))
                            }
                        }
                        else -> error("Unexpected request: ${request.method.value} ${request.url}")
                    }
                }
            }
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }

        val wallet = wallet()
        val stored = WalletIssuanceHandler.pollDeferredFlow(
            wallet = wallet,
            request = PollDeferredRequest(
                deferredCredentialEndpoint = Url("$ISSUER/deferred"),
                transactionId = "transaction-1",
                accessToken = "access-token",
                credentialIssuerBaseUrl = ISSUER,
                credentialConfigurationId = "pid",
                tokenType = "DPoP",
                dpopKeyId = wallet.staticKey!!.getKeyId(),
            ),
            httpClient = client,
        ).toList()

        assertEquals(1, stored.size)
        assertEquals(2, authorizations.size)
        assertTrue(authorizations.all { it?.startsWith("DPoP ") == true })
        assertEquals(2, proofs.size)
        assertTrue(proofs.all { !it.isNullOrBlank() })
    }

    @Test
    fun reportCredentialDeletedPostsDeletedEvent() = runTest {
        val notifications = mutableListOf<String>()
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    notifications += Json.parseToJsonElement(request.bodyText()).jsonObject
                        .getValue("event").jsonPrimitive.content
                    respond(content = "", status = HttpStatusCode.NoContent)
                }
            }
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }

        WalletIssuanceHandler.reportCredentialDeleted(
            notificationEndpoint = "$ISSUER/notification",
            notificationId = "notification-id",
            accessToken = "access-token",
            tokenType = "Bearer",
            httpClient = client,
        )

        assertEquals(listOf("credential_deleted"), notifications)
    }

    @Test
    fun isolatedFetchWithoutStoreDoesNotNotify() = runTest {
        val notifications = mutableListOf<String>()
        val history = RecordingHistory()
        val result = WalletIssuanceHandler.fetchCredential(
            wallet = wallet(history = history),
            request = FetchCredentialRequest(
                credentialEndpoint = Url("$ISSUER/credential"),
                accessToken = "access-token",
                credentialConfigurationId = "pid",
            ),
            httpClient = issuanceClient(notifications),
        )

        assertEquals("notification-id", result.notificationId)
        assertEquals(emptyList(), notifications)
        assertTrue(history.events.isEmpty())
    }

    @Test
    fun isolatedFetchStoreInWalletPostsCredentialAccepted() = runTest {
        val notifications = mutableListOf<String>()
        val history = RecordingHistory()
        val store = RecordingCredentialStore()
        val result = WalletIssuanceHandler.fetchCredential(
            wallet = wallet(store, history),
            request = FetchCredentialRequest(
                credentialEndpoint = Url("$ISSUER/credential"),
                accessToken = "access-token",
                credentialConfigurationId = "pid",
                storeInWallet = true,
                credentialIssuerBaseUrl = ISSUER,
            ),
            httpClient = issuanceClient(notifications),
        )

        assertEquals(1, result.rawCredentials.size)
        assertEquals("notification-id", result.notificationId)
        assertEquals("credential_accepted", notifications.single())
        val event = history.events.values.single()
        assertEquals(HistoryOutcome.Completed, event.facts.outcome)
        assertTrue(event.links.matches(store.listCredentials().toList().single()))
    }

    @Test
    fun rejectIssuedCredentialPostsDeletedEvent() = runTest {
        val notifications = mutableListOf<String>()
        val client = issuanceClient(notifications)

        WalletIssuanceHandler.rejectIssuedCredential(
            request = RejectIssuedCredentialRequest(
                notificationId = "notification-id",
                accessToken = "access-token",
                notificationEndpoint = "$ISSUER/notification",
            ),
            httpClient = client,
        )

        assertEquals(listOf("credential_deleted"), notifications)
    }

    @Test
    fun rejectIssuedCredentialResolvesNotificationEndpointFromIssuerMetadata() = runTest {
        val notifications = mutableListOf<String>()
        val client = issuanceClient(notifications)

        WalletIssuanceHandler.rejectIssuedCredential(
            request = RejectIssuedCredentialRequest(
                notificationId = "notification-id",
                accessToken = "access-token",
                credentialIssuerBaseUrl = ISSUER,
            ),
            httpClient = client,
        )

        assertEquals(listOf("credential_deleted"), notifications)
    }

    @Test
    fun rejectIssuedCredentialIsNoOpWhenIssuerHasNoNotificationEndpoint() = runTest {
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    when (request.url.toString()) {
                        "$ISSUER/.well-known/openid-credential-issuer" -> respondJson(
                            """
                            {
                              "credential_issuer": "$ISSUER",
                              "credential_endpoint": "$ISSUER/credential",
                              "credential_configurations_supported": {
                                "pid": { "format": "jwt_vc_json" }
                              }
                            }
                            """
                        )
                        else -> error("Unexpected request: ${request.method.value} ${request.url}")
                    }
                }
            }
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }

        WalletIssuanceHandler.rejectIssuedCredential(
            request = RejectIssuedCredentialRequest(
                notificationId = "notification-id",
                accessToken = "access-token",
                credentialIssuerBaseUrl = ISSUER,
            ),
            httpClient = client,
        )
    }

    @Test
    fun rejectIssuedCredentialRequiresEndpointOrIssuerBaseUrl() {
        val error = assertFails {
            RejectIssuedCredentialRequest(
                notificationId = "notification-id",
                accessToken = "access-token",
            )
        }
        assertTrue(error is IllegalArgumentException)
    }

    private suspend fun wallet(store: WalletCredentialStore = RecordingCredentialStore(), history: WalletHistoryStore? = null): Wallet =
        Wallet(
            id = "notification-wallet",
            history = history,
            staticKey = JWKKey.generate(KeyType.Ed25519),
            credentialStores = listOf(store),
        )

    private suspend fun issuanceClient(
        notifications: MutableList<String>,
        credentialCount: Int = 1,
        notificationStatus: HttpStatusCode = HttpStatusCode.NoContent,
    ): HttpClient {
        val credential = signedCredential()
        return HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    when (request.url.toString()) {
                        "$ISSUER/.well-known/openid-credential-issuer" -> respondJson(ISSUER_METADATA)
                        "$ISSUER/.well-known/oauth-authorization-server" -> respondJson(AUTHORIZATION_SERVER_METADATA)
                        "$ISSUER/token" -> respondJson(grantedToken("access-token", configurations = listOf("pid")))
                        "$ISSUER/credential", "$ISSUER/deferred" -> respondJson(credentialResponse(credential, credentialCount))
                        "$ISSUER/notification" -> {
                            notifications += Json.parseToJsonElement(request.bodyText()).jsonObject
                                .getValue("event").jsonPrimitive.content
                            assertTrue(request.headers[HttpHeaders.Authorization]?.startsWith("Bearer ") == true)
                            respond(content = "", status = notificationStatus)
                        }
                        else -> error("Unexpected request: ${request.method.value} ${request.url}")
                    }
                }
            }
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
    }

    private suspend fun signedCredential(): String =
        JWKKey.generate(KeyType.Ed25519).signJws(
            """{"iss":"$ISSUER","sub":"did:example:holder","vc":{"@context":["https://www.w3.org/2018/credentials/v1"],"type":["VerifiableCredential","PID"],"issuer":"$ISSUER","credentialSubject":{"id":"did:example:holder"}}}"""
                .encodeToByteArray(),
        )

    private fun credentialResponse(credential: String, credentialCount: Int = 1): String {
        val credentials = List(credentialCount) { """{"credential":${Json.encodeToString(credential)}}""" }.joinToString(",")
        return """{"credentials":[$credentials],"notification_id":"notification-id"}"""
    }

    private class RecordingCredentialStore : WalletCredentialStore {
        private val credentials = mutableListOf<StoredCredential>()
        override suspend fun getCredential(id: String): StoredCredential? = credentials.find { it.id == id }
        override suspend fun listCredentials(): Flow<StoredCredential> = credentials.asFlow()
        override suspend fun addCredential(entry: StoredCredential) { credentials += entry }
        override suspend fun removeCredential(id: String): Boolean = credentials.removeAll { it.id == id }
    }

    private class FailingSecondCredentialStore : WalletCredentialStore {
        private val credentials = mutableListOf<StoredCredential>()
        override suspend fun getCredential(id: String): StoredCredential? = credentials.find { it.id == id }
        override suspend fun listCredentials(): Flow<StoredCredential> = credentials.asFlow()
        override suspend fun addCredential(entry: StoredCredential) {
            if (credentials.isNotEmpty()) error("second credential failed")
            credentials += entry
        }
        override suspend fun removeCredential(id: String): Boolean = credentials.removeAll { it.id == id }
    }

    private companion object {
        const val ISSUER = "https://issuer.example"
        const val CREDENTIAL_OFFER = """
            {
              "credential_issuer": "$ISSUER",
              "credential_configuration_ids": ["pid"],
              "grants": {
                "urn:ietf:params:oauth:grant-type:pre-authorized_code": {
                  "pre-authorized_code": "pre-authorized-code"
                }
              }
            }
        """
        const val ISSUER_METADATA = """
            {
              "credential_issuer": "$ISSUER",
              "credential_endpoint": "$ISSUER/credential",
              "deferred_credential_endpoint": "$ISSUER/deferred",
              "notification_endpoint": "$ISSUER/notification",
              "credential_configurations_supported": {
                "pid": {
                  "format": "jwt_vc_json",
                  "credential_definition": {
                    "type": ["VerifiableCredential", "PID"]
                  }
                }
              }
            }
        """
        const val AUTHORIZATION_SERVER_METADATA = """
            {
              "issuer": "$ISSUER",
              "authorization_endpoint": "$ISSUER/authorize",
              "token_endpoint": "$ISSUER/token",
              "response_types_supported": ["code"],
              "authorization_details_types_supported": ["openid_credential"],
              "dpop_signing_alg_values_supported": ["EdDSA"]
            }
        """
    }
}

private fun io.ktor.client.engine.mock.MockRequestHandleScope.respondJson(content: String) = respond(
    content = content.trimIndent(),
    status = HttpStatusCode.OK,
    headers = headersOf(HttpHeaders.ContentType, "application/json"),
)

private fun HttpRequestData.bodyText(): String = when (val requestBody = body) {
    is OutgoingContent.ByteArrayContent -> requestBody.bytes().decodeToString()
    is TextContent -> requestBody.text
    else -> error("Unsupported request body type: ${requestBody::class}")
}
