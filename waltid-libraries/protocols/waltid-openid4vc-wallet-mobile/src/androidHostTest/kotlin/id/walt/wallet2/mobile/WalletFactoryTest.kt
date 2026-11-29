@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.wallet2.mobile

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.sun.net.httpserver.HttpServer
import id.walt.credentials.CredentialParser
import id.walt.credentials.examples.SdJwtExamples
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.Key as ManagedKeyMaterial
import id.walt.crypto2.keys.KeyCapabilities
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyUseAuthorizationException
import id.walt.crypto2.keys.KeyUseAuthorizationFailure
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.KeyUseAuthorizationReuseEnforcement
import id.walt.crypto2.keys.KeyUseAuthorizationReuseTimeoutValidation
import id.walt.crypto2.keys.KeyUseAuthorizationSupport
import id.walt.crypto2.keys.KeyUseAuthorizationUnsupportedReason
import id.walt.crypto2.keys.ManagedKey
import id.walt.crypto2.keys.PlatformKeyFacts
import id.walt.crypto2.keys.ProviderId
import id.walt.crypto2.keys.SoftwareKey
import id.walt.crypto2.keys.StoredKey
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.CryptographySoftwareKeyProvider
import id.walt.crypto2.serialization.BinaryData
import id.walt.did.dids.Crypto2DidService
import id.walt.did.dids.DidService
import id.walt.did.dids.registrar.DidResult
import id.walt.did.dids.registrar.dids.DidCreateOptions
import id.walt.did.dids.registrar.dids.DidKeyCreateOptions
import id.walt.did.dids.registrar.local.key.DidKeyRegistrar
import id.walt.did.dids.resolver.local.DidWebResolver
import id.walt.mdoc.proximity.ReaderSelectedTransportProvider
import id.walt.mdoc.proximity.mobile.BleMdocRoleSelection
import id.walt.mdoc.proximity.mobile.BleProximityAvailability
import id.walt.mdoc.proximity.mobile.BleProximityTransportConfiguration
import id.walt.mdoc.proximity.mobile.BleProximityTransportFactory
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.history.HistoryFacts
import id.walt.wallet2.history.HistoryOutcome
import id.walt.wallet2.history.HistoryReason
import id.walt.wallet2.mobile.history.AuditedKeyProvider
import id.walt.wallet2.mobile.credentials.CredentialStatusMaintenancePreference
import id.walt.wallet2.mobile.persistence.DatabaseKeySource
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialProtocols
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialRequest
import id.walt.wallet2.mobile.identity.*
import id.walt.wallet2.mobile.identity.WalletDidSupport
import id.walt.wallet2.mobile.identity.WalletKeyType
import id.walt.wallet2.mobile.presentation.PresentationPreviewResult
import id.walt.wallet2.mobile.presentation.PresentationRequestAuthentication
import id.walt.wallet2.persistence.db.WalletPersistenceDatabase
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider
import id.walt.wallet2.persistence.keys.PlatformManagedKeyProvider
import id.walt.wallet2.persistence.keys.PlatformManagedKeyRestoration
import id.walt.wallet2.persistence.keys.WalletKeyCreationRequest
import id.walt.wallet2.persistence.keys.WalletKeyProtection
import id.walt.wallet2.persistence.keys.WalletKeyRequirements
import id.walt.wallet2.persistence.stores.SqlDelightCredentialStore
import id.walt.wallet2.persistence.stores.SqlDelightKeyStore
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import io.ktor.http.URLBuilder
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class WalletFactoryTest {
    @Test
    fun closeDisposesEachOwnedDriverOnceAndDeleteReopensOnlyForErasure() = runTest {
        database().use { db ->
            var opened = 0
            var closed = 0
            val wallet = encryptedWallet(WalletConfiguration(walletId = "driver-disposal"), db, FakePlatformManagedKeyProvider(),
                onClose = { closed++ }, onOpen = { opened++ })
            wallet.close()
            wallet.close()
            assertEquals(1, opened)
            assertEquals(1, closed)
            wallet.deleteLocalData()
            wallet.deleteLocalData()
            assertEquals(2, opened)
            assertEquals(opened, closed)
        }
    }

    @Test
    fun aClosedHandleCannotEraseStorageUsedByItsSuccessor() = runTest {
        database().use { db ->
            val config = WalletConfiguration(walletId = "successor")
            val keys = FakePlatformManagedKeyProvider()
            val first = encryptedWallet(config, db, keys, onClose = {})
            val binding = assertNotNull(first.setCredentialStatusMaintenance(CredentialStatusMaintenancePreference.ENABLED)?.binding)
            first.close()
            val successor = encryptedWallet(config, db, keys, onClose = {})
            assertFailsWith<IllegalStateException> { first.deleteLocalData() }
            assertEquals(binding, successor.credentialStatusMaintenanceEnrollment()?.binding)
            assertTrue(successor.credentials().isEmpty())
            successor.close()
            first.deleteLocalData()
            assertNull(db.queries.selectCredentialStatusMaintenance(config.walletId).executeAsOneOrNull())
            first.deleteLocalData()
        }
    }

    @Test
    fun aSharedHostStoreExcludesOpensDuringErasureAcrossWalletIds() = runTest {
        val store = Any()
        val first = WalletStorageLease("first.db", "first", listOf(store))
        val second = WalletStorageLease("second.db", "second", listOf(store))
        first.open()
        second.open()
        assertFailsWith<IllegalStateException> { first.beginErase() }
        second.close()
        first.beginErase()
        assertFailsWith<IllegalStateException> { second.open() }
        first.finishErase()
        second.open()
        second.close()
    }

    @Test
    fun cancellationDuringDriverCreationDisposesTheUnpublishedDriver() = runTest {
        database().use { db ->
            var closed = 0
            val opening = async {
                val openingContext = currentCoroutineContext()
                encryptedWallet(WalletConfiguration(), db, FakePlatformManagedKeyProvider(),
                    onClose = { closed++ }, onOpen = { openingContext.cancel() })
            }
            opening.join()
            assertTrue(opening.isCancelled)
            assertEquals(1, closed)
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
            val config = WalletConfiguration()
            val original = wallet(config, database, provider)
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
                try {
                    // Authenticate before initialize(): resolver setup must not depend on identity work.
                    val online = assertIs<PresentationPreviewResult.Ready>(reopened.previewPresentation(
                        requestUrl(clientId, signedDidRequest(verifier, verifierDid, "direct_post", kid)),
                    )).preview
                    assertEquals(clientId, online.request.clientId)
                    assertEquals("saved-pid", online.credentialOptions.single().credential.id)
                    assertIs<PresentationRequestAuthentication.Authenticated>(online.request.requestAuthentication)
                    val dc = reopened.previewDigitalCredentialPresentation(DigitalCredentialRequest(
                        protocol = DigitalCredentialProtocols.OPENID4VP_SIGNED,
                        dataJson = buildJsonObject { put("request", signedDidRequest(verifier, verifierDid, "dc_api", kid)) }.toString(),
                        verifiedOrigin = "https://verifier.example",
                    ))
                    assertEquals(clientId, dc.request.clientId)
                    assertEquals("saved-pid", dc.credentialOptions.single().credential.id)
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
                } finally {
                    reopened.close()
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
                        encryptedWallet(WalletConfiguration(), database, FakePlatformManagedKeyProvider()).close()
                    }
                }
            }.awaitAll()
            assertEquals(1, DidService.didResolvers.size)
            assertEquals(1, DidService.didRegistrars.size)
            assertTrue(DidService.resolverMethods.keys.containsAll(listOf("key", "jwk", "web")))
        }
    }

    @Test
    fun cancellationAtKeyDeliveryPreventsOpeningTheDatabase() = runTest {
        val keys = object : DatabaseEncryptionKeyProvider {
            override suspend fun getOrCreateKey(walletId: String, databaseName: String): DatabaseEncryptionKey {
                currentCoroutineContext().cancel()
                return DatabaseEncryptionKey("cancelled", ByteArray(32))
            }
            override suspend fun deleteKey(walletId: String, databaseName: String) = Unit
        }
        val config = WalletConfiguration(persistence = WalletPersistence(DatabaseKeySource.Provided(keys)))
        database().use { database ->
            var opens = 0
            val job = async { encryptedWallet(config, database, FakePlatformManagedKeyProvider()) { opens++ } }
            job.join()
            assertTrue(job.isCancelled)
            assertEquals(0, opens)
        }
    }

    private suspend fun encryptedWallet(
        config: WalletConfiguration,
        database: TestDatabase,
        provider: FakePlatformManagedKeyProvider,
        onClose: (() -> Unit)? = null,
        onOpen: () -> Unit = {},
    ): Wallet = openEncryptedSqlDelightWallet(
        config = config,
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
        openEncryptedDriver = { _, _, _, _ ->
            onOpen()
            object : SqlDriver by database.driver {
                override fun close() { onClose?.invoke() }
            }
        },
        deleteDatabase = {},
        maintenanceLocation = { "test-database" },
    )

    private suspend fun signedDidRequest(
        key: JWKKey,
        did: String,
        responseMode: String,
        kid: String,
    ): String = key.signJws(
        buildJsonObject {
            put("client_id", "decentralized_identifier:$did")
            put("aud", AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE)
            put("response_type", "vp_token")
            put("response_mode", responseMode)
            put("nonce", "cold-start-nonce")
            if (responseMode == "direct_post") put("response_uri", "https://verifier.example/response")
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
        val initialized = WalletDidSupport::class.java.getDeclaredField("initialized").apply { isAccessible = true }
        val wasInitialized = initialized.getBoolean(WalletDidSupport)
        val resolvers = DidService.didResolvers.toList()
        val registrars = DidService.didRegistrars.toList()
        val resolverMethods = DidService.resolverMethods.toMap()
        val registrarMethods = DidService.registrarMethods.toMap()
        DidService.didResolvers.clear()
        DidService.didRegistrars.clear()
        DidService.resolverMethods.clear()
        DidService.registrarMethods.clear()
        initialized.setBoolean(WalletDidSupport, false)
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
            initialized.setBoolean(WalletDidSupport, wasInitialized)
        }
    }

    @Test
    fun `retained signing manager cannot recreate keys after wallet deletion`() = runTest {
        database().use { database ->
            val provider = FakePlatformManagedKeyProvider()
            val wallet = wallet(WalletConfiguration(), database, provider)
            val manager = wallet.signingIdentity
            assertIs<SigningIdentityOperationResult.Active>(manager.initialize())
            wallet.deleteLocalData()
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
            val config = WalletConfiguration()
            val original = wallet(config, database, provider)
            val identity = assertIs<SigningIdentityOperationResult.Active>(original.signingIdentity.initialize()).identity
            assertEquals(KeyUseAuthorizationPolicy.BiometricCurrentSet, identity.authorization)
            val generation = original.historyPage("KeyLifecycle").entries.single()
            assertEquals(HistoryFacts(HistoryOutcome.Completed, operation = "Generation", protection = "SOFTWARE"), generation.facts)
            assertTrue(identity.did.startsWith("did:jwk:"))
            assertStoredDidContainsPublicMaterialOnly(database, identity.did)
            val reopened = wallet(config, database, provider)
            assertEquals(identity, assertIs<SigningIdentityOperationResult.Active>(reopened.signingIdentity.initialize()).identity)
            assertEquals(listOf(generation), reopened.historyPage("KeyLifecycle").entries)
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
    fun interruptedHolderKeyDestructionResumesTheExistingIntent() = runTest {
        database().use { database ->
            val provider = FakePlatformManagedKeyProvider()
            val wallet = wallet(WalletConfiguration(), database, provider)
            val holder = wallet.createIssuanceHolderKeys(1).single()
            val keys = SqlDelightKeyStore(AuditedKeyProvider(provider, wallet.retainedHistory), database.queries)

            provider.interruptDeletion = true
            assertFailsWith<kotlinx.coroutines.CancellationException> { keys.removeKey(holder.keyId) }
            val pending = wallet.historyPage("KeyLifecycle").entries.single { it.facts?.operation == "Destruction" }
            assertEquals(HistoryOutcome.Pending, pending.facts?.outcome)
            assertNotNull(keys.readStoredKey(holder.keyId))

            provider.interruptDeletion = false
            assertTrue(keys.removeKey(holder.keyId))
            assertNull(keys.readStoredKey(holder.keyId))
            val destroyed = wallet.historyPage("KeyLifecycle").entries.single { it.facts?.operation == "Destruction" }
            assertEquals(pending.id, destroyed.id)
            assertEquals(pending.time, destroyed.time)
            assertEquals(HistoryFacts(HistoryOutcome.Completed, operation = "Destruction", protection = "SOFTWARE"), destroyed.facts)
        }
    }

    @Test
    fun `identity creation uses the configured DID service`() = runTest {
        database().use { database ->
            val didService = RecordingDidService()
            val result = wallet(WalletConfiguration(), database, FakePlatformManagedKeyProvider(), didService).signingIdentity.initialize()
            assertIs<SigningIdentityOperationResult.Active>(result)
            assertEquals(listOf("jwk"), didService.registeredMethods)
        }
    }

    @Test
    fun `unsupported native authorization never silently selects software`() = runTest {
        database().use { database ->
            val provider = FakePlatformManagedKeyProvider().apply {
                preflightResult = KeyUseAuthorizationSupport.Unsupported(KeyUseAuthorizationUnsupportedReason.BiometricNotEnrolled)
            }
            val result = wallet(WalletConfiguration(), database, provider).signingIdentity.initialize()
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
            val wallet = wallet(WalletConfiguration(), database, provider)
            val result = wallet.signingIdentity.initialize()
            assertEquals(SigningIdentityFailure.AuthorizationNotCompleted, assertIs<SigningIdentityOperationResult.Failed>(result).reason)
            assertEquals(1, provider.generateCount)
            assertTrue(database.queries.selectAll().executeAsList().isEmpty())
            val failure = wallet.historyPage("KeyLifecycle").entries.single { it.facts?.operation == "Generation" }
            assertEquals(HistoryFacts(HistoryOutcome.Failed, HistoryReason.KeyUnavailable, operation = "Generation"), failure.facts)
            assertEquals(failure.id, wallet.historyPage("SecurityException").entries.single().links.relatedId)
            provider.generateFailure = null
            assertIs<SigningIdentityOperationResult.Active>(wallet.signingIdentity.initialize())
            assertEquals(listOf(HistoryOutcome.Completed, HistoryOutcome.Failed),
                wallet.historyPage("KeyLifecycle").entries.filter { it.facts?.operation == "Generation" }.map { it.facts?.outcome })
        }
    }

    private fun wallet(
        config: WalletConfiguration,
        database: TestDatabase,
        provider: FakePlatformManagedKeyProvider,
        didService: Crypto2DidService = Crypto2DidService,
    ): Wallet = openSqlDelightWallet(
        config = config,
        db = database.database,
        historyKey = ByteArray(32) { 7 },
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
        val keyType: WalletKeyType,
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
        var interruptDeletion = false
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
            if (interruptDeletion) throw kotlinx.coroutines.CancellationException("Interrupted by fixture")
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
