package id.walt.issuer2.repository

import id.walt.openid4vci.deferred.*
import id.walt.openid4vci.proofs.attestation.AcceptedKeyAttestation
import id.walt.openid4vci.repository.replay.ProofReplayNamespace
import id.walt.openid4vci.requests.credential.AcceptedCredentialRequest
import id.walt.openid4vci.requests.credential.DefaultCredentialRequest
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.responses.credential.CredentialResponse
import id.walt.openid4vci.responses.credential.IssuedCredential
import id.walt.issuer2.application.Issuer2Module
import id.walt.issuer2.config.Issuer2MetadataConfig
import id.walt.issuer2.config.Issuer2ProfilesConfig
import id.walt.issuer2.config.Issuer2ServiceConfig
import id.walt.issuer2.testsupport.clearIssuer2TestEnvironment
import id.walt.issuer2.testsupport.loadIssuer2ConfigFiles
import id.walt.issuer2.service.IssuanceSessionService
import id.walt.issuer2.models.DeferredOfferCompletion
import id.walt.openid4vci.attestation.AttestationTrustMatch
import id.walt.openid4vci.attestation.VerifiedAttestationLifetime
import id.walt.openid4vci.clientauth.attestation.VerifiedClientAttestation
import kotlinx.coroutines.*
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import id.walt.commons.config.ConfigManager
import id.walt.commons.featureflag.CommonsFeatureCatalog
import id.walt.commons.featureflag.FeatureManager
import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.commons.persistence.PersistenceNode
import id.walt.crypto.keys.KeySerialization
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.ShaUtils
import id.walt.issuer2.domain.IssuanceRequest
import id.walt.issuer2.domain.CredentialStatusConfiguration
import id.walt.issuer2.domain.CredentialStatusConfigurationTest.Companion.tokenGroups
import id.walt.issuer2.domain.CredentialStatusConfigurationTest.Companion.tokenStatus
import id.walt.issuer2.domain.CredentialStatusConfigurationTest.Companion.w3cStatus
import id.walt.issuer2.domain.IssuanceResult
import id.walt.issuer2.domain.IssuanceSession
import id.walt.issuer2.repository.openid4vci.ConfiguredAuthorizationCodeRepository
import id.walt.issuer2.repository.openid4vci.ConfiguredProofReplayRepository
import id.walt.issuer2.repository.openid4vci.ConfiguredPARRepository
import id.walt.issuer2.repository.openid4vci.ConfiguredPreAuthorizedCodeRepository
import id.walt.issuer2.repository.openid4vci.ConfiguredRefreshTokenRepository
import id.walt.openid4vci.DefaultClient
import id.walt.openid4vci.DefaultSession
import id.walt.openid4vci.TokenType
import id.walt.openid4vci.offers.AuthenticationMethod
import id.walt.openid4vci.offers.TxCode
import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.openid4vci.repository.authorization.DefaultAuthorizationCodeRecord
import id.walt.openid4vci.repository.par.DefaultPARRecord
import id.walt.openid4vci.repository.preauthorized.DefaultPreAuthorizedCodeRecord
import id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeRedemptionState
import id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeStatus
import id.walt.openid4vci.repository.refresh.DefaultRefreshTokenRecord
import id.walt.openid4vci.requests.authorization.DefaultAuthorizationRequest
import id.walt.openid4vci.requests.token.DefaultAccessTokenRequest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Instant
import kotlin.time.Duration
import kotlinx.serialization.json.Json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.util.JedisClusterCRC16

@Tag("redis")
@Testcontainers
class ConfiguredRedisRepositoryTest {
    private companion object {
        @Container
        @JvmField
        val redisContainer: GenericContainer<*> = GenericContainer("redis:7-alpine")
            .withExposedPorts(6379)
            .waitingFor(Wait.forSuccessfulCommand("redis-cli ping"))
    }

    @AfterEach
    fun clear() = clearIssuer2TestEnvironment()

    @Test
    fun authorizationCodesRedeemAcrossRedisBackedIssuerProcessesOnce() = runBlocking {
        checkRedisIssuerReplicas(redisContainer.host, redisContainer.firstMappedPort)
    }

    @Test
    fun reopenedReplayRepositoryRecognizesPreviouslyRecordedKeys() = runTest {
        configureRedisPersistence()
        val issuer = "https://issuer.example/openid4vci"
        val replayKey = java.util.UUID.randomUUID().toString()
        val now = Clock.System.now()
        val retainUntil = now + 1.minutes
        ConfiguredProofReplayRepository(issuer).use { first ->
            assertTrue(first.recordIfUnused(ProofReplayNamespace.DPOP, replayKey, now, retainUntil))
        }
        ConfiguredProofReplayRepository(issuer).use { reopened ->
            assertFalse(reopened.recordIfUnused(ProofReplayNamespace.DPOP, replayKey, now, retainUntil))
        }
    }

    @Test
    fun statusReservationsAreAtomicPermanentAndRecoverAcrossRepositoryInstances() = runTest {
        withStatusLedger { redis, storage, keys ->
            fun repository() = ConfiguredCredentialStatusConsumptionRepository(storage)
            val deadline = Clock.System.now() + 1.days
            val reserved = repository().reserve("profile", "first", listOf("A", "B"), statusGroups(1, 2, 3), deadline)
            assertEquals(reserved, repository().reserve("profile", "first", listOf("A", "B"), statusGroups(3, 2, 1), deadline))
            assertEquals(-1L, redis.pttl(keys.records))
            assertEquals(CredentialStatusOwner("profile", "first"), Json.decodeFromString<CredentialStatusOwner>(
                redis.hget(keys.records, "entry:" + statusGroups(1).single().references.single()),
            ))
            val next = repository().reserve("profile", "after-restart", listOf("C"), statusGroups(2, 1, 4, 3), deadline)
            assertEquals(statusGroups(4).single().statuses, next.single())
            val results = coroutineScope {
                (1..12).map { index -> async(Dispatchers.IO) {
                    runCatching { repository().reserve("concurrent-" + index, "request-" + index, listOf("key1", "key2"),
                        statusGroups(10, 11, 12), deadline) }
                } }.awaitAll()
            }
            assertEquals(1, results.count { it.isSuccess })
            kotlin.test.assertTrue(results.filter { it.isFailure }.all { it.exceptionOrNull() is CredentialStatusCapacityException })
            assertEquals(5, redis.hkeys(keys.records).count { it.startsWith("entry:") })
        }
    }

    @Test
    fun statusProfilesCannotReuseEntriesOrPartiallyConsumeAnExhaustedBatch() = runTest {
        withStatusLedger { redis, storage, keys ->
            fun repository() = ConfiguredCredentialStatusConsumptionRepository(storage)
            val groups = statusGroups(1, 2, 3)
            val deadline = Clock.System.now() + 1.days
            repository().reserve("A", "first", listOf("A1", "A2"), groups, deadline)
            assertFailsWith<CredentialStatusCapacityException> {
                repository().reserve("B", "second", listOf("B1", "B2"), groups, deadline)
            }
            assertNull(redis.hget(keys.records, "entry:" + groups.last().references.single()))
            assertEquals(listOf(groups.last().statuses), repository().reserve("B", "second", listOf("B"), groups, deadline))
            assertEquals(CredentialStatusOwner("B", "second"), Json.decodeFromString<CredentialStatusOwner>(
                redis.hget(keys.records, "entry:" + groups.last().references.single()),
            ))
            assertFailsWith<CredentialStatusOperationException> {
                repository().reserve("B", "first", listOf("A1", "A2"), groups, deadline)
            }
        }
    }

    @Test
    fun equivalentListUrisShareOwnershipAcrossProfilesAndFormats() = runTest {
        withStatusLedger { _, storage, _ ->
            val deadline = Clock.System.now() + 1.days
            val mdoc = JsonArray(listOf(tokenStatus(7, "HTTPS://STATUS.EXAMPLE.COM:443")))
            val sdJwt = JsonArray(listOf(tokenStatus(7, "https://status.example.com/")))
            val w3c = JsonObject(w3cStatus(7) + ("statusListCredential" to JsonPrimitive("https://status.example.com")))
            val w3cGroups = JsonArray(listOf(JsonArray(listOf(w3c))))
            suspend fun reserve(profile: String, format: CredentialFormat, inventory: JsonArray) {
                val groups = assertIs<CredentialStatusConfiguration.Preallocated>(
                    CredentialStatusConfiguration.parse(inventory, format),
                ).groups
                ConfiguredCredentialStatusConsumptionRepository(storage).reserve(profile, profile, listOf("key"), groups, deadline)
            }
            reserve("mdoc", CredentialFormat.MSO_MDOC, mdoc)
            assertFailsWith<CredentialStatusCapacityException> { reserve("sd-jwt", CredentialFormat.SD_JWT_VC, sdJwt) }
            assertFailsWith<CredentialStatusCapacityException> { reserve("w3c", CredentialFormat.JWT_VC_JSON, w3cGroups) }
        }
    }

    @Test
    fun dotSegmentAliasesCannotSpendAnIndexInAnotherProfile() = runTest {
        withStatusLedger { redis, storage, keys ->
            val repository = ConfiguredCredentialStatusConsumptionRepository(storage)
            val deadline = Clock.System.now() + 1.days
            val original = tokenStatus(7, "https://status.example.com/list")
            val alias = tokenStatus(7, "https://status.example.com/unused/../list")
            fun groups(vararg values: JsonObject) = assertIs<CredentialStatusConfiguration.Preallocated>(
                CredentialStatusConfiguration.parse(JsonArray(values.toList()), CredentialFormat.SD_JWT_VC),
            ).groups

            assertEquals(listOf(JsonArray(listOf(original))), repository.reserve(
                "first-profile", "first-request", listOf("first-key"), groups(original), deadline,
            ))
            assertFailsWith<CredentialStatusCapacityException> {
                repository.reserve("second-profile", "second-request", listOf("second-key"), groups(alias), deadline)
            }
            val next = tokenStatus(8, "https://status.example.com/unused/%2E%2e/list")
            assertEquals(listOf(JsonArray(listOf(next))), repository.reserve(
                "second-profile", "second-request", listOf("second-key"), groups(alias, next), deadline,
            ))
            assertEquals(4L, redis.hlen(keys.records))
        }
    }

    @Test
    fun statusBatchesPreserveUnsignedIndexesAcrossDifferentLists() = runTest {
        withStatusLedger { redis, storage, keys ->
            val values = JsonArray(listOf("https://status.example.com/A", "https://status.example.com/B").map { uri ->
                buildJsonObject { put("status_list", buildJsonObject {
                    put("uri", uri); put("idx", Json.parseToJsonElement(ULong.MAX_VALUE.toString()))
                }) }
            })
            val groups = (CredentialStatusConfiguration.parse(values, CredentialFormat.SD_JWT_VC)
                as CredentialStatusConfiguration.Preallocated).groups
            val deadline = Clock.System.now() + 1.days
            val first = ConfiguredCredentialStatusConsumptionRepository(storage)
                .reserve("A", "batch", listOf("one", "two"), groups, deadline)
            assertEquals(groups.map { it.statuses }, first)
            assertEquals(first, ConfiguredCredentialStatusConsumptionRepository(storage)
                .reserve("A", "batch", listOf("one", "two"), groups.reversed(), deadline))
            assertFailsWith<CredentialStatusCapacityException> {
                ConfiguredCredentialStatusConsumptionRepository(storage).reserve("B", "next", listOf("key"), groups, deadline)
            }
            assertEquals(2, redis.hkeys(keys.records).count { it.startsWith("entry:") })
            val slots = listOf(keys.records, keys.deadlines)
                .map { JedisClusterCRC16.getSlot(it) }.toSet()
            assertEquals(1, slots.size, "Ownership and expiry keys must share a Redis Cluster slot")
        }
    }

    @Test
    fun expiredRetryRecordsArePrunedWhileOwnershipSurvives() = runTest {
        withStatusLedger { redis, storage, keys ->
            var now = Clock.System.now()
            fun repository() = ConfiguredCredentialStatusConsumptionRepository(storage, now = { now })
            val groups = statusGroups(1, 2)
            repository().reserve("A", "pending", listOf("A1", "A2"), groups, now + 1.days)
            now += 2.days
            repository().reserve("B", "later", listOf("B"), statusGroups(3), now + 1.days)
            assertNull(redis.hget(keys.records, "operation:pending"))
            assertNull(redis.zscore(keys.deadlines, "pending"))
            assertFailsWith<CredentialStatusCapacityException> {
                repository().reserve("C", "spent", listOf("C"), groups, now + 1.days)
            }
            for (group in groups) {
                val owner = redis.hget(keys.records, "entry:" + group.references.single())
                assertEquals(CredentialStatusOwner("A", "pending"), Json.decodeFromString<CredentialStatusOwner>(owner))
            }
        }
    }

    @Test
    fun w3cStatusPurposesRemainAtomicAcrossProfiles() = runTest {
        withStatusLedger { redis, storage, keys ->
            fun groups(revocation: Int, suspension: Int) = (CredentialStatusConfiguration.parse(
                JsonArray(listOf(JsonArray(listOf(w3cStatus(revocation), w3cStatus(suspension, "suspension"))))),
                CredentialFormat.JWT_VC_JSON,
            ) as CredentialStatusConfiguration.Preallocated).groups
            val first = groups(1, 7).single()
            val second = groups(2, 8).single()
            val deadline = Clock.System.now() + 1.days
            fun repository() = ConfiguredCredentialStatusConsumptionRepository(storage)
            assertEquals(listOf(first.statuses), repository().reserve("first-W3C", "first", listOf("key"),
                listOf(first, second), deadline))
            assertEquals(listOf(second.statuses), repository().reserve("other-W3C", "next", listOf("key"),
                listOf(first, second), deadline))
            assertEquals(8, redis.hkeys(keys.records).count { it.startsWith("entry:") })
            for (reference in second.references) assertEquals(CredentialStatusOwner("other-W3C", "next"),
                Json.decodeFromString<CredentialStatusOwner>(redis.hget(keys.records, "entry:" + reference)))
            val overlapping = groups(1, 99).single()
            assertFailsWith<CredentialStatusCapacityException> {
                repository().reserve("third-W3C", "third", listOf("key"), listOf(overlapping), deadline)
            }
            for (unused in overlapping.references - first.references) assertNull(redis.hget(keys.records, "entry:" + unused))
        }
    }

    private fun statusGroups(vararg indexes: Int) = (CredentialStatusConfiguration.parse(
        tokenGroups(*indexes), CredentialFormat.SD_JWT_VC,
    ) as CredentialStatusConfiguration.Preallocated).groups

    private suspend fun withStatusLedger(block: suspend (
        JedisPooled,
        id.walt.commons.persistence.RedisPersistence<CredentialStatusConsumption>,
        CredentialStatusRedisKeys,
    ) -> Unit) {
        JedisPooled(redisContainer.host, redisContainer.firstMappedPort).use { redis ->
            val namespace = "global-status-" + java.util.UUID.randomUUID()
            val keys = CredentialStatusRedisKeys(namespace)
            val storage = id.walt.commons.persistence.RedisPersistence(namespace, Duration.INFINITE,
                { value: CredentialStatusConsumption -> Json.encodeToString(value) },
                { Json.decodeFromString<CredentialStatusConsumption>(it) }, redis)
            try { block(redis, storage, keys) }
            finally {
                redis.del(keys.records, keys.deadlines)
            }
        }
    }

    @Test
    fun infiniteRedisExpiryDoesNotResetToFiniteOrOverflow() {
        JedisPooled(redisContainer.host, redisContainer.firstMappedPort).use { redis ->
            val namespace = "permanent-status-" + java.util.UUID.randomUUID()
            val persistence = id.walt.commons.persistence.RedisPersistence<String>(
                namespace, Duration.INFINITE, { it }, { it }, redis,
            )
            try {
                persistence["key"] = "first"
                assertEquals(-1L, redis.pttl(namespace + ":key"))
                kotlin.test.assertTrue(persistence.compareAndSet("key", "first", "second", Duration.INFINITE))
                assertEquals(-1L, redis.pttl(namespace + ":key"))
                persistence.set("key", "third", 1.minutes)
                kotlin.test.assertTrue(persistence.retainForAtLeast("key", Duration.INFINITE))
                assertEquals(-1L, redis.pttl(namespace + ":key"))
                kotlin.test.assertTrue(persistence.retainForAtLeast("key", 5.minutes))
                assertEquals(-1L, redis.pttl(namespace + ":key"))
                persistence.listAdd("list", "first", 1.minutes)
                persistence.listAdd("list", "second", Duration.INFINITE)
                assertEquals(-1L, redis.pttl(namespace + ":list"))
            } finally {
                persistence.remove("key")
                persistence.remove("list")
            }
        }
    }

    @Test
    fun closingIssuerReleasesItsStatusPoolAndLeavesInjectedStorageUsable() = runTest {
        loadIssuer2ConfigFiles()
        val service = ConfigManager.getConfig<Issuer2ServiceConfig>()
        val metadata = ConfigManager.getConfig<Issuer2MetadataConfig>()
        val profiles = ConfigManager.getConfig<Issuer2ProfilesConfig>()
        configureRedisPersistence()
        val id = java.util.UUID.randomUUID().toString()
        val groups = (CredentialStatusConfiguration.parse(buildJsonArray {
            addJsonObject { putJsonObject("status_list") { put("uri", "https://status.example.com/$id"); put("idx", 0) } }
        }, CredentialFormat.SD_JWT_VC) as CredentialStatusConfiguration.Preallocated).groups
        val deadline = Clock.System.now() + 1.days
        val owned = Issuer2Module(service, metadata, profiles).use { module ->
            module.statusConsumption.also { it.reserve("profile", id, listOf("holder"), groups, deadline) }
        }
        val error = kotlin.test.assertFails { owned.reserve("profile", id, listOf("holder"), groups, deadline) }
        kotlin.test.assertTrue(generateSequence(error) { it.cause }.any {
            it.message.orEmpty().contains("closed", ignoreCase = true) || it.message.orEmpty().contains("not open", ignoreCase = true)
        }, error.toString())

        configuredCredentialStatusStorage().use { storage ->
            val injected = ConfiguredCredentialStatusConsumptionRepository(storage)
            Issuer2Module(service, metadata, profiles, credentialStatusConsumptionRepository = injected).close()
            assertEquals(groups.map { it.statuses }, injected.reserve("profile", id, listOf("holder"), groups, deadline))
            val redis = (storage.underlyingPersistence as id.walt.commons.persistence.RedisPersistence<*>).pool
            val keys = CredentialStatusRedisKeys(storage.discriminator)
            redis.hdel(keys.records, "entry:" + groups.single().references.single(), "operation:$id")
            redis.zrem(keys.deadlines, id)
        }
    }

    @Test
    fun immediateStatusCheckpointAndLeaseSurviveRedisSessionRecovery() = runTest {
        configureRedisPersistence()
        var now = Clock.System.now()
        val repository = ConfiguredIssuanceSessionRepository()
        val original = testSession("status-lease-" + java.util.UUID.randomUUID()).copy(expiresAt = now + 1.days)
        repository.save(original)
        try {
            val first = IssuanceSessionService(repository, now = { now })
            val stale = assertNotNull(first.claimCredentialStatusSession(original.sessionId))
            val identifier = original.issuanceRequests.single().credentialIdentifier
            val operation = first.prepareCredentialStatusOperation(stale, identifier, listOf("key1", "key2"))
            val response = CredentialResponse(listOf(
                IssuedCredential(JsonPrimitive("signed-copy-1")), IssuedCredential(JsonPrimitive("signed-copy-2")),
            ))
            first.checkpointCredentialStatusResponse(stale, identifier, operation.id, response)
            now += 6.minutes
            val restartedRepository = ConfiguredIssuanceSessionRepository()
            val restarted = IssuanceSessionService(restartedRepository, now = { now })
            val recovered = assertNotNull(restarted.claimCredentialStatusSession(original.sessionId))
            val restored = restarted.prepareCredentialStatusOperation(recovered, identifier, listOf("key1", "key2"))
            assertEquals(operation.id, restored.id)
            assertEquals(response, restored.response)
            assertNotNull(restartedRepository.get(original.sessionId)!!.issuanceRequests.single().crypto2IssuerStoredKey)
            assertFailsWith<CredentialStatusOperationException> { first.releaseCredentialStatusSession(stale) }
            val complete = restarted.finishCredentialStatusSession(recovered, identifier) { current ->
                current.copy(issuanceResults = current.issuanceResults + (identifier to IssuanceResult("dc+sd-jwt")))
            }
            assertEquals(emptyMap(), complete.credentialStatusIssuance!!.operations)
        } finally { repository.remove(original.sessionId) }
    }

    @Test
    fun grantDeadlineIsCheckedInTheRedisWrite() = runBlocking {
        JedisPooled(redisContainer.host, redisContainer.firstMappedPort).use { redis ->
            val namespace = "grant-deadline-" + java.util.UUID.randomUUID()
            fun serverTime(): Instant {
                val time = redis.eval("return redis.call('TIME')") as List<*>
                return Instant.fromEpochSeconds(time[0].toString().toLong(), time[1].toString().toLong() * 1_000L)
            }
            val encoding = CompletableDeferred<Unit>()
            val resume = java.util.concurrent.CountDownLatch(1)
            val store = id.walt.commons.persistence.RedisPersistence<String>(namespace, 60.minutes, { value ->
                if (value == "active") {
                    encoding.complete(Unit)
                    check(resume.await(10, java.util.concurrent.TimeUnit.SECONDS))
                }
                value
            }, { it }, redis)
            val deadline = serverTime() + 2.seconds
            // A legacy relative TTL can physically retain the claim beyond its recorded deadline.
            store["code"] = "claimed"
            val expiration = deadline + 5.minutes
            val activation = async(Dispatchers.IO) { store.compareAndSetUntil("code", "claimed", "active", deadline, expiration) }
            try {
                withTimeout(10_000) { encoding.await() }
                assertTrue(serverTime() < deadline)
                while (serverTime() < deadline) delay(10)
            } finally { resume.countDown() }
            assertFalse(activation.await())
            assertEquals("claimed", store["code"])
            assertTrue(store.compareAndSetUntil("other", null, "claimed", null, expiration))
            assertEquals(expiration.toEpochMilliseconds() + (if (expiration.nanosecondsOfSecond % 1_000_000 == 0) 0 else 1),
                redis.pexpireTime("$namespace:other"))
        }
    }

    @Test
    fun redisWritesRetainTheFullFractionalLifetime() {
        JedisPooled(redisContainer.host, redisContainer.firstMappedPort).use { redis ->
            val namespace = "fractional-ttl-${java.util.UUID.randomUUID()}"
            val ttl = 60_990_500.microseconds
            val persistence = id.walt.commons.persistence.RedisPersistence<String>(namespace, ttl, { it }, { it }, redis)
            // A key written later with the same rounded-up TTL must expire at least this late.
            redis.psetex("$namespace:reference", 60_991L, "reference")
            val earliestExpiry = redis.pexpireTime("$namespace:reference")
            persistence["default"] = "value"
            persistence.set("explicit", "value", ttl)
            for (id in listOf("default", "explicit")) {
                kotlin.test.assertTrue(redis.pexpireTime("$namespace:$id") >= earliestExpiry)
            }
        }
    }

    @Test
    fun redisRetentionDoesNotShortenExistingDeadline() = runTest {
        JedisPooled(redisContainer.host, redisContainer.firstMappedPort).use { redis ->
            val namespace = "deferred-retention-${java.util.UUID.randomUUID()}"
            val persistence = id.walt.commons.persistence.RedisPersistence<String>(namespace, 5.minutes, { it }, { it }, redis)
            try {
                persistence.set("key", "private-key", 1.minutes)
                kotlin.test.assertTrue(persistence.retainForAtLeast("key", 7.days))
                kotlin.test.assertTrue(persistence.retainForAtLeast("key", 1.minutes))
                kotlin.test.assertTrue(redis.pttl("$namespace:key") > 6.days.inWholeMilliseconds)
                assertFalse(persistence.retainForAtLeast("missing", 1.minutes))
            } finally { persistence.remove("key") }
        }
    }

    @Test
    fun configuredRepositoriesCanUseRedisPersistence() = runTest {
        configureRedisPersistence()

        val suffix = Clock.System.now().toEpochMilliseconds().toString()
        val sessionRepository = ConfiguredIssuanceSessionRepository()
        val authorizationCodeRepository = ConfiguredAuthorizationCodeRepository()
        val preAuthorizedCodeRepository = ConfiguredPreAuthorizedCodeRepository()
        val parRepository = ConfiguredPARRepository()
        val refreshTokenRepository = ConfiguredRefreshTokenRepository()

        val session = testSession(suffix)
        val authorizationCode = testAuthorizationCode(suffix).copy(
            pkceBinding = id.walt.openid4vci.pkce.PkceBinding.Challenge(
                "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", "S256"),
        )
        val preAuthorizedCode = testPreAuthorizedCode(suffix)
        val pushedAuthorizationRequest = testPushedAuthorizationRequest(suffix)
        val refreshToken = testRefreshToken(suffix)
        val rotatedRefreshToken = testRefreshToken("$suffix-rotated")

        try {
            // Compared against the saved session because save() attaches the crypto2 sidecar.
            val savedSession = sessionRepository.save(session)
            val restartedSessionRepository = ConfiguredIssuanceSessionRepository()
            assertEquals(savedSession, restartedSessionRepository.get(session.sessionId))
            assertEquals(savedSession, restartedSessionRepository.take(session.sessionId))
            assertNull(sessionRepository.take(session.sessionId))

            val profileSession = session.copy(authenticationMethod = AuthenticationMethod.AUTHORIZED)
            val competingSession = profileSession.copy(issuanceRequests = profileSession.issuanceRequests.map {
                it.copy(credentialIdentifier = "competing-credential")
            })
            val (inserted, competingInserted) = awaitAll(
                async(Dispatchers.IO) { sessionRepository.insertProfileSession(profileSession) },
                async(Dispatchers.IO) { restartedSessionRepository.insertProfileSession(competingSession) },
            )
            assertEquals(!inserted, competingInserted)
            val winner = if (inserted) profileSession else competingSession
            val persisted = assertNotNull(restartedSessionRepository.take(session.sessionId))
            assertEquals(winner.issuanceRequests.single().credentialIdentifier, persisted.issuanceRequests.single().credentialIdentifier)
            assertNotNull(persisted.issuanceRequests.single().crypto2IssuerStoredKey)
            assertNull(sessionRepository.get(session.sessionId))

            authorizationCodeRepository.save(AuthorizationGrant(authorizationCode))
            val restartedAuthorizationCodeRepository = ConfiguredAuthorizationCodeRepository()
            val grantId = AuthorizationGrant.idFor(authorizationCode.code)
            val pending = assertNotNull(restartedAuthorizationCodeRepository.get(grantId))
            assertEquals(authorizationCode, pending.record)
            assertTrue(restartedAuthorizationCodeRepository.consume(pending, null, pending.retainUntil))
            assertFalse(authorizationCodeRepository.consume(pending, null, pending.retainUntil))

            preAuthorizedCodeRepository.save(preAuthorizedCode)
            val attempted = PreAuthorizedCodeRedemptionState(1, PreAuthorizedCodeStatus.ACTIVE)
            assertTrue(preAuthorizedCodeRepository.compareAndSetRedemptionState(preAuthorizedCode, attempted))
            val restartedPreAuthorizedCodeRepository = ConfiguredPreAuthorizedCodeRepository()
            val reloaded = assertNotNull(restartedPreAuthorizedCodeRepository.get(preAuthorizedCode.code))
            assertEquals(preAuthorizedCode.copy(redemptionState = attempted), reloaded)
            val locked = attempted.copy(failedAttempts = 2, status = PreAuthorizedCodeStatus.LOCKED)
            val (didLock, didConsume) = coroutineScope {
                val lock = async(Dispatchers.IO) {
                    preAuthorizedCodeRepository.compareAndSetRedemptionState(reloaded, locked)
                }
                val consume = async(Dispatchers.IO) { restartedPreAuthorizedCodeRepository.consume(reloaded.code) }
                lock.await() to (consume.await() != null)
            }
            assertTrue(didLock xor didConsume)
            assertNull(preAuthorizedCodeRepository.get(preAuthorizedCode.code))
            assertNull(ConfiguredPreAuthorizedCodeRepository().consume(preAuthorizedCode.code))
            val terminal = restartedPreAuthorizedCodeRepository.getForRedemption(preAuthorizedCode.code)
            assertEquals(if (didLock) preAuthorizedCode.copy(redemptionState = locked) else null, terminal)

            parRepository.save(pushedAuthorizationRequest)
            assertEquals(
                pushedAuthorizationRequest,
                parRepository.consume(pushedAuthorizationRequest.requestId, Clock.System.now()),
            )
            assertNull(parRepository.consume(pushedAuthorizationRequest.requestId, Clock.System.now()))

            refreshTokenRepository.save(refreshToken)
            assertEquals(refreshToken, refreshTokenRepository.get(refreshToken.tokenSignature))
            assertEquals(
                refreshToken,
                refreshTokenRepository.rotate(refreshToken.tokenSignature, rotatedRefreshToken),
            )
            assertFalse(refreshTokenRepository.get(refreshToken.tokenSignature)!!.active)
            assertEquals(rotatedRefreshToken, refreshTokenRepository.get(rotatedRefreshToken.tokenSignature))
        } finally {
            sessionRepository.remove(session.sessionId)
            parRepository.consume(pushedAuthorizationRequest.requestId, Clock.System.now())
        }
    }

    @Test
    fun deferredTransactionsKeepBindingsAndResponseAcrossRestartAndConcurrentPolling() = runTest {
        configureRedisPersistence()
        val repository = ConfiguredIssuanceSessionRepository()
        val original = testSession("deferred-${java.util.UUID.randomUUID()}").copy(
            deferredStatus = DeferredStatus.PENDING, deferredState = DeferredIssuanceState(),
        )
        repository.save(original)
        try {
            val first = DeferredIssuance(IssuanceSessionService(repository).deferredStore)
            first.start(original.sessionId, Clock.System.now() + 7.days)
            val selected = original.issuanceRequests.single()
            val accepted = AcceptedCredentialRequest(
                DefaultCredentialRequest(
                    client = DefaultClient("client", emptyList(), emptySet(), emptySet()),
                    credentialIdentifier = selected.credentialIdentifier, credentialConfigurationId = null,
                    proofs = null, credentialResponseEncryption = null, accessTokenClientId = "client",
                ), selected.credentialIdentifier, selected.credentialConfigurationId,
                CredentialConfiguration(CredentialFormat.SD_JWT_VC, vct = "https://example.com/type"), emptyList(),
            )
            val transactions = coroutineScope {
                (1..12).map { async(Dispatchers.IO) { first.accept(original.sessionId, accepted) } }.awaitAll()
            }
            val transaction = transactions.first()
            assertEquals(1, transactions.map { it.id }.distinct().size)
            first.decide(original.sessionId, DeferredStatus.READY)
            val restartedRepository = ConfiguredIssuanceSessionRepository()
            val restarted = DeferredIssuance(IssuanceSessionService(restartedRepository).deferredStore)
            assertEquals(transaction, restarted.accept(original.sessionId, accepted))
            val claims = coroutineScope { (1..12).map { index -> async(Dispatchers.IO) {
                (if (index % 2 == 0) first else restarted).collect(original.sessionId, transaction.id, setOf(selected.credentialIdentifier), "client")
            } }.awaitAll() }
            val claim = claims.filterIsInstance<DeferredIssuance.Collection.Claimed>().single().transaction
            val response = CredentialResponse(listOf(IssuedCredential(JsonPrimitive("signed-once"))))
            first.checkpoint(original.sessionId, claim, response)
            first.release(original.sessionId, claim)
            val recovered = assertIs<DeferredIssuance.Collection.Claimed>(restarted.collect(original.sessionId, transaction.id, setOf(selected.credentialIdentifier), "client")).transaction
            assertEquals(response, recovered.response)
            assertEquals(accepted, recovered.accepted)
            assertNotNull(restartedRepository.get(original.sessionId)!!.issuanceRequests.single().crypto2IssuerStoredKey)
            restarted.consume(original.sessionId, recovered)
            assertEquals("invalid_transaction_id", assertFailsWith<DeferredProtocolException> {
                first.collect(original.sessionId, transaction.id, setOf(selected.credentialIdentifier), "client")
            }.error.error)
        } finally { repository.remove(original.sessionId) }
    }

    @Test
    fun approvingADeferredSessionKeepsTheEvidenceOfANewerNode() = runTest {
        configureRedisPersistence()
        val repository = ConfiguredIssuanceSessionRepository()
        val service = IssuanceSessionService(repository)
        val deferred = DeferredIssuance(service.deferredStore)
        val trust = AttestationTrustMatch("TRUSTED", sourceId = "wallet-providers", entityId = "wallet-provider")
        val lifetime = VerifiedAttestationLifetime(issuedAt = 1, expiresAt = 2, clockSkewSeconds = 60)
        for (approve in listOf<suspend (String) -> Unit>(
            { deferred.decide(it, DeferredStatus.READY) },
            { service.complete(it, DeferredOfferCompletion(runtimeOverrides = JsonObject(emptyMap()))) { session -> session } },
        )) {
            val session = testSession("evidence-${java.util.UUID.randomUUID()}")
                .copy(deferredStatus = DeferredStatus.PENDING, deferredState = DeferredIssuanceState())
            repository.save(session)
            deferred.start(session.sessionId, Clock.System.now() + 7.days)
            val selected = session.issuanceRequests.single()
            val transaction = deferred.accept(session.sessionId, AcceptedCredentialRequest(
                DefaultCredentialRequest(
                    client = DefaultClient("client", emptyList(), emptySet(), emptySet()),
                    credentialIdentifier = selected.credentialIdentifier, credentialConfigurationId = null,
                    proofs = null, credentialResponseEncryption = null, accessTokenClientId = "client",
                ), selected.credentialIdentifier, selected.credentialConfigurationId,
                CredentialConfiguration(CredentialFormat.SD_JWT_VC, vct = "https://example.com/type"), emptyList(),
                clientAttestation = VerifiedClientAttestation("client", buildJsonObject { put("kty", "EC") }, lifetime, trust = trust),
                proofs = listOf(AcceptedCredentialProof("jwt", AcceptedKeyAttestation(
                    lifetime, setOf("thumbprint"), keyStorage = listOf("iso_18045_high"),
                    userAuthentication = listOf("iso_18045_moderate"), certification = "https://wallet.example/certification", trust = trust,
                ))),
            ))
            val beforeApproval = assertNotNull(repository.get(session.sessionId))

            approve(session.sessionId)

            val state = assertNotNull(assertNotNull(ConfiguredIssuanceSessionRepository().get(session.sessionId)).deferredState)
            assertEquals(DeferredStatus.READY, state.status)
            assertEquals(transaction.accepted, state.transactions.getValue(transaction.id).accepted)
            assertFalse(repository.compareAndSet(beforeApproval, beforeApproval.copy(isClosed = true)))
            repository.remove(session.sessionId)
        }
    }

    @Test
    fun recordsFromANewerVersionKeepTheirBindingsAndAreConsumedOnce() = runTest {
        configureRedisPersistence()
        val suffix = java.util.UUID.randomUUID().toString()
        val codes = ConfiguredAuthorizationCodeRepository()
        val preAuthorizedCodes = ConfiguredPreAuthorizedCodeRepository()
        val pushedRequests = ConfiguredPARRepository()
        val code = testAuthorizationCode(suffix).copy(
            pkceBinding = id.walt.openid4vci.pkce.PkceBinding.Challenge("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", "S256"),
            dpopBinding = id.walt.openid4vci.dpop.DPoPBinding.Bound("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"),
        )
        val preAuthorizedCode = testPreAuthorizedCode(suffix)
        val pushedRequest = testPushedAuthorizationRequest(suffix)
        val grantId = AuthorizationGrant.idFor(code.code)
        codes.save(AuthorizationGrant(code))
        preAuthorizedCodes.save(preAuthorizedCode)
        pushedRequests.save(pushedRequest)
        JedisPooled(redisContainer.host, redisContainer.firstMappedPort).use { redis ->
            fun addUnknownFields(key: String, nested: String) {
                val record = Json.parseToJsonElement(assertNotNull(redis.get(key))).jsonObject
                val added = "addedLater" to buildJsonObject { put("a", 1) }
                redis.psetex(key, 5.minutes.inWholeMilliseconds,
                    JsonObject(record + added + (nested to JsonObject(record.getValue(nested).jsonObject + added))).toString())
            }
            addUnknownFields("issuer2_authorization_grants:${ShaUtils.calculateSha256Base64Url("")}:$grantId", "record")
            addUnknownFields("issuer2_pre_authorized_codes:${preAuthorizedCode.code}", "txCode")
            addUnknownFields("issuer2_pushed_authorization_requests:${pushedRequest.requestId}", "authorizationRequest")
        }
        val pending = assertNotNull(codes.get(grantId))
        assertEquals(AuthorizationGrant(code), pending)
        assertTrue(codes.consume(pending, null, pending.retainUntil))
        assertFalse(codes.consume(pending, null, pending.retainUntil))
        assertEquals(preAuthorizedCode, preAuthorizedCodes.consume(preAuthorizedCode.code))
        assertNull(preAuthorizedCodes.consume(preAuthorizedCode.code))
        assertEquals(pushedRequest, pushedRequests.consume(pushedRequest.requestId, Clock.System.now()))
        assertNull(pushedRequests.consume(pushedRequest.requestId, Clock.System.now()))
    }

    private fun configureRedisPersistence() {
        ConfigManager.preclear()
        FeatureManager.preclear()

        ConfigManager.preloadAndRegisterConfig(
            "persistence",
            PersistenceConfiguration(
                type = "redis",
                nodes = listOf(PersistenceNode(host = redisContainer.host, port = redisContainer.firstMappedPort)),
            )
        )
        ConfigManager.loadConfigs()
        FeatureManager.enabledFeatures.add(CommonsFeatureCatalog.persistenceFeature.name)
    }

    private suspend fun testSession(suffix: String) = IssuanceSession(
        sessionId = "redis-session-$suffix",
        authenticationMethod = AuthenticationMethod.PRE_AUTHORIZED,
        issuanceRequests = listOf(
            IssuanceRequest(
                credentialIdentifier = "credential-$suffix",
                profileId = "profile-id",
                credentialConfigurationId = "identity_credential",
                issuerKey = KeySerialization.serializeKeyToJson(JWKKey.generate(KeyType.secp256r1)).jsonObject,
                credentialData = buildJsonObject {
                    put("given_name", "Jane")
                    put("family_name", "Doe")
                },
                issuerDid = "did:web:issuer.example",
            )
        ),
        expiresAt = Clock.System.now().plus(5.minutes),
    )

    private fun testAuthorizationCode(suffix: String) = DefaultAuthorizationCodeRecord(
        issuedAt = kotlin.time.Clock.System.now(),
        pkceBinding = id.walt.openid4vci.pkce.PkceBinding.NotUsed,
        code = "redis-auth-code-$suffix",
        clientId = "wallet-client",
        redirectUri = "https://wallet.example/callback",
        grantedScopes = setOf("openid"),
        grantedAudience = setOf("issuer2"),
        session = DefaultSession(subject = "subject"),
        expiresAt = Clock.System.now().plus(5.minutes),
    )

    private fun testPreAuthorizedCode(suffix: String) = DefaultPreAuthorizedCodeRecord(
        code = "redis-pre-auth-code-$suffix",
        clientId = null,
        txCode = TxCode(inputMode = "numeric", length = 6, description = "PIN"),
        txCodeValue = "hashed-pin",
        grantedScopes = setOf("openid"),
        grantedAudience = setOf("issuer2"),
        session = DefaultSession(subject = "subject"),
        expiresAt = Clock.System.now().plus(5.minutes),
        issuanceSessionId = "redis-session-$suffix",
    )

    private fun testPushedAuthorizationRequest(suffix: String): DefaultPARRecord {
        val now = Clock.System.now()
        return DefaultPARRecord(
            requestId = "redis-par-$suffix",
            authorizationRequest = DefaultAuthorizationRequest(
                client = DefaultClient("wallet-client", listOf("https://wallet.example/callback"), setOf("authorization_code"), setOf("code")),
                responseTypes = setOf("code"), redirectUri = "https://wallet.example/callback", state = null,
                requestedScopes = setOf("openid"),
                requestForm = mapOf(
                    "client_id" to listOf("wallet-client"),
                    "response_type" to listOf("code"),
                    "redirect_uri" to listOf("https://wallet.example/callback"),
                    "scope" to listOf("openid"),
                ),
            ),
            createdAt = now,
            expiresAt = now.plus(5.minutes),
        )
    }

    private fun testRefreshToken(suffix: String): DefaultRefreshTokenRecord {
        val refreshTokenExpiresAt = timestampOffset(5.minutes)
        val session = DefaultSession(
            subject = "subject",
            expiresAt = mapOf(
                TokenType.ACCESS_TOKEN to timestampOffset(5.minutes),
                TokenType.REFRESH_TOKEN to refreshTokenExpiresAt,
            ),
            customAttributes = mapOf("issuance_session_id" to "redis-session-$suffix"),
        )
        val client = DefaultClient(
            id = "wallet-client",
            redirectUris = listOf("https://wallet.example/callback"),
            grantTypes = setOf("authorization_code", "refresh_token"),
            responseTypes = setOf("code"),
            scopes = setOf("openid"),
            audience = setOf("issuer2"),
        )
        val accessTokenRequest = DefaultAccessTokenRequest(
            id = "redis-access-token-request-$suffix",
            requestedAt = timestampOffset(0.minutes),
            client = client,
            grantTypes = setOf("authorization_code"),
            handledGrantTypes = setOf("authorization_code"),
            requestedScopes = setOf("openid"),
            grantedScopes = setOf("openid"),
            requestedAudience = setOf("issuer2"),
            grantedAudience = setOf("issuer2"),
            requestForm = mapOf(
                "grant_type" to listOf("authorization_code"),
                "client_id" to listOf(client.id),
            ),
            session = session,
            issClaim = "http://localhost",
        )

        return DefaultRefreshTokenRecord(
            dpopJwkThumbprint = "verified-wallet-thumbprint",
            tokenSignature = "redis-refresh-token-$suffix",
            active = true,
            accessTokenRequest = accessTokenRequest,
            accessTokenSignature = "redis-access-token-$suffix",
            clientId = client.id,
            grantedScopes = setOf("openid"),
            grantedAudience = setOf("issuer2"),
            session = session,
            expiresAt = refreshTokenExpiresAt,
        )
    }

    private fun timestampOffset(duration: kotlin.time.Duration): Instant =
        Instant.fromEpochMilliseconds(Clock.System.now().plus(duration).toEpochMilliseconds())
}
