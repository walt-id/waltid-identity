package id.waltid.openid4vp.wallet.request

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.dn.DistinguishedName
import id.walt.credentials.status.CheckFailure
import id.walt.credentials.status.CredentialStatusException
import id.walt.credentials.status.requireClearJwtStatus
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.decodeFromBase64
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeyEncodingFormat
import id.walt.crypto2.jose.CompactJws
import id.walt.errors.HttpStatusError
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.clientidprefix.prefixes.X509Hash
import id.walt.openid4vp.clientidprefix.prefixes.X509SanDns
import id.walt.registration.RegistrationCertificate
import id.walt.verifier.openid.models.credentials.AttestationFormat
import id.walt.webdatafetching.WebDataFetcher
import id.waltid.openid4vp.wallet.presentation.requireCurrentRegistration
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.time.Instant

class RegistrationStatusUnavailableException(cause: Throwable) :
    IllegalStateException("Registration certificate status is temporarily unavailable", cause), HttpStatusError {
    override val status = 503
}

/** Shared by redirect, request_uri and DC API resolution, before any credential selection. */
internal suspend fun ResolvedAuthorizationRequest.validateRegistrationCertificates(configuration: ClientIdTrustConfiguration): ResolvedAuthorizationRequest {
    val items = authorizationRequest.verifierInfo.orEmpty().filter { it.format == AttestationFormat.REGISTRATION_CERT }
    if (items.isEmpty()) return this
    val signed = this as? ResolvedAuthorizationRequest.AuthenticatedRequestObject
        ?: throw IllegalArgumentException("Registration certificates require an authenticated signed request")
    val trust = requireNotNull(configuration.registrationCertificates) { "No relying-party registration trust is configured" }
    val clientId = signed.authentication.clientId
    val accessCertificate = if (clientId is X509Hash || clientId is X509SanDns) {
        val header = CompactJws.decodeUnverified(signed.requestObject).protectedHeader
        val chain = requireNotNull(header["x5c"] as? JsonArray) { "Authenticated request has no access certificate" }
        val encoded = requireNotNull((chain.firstOrNull() as? JsonPrimitive)?.takeIf { it.isString }?.content)
        X509CertificateUtil.parseCertificateDerEncoded(ByteString(encoded.decodeFromBase64()))
    } else null
    val attributes = accessCertificate?.let { DistinguishedName.ofString(it.data.subjectDn).rdnList.flatten() }
    val expectedSubject = trust.subjects[clientId.rawValue] ?: run {
        val organization = attributes.orEmpty().filter { it.type.oid == "2.5.4.97" }
        val identifiers = organization.ifEmpty { attributes.orEmpty().filter { it.type.oid == "2.5.4.5" } }
        require(identifiers.size == 1) { "The authenticated verifier has no unambiguous registered identity" }
        identifiers.single().value
    }
    val query = requireNotNull(authorizationRequest.dcqlQuery) { "Registration checking requires dcql_query" }
    query.precheck()
    val requestedIds = query.credentials.mapTo(mutableSetOf()) { it.id }
    val coveredIds = mutableSetOf<String>()
    val validatedRegistrations = mutableListOf<RegistrationCertificate>()
    for (item in items) {
        val ids = item.credentialIds ?: requestedIds.toList()
        require(ids.isNotEmpty() && ids.distinct().size == ids.size && requestedIds.containsAll(ids)) {
            "Registration credential_ids must reference existing credential queries"
        }
        try {
            val compact = if (item.data.count { it == '.' } == 2) item.data else
                item.data.decodeFromBase64Url().decodeToString(throwOnInvalidSequence = true)
            val registration = RegistrationCertificate.parse(compact)
            if (accessCertificate != null) {
                val names = attributes.orEmpty().filter { it.type.oid == "2.5.4.3" }
                val name = (registration.claims["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: (registration.claims["sub_ln"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                require(names.size == 1 && name != null && names.single().value == name) {
                    "Registration name does not match the authenticated access certificate"
                }
            }
            // Refuse over-asking before contacting any status endpoint.
            registration.requireAuthorizedRequest(query.copy(credentials = query.credentials.filter { it.id in ids }, credentialSets = null))
            // Authenticate every registration locally before evaluating any remote status.
            registration.validate(trust.anchors, expectedSubject, checkStatus = {})
            validatedRegistrations.add(registration)
            coveredIds.addAll(ids)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalArgumentException) {
            throw failure
        } catch (failure: Exception) {
            throw IllegalArgumentException("Invalid relying-party registration certificate", failure)
        }
    }
    require(coveredIds == requestedIds) { "Registration certificates do not cover every requested credential query" }
    suspend fun validateStatus(registration: RegistrationCertificate): Instant {
        try {
            return trust.checkStatus?.let { checker ->
                checker(registration)
                // Custom checkers provide no freshness deadline, so check them again before disclosure.
                Clock.System.now()
            } ?: checkRegistrationStatus(registration)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: CredentialStatusException) {
            when (failure.reason) {
                CheckFailure.Reason.TRANSPORT, CheckFailure.Reason.TIMEOUT, is CheckFailure.RateLimited ->
                    throw RegistrationStatusUnavailableException(failure)
                else -> throw IllegalArgumentException("Registration certificate status could not be validated", failure)
            }
        } catch (failure: IllegalArgumentException) {
            throw failure
        } catch (failure: Exception) {
            throw IllegalArgumentException("Registration certificate status could not be validated", failure)
        }
    }
    val statusRegistrations = validatedRegistrations.filter { "status" in it.claims }
    var statusDeadline = statusRegistrations.map { validateStatus(it) }.minOrNull()
    val recheckStatus: (suspend () -> Unit)? = if (statusRegistrations.isEmpty()) null else suspend {
        val deadline = statusDeadline
        if (deadline == null || Clock.System.now() >= deadline) {
            statusDeadline = statusRegistrations.map { validateStatus(it) }.minOrNull()
        }
    }
    val expiresAt = validatedRegistrations.flatMap { registration ->
        registration.certificateChain.map { it.data.validity.notAfter } + listOfNotNull(
            (registration.claims["exp"] as? JsonPrimitive)?.longOrNull?.let(Instant::fromEpochSeconds),
        )
    }.minOrNull()
    requireCurrentRegistration(expiresAt, Clock.System.now())
    return signed.copy(client = signed.client.copy(registrationExpiresAt = expiresAt, recheckRegistrationStatus = recheckStatus))
}

private suspend fun checkRegistrationStatus(certificate: RegistrationCertificate): Instant {
    val publicKey = certificate.certificateChain.first()
        .restoreSubjectPublicKey(X509CertificateUtil.services.cryptoRuntime)
    val jwk = requireNotNull(publicKey.capabilities.publicKeyExporter).exportPublicKey(KeyEncodingFormat.JWK) as EncodedKey.Jwk
    val key = JWKKey.importJWK(jwk.data.toByteArray().decodeToString()).getOrThrow()
    val status = requireNotNull(certificate.claims["status"] as? JsonObject) { "Invalid registration status reference" }
    return WebDataFetcher("WALLET_REGISTRATION_STATUS").use { fetcher ->
        requireClearJwtStatus(status, key, fetcher.httpClient)
    }
}
