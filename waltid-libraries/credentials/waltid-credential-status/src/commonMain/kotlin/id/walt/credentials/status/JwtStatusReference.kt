package id.walt.credentials.status

import id.walt.crypto.keys.Key
import id.walt.crypto2.jose.CompactJws
import id.walt.policies2.vc.policies.status.StatusListContent
import id.walt.statuslist.token.IetfStatusListToken
import io.ktor.client.HttpClient
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.seconds

/** A valid decision can still require a new HTTP validation on its next use. */
data class JwtStatusEvidence(val validUntil: Instant, val reusable: Boolean = true)

/**
 * Evaluates a generic JWT's IETF status reference with a caller-authorized status signer key.
 * Uses the wallet transport's HTTPS, redirect, credential stripping and size limits. No signer is
 * discovered from the returned token: authorization is the caller's responsibility. The result retains
 * signed validity independently of whether HTTP policy permits reuse.
 */
suspend fun requireClearJwtStatus(
    status: JsonObject,
    issuerKey: Key,
    client: HttpClient,
    limits: CredentialStatusLimits = CredentialStatusLimits(),
    clock: Clock = Clock.System,
): JwtStatusEvidence = coroutineScope {
    require(status.keys == setOf("status_list")) { "Unsupported JWT status mechanism" }
    val reference = requireNotNull(status["status_list"] as? JsonObject) { "Missing status_list reference" }
    val uri = requireNotNull((reference["uri"] as? JsonPrimitive)?.takeIf { it.isString }?.content) { "Invalid status-list URI" }
    val index = requireNotNull((reference["idx"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull) { "Invalid status-list index" }
    require(index >= 0) { "Status-list index cannot be negative" }
    val transport = StatusListTransport(client, this, { clock.now() }, limits)
    try {
        val resource = try {
            transport.fetch(StatusListRequest(uri, StatusListRepresentation.TOKEN_JWT), force = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: CredentialStatusException) {
            throw failure
        } catch (failure: Exception) {
            throw CredentialStatusException(CheckFailure.Reason.TRANSPORT, failure)
        }
        val jwt = requireNotNull(resource.content as? StatusListContent.Text) { "A JWT status list is required" }.content
        require(issuerKey.verifyJws(jwt).isSuccess) { "Status list is not signed by the authorized status signer" }
        val decoded = CompactJws.decodeUnverified(jwt)
        val payload = Json.parseToJsonElement(decoded.payload.decodeToString(throwOnInvalidSequence = true)).jsonObject
        val token = IetfStatusListToken.fromJwt(decoded.protectedHeader, payload, uri, limits.maxExpandedBytes)
        require(token.validity.isValidAt(clock.now(), resource.retrievedAt)) { "Status list is outside its validity interval" }
        require(token.readStatus(index) == 0u) { "JWT status is not clear" }
        // A fresh decision remains usable now, but HTTP policy can forbid retaining it for a preview.
        val reusable = resource.storageAllowed && !resource.revalidate && resource.freshUntil > resource.retrievedAt
        val validUntil = listOfNotNull(
            token.validity.expiresAt?.let { Instant.fromEpochSeconds(0) + it.seconds },
            token.validity.ttl?.let { resource.retrievedAt + it.seconds },
            resource.freshUntil.takeIf { reusable },
            resource.retrievedAt + limits.maximumFreshness,
        ).min()
        JwtStatusEvidence(validUntil, reusable)

    } finally {
        transport.close()
    }
}
