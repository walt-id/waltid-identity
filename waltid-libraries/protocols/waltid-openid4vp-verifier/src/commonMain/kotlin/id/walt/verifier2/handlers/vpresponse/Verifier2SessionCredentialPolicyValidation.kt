package id.walt.verifier2.handlers.vpresponse

import id.walt.credentials.formats.DigitalCredential
import id.walt.crypto.utils.MAX_STORED_JSON_TEXT
import id.walt.policies2.vc.WebhookPolicyException
import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.policies2.vc.ExpirationDatePolicyException
import id.walt.policies2.vc.NotBeforePolicyException
import id.walt.policies2.vc.policies.AuthenticatedStatusRejection
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vc.policies.CredentialVerificationPolicy2
import id.walt.policies2.vc.policies.StatusSignerTrustPolicy
import id.walt.policies2.vc.policies.VerifiedStatusSignerTrust
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.policies2.vc.policies.PolicyServiceKey
import id.walt.policies2.vc.policies.RevocationPolicy
import id.walt.policies2.vc.policies.VicalPolicy
import id.walt.policies2.vc.policies.X509TrustPolicy
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import id.walt.verifier2.data.Verification2Session
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object Verifier2SessionCredentialPolicyValidation {

    private val log = KotlinLogging.logger {}

    @Serializable
    data class CredentialPolicyResults(
        @SerialName("vc_policies")
        val vcPolicies: List<CredentialPolicyResult>,

        @SerialName("specific_vc_policies")
        val specificVcPolicies: Map<String, List<CredentialPolicyResult>>
    )

    suspend fun validateCredentialPolicies(
        policies: Verification2Session.DefinedVerificationPolicies,
        validatedCredentials: Map<String, List<DigitalCredential>>,
        context: PolicyExecutionContext = PolicyExecutionContext.Empty
    ): CredentialPolicyResults = evaluatePolicies(policies, validatedCredentials, context, presentationId = null).results

    // Keep diagnostics separate from serialized results and collect them only after all checks finish.
    internal class Evaluation(
        val results: CredentialPolicyResults,
        val statusRejections: List<AuthenticatedStatusRejection>,
    )

    private class PolicyCheck(
        val result: CredentialPolicyResult,
        val revocation: AuthenticatedStatusRejection.Mechanism? = null,
    )

    internal suspend fun evaluatePolicies(
        policies: Verification2Session.DefinedVerificationPolicies,
        validatedCredentials: Map<String, List<DigitalCredential>>,
        context: PolicyExecutionContext,
        presentationId: String?,
    ): Evaluation = coroutineScope {
        val sessionId = context.services[PolicyServiceKey.VERIFICATION_SESSION_ID] as? String
        val evaluations = validatedCredentials.flatMap { (queryId, credentials) ->
            val general = policies.vc_policies?.policies.orEmpty()
            val specific = policies.specific_vc_policies?.get(queryId)?.policies.orEmpty()
            credentials.mapIndexed { index, credential ->
                async(Dispatchers.Default) {
                    val applicable = general + specific
                    val checks = evaluateCredential(queryId, index, credential, applicable, context)
                    val results = checks.map { it.result }
                    val rejections = if (sessionId.isNullOrBlank() || presentationId.isNullOrBlank()) {
                        emptyList()
                    } else checks.mapNotNull { check ->
                        check.revocation?.let { AuthenticatedStatusRejection(sessionId, presentationId, queryId, index, it) }
                    }
                    val policyResults = CredentialPolicyResults(
                        results.take(general.size),
                        if (specific.isEmpty()) emptyMap() else mapOf(queryId to results.drop(general.size)),
                    )
                    Evaluation(policyResults, rejections)
                }
            }
        }.awaitAll()
        val results = CredentialPolicyResults(
            vcPolicies = evaluations.flatMap { it.results.vcPolicies },
            specificVcPolicies = evaluations.flatMap { it.results.specificVcPolicies.entries }
                .groupBy({ it.key }, { it.value }).mapValues { (_, groups) -> groups.flatten() },
        )
        Evaluation(results, evaluations.flatMap { it.statusRejections })
    }

    private suspend fun evaluateCredential(
        queryId: String,
        index: Int,
        credential: DigitalCredential,
        policies: List<CredentialVerificationPolicy2>,
        context: PolicyExecutionContext,
    ): List<PolicyCheck> = coroutineScope {
        // Each credential evaluation uses one immutable snapshot of each configured VICAL source.
        val vicalSources = policies.filterIsInstance<VicalPolicy>()
            .distinctBy { it.vicalUrl ?: it.vical }.associate { policy ->
                (policy.vicalUrl ?: policy.vical) to async(start = CoroutineStart.LAZY) {
                    try { Result.success(policy.resolveVicalBytes()) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { Result.failure(error) }
                }
            }
        suspend fun VicalPolicy.bytesForEvaluation() =
            vicalSources.getValue(vicalUrl ?: vical).await().getOrThrow()
        // Only decisions for this credential and its applicable policies can supply its issuer.
        val checkTokenStatus = policies.any { it is StatusPolicy && it.checksTokenStatusList }
        val trustChecks = policies.filterIsInstance<StatusSignerTrustPolicy>().distinct().associateWith { policy ->
            async {
                var trust: VerifiedStatusSignerTrust? = null
                val collect: (VerifiedStatusSignerTrust) -> Unit = { trust = it }
                val result = if (policy is VicalPolicy) {
                    policy.verifyWithVicalSource(credential, checkTokenStatus, collect) { policy.bytesForEvaluation() }
                } else policy.verifyWithStatusSignerTrust(credential, context, checkTokenStatus, collect)
                result to trust.takeIf { result.isSuccess }
            }
        }
        val statusAuthorizers = policies.mapNotNull { policy ->
            when (policy) {
                is VicalPolicy -> StatusListSignerAuthorizer { request ->
                    trustChecks.getValue(policy).await().first.isSuccess &&
                        policy.authorizeStatusListSigner(request) { policy.bytesForEvaluation() }
                }
                is X509TrustPolicy -> policy.statusListSignerAuthorizer()
                else -> null
            }
        }
        val credentialContext = if (statusAuthorizers.isEmpty()) context else {
            val configured = context.getService<StatusListSignerAuthorizer>(PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER)
            PolicyExecutionContext(context.services + (PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER to
                StatusListSignerAuthorizer { request ->
                    configured?.authorize(request) == true || statusAuthorizers.any { it.authorize(request) }
                }))
        }
        suspend fun verify(policy: CredentialVerificationPolicy2): PolicyCheck {
            var revocation: AuthenticatedStatusRejection.Mechanism? = null
            val result = try {
                when (policy) {
                    is StatusSignerTrustPolicy -> trustChecks.getValue(policy).await().first
                    is StatusPolicy -> policy.verifyAndReportRevocation(
                        credential, credentialContext, trustChecks.values.mapNotNull { it.await().second },
                    ) { revocation = it }
                    else -> policy.verify(credential, credentialContext)
                }
            } catch (cause: Exception) {
                Result.failure(cause)
            }
            val cause = result.exceptionOrNull()
            val denial = (cause as? WebhookPolicyException)?.response
            val genericError = "Credential did not pass the '${policy.id}' policy"
            val error = when (cause) {
                null -> null
                is CancellationException -> throw cause
                is Error -> throw cause
                is WebhookPolicyException -> listOf("reason", "message", "error").firstNotNullOfOrNull { field ->
                    val value = (denial as? JsonObject)?.get(field) as? JsonPrimitive
                    value?.takeIf { it.isString && it.content.isNotBlank() }?.content
                        ?.take(MAX_STORED_JSON_TEXT)?.trimEnd { it.isHighSurrogate() }
                } ?: genericError
                is ExpirationDatePolicyException -> "Credential has expired"
                is NotBeforePolicyException -> "Credential is not yet valid"
                else -> {
                    log.warn { "Credential policy '${policy.id}' failed for '$queryId' credential #$index (${cause::class.simpleName})" }
                    genericError
                }
            }
            val check = CredentialPolicyResult(policy, result.isSuccess, result.getOrNull() ?: denial, error, queryId, index)
            return PolicyCheck(check, revocation)
        }
        try {
            val signatures = policies.filterIsInstance<CredentialSignaturePolicy>()
                .associateWith { verify(it) }
            val signatureFailed = signatures.values.any { !it.result.success }
            policies.map { policy ->
                async {
                    signatures[policy] ?: if (signatureFailed && (policy is StatusPolicy || policy is RevocationPolicy)) {
                        PolicyCheck(CredentialPolicyResult(policy = policy, success = false,
                            error = "Status check skipped because issuer signature verification failed",
                            queryId = queryId, credentialIndex = index))
                    } else verify(policy)
                }
            }.awaitAll()
        } finally {
            vicalSources.values.forEach { it.cancel() }
        }
    }
}
