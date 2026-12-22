package id.walt.verifier2.handlers.sessioncreation

import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.dcql.models.DcqlQuery
import id.walt.errors.ClientRequestException
import id.walt.registration.RegistrationCertificate
import id.walt.verifier.openid.models.credentials.AttestationFormat
import id.walt.verifier2.data.DcApiAnnexCFlowSetup
import id.walt.verifier2.data.VerificationSessionSetup
import id.walt.verifier2.data.buildRequestedElementsDcqlQuery
import kotlinx.coroutines.CancellationException

/** An operator's registration or query cannot be used to create the requested session. */
class RegistrationPreflightException(message: String, cause: Throwable? = null) : ClientRequestException(message, cause)

/**
 * Check before generating a request or storing a session. This checks the operator's supplied permissions,
 * not registrar trust: the wallet still authenticates the verifier and validates registration trust/status.
 */
suspend fun VerificationSessionSetup.requireRegisteredRequest() {
    val registrations = core.verifierInfo.orEmpty().filter { it.format == AttestationFormat.REGISTRATION_CERT }
    if (registrations.isEmpty()) return
    val query = core.dcqlQuery ?: core.requestedElements?.let(::buildRequestedElementsDcqlQuery)
        ?: throw RegistrationPreflightException("Registration pre-check requires a credential query")
    val requestedIds = query.credentials.mapTo(mutableSetOf()) { it.id }
    val coveredIds = mutableSetOf<String>()
    for (item in registrations) {
        val ids = item.credentialIds ?: requestedIds.toList()
        if (ids.isEmpty() || ids.distinct().size != ids.size || !requestedIds.containsAll(ids)) {
            throw RegistrationPreflightException("Registration credential_ids must reference existing credential queries")
        }
        val certificate = try {
            val compact = if (item.data.count { it == '.' } == 2) item.data else
                item.data.decodeFromBase64Url().decodeToString(throwOnInvalidSequence = true)
            RegistrationCertificate.parse(compact).also { it.verifySignature() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw RegistrationPreflightException("Invalid registration certificate in verifier_info", failure)
        }
        try {
            val credentials = query.credentials.filter { it.id in ids }.mapIndexed { index, credential ->
                // Annex C requestedElements uses document types as internal IDs, not OpenID4VP query IDs.
                val generated = if (this is DcApiAnnexCFlowSetup) {
                    // Our Annex C DeviceRequest builder marks every requested element as not retained.
                    credential.copy(claims = credential.claims?.map { it.copy(intentToRetain = false) })
                } else credential
                if (core.dcqlQuery == null) generated.copy(id = "registration_$index") else generated
            }
            certificate.requireAuthorizedRequest(DcqlQuery(credentials))
        } catch (failure: IllegalArgumentException) {
            throw RegistrationPreflightException("Credential query exceeds the registration certificate's permissions", failure)
        }
        coveredIds.addAll(ids)
    }
    if (coveredIds != requestedIds) {
        throw RegistrationPreflightException("Registration certificates do not cover every requested credential query")
    }
}
