@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.wallet2.mobile

import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import id.walt.crypto2.keys.Key as ManagedKeyMaterial
import id.walt.wallet2.mobile.identity.*
import id.walt.crypto2.keys.PlatformKeyFacts
import id.walt.wallet2.persistence.keys.WalletKeyProtection
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.sun.net.httpserver.HttpServer
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.KeyCapabilities
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.ManagedKey
import id.walt.crypto2.keys.ProviderId
import id.walt.crypto2.keys.SoftwareKey
import id.walt.crypto2.keys.StoredKey
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.CryptographySoftwareKeyProvider
import id.walt.crypto2.serialization.BinaryData
import id.walt.crypto2.serialization.StoredKeyCodec
import id.walt.crypto2.signum.SignumKeyPolicyMismatchException
import id.walt.did.dids.Crypto2DidService
import id.walt.did.dids.DidService
import id.walt.did.dids.registrar.DidResult
import id.walt.did.dids.registrar.dids.DidCreateOptions
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.crypto2.keys.KeyUseAuthorizationException
import id.walt.crypto2.keys.KeyUseAuthorizationFailure
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.KeyUseAuthorizationReuseEnforcement
import id.walt.crypto2.keys.KeyUseAuthorizationReuseTimeoutValidation
import id.walt.wallet2.persistence.keys.WalletKeyCreationRequest
import id.walt.wallet2.persistence.keys.WalletKeyRequirements
import id.walt.crypto2.keys.KeyUseAuthorizationSupport
import id.walt.crypto2.keys.KeyUseAuthorizationUnsupportedReason
import id.walt.wallet2.persistence.keys.PlatformManagedKeyRestoration
import id.walt.wallet2.persistence.keys.PlatformManagedKeyProvider
import id.walt.wallet2.persistence.stores.SqlDelightKeyStore
import id.walt.credentials.CredentialParser
import id.walt.credentials.examples.SdJwtExamples
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.did.dids.registrar.dids.DidKeyCreateOptions
import id.walt.did.dids.registrar.local.key.DidKeyRegistrar
import id.walt.did.dids.resolver.local.DidWebResolver
import id.walt.mdoc.proximity.ReaderSelectedTransportProvider
import id.walt.mdoc.proximity.mobile.BleMdocRoleSelection
import id.walt.mdoc.proximity.mobile.BleProximityAvailability
import id.walt.mdoc.proximity.mobile.BleProximityTransportConfiguration
import id.walt.mdoc.proximity.mobile.BleProximityTransportFactory
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.stores.SqlDelightCredentialStore
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import io.ktor.http.URLBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MobileWalletFactoryTest {
    @Test
    fun stalledProfileSourceDoesNotBlockWalletCreationOrSigningIdentity() = runTest {
        database().use { database ->
            val requested = CompletableDeferred<Unit>()
            val profiles = CompletableDeferred<List<MobileWalletTransactionDataProfile>>()
            val config = MobileWalletConfig(transactionDataProfilesLoader = {
                requested.complete(Unit)
                profiles.await()
            })
            val wallet = wallet(config, database, FakePlatformManagedKeyProvider())
            assertTrue(!requested.isCompleted)
            assertIs<SigningIdentityOperationResult.Active>(wallet.signingIdentity.initialize())
            assertTrue(!requested.isCompleted)
            assertFailsWith<IllegalArgumentException> { wallet.previewPresentation("openid4vp://authorize") }
            assertTrue(!requested.isCompleted)
            assertTrue(!profiles.isCompleted)
            wallet.close()
        }
    }


    @Test
    fun factoryClosesItsDriverOnceAndReopensOnlyToDelete() = runTest {
        database().use { database ->
            var opened = 0
            var closed = 0
            val wallet = encryptedWallet(MobileWalletConfig(), database, FakePlatformManagedKeyProvider()) {
                opened++
                object : SqlDriver by database.driver {
                    override fun close() { closed++ }
                }
            }
            database.queries.insertCredential("unindexed", "unreadable", "mso_mdoc", null, 0, null, null)
            wallet.close()
            wallet.close()
            assertEquals(1, opened)
            assertEquals(1, closed)
            assertFailsWith<IllegalStateException> { wallet.credentialSummaries() }
            wallet.deleteWallet()
            wallet.deleteWallet()
            assertEquals(2, opened)
            assertEquals(2, closed)
            assertTrue(database.queries.selectCredentialIds().executeAsList().isEmpty())
        }
    }

    @Test
    fun migratedMultiSelectionSkipsUnrelatedCredentialsBeforeInventoryBackfill() = runTest {
        database().use { database ->
            val registry = CapturingRegistry()
            val config = MobileWalletConfig(walletId = "migrated", credentialRegistry = registry)
            val wallet = wallet(config, database, FakePlatformManagedKeyProvider())
            try {
                wallet.signingIdentity.initialize()
                val queries = database.queries
                // Recreate the pre-inventory schema and use the real upgrade on existing rows.
                for (event in listOf("insert", "update", "delete")) {
                    database.driver.execute(null, "DROP TRIGGER invalidate_inventory_on_$event", 0)
                }
                database.driver.execute(null, "DROP TABLE credential_inventory", 0)
                val ids = listOf("z", "a")
                for (id in ids) {
                    queries.insertCredential(id, SdJwtExamples.sdJwtVcSignedExample2, "dc+sd-jwt", null, 0, null, null)
                }
                wallet.refreshDigitalCredentialRegistration()
                // Any attempt to decode this unselected row fails.
                queries.insertCredential("other", "unreadable", "dc+sd-jwt", null, 0, null, null)
                WalletPersistenceDatabase.Schema.migrate(database.driver, 4, 5)

                val preview = wallet.previewDigitalCredentialPresentation(MobileWalletDigitalCredentialRequest(
                    protocol = MobileWalletDigitalCredentialProtocols.OPENID4VP_UNSIGNED,
                    verifiedOrigin = "https://verifier.example",
                    selectedRegistryEntryIds = registry.records.reversed().map { it.registryEntryId },
                    dataJson = """{"response_type":"vp_token","response_mode":"dc_api","nonce":"nonce",
                        "dcql_query":{"credentials":[{"id":"pid","format":"dc+sd-jwt","multiple":true,
                        "meta":{"vct_values":["https://credentials.example.com/identity_credential"]},
                        "claims":[{"path":["family_name"]}]}]}}""",
                ))
                assertEquals(ids, preview.credentialOptions.map { it.credentialId })
                val selected = ids.reversed().map { MobileWalletPresentationCredentialSelection("pid", it) }
                val review = wallet.reviewDigitalCredentialPresentation(preview.requestId, selected)
                assertEquals(ids, review.credentials.map { it.credentialId })
                val response = wallet.submitDigitalCredentialPresentation(preview.requestId, selected)
                val tokens = Json.parseToJsonElement(response.dataJson).jsonObject.getValue("vp_token").jsonObject
                assertEquals(2, tokens.getValue("pid").jsonArray.size)
                val unindexed = queries.selectCredentialSummaries().executeAsList().filter { it.type_metadata == null }
                assertEquals(ids + "other", unindexed.map { it.id })
            } finally {
                wallet.close()
            }
        }
    }

    @Test
    fun reopenedWalletSubmitsReviewedPaymentsWithoutRefetchingProfiles() = runTest {
        DidService.minimalInit()
        val wasExplicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        val previous = PrivateNetworkGuardSettings.allowLoopback
        PrivateNetworkGuardSettings.allowLoopback = true
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/response") { exchange ->
                exchange.requestBody.readBytes()
                val body = "{}".encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            database().use { database ->
                var loads = 0
                val config = MobileWalletConfig(walletId = "retained-payment", transactionDataProfilesLoader = {
                    loads++
                    listOf(MobileWalletTransactionDataProfile("payment_authorization", "Reviewed payment", listOf("amount")))
                })
                val provider = FakePlatformManagedKeyProvider()
                val original = wallet(config, database, provider)
                val verifier = JWKKey.generate(KeyType.secp256r1)
                val did = DidKeyRegistrar().registerByKey(verifier, DidKeyCreateOptions()).did
                val kid = "$did#${did.removePrefix("did:key:")}"
                val payment = """{"type":"payment_authorization","credential_ids":["pid"],"amount":"42.00"}"""
                    .encodeToByteArray().encodeToBase64Url()
                val selected = listOf(MobileWalletPresentationCredentialSelection("pid", "saved-pid"))
                val (online, dc) = try {
                    original.signingIdentity.initialize()
                    SqlDelightCredentialStore(database.queries).addCredential(StoredCredential(
                        id = "saved-pid", credential = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2).second))
                    signedPreviews(original, verifier, did, kid, listOf(payment), "http://127.0.0.1:${server.address.port}/response")
                        .also { (online, dc) ->
                            assertEquals("Reviewed payment", online.request.transactionData.single().displayName)
                            assertEquals("Reviewed payment", dc.request.transactionData.single().displayName)
                            original.reviewPresentation(online.previewHandle, selected)
                            original.reviewDigitalCredentialPresentation(dc.requestId, selected)
                        }
                } finally { original.close() }
                val reopened = wallet(config.copy(transactionDataProfilesLoader = { error("Must reuse the reviewed profile") }), database, provider)
                try {
                    assertIs<MobileWalletPresentationResult.Transmitted.Succeeded>(withContext(Dispatchers.Default) {
                        reopened.submitPresentation(online.previewHandle, selected)
                    })
                    assertNotNull(Json.parseToJsonElement(reopened.submitDigitalCredentialPresentation(dc.requestId, selected).dataJson)
                        .jsonObject["vp_token"])
                    assertEquals(1, loads)
                } finally { reopened.deleteWallet() }
            }
        } finally {
            server.stop(0)
            if (wasExplicit) PrivateNetworkGuardSettings.allowLoopback = previous
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }

    @Test
    fun reopenedWalletCanReviewPendingOpenIdAndDigitalCredentialPreviews() = runTest {
        database().use { database ->
            val config = MobileWalletConfig(walletId = "pending-previews")
            val provider = FakePlatformManagedKeyProvider()
            val original = wallet(config, database, provider)
            val verifier = JWKKey.generate(KeyType.secp256r1)
            val did = DidKeyRegistrar().registerByKey(verifier, DidKeyCreateOptions()).did
            val kid = "$did#${did.removePrefix("did:key:")}"
            val (online, dc) = try {
                original.signingIdentity.initialize()
                SqlDelightCredentialStore(database.queries).addCredential(StoredCredential(
                    id = "saved-pid",
                    credential = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2).second,
                ))
                signedPreviews(original, verifier, did, kid)
            } finally { original.close() }

            val reopened = wallet(config, database, provider)
            try {
                val selected = listOf(MobileWalletPresentationCredentialSelection("pid", "saved-pid"))
                assertEquals("saved-pid", reopened.reviewPresentation(online.previewHandle, selected).credentials.single().credentialId)
                assertEquals("saved-pid", reopened.reviewDigitalCredentialPresentation(dc.requestId, selected).credentials.single().credentialId)
            } finally { reopened.deleteWallet() }
        }
    }

    @Test
    fun `cold factory reopens saved identity and authenticates DID requests without creating keys`() = runTest {
        val verifier = JWKKey.generate(KeyType.secp256r1)
        val did = DidKeyRegistrar().registerByKey(verifier, DidKeyCreateOptions()).did
        assertColdFactoryAuthenticatesDidRequests(verifier, did, "$did#${did.removePrefix("did:key:")}")
    }

    @Test
    fun `cold factory authenticates did web requests using the selected verification method`() = runTest {
        val verifier = JWKKey.generate(KeyType.secp256r1)
        val otherKey = JWKKey.generate(KeyType.secp256r1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val did = "did:web:127.0.0.1%3A${server.address.port}:verifier"
        val kid = "$did#request-signing-key"
        val document = buildJsonObject {
            put("id", did)
            put("verificationMethod", JsonArray(listOf(
                "$did#other-key" to otherKey.getPublicKey().exportJWKObject(),
                kid to verifier.getPublicKey().exportJWKObject(),
            ).map { (id, publicKey) ->
                buildJsonObject {
                    put("id", id)
                    put("type", "JsonWebKey2020")
                    put("controller", did)
                    put("publicKeyJwk", publicKey)
                }
            }))
            put("authentication", JsonArray(listOf(JsonPrimitive(kid))))
        }.toString().encodeToByteArray()
        val requests = AtomicInteger()
        server.createContext("/verifier/did.json") { exchange ->
            requests.incrementAndGet()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, document.size.toLong())
            exchange.responseBody.use { it.write(document) }
        }
        val httpsEnabled = DidWebResolver.urlProtocol == "https"
        server.start()
        try {
            // HTTP is scoped to this loopback fixture; restore the previous setting in finally.
            DidWebResolver.enableHttps(false)
            assertColdFactoryAuthenticatesDidRequests(verifier, did, kid)
            assertTrue(requests.get() > 0)
        } finally {
            DidWebResolver.enableHttps(httpsEnabled)
            server.stop(0)
        }
    }

    private suspend fun assertColdFactoryAuthenticatesDidRequests(verifier: JWKKey, verifierDid: String, kid: String) {
        database().use { database ->
            val provider = FakePlatformManagedKeyProvider()
            val config = MobileWalletConfig()
            val didService = RecordingDidService()
            val original = wallet(config, database, provider, didService)
            val identity = assertIs<SigningIdentityOperationResult.Active>(original.signingIdentity.initialize()).identity
            SqlDelightCredentialStore(database.queries).addCredential(StoredCredential(
                id = "saved-pid",
                credential = CredentialParser.detectAndParse(SdJwtExamples.sdJwtVcSignedExample2).second,
            ))
            val savedCredentials = original.credentials()
            val clientId = "decentralized_identifier:$verifierDid"

            withColdDidSupport {
                assertTrue(DidService.resolverMethods.isEmpty())
                assertTrue(Crypto2DidService.resolveToKeys(verifierDid).isFailure)
                val reopened = encryptedWallet(config, database, provider)
                // Authenticate before initialize(): resolver setup must not depend on identity work.
                val (online, dc) = signedPreviews(reopened, verifier, verifierDid, kid)
                assertEquals(clientId, online.request.clientId)
                assertEquals("saved-pid", online.credentialOptions.single().credentialId)
                assertIs<MobileWalletRequestAuthentication.Authenticated>(online.request.requestAuthentication)
                assertEquals(clientId, dc.request.clientId)
                assertEquals("saved-pid", dc.credentialOptions.single().credentialId)
                assertEquals(identity, assertIs<SigningIdentityOperationResult.Active>(reopened.signingIdentity.initialize()).identity)
                assertEquals(savedCredentials, reopened.credentials())
                assertEquals(1, provider.generateCount)
                assertEquals(0, provider.deleteCount)

                val badSignature = signedDidRequest(JWKKey.generate(KeyType.secp256r1), verifierDid, "direct_post", kid)
                assertFailsWith<AuthorizationRequestResolver.SignedAuthorizationRequestValidationException> {
                    reopened.previewPresentation(requestUrl(clientId, badSignature))
                }
                val badKid = signedDidRequest(verifier, verifierDid, "direct_post", "$verifierDid#missing")
                assertFailsWith<AuthorizationRequestResolver.SignedAuthorizationRequestValidationException> {
                    reopened.previewPresentation(requestUrl(clientId, badKid))
                }
            }
        }
    }

    @Test
    fun `concurrent factory opens initialize local resolvers only once`() = runTest {
        withColdDidSupport {
            (1..8).map {
                async(Dispatchers.Default) {
                    database().use { database ->
                        encryptedWallet(MobileWalletConfig(), database, FakePlatformManagedKeyProvider())
                    }
                }
            }.awaitAll()
            assertEquals(1, DidService.didResolvers.size)
            assertEquals(1, DidService.didRegistrars.size)
            assertTrue(DidService.resolverMethods.keys.containsAll(listOf("key", "jwk", "web")))
        }
    }

    private suspend fun encryptedWallet(
        config: MobileWalletConfig,
        database: TestDatabase,
        provider: FakePlatformManagedKeyProvider,
        openDriver: () -> SqlDriver = { database.driver },
    ): MobileWallet = createEncryptedSqlDelightMobileWallet(
        config = config,
        clientIdTrustConfiguration = ClientIdTrustConfiguration(),
        managedDatabaseKeyProvider = object : DatabaseEncryptionKeyProvider {
            override suspend fun getOrCreateKey(walletId: String, databaseName: String) =
                DatabaseEncryptionKey("test", ByteArray(32))
            override suspend fun deleteKey(walletId: String, databaseName: String) = Unit
        },
        platformKeyProvider = provider,
        proximityTransportFactory = object : BleProximityTransportFactory {
            override suspend fun capability(roles: BleMdocRoleSelection) =
                BleProximityAvailability.Unavailable("test", "No transport needed")
            override fun create(configuration: BleProximityTransportConfiguration): ReaderSelectedTransportProvider =
                error("No transport needed")
        },
        openEncryptedDriver = { _, _, _, _ -> openDriver() },
        deleteDatabase = {},
    )

    private suspend fun signedPreviews(wallet: MobileWallet, verifier: JWKKey, did: String, kid: String,
        transactionData: List<String> = emptyList(), responseUri: String = "https://verifier.example/response"):
        Pair<MobileWalletPresentationPreview, MobileWalletDigitalCredentialPreview> {
        val online = assertIs<MobileWalletPresentationPreviewResult.Ready>(wallet.previewPresentation(
            requestUrl("decentralized_identifier:$did", signedDidRequest(verifier, did, "direct_post", kid, transactionData, responseUri)),
        )).preview
        val dc = wallet.previewDigitalCredentialPresentation(MobileWalletDigitalCredentialRequest(
            protocol = MobileWalletDigitalCredentialProtocols.OPENID4VP_SIGNED,
            dataJson = buildJsonObject { put("request", signedDidRequest(verifier, did, "dc_api", kid, transactionData, responseUri)) }.toString(),
            verifiedOrigin = "https://verifier.example",
        ))
        return online to dc
    }

    private suspend fun signedDidRequest(
        key: JWKKey,
        did: String,
        responseMode: String,
        kid: String,
        transactionData: List<String> = emptyList(),
        responseUri: String = "https://verifier.example/response",
    ): String = key.signJws(
        buildJsonObject {
            put("client_id", "decentralized_identifier:$did")
            put("aud", AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE)
            put("response_type", "vp_token")
            put("response_mode", responseMode)
            put("nonce", "cold-start-nonce")
            if (responseMode == "direct_post") put("response_uri", responseUri)
            if (transactionData.isNotEmpty()) put("transaction_data", JsonArray(transactionData.map(::JsonPrimitive)))
            put("expected_origins", Json.parseToJsonElement("[\"https://verifier.example\"]"))
            put("client_metadata", Json.parseToJsonElement("""{"vp_formats_supported":{"dc+sd-jwt":{"sd-jwt_alg_values":["ES256"],"kb-jwt_alg_values":["ES256"]}}}"""))
            put("dcql_query", Json.parseToJsonElement("""{"credentials":[{"id":"pid","format":"dc+sd-jwt","meta":{"vct_values":["https://credentials.example.com/identity_credential"]},"claims":[{"path":["family_name"]}]}]}"""))
        }.toString().encodeToByteArray(),
        mapOf("typ" to JsonPrimitive("oauth-authz-req+jwt"), "kid" to JsonPrimitive(kid)),
    )

    private fun requestUrl(clientId: String, request: String): String = URLBuilder("openid4vp://authorize").apply {
        parameters.append("client_id", clientId)
        parameters.append("request", request)
    }.buildString()

    // Isolate both pieces of process-local state. Resetting resolver maps alone leaves the
    // once-only initializer warm and cannot reproduce a real cold start. Restore other tests' state.
    private suspend fun withColdDidSupport(block: suspend () -> Unit) {
        val initialized = MobileDidSupport::class.java.getDeclaredField("initialized").apply { isAccessible = true }
        val wasInitialized = initialized.getBoolean(MobileDidSupport)
        val resolvers = DidService.didResolvers.toList()
        val registrars = DidService.didRegistrars.toList()
        val resolverMethods = DidService.resolverMethods.toMap()
        val registrarMethods = DidService.registrarMethods.toMap()
        DidService.didResolvers.clear()
        DidService.didRegistrars.clear()
        DidService.resolverMethods.clear()
        DidService.registrarMethods.clear()
        initialized.setBoolean(MobileDidSupport, false)
        try {
            block()
        } finally {
            DidService.didResolvers.clear()
            DidService.didResolvers.addAll(resolvers)
            DidService.didRegistrars.clear()
            DidService.didRegistrars.addAll(registrars)
            DidService.resolverMethods.clear()
            DidService.resolverMethods.putAll(resolverMethods)
            DidService.registrarMethods.clear()
            DidService.registrarMethods.putAll(registrarMethods)
            initialized.setBoolean(MobileDidSupport, wasInitialized)
        }
    }

    @Test
    fun `retained signing manager cannot recreate keys after wallet deletion`() = runTest {
        database().use { database ->
            val provider = FakePlatformManagedKeyProvider()
            val wallet = wallet(MobileWalletConfig(), database, provider)
            val manager = wallet.signingIdentity
            assertIs<SigningIdentityOperationResult.Active>(manager.initialize())
            wallet.deleteWallet()
            assertFailsWith<IllegalStateException> { manager.initialize() }
            assertFailsWith<IllegalStateException> { manager.creationOptions() }
            assertEquals(1, provider.generateCount)
            assertTrue(database.queries.selectAll().executeAsList().isEmpty())
        }
    }

    @Test
    fun `identity initialization persists one matched P256 DID and signs after restart`() = runTest {
        database().use { database ->
            val provider = FakePlatformManagedKeyProvider()
            val config = MobileWalletConfig(signingIdentity = SigningIdentityConfiguration(enableHolderDid = true))
            val didService = RecordingDidService()
            val original = wallet(config, database, provider, didService)
            val identity = assertIs<SigningIdentityOperationResult.Active>(original.signingIdentity.initialize()).identity
            assertEquals(KeyUseAuthorizationPolicy.BiometricCurrentSet, identity.authorization)
            assertTrue(assertNotNull(identity.did).startsWith("did:jwk:"))
            assertEquals(listOf("jwk"), didService.registeredMethods)
            assertStoredDidContainsPublicMaterialOnly(database, identity.did)
            val reopened = wallet(MobileWalletConfig(), database, provider)
            assertEquals(identity, assertIs<SigningIdentityOperationResult.Active>(reopened.signingIdentity.initialize()).identity)
            assertEquals(1, provider.generateCount)
            val key = assertNotNull(SqlDelightKeyStore(provider, database.queries).getCrypto2Key(identity.keyId))
            val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256)
            val message = "identity-restart".encodeToByteArray()
            val signature = assertNotNull(key.capabilities.signer).sign(message, algorithm)
            assertTrue(assertNotNull(key.capabilities.verifier).verify(message, signature, algorithm))
            assertDidMatchesPublicKey(identity.did, key)
        }
    }

    @Test
    fun `default initialization never registers or stores a DID`() = runTest {
        database().use { database ->
            val didService = RecordingDidService()
            val result = wallet(MobileWalletConfig(), database, FakePlatformManagedKeyProvider(), didService).signingIdentity.initialize()
            assertNull(assertIs<SigningIdentityOperationResult.Active>(result).identity.did)
            assertTrue(didService.registeredMethods.isEmpty())
            assertTrue(database.queries.selectAllDids().executeAsList().isEmpty())
            assertNull(database.queries.selectActiveIdentity("default").executeAsOne().did)
        }
    }

    @Test
    fun `unsupported native authorization never silently selects software`() = runTest {
        database().use { database ->
            val provider = FakePlatformManagedKeyProvider().apply {
                preflightResult = KeyUseAuthorizationSupport.Unsupported(KeyUseAuthorizationUnsupportedReason.BiometricNotEnrolled)
            }
            val result = wallet(MobileWalletConfig(), database, provider).signingIdentity.initialize()
            assertEquals(SigningIdentityFailure.UnsupportedPolicy, assertIs<SigningIdentityOperationResult.Failed>(result).reason)
            assertEquals(0, provider.generateCount)
            assertTrue(database.queries.selectAll().executeAsList().isEmpty())
        }
    }

    @Test
    fun `authorization cancellation cleans owned operation without choosing a weaker key`() = runTest {
        database().use { database ->
            val provider = FakePlatformManagedKeyProvider().apply {
                generateFailure = KeyUseAuthorizationException(KeyUseAuthorizationFailure.AuthorizationNotCompleted, "Test cancellation")
            }
            val result = wallet(MobileWalletConfig(), database, provider).signingIdentity.initialize()
            assertEquals(SigningIdentityFailure.AuthorizationNotCompleted, assertIs<SigningIdentityOperationResult.Failed>(result).reason)
            assertEquals(1, provider.generateCount)
            assertTrue(database.queries.selectAll().executeAsList().isEmpty())
        }
    }

    private fun wallet(
        config: MobileWalletConfig,
        database: TestDatabase,
        provider: FakePlatformManagedKeyProvider,
        didService: Crypto2DidService = Crypto2DidService,
    ): MobileWallet = createSqlDelightMobileWallet(
        config = config,
        clientIdTrustConfiguration = ClientIdTrustConfiguration(),
        db = database.database,
        keyProvider = provider,
        didService = didService,
        deleteLocalPersistence = {},
    )

    private suspend fun assertDidMatchesPublicKey(did: String, original: ManagedKeyMaterial) {
        val resolved = Crypto2DidService.resolveToKeys(did).getOrThrow().single()
        assertEquals(publicMembers(publicJwk(original)), publicMembers(publicJwk(resolved)))
    }

    private suspend fun publicJwk(key: ManagedKeyMaterial): JsonObject {
        val encoded = assertNotNull(key.capabilities.publicKeyExporter).exportPublicKey().toPublicJwk(key.spec)
        return Json.parseToJsonElement(encoded.data.toByteArray().decodeToString()).jsonObject
    }

    private fun assertStoredDidContainsPublicMaterialOnly(database: TestDatabase, did: String) {
        val document = Json.parseToJsonElement(
            database.queries.selectDidByDid(did).executeAsOne().document
        ).jsonObject
        val publicJwk = document.getValue("verificationMethod").jsonArray.single().jsonObject
            .getValue("publicKeyJwk").jsonObject
        assertTrue(PRIVATE_JWK_MEMBERS.none(publicJwk::containsKey))
    }

    private fun publicMembers(jwk: JsonObject): JsonObject = when (jwk.getValue("kty").jsonPrimitive.content) {
        "EC" -> JsonObject(jwk.filterKeys { it in setOf("kty", "crv", "x", "y") })
        "OKP" -> JsonObject(jwk.filterKeys { it in setOf("kty", "crv", "x") })
        "RSA" -> JsonObject(jwk.filterKeys { it in setOf("kty", "n", "e") })
        else -> error("Unsupported public JWK")
    }

    private fun database(): TestDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        WalletPersistenceDatabase.Schema.create(driver)
        return TestDatabase(driver, WalletPersistenceDatabase(driver))
    }

    private data class BootstrapCase(
        val keyType: MobileWalletKeyType,
        val didMethod: String,
        val signatureAlgorithm: SignatureAlgorithm,
    )

    private data class PolicyCase(
        val configured: KeyUseAuthorizationPolicy,
        val requested: KeyUseAuthorizationPolicy?,
        val expected: KeyUseAuthorizationPolicy,
    )

    private class TestDatabase(
        val driver: JdbcSqliteDriver,
        val database: WalletPersistenceDatabase,
    ) : AutoCloseable {
        val queries = database.walletPersistenceQueries

        override fun close() = driver.close()
    }

    private class FakePlatformManagedKeyProvider : PlatformManagedKeyProvider {
        private val softwareProvider = CryptographySoftwareKeyProvider()
        private val keys = mutableMapOf<KeyId, SoftwareKey>()
        private val policies = mutableMapOf<KeyId, KeyUseAuthorizationPolicy>()
        var generateCount = 0
        var deleteCount = 0
        var generateFailure: Throwable? = null
        var preflightResult: KeyUseAuthorizationSupport? = null
        val preflightPolicies = mutableListOf<KeyUseAuthorizationPolicy>()
        val generatedPolicies = mutableListOf<KeyUseAuthorizationPolicy>()

        override suspend fun preflight(requirements: WalletKeyRequirements): KeyUseAuthorizationSupport {
            preflightPolicies += requirements.authorizationPolicy
            return preflightResult ?: if (requirements.protection == WalletKeyProtection.HardwareRequired)
                KeyUseAuthorizationSupport.Unsupported(KeyUseAuthorizationUnsupportedReason.UnsupportedCombination)
            else requirements.authorizationPolicy.toSupportedPreflight()
        }

        override suspend fun generateManagedKey(request: WalletKeyCreationRequest): ManagedKey {
            generateCount++
            generateFailure?.let { throw it }
            generatedPolicies += request.requirements.authorizationPolicy
            val software = softwareProvider.generate(
                GenerateSoftwareKeyRequest(request.id, request.requirements.spec, request.requirements.usages)
            )
            keys[request.id] = software
            policies[request.id] = request.requirements.authorizationPolicy
            val publicKey = assertNotNull(software.capabilities.publicKeyExporter)
                .exportPublicKey().toPublicJwk(request.requirements.spec)
            return managedKey(
                StoredKey.Managed(
                    version = StoredKey.CURRENT_VERSION,
                    id = request.id,
                    spec = request.requirements.spec,
                    usages = request.requirements.usages,
                    provider = PROVIDER_ID,
                    providerSchemaVersion = 1,
                    providerData = BinaryData(request.id.value.encodeToByteArray()),
                    publicKey = publicKey,
                ),
                software,
            )
        }

        override fun keyUseAuthorizationPolicy(stored: StoredKey.Managed): KeyUseAuthorizationPolicy =
            requireNotNull(policies[stored.id]) { "Missing authorization policy for ${stored.id.value}" }

        override suspend fun restoreManagedKey(stored: StoredKey.Managed): PlatformManagedKeyRestoration {
            require(stored.provider == PROVIDER_ID)
            return keys[stored.id]?.let {
                PlatformManagedKeyRestoration.Restored(
                    key = managedKey(stored, it),
                    authorizationPolicy = keyUseAuthorizationPolicy(stored),
                )
            } ?: PlatformManagedKeyRestoration.Missing(keyUseAuthorizationPolicy(stored))
        }

        override suspend fun keyFacts(stored: StoredKey.Managed): PlatformKeyFacts = PlatformKeyFacts(
            origin = id.walt.crypto2.keys.KeyOrigin.GENERATED,
            protection = id.walt.crypto2.keys.KeyProtectionLevel.SOFTWARE,
            securityLevel = id.walt.crypto2.keys.KeySecurityLevel.SOFTWARE,
        )
        override suspend fun deleteUncommittedKey(request: WalletKeyCreationRequest, imported: Boolean) = Unit

        override suspend fun deleteManagedKey(stored: StoredKey.Managed) {
            deleteCount++
            keys.remove(stored.id)
            policies.remove(stored.id)
        }

        private fun managedKey(stored: StoredKey.Managed, software: SoftwareKey): ManagedKey = object : ManagedKey {
            override val storedKey = stored
            override val capabilities: KeyCapabilities = software.capabilities
        }

        private companion object {
            val PROVIDER_ID = ProviderId("mobile-identity-test")
        }
    }

    private class RecordingDidService : Crypto2DidService by Crypto2DidService {
        val registeredMethods = mutableListOf<String>()

        override suspend fun registerByKey(
            method: String,
            key: ManagedKeyMaterial,
            options: DidCreateOptions,
        ): DidResult {
            registeredMethods += method
            return Crypto2DidService.registerByKey(method, key, options)
        }
    }

    private companion object {
        val PRIVATE_JWK_MEMBERS = setOf("d", "p", "q", "dp", "dq", "qi", "oth", "k")
    }
}

private fun KeyUseAuthorizationPolicy.toSupportedPreflight(): KeyUseAuthorizationSupport.Supported = when (this) {
    is KeyUseAuthorizationPolicy.BiometricTimedReuse -> KeyUseAuthorizationSupport.Supported(
        effectivePolicy = this,
        reuseEnforcement = KeyUseAuthorizationReuseEnforcement.ProviderProcess,
        timeoutValidation = KeyUseAuthorizationReuseTimeoutValidation.ProviderConfigurationOnly,
    )
    else -> KeyUseAuthorizationSupport.Supported(this)
}
