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
import id.walt.policies2.vc.policies.StatusDecisionObserver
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
    ): CredentialPolicyResults = coroutineScope {

        val results = validatedCredentials.flatMap { (queryId, credentials) ->
            val general = policies.vc_policies?.policies.orEmpty()
            val specific = policies.specific_vc_policies?.get(queryId)?.policies.orEmpty()
            credentials.mapIndexed { index, credential ->
                async(Dispatchers.Default) {
                    val applicable = general + specific
                    val checks = evaluateCredential(queryId, index, credential, applicable, context)
                    CredentialPolicyResults(
                        checks.take(general.size),
                        if (specific.isEmpty()) emptyMap() else mapOf(queryId to checks.drop(general.size)),
                    )
                }
            }
        }.awaitAll()
        CredentialPolicyResults(
            vcPolicies = results.flatMap { it.vcPolicies },
            specificVcPolicies = results.flatMap { it.specificVcPolicies.entries }
                .groupBy({ it.key }, { it.value }).mapValues { (_, groups) -> groups.flatten() },
        )
    }

    private fun PolicyExecutionContext.reportRejection(
        queryId: String,
        index: Int,
        mechanism: AuthenticatedStatusRejection.Mechanism,
    ) {
        val observer = getService<StatusDecisionObserver>(PolicyServiceKey.STATUS_DECISION_OBSERVER) ?: return
        val sessionId = getService<String>(PolicyServiceKey.VERIFICATION_SESSION_ID) ?: return
        val presentationId = getService<String>(PolicyServiceKey.VERIFICATION_PRESENTATION_ID) ?: return
        try {
            observer.onRejected(AuthenticatedStatusRejection(sessionId, presentationId, queryId, index, mechanism))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Diagnostics must not change the credential decision or expose observer data in logs.
            log.warn { "Status decision observer failed" }
        }
    }

    private suspend fun evaluateCredential(
        queryId: String,
        index: Int,
        credential: DigitalCredential,
        policies: List<CredentialVerificationPolicy2>,
        context: PolicyExecutionContext,
    ): List<CredentialPolicyResult> = coroutineScope {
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
        suspend fun verify(policy: CredentialVerificationPolicy2): CredentialPolicyResult {
            val result = try {
                when (policy) {
                    is StatusSignerTrustPolicy -> trustChecks.getValue(policy).await().first
                    is StatusPolicy -> policy.verifyWithStatusSignerTrust(
                        credential, credentialContext, trustChecks.values.mapNotNull { it.await().second },
                    ) { mechanism -> credentialContext.reportRejection(queryId, index, mechanism) }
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
            return CredentialPolicyResult(policy, result.isSuccess, result.getOrNull() ?: denial, error, queryId, index)
        }
        try {
            val signatures = policies.filterIsInstance<CredentialSignaturePolicy>()
                .associateWith { verify(it) }
            val signatureFailed = signatures.values.any { !it.success }
            policies.map { policy ->
                async {
                    signatures[policy] ?: if (signatureFailed && (policy is StatusPolicy || policy is RevocationPolicy)) {
                        CredentialPolicyResult(policy = policy, success = false,
                            error = "Status check skipped because issuer signature verification failed",
                            queryId = queryId, credentialIndex = index)
                    } else verify(policy)
                }
            }.awaitAll()
        } finally {
            vicalSources.values.forEach { it.cancel() }
        }
    }
}
