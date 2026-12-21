package id.walt.openid4vp.conformance.testplans.plans.vp.verifier

import id.walt.credentials.formats.SdJwtCredential
import id.walt.credentials.presentations.DcSdJwtPresentationValidationError
import id.walt.credentials.presentations.formats.MsoMdocPresentation
import id.walt.dcql.DcqlDisclosure
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.RawDcqlCredential
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.mdoc.verification.MdocVerificationContext
import id.walt.mdoc.verification.MdocVerifier
import id.walt.mdoc.verification.verifyDeviceAuthentication
import id.walt.openid4vp.conformance.testplans.runner.req.ExpectedVerifierOutcome
import id.walt.policies2.vc.policies.AuthenticatedStatusRejection
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vp.policies.AudienceCheckSdJwtVPPolicy
import id.walt.policies2.vp.policies.DeviceAuthMdocVpPolicy
import id.walt.policies2.vp.policies.KbJwtIatCheckSdJwtVPPolicy
import id.walt.policies2.vp.policies.KbJwtSignatureSdJwtVPPolicy
import id.walt.policies2.vp.policies.NonceCheckSdJwtVPPolicy
import id.walt.policies2.vp.policies.SdHashCheckSdJwtVPPolicy
import id.walt.verifier2.data.DcqlFulfillmentFailure
import id.walt.verifier2.data.SessionFailure
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.data.Verification2Session.VerificationSessionStatus.FAILED
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

internal data class VerifierSessionCheck(val error: String? = null, val confirmedRejection: String? = null)

/** Match only the decision for the one credential requested in this HAIP session. */
internal suspend fun checkVerifierSession(
    module: String,
    session: Verification2Session,
    expectedSessionId: String,
    query: CredentialQuery?,
    expected: ExpectedVerifierOutcome,
    statusRejection: AuthenticatedStatusRejection? = null,
): VerifierSessionCheck {
    if (expectedSessionId.isBlank() || session.id != expectedSessionId) {
        return VerifierSessionCheck("Verifier returned a different session")
    }
    RevocationCheck.entries.singleOrNull { it.module == module }?.let {
        val failure = it.failureReason(session, expectedSessionId, query?.id, statusRejection)
        if (failure != null) return VerifierSessionCheck(failure)
        if (query == null || query != session.authorizationRequest.dcqlQuery?.credentials?.singleOrNull()) {
            return VerifierSessionCheck("Verifier did not use the requested credential query")
        }
        return VerifierSessionCheck(confirmedRejection = it.name)
    }
    if (expected.fullPlanStatus != FAILED) return VerifierSessionCheck()
    if (session.status != FAILED) {
        return VerifierSessionCheck("Verifier did not report a rejection for this session")
    }
    if (query == null || query != session.authorizationRequest.dcqlQuery?.credentials?.singleOrNull()) {
        return VerifierSessionCheck("Verifier did not use the requested credential query")
    }
    val check = VerifierRejection.entries.singleOrNull { it.module == module }
        ?: return VerifierSessionCheck("No verifier rejection check is defined for this module")
    return if (check.matches(session, query)) VerifierSessionCheck(confirmedRejection = check.name)
        else VerifierSessionCheck("Verifier rejection did not establish the expected ${check.name} failure")
}

internal enum class VerifierRejection(suffix: String) {
    WRONG_VCT("wrong-vct"),
    CREDENTIAL_SIGNATURE("invalid-credential-signature"),
    KB_SIGNATURE("invalid-kb-jwt-signature"),
    SD_HASH("invalid-sd-hash"),
    NONCE("invalid-kb-jwt-nonce"),
    AUDIENCE("invalid-kb-jwt-aud"),
    IAT_PAST("kb-jwt-iat-in-past"),
    IAT_FUTURE("kb-jwt-iat-in-future"),
    SESSION_TRANSCRIPT("invalid-session-transcript");

    val module = "oid4vp-1final-verifier-$suffix"

    suspend fun matches(session: Verification2Session, query: CredentialQuery): Boolean {
        when (val failure = session.failure) {
            is SessionFailure.DcqlFulfillment -> return this == WRONG_VCT &&
                failure.failure == DcqlFulfillmentFailure(missingQueryIds = setOf(query.id)) &&
                session.hasUnrequestedType(query)
            is SessionFailure.VcPolicyViolations -> {
                // Verifier2 skips status on issuer signature failure and records both as violations.
                val violations = failure.violations
                return this == CREDENTIAL_SIGNATURE && violations.size == 2 &&
                    violations.all { !it.success && it.queryId == query.id && it.credentialIndex == 0 } &&
                    violations.count { it.policy is CredentialSignaturePolicy } == 1 &&
                    violations.count { it.policy is StatusPolicy } == 1
            }
            is SessionFailure.PresentationValidation -> {
                val (id, result) = failure.failedPolicies.onlyQuery(query.id)?.entries?.singleOrNull() ?: return false
                val policy = result.policyExecuted
                if (policy.id != id || result.success || result.errors.size != 1) return false
                // These are allowlisted enum descriptions from PolicyRunError.publicView(). Never
                // inspect the session's free-form reason or match substrings in exception messages.
                fun reports(error: DcSdJwtPresentationValidationError) = result.errors.single().message == error.errorMessage
                return when (this) {
                    KB_SIGNATURE -> policy is KbJwtSignatureSdJwtVPPolicy &&
                        reports(DcSdJwtPresentationValidationError.SIGNATURE_VERIFICATION_FAILED)
                    SD_HASH -> policy is SdHashCheckSdJwtVPPolicy && reports(DcSdJwtPresentationValidationError.SD_HASH_MISMATCH)
                    NONCE -> policy is NonceCheckSdJwtVPPolicy && reports(DcSdJwtPresentationValidationError.NONCE_MISMATCH)
                    AUDIENCE -> policy is AudienceCheckSdJwtVPPolicy && reports(DcSdJwtPresentationValidationError.AUDIENCE_MISMATCH)
                    IAT_PAST, IAT_FUTURE -> policy is KbJwtIatCheckSdJwtVPPolicy &&
                        session.issuedOutsideWindow(query.id, policy, past = this == IAT_PAST)
                    SESSION_TRANSCRIPT -> policy is DeviceAuthMdocVpPolicy && session.hasInvalidTranscript(query.id)
                    else -> false
                }
            }
            else -> return false
        }
    }
}

private fun <T> Map<String, T>.onlyQuery(id: String): T? = if (size == 1) this[id] else null

// Missing presentations and missing claims produce the same DCQL failure. Check that the
// credential returned for this query meets every constraint except the requested type.
private fun Verification2Session.hasUnrequestedType(query: CredentialQuery): Boolean {
    val meta = query.meta as? SdJwtVcMeta ?: return false
    val credential = presentedCredentials?.onlyQuery(query.id)?.singleOrNull() as? SdJwtCredential ?: return false
    val vct = credential.credentialData["vct"] as? JsonPrimitive ?: return false
    if (!vct.isString || vct.content.isBlank() || vct.content in meta.vctValues) return false
    val presented = RawDcqlCredential(
        query.id, credential.format, credential.credentialData,
        credential.disclosures?.map { DcqlDisclosure(it.name, it.value, it.location) },
    )
    return DcqlMatcher.matchCredential(query.copy(meta = SdJwtVcMeta(listOf(vct.content))), presented).isSuccess
}

// The failed freshness policy does not expose a direction. The successful signature policy
// retains the authenticated iat. Verification occurred between creation and this observation
// of the completed session. A session may have no expiration date.
private fun Verification2Session.issuedOutsideWindow(
    queryId: String,
    policy: KbJwtIatCheckSdJwtVPPolicy,
    past: Boolean,
): Boolean {
    val signature = presentationValidationResults?.onlyQuery(queryId)?.values?.singleOrNull {
        it.policyExecuted is KbJwtSignatureSdJwtVPPolicy && it.success && it.errors.isEmpty()
    } ?: return false
    val claims = signature.results["verified_kb_jwt_content"] as? JsonObject ?: return false
    val iat = claims["iat"] as? JsonPrimitive ?: return false
    val issued = Instant.fromEpochSeconds(iat.takeUnless { it.isString }?.longOrNull ?: return false)
    val skew = policy.maxAgeMinutes.minutes
    return if (past) issued < creationDate - skew else issued > Clock.System.now() + skew
}

// The device-auth policy also rejects malformed signatures. Confirm the retained signature
// verifies over the exact transcript used by suite 5.3.4's InvalidateNonce condition.
private suspend fun Verification2Session.hasInvalidTranscript(queryId: String): Boolean {
    val presentation = presentedPresentations?.onlyQuery(queryId)?.singleOrNull() as? MsoMdocPresentation ?: return false
    val context = MdocVerificationContext(
        expectedNonce = (authorizationRequest.nonce ?: return false) + "INVALID",
        expectedAudience = authorizationRequest.clientId ?: return false,
        responseUri = authorizationRequest.responseUri ?: return false,
        jwkThumbprint = jwkThumbprint ?: return false,
        isEncrypted = true,
    )
    return try {
        val mdoc = presentation.mdoc
        verifyDeviceAuthentication(mdoc.document, mdoc.documentMso, MdocVerifier.buildSessionTranscriptForContext(context))
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}
