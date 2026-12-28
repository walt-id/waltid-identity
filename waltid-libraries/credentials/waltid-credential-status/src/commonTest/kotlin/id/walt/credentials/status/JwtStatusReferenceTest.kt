package id.walt.credentials.status

import id.walt.crypto.keys.Key
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.statuslist.codec.TokenStatusListCodec
import id.walt.statuslist.compression.StatusListSizeLimitException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.seconds

class JwtStatusReferenceTest {
    private val uri = "https://registrar.example/status"

    private fun reference(url: String = uri, index: Int = 0) = buildJsonObject {
        put("status_list", buildJsonObject { put("uri", url); put("idx", index) })
    }

    private suspend fun token(key: Key, value: Byte = 0, subject: String = uri, expired: Boolean = false, size: Int = 1): String = key.signJws(
        buildJsonObject {
            val now = Clock.System.now().epochSeconds
            put("sub", subject); put("iat", now - 60); put("exp", if (expired) now - 1 else now + 60)
            put("status_list", buildJsonObject { put("bits", 1); put("lst", TokenStatusListCodec.encode(ByteArray(size) { value })) })
        }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive("statuslist+jwt")),
    )

    @Test
    fun `HTTP responses that forbid reuse return a fresh non-reusable decision`() = runTest {
        val issuer = JWKKey.generate(KeyType.Ed25519)
        for (control in listOf("no-store", "no-cache, max-age=3600", "max-age=0")) {
            var body = token(issuer)
            var requests = 0
            val http = HttpClient(MockEngine(MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler {
                    requests++
                    respond(body, headers = headersOf(HttpHeaders.ContentType to listOf("application/statuslist+jwt"),
                        HttpHeaders.CacheControl to listOf(control)))
                }
            }))
            try {
                assertEquals(false, requireClearJwtStatus(reference(), issuer, http).reusable)
                body = token(issuer, value = 1)
                assertFailsWith<IllegalArgumentException> { requireClearJwtStatus(reference(), issuer, http) }
                assertEquals(2, requests)
            } finally { http.close() }
        }
    }

    @Test
    fun `clear status evidence expires at the earliest signed or transport deadline`() = runTest {
        val now = Instant.fromEpochSeconds(Clock.System.now().epochSeconds)
        val clock = object : Clock { override fun now(): Instant = now }
        val issuer = JWKKey.generate(KeyType.Ed25519)
        suspend fun signed(expiresIn: Int, ttl: Int) = issuer.signJws(buildJsonObject {
            put("sub", uri); put("iat", now.epochSeconds - 60); put("exp", now.epochSeconds + expiresIn); put("ttl", ttl)
            put("status_list", buildJsonObject { put("bits", 1); put("lst", TokenStatusListCodec.encode(byteArrayOf(0))) })
        }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive("statuslist+jwt")))
        var body = signed(60, 20)
        val http = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { respond(body, headers = headersOf(HttpHeaders.ContentType, "application/statuslist+jwt")) }
        }))
        try {
            assertEquals(now + 20.seconds, requireClearJwtStatus(reference(), issuer, http, clock = clock).validUntil)
            body = signed(5, 20)
            assertEquals(now + 5.seconds, requireClearJwtStatus(reference(), issuer, http, clock = clock).validUntil)
            assertEquals(now + 2.seconds, requireClearJwtStatus(reference(), issuer, http,
                CredentialStatusLimits(maximumFreshness = 2.seconds), clock).validUntil)
        } finally { http.close() }
    }

    @Test
    fun `only clear current lists signed by the referenced JWT issuer pass`() = runTest {
        val issuer = JWKKey.generate(KeyType.Ed25519)
        var body = token(issuer)
        var calls = 0
        val http = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                calls++
                assertNull(it.headers[HttpHeaders.Authorization])
                assertNull(it.headers[HttpHeaders.Cookie])
                respond(body, headers = headersOf(HttpHeaders.ContentType, "application/statuslist+jwt"))
            }
        })) {
            defaultRequest { header(HttpHeaders.Authorization, "private"); header(HttpHeaders.Cookie, "private") }
        }
        try {
            requireClearJwtStatus(reference(), issuer.getPublicKey(), http)
            for (invalid in listOf(token(issuer, value = 1), token(JWKKey.generate(KeyType.Ed25519)),
                token(issuer, subject = "https://registrar.example/other"), token(issuer, expired = true), "not-a-token")) {
                body = invalid
                assertFailsWith<IllegalArgumentException> { requireClearJwtStatus(reference(), issuer.getPublicKey(), http) }
            }
            val before = calls
            assertFailsWith<CredentialStatusException> { requireClearJwtStatus(reference("http://registrar.example/status"), issuer, http) }
            assertFailsWith<IllegalArgumentException> { requireClearJwtStatus(reference(index = -1), issuer, http) }
            assertEquals(before, calls)
            body = token(issuer)
            assertFailsWith<IndexOutOfBoundsException> { requireClearJwtStatus(reference(index = 100), issuer, http) }
        } finally { http.close() }
    }

    @Test
    fun `transport and decompression limits stay enforced and redirects are not followed`() = runTest {
        val issuer = JWKKey.generate(KeyType.Ed25519)
        var body = token(issuer)
        var redirect = false
        var calls = 0
        val http = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                calls++
                if (redirect) respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://other.example/status"))
                else respond(body, headers = headersOf(HttpHeaders.ContentType, "application/statuslist+jwt"))
            }
        }))
        try {
            requireClearJwtStatus(reference(), issuer, http, CredentialStatusLimits(maxResponseBytes = body.length))
            assertFailsWith<CredentialStatusException> {
                requireClearJwtStatus(reference(), issuer, http, CredentialStatusLimits(maxResponseBytes = body.length - 1))
            }
            body = token(issuer, size = 32)
            requireClearJwtStatus(reference(), issuer, http, CredentialStatusLimits(maxExpandedBytes = 32))
            body = token(issuer, size = 33)
            assertFailsWith<StatusListSizeLimitException> {
                requireClearJwtStatus(reference(), issuer, http, CredentialStatusLimits(maxExpandedBytes = 32))
            }
            redirect = true
            val before = calls
            assertFailsWith<CredentialStatusException> { requireClearJwtStatus(reference(), issuer, http) }
            assertEquals(before + 1, calls)
        } finally { http.close() }
    }
    @Test
    fun `connection failures and outages remain temporary while cancellation propagates`() = runTest {
        val issuer = JWKKey.generate(KeyType.Ed25519)
        for (mode in listOf("connection", "outage", "cancelled")) {
            val http = HttpClient(MockEngine(MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler {
                    when (mode) {
                        "connection" -> throw IOException("connection unavailable")
                        "cancelled" -> throw CancellationException("cancelled")
                        else -> respond("", HttpStatusCode.ServiceUnavailable)
                    }
                }
            }))
            try {
                if (mode == "cancelled") {
                    assertFailsWith<CancellationException> { requireClearJwtStatus(reference(), issuer, http) }
                } else {
                    val failure = assertFailsWith<CredentialStatusException> { requireClearJwtStatus(reference(), issuer, http) }
                    assertEquals(CheckFailure.Reason.TRANSPORT, failure.reason)
                }
            } finally { http.close() }
        }
    }

}
