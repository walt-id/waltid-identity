package id.walt.policies2.vc.policies.status

import id.walt.credentials.status.CredentialStatusLimits
import id.walt.credentials.status.StatusOriginalUrl
import id.walt.credentials.status.StatusRequestBoundary
import id.walt.credentials.status.readBoundedStatusBytes
import id.walt.credentials.status.requireStatusEndpoint
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import id.walt.webdatafetching.webDataUrlPolicyRevision
import id.walt.credentials.status.StatusProtocol
import id.walt.credentials.status.StatusListRequest
import id.walt.credentials.status.StatusListRepresentation
import id.walt.cose.CoseSign1
import id.walt.cose.coseCompliantCbor
import id.walt.policies2.vc.policies.status.content.JwtParser
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.*
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.CborLabel
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Represents fetched status list content, supporting both text (JWT) and binary (CWT) formats.
 */
sealed class StatusListContent {
    /**
     * Text-based content (e.g., JWT status lists).
     */
    data class Text(val content: String) : StatusListContent()

    /**
     * Binary content (e.g., CWT status lists as raw CBOR bytes).
     */
    data class Binary(val content: ByteArray) : StatusListContent() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Binary) return false
            return content.contentEquals(other.content)
        }

        override fun hashCode(): Int = content.contentHashCode()
    }
}

/**
 * Fetches status-list tokens and, when HTTP freshness is reusable, reuses a body until the
 * earliest of remaining HTTP freshness and the token `ttl`/`exp` claims. Missing, `no-store`,
 * `no-cache`, or exhausted freshness keep the previous always-fetch behavior.
 */
class CredentialFetcher(
    client: HttpClient,
    private val now: () -> Instant,
    private val limits: CredentialStatusLimits,
) : AutoCloseable {
    constructor(client: HttpClient) : this(client, { Clock.System.now() }, CredentialStatusLimits())
    constructor(client: HttpClient, now: () -> Instant) : this(client, now, CredentialStatusLimits())

    private val client = client.config {
        followRedirects = false
        install(HttpTimeout) {
            val limit = limits.requestTimeout.inWholeMilliseconds.coerceAtLeast(1)
            requestTimeoutMillis = minOf(requestTimeoutMillis ?: Long.MAX_VALUE, limit)
        }
        install(StatusRequestBoundary)
    }

    private val logger = KotlinLogging.logger { }
    private val mutex = Mutex()
    private val cache = mutableMapOf<StatusListRequest, CachedStatusList>()

    /**
     * Fetches status list content from the given URL.
     * Returns [StatusListContent.Binary] for CWT content types and [StatusListContent.Text] for others.
     */
    suspend fun fetch(url: String): Result<StatusListContent> = fetch(url, null)

    suspend fun fetch(url: String, profile: StatusProtocol?): Result<StatusListContent> =
        fetch(url, when (profile) {
            StatusProtocol.ISO_MSO_STATUS_LIST -> StatusListRepresentation.TOKEN_CWT
            StatusProtocol.ISO_MSO_IDENTIFIER_LIST -> StatusListRepresentation.IDENTIFIER_LIST_CWT
            else -> StatusListRepresentation.ANY_STATUS_LIST
        })

    internal suspend fun fetch(url: String, representation: StatusListRepresentation): Result<StatusListContent> = runStatusCheck {
        requireStatusEndpoint(url, allowLocalHttp =
            PrivateNetworkGuardSettings.allowLoopbackExplicit && PrivateNetworkGuardSettings.allowLoopback)
        val request = StatusListRequest(url, representation)
        val policyRevision = client.webDataUrlPolicyRevision
        cached(request, policyRevision)?.let { cached ->
            logger.debug { "Using cached status list" }
            return@runStatusCheck cached
        }
        logger.debug { "Fetching status-list content" }
        val requestStart = now()
        client.prepareGet(url) {
            attributes.put(StatusOriginalUrl, Url(url))
            header(HttpHeaders.Accept, request.representation.accept)
        }.execute { response ->
            if (!response.status.isSuccess()) throw StatusListHttpException(response.status.value)
            val receivedAt = now()
            val bytes = response.readBoundedStatusBytes(limits.maxResponseBytes)
            val content = if (response.contentType()?.let {
                it.match(ContentType("application", "statuslist+cwt")) || it.match(ContentType("application", "identifierlist+cwt"))
            } == true) {
                logger.debug { "Received binary CWT content" }
                StatusListContent.Binary(bytes)
            } else {
                logger.debug { "Received text content" }
                StatusListContent.Text(bytes.decodeToString())
            }
            remember(
                request = request,
                policyRevision = policyRevision,
                content = content,
                byteSize = bytes.size,
                cacheControlValues = response.headers.getAll(HttpHeaders.CacheControl).orEmpty(),
                ageSeconds = response.headers[HttpHeaders.Age]?.toLongOrNull(),
                responseDelay = receivedAt - requestStart,
            )
            content
        }
    }.onFailure { logger.error { "Failed to fetch status-list content" } }

    override fun close() = client.close()

    private suspend fun cached(request: StatusListRequest, policyRevision: String?): StatusListContent? = mutex.withLock {
        val entry = cache[request] ?: return null
        if (now() < entry.expiresAt && entry.policyRevision == policyRevision) {
            entry.content
        } else {
            cache.remove(request)
            null
        }
    }

    private suspend fun remember(
        request: StatusListRequest,
        policyRevision: String?,
        content: StatusListContent,
        byteSize: Int,
        cacheControlValues: List<String>,
        ageSeconds: Long?,
        responseDelay: Duration,
    ) {
        val currentTime = now()
        val (ttlSeconds, expEpochSeconds) = StatusListTokenLifetime.from(content)
        val expiresAt = StatusListCacheExpiry.of(
            now = currentTime,
            httpRemaining = HttpCacheControl.remainingFreshness(cacheControlValues, ageSeconds, responseDelay),
            ttlSeconds = ttlSeconds,
            expEpochSeconds = expEpochSeconds,
        ) ?: return
        mutex.withLock {
            cache.entries.removeAll { it.value.expiresAt <= currentTime }
            cache[request] = CachedStatusList(content, expiresAt, byteSize, policyRevision)
            while (cache.size > limits.maxCachedLists || cache.values.sumOf { it.byteSize } > limits.maxCachedBytes) {
                val oldest = cache.minBy { it.value.expiresAt }
                cache.remove(oldest.key)
            }
        }
    }

    private data class CachedStatusList(
        val content: StatusListContent,
        val expiresAt: Instant,
        val byteSize: Int,
        val policyRevision: String?,
    )
}

internal class StatusListHttpException(val status: Int) :
    IllegalStateException("Status-list endpoint returned unexpected status: $status")

internal object HttpCacheControl {
    fun remainingFreshness(
        cacheControlValues: List<String>,
        ageSeconds: Long?,
        responseDelay: Duration,
    ): Duration? {
        val combined = cacheControlValues.joinToString(",")
        val maxAge = maxAgeSeconds(combined) ?: return null
        val age = (ageSeconds ?: 0L).coerceAtLeast(0L)
        val delaySeconds = responseDelay.inWholeSeconds.coerceAtLeast(0L)
        val remaining = maxAge - age - delaySeconds
        return remaining.takeIf { it > 0 }?.seconds
    }

    fun maxAgeSeconds(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val directives = header.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (directives.any { it == "no-store" || it == "no-cache" || it.startsWith("no-store") || it.startsWith("no-cache") }) {
            return null
        }
        val maxAge = directives.firstNotNullOfOrNull { directive ->
            directive.takeIf { it.startsWith("max-age=") }
                ?.substringAfter("=")
                ?.substringBefore(';')
                ?.toLongOrNull()
        }
        return maxAge?.takeIf { it > 0 }
    }
}

internal object StatusListCacheExpiry {
    fun of(
        now: Instant,
        httpRemaining: Duration?,
        ttlSeconds: Long?,
        expEpochSeconds: Long?,
    ): Instant? {
        val httpDeadline = now + (httpRemaining ?: return null)
        val deadlines = buildList {
            add(httpDeadline)
            ttlSeconds?.takeIf { it > 0 }?.let { add(now + it.seconds) }
            expEpochSeconds?.let { add(Instant.fromEpochSeconds(it)) }
        }
        return deadlines.minOrNull()?.takeIf { it > now }
    }
}

internal object StatusListTokenLifetime {
    private val jwtParser = JwtParser()

    fun from(content: StatusListContent): Pair<Long?, Long?> = when (content) {
        is StatusListContent.Text -> fromJwt(content.content)
        is StatusListContent.Binary -> fromCwt(content.content)
    }

    fun fromJwt(jwt: String): Pair<Long?, Long?> = runCatching {
        val payload = jwtParser.parse(jwt)
        payload["ttl"]?.jsonPrimitive?.longOrNull to payload["exp"]?.jsonPrimitive?.longOrNull
    }.getOrDefault(null to null)

    fun fromCwt(cwt: ByteArray): Pair<Long?, Long?> = runCatching {
        val payload = CoseSign1.fromTagged(cwt).payload ?: return null to null
        fromCwtPayload(payload)
    }.getOrDefault(null to null)

    @OptIn(ExperimentalSerializationApi::class)
    fun fromCwtPayload(payload: ByteArray): Pair<Long?, Long?> = runCatching {
        val claims = coseCompliantCbor.decodeFromByteArray<CwtLifetimeClaims>(payload)
        claims.ttl to claims.exp
    }.getOrDefault(null to null)

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    private data class CwtLifetimeClaims(
        @CborLabel(4) val exp: Long? = null,
        @CborLabel(65534) val ttl: Long? = null,
    )
}
