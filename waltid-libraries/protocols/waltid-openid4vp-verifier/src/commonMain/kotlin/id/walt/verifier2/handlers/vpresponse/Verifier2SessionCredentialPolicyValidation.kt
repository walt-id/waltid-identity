package id.walt.verifier2.handlers.vpresponse

import id.walt.credentials.formats.DigitalCredential
import id.walt.crypto.utils.MAX_STORED_JSON_TEXT
import id.walt.policies2.vc.WebhookPolicyException
import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.policies2.vc.ExpirationDatePolicyException
import id.walt.policies2.vc.NotBeforePolicyException
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vc.policies.CredentialVerificationPolicy2
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.policies2.vc.policies.PolicyServiceKey
import id.walt.policies2.vc.policies.RevocationPolicy
import id.walt.policies2.vc.policies.StatusPolicy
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

        val credentialJobs = validatedCredentials.flatMap { (queryId, credentials) ->
            credentials.mapIndexed { credentialIndex, credential ->
                async(Dispatchers.Default) {
                    // --- General VC Policies ---
                    val generalPolicies = policies.vc_policies?.policies.orEmpty()
                    // --- Specific VC Policies ---
                    val specificPolicies = policies.specific_vc_policies?.get(queryId)?.policies.orEmpty()
                    val allPolicies = generalPolicies + specificPolicies
                    // Each credential evaluation uses one immutable snapshot of each configured VICAL source.
                    val vicalSources = allPolicies.filterIsInstance<VicalPolicy>()
                        .distinctBy { it.vicalUrl ?: it.vical }.associate { policy ->
                            (policy.vicalUrl ?: policy.vical) to async(start = CoroutineStart.LAZY) {
                                try { Result.success(policy.resolveVicalBytes()) }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (error: Exception) { Result.failure(error) }
                            }
                        }
                    suspend fun VicalPolicy.bytesForEvaluation() =
                        vicalSources.getValue(vicalUrl ?: vical).await().getOrThrow()
                    val statusAuthorizers = allPolicies.mapNotNull { policy ->
                        when (policy) {
                            is VicalPolicy -> StatusListSignerAuthorizer { request ->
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
                        log.trace { "Validating '$queryId' credential#$credentialIndex with policy '${policy.id}'" }
                        val result = try {
                            if (policy is VicalPolicy) {
                                policy.verifyWithVicalSource(credential) { policy.bytesForEvaluation() }
                            } else policy.verify(credential, credentialContext)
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
                                value?.takeIf { it.isString && it.content.isNotBlank() }?.content?.take(MAX_STORED_JSON_TEXT)
                            } ?: genericError
                            is ExpirationDatePolicyException -> "Credential has expired"
                            is NotBeforePolicyException -> "Credential is not yet valid"
                            else -> {
                                log.warn { "Credential policy '${policy.id}' failed for '$queryId' credential #$credentialIndex (${cause::class.simpleName})" }
                                genericError
                            }
                        }
                        return CredentialPolicyResult(policy, result.isSuccess, result.getOrNull() ?: denial, error, queryId, credentialIndex)
                    }

                    // Authenticate before any status traffic. Explicit callers without a signature policy keep their configured behavior.
                    val signatureResults = allPolicies.filterIsInstance<CredentialSignaturePolicy>()
                        .map { policy -> async { policy to verify(policy) } }.awaitAll().toMap()
                    val signatureFailed = signatureResults.values.any { !it.success }
                    val results = allPolicies.map { policy ->
                        async {
                            signatureResults[policy] ?: if (signatureFailed && (policy is StatusPolicy || policy is RevocationPolicy)) {
                                CredentialPolicyResult(
                                    policy = policy,
                                    success = false,
                                    error = "Status check skipped because issuer signature verification failed",
                                    queryId = queryId,
                                    credentialIndex = credentialIndex,
                                )
                            } else verify(policy)
                        }
                    }.awaitAll()
                    // An inapplicable policy never starts its lazy source; do not leave that child pending.
                    vicalSources.values.forEach { it.cancel() }
                    CredentialPolicyResults(
                        vcPolicies = results.take(generalPolicies.size),
                        specificVcPolicies = if (specificPolicies.isEmpty()) emptyMap()
                        else mapOf(queryId to results.drop(generalPolicies.size)),
                    )
                }
            }
        }

        // --- Await all policy runs ---
        // Wait for all to finish
        val results = credentialJobs.awaitAll()
        // Group the specific results back into a Map<String, List<PolicyResult>>
        CredentialPolicyResults(
            vcPolicies = results.flatMap { it.vcPolicies },
            specificVcPolicies = results.flatMap { it.specificVcPolicies.entries }
                .groupBy({ it.key }, { it.value }).mapValues { (_, groups) -> groups.flatten() },
        )
    }
}
