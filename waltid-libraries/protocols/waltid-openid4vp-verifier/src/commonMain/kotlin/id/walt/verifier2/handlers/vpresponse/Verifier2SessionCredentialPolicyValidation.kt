package id.walt.verifier2.handlers.vpresponse

import id.walt.credentials.formats.DigitalCredential
import id.walt.crypto.utils.MAX_STORED_JSON_TEXT
import id.walt.policies2.vc.WebhookPolicyException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.policies2.vc.ExpirationDatePolicyException
import id.walt.policies2.vc.NotBeforePolicyException
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vc.policies.CredentialVerificationPolicy2
import id.walt.policies2.vc.policies.ETSITrustListPolicy
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.policies2.vc.policies.PolicyServiceKey
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.RevocationPolicy
import id.walt.policies2.vc.policies.VicalPolicy
import id.walt.policies2.vc.policies.X509TrustPolicy
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import id.walt.policies2.vc.policies.status.signature.delegatedStatusSignerAuthorizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import id.walt.verifier2.data.Verification2Session
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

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

        val general = policies.vc_policies?.policies.orEmpty()
        val results = validatedCredentials.flatMap { (queryId, credentials) ->
            val specific = policies.specific_vc_policies?.get(queryId)?.policies.orEmpty()
            credentials.mapIndexed { index, credential ->
                async(Dispatchers.Default) {
                    val checks = evaluateCredential(queryId, index, credential, general + specific, context)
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

    private suspend fun evaluateCredential(
        queryId: String,
        index: Int,
        credential: DigitalCredential,
        policies: List<CredentialVerificationPolicy2>,
        context: PolicyExecutionContext,
    ): List<CredentialPolicyResult> = coroutineScope {
        // Evaluate each VICAL source once per credential, only when its policy needs it.
        val vicalSources = policies.filterIsInstance<VicalPolicy>()
            .distinctBy { it.vicalUrl ?: it.vical }.associate { policy ->
                (policy.vicalUrl ?: policy.vical) to async(start = CoroutineStart.LAZY) {
                    try {
                        Result.success(policy.resolveVicalBytes())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                }
            }
        suspend fun VicalPolicy.bytesForEvaluation() =
            vicalSources.getValue(vicalUrl ?: vical).await().getOrThrow()

        // ETSI trust decisions are scoped to this credential and its applicable policies.
        val trustChecks = policies.filterIsInstance<ETSITrustListPolicy>().distinct().associateWith { policy ->
            async {
                var issuingCa: String? = null
                val result = policy.verifyWithIssuingCa(credential, context) { issuingCa = it }
                result to issuingCa.takeIf { result.isSuccess }
            }
        }
        val statusAuthorizers = policies.mapNotNull { policy ->
            when (policy) {
                is VicalPolicy -> StatusListSignerAuthorizer { request ->
                    policy.authorizeStatusListSigner(request) { policy.bytesForEvaluation() }
                }
                is X509TrustPolicy -> policy.statusListSignerAuthorizer()
                else -> null
            }
        }
        val credentialContext = if (statusAuthorizers.isEmpty() && trustChecks.isEmpty()) context else {
            val configured = context.getService<StatusListSignerAuthorizer>(PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER)
            PolicyExecutionContext(context.services + (PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER to
                StatusListSignerAuthorizer { request ->
                    configured?.authorize(request) == true || statusAuthorizers.any { it.authorize(request) } ||
                        trustChecks.values.any { check ->
                            check.await().second?.let { delegatedStatusSignerAuthorizer(it).authorize(request) } == true
                        }
                }))
        }
        suspend fun verify(policy: CredentialVerificationPolicy2): CredentialPolicyResult {
            val result = try {
                when (policy) {
                    is ETSITrustListPolicy -> trustChecks.getValue(policy).await().first
                    is VicalPolicy -> policy.verifyWithVicalSource(credential) { policy.bytesForEvaluation() }
                    else -> policy.verify(credential, credentialContext)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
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
            val signatures = policies.filterIsInstance<CredentialSignaturePolicy>().associateWith { verify(it) }
            val signatureFailed = signatures.values.any { !it.success }
            policies.map { policy ->
                async {
                    signatures[policy] ?: if (signatureFailed && (policy is StatusPolicy || policy is RevocationPolicy)) {
                        CredentialPolicyResult(
                            policy = policy,
                            success = false,
                            error = "Status check skipped because issuer signature verification failed",
                            queryId = queryId,
                            credentialIndex = index,
                        )
                    } else verify(policy)
                }
            }.awaitAll()
        } finally {
            vicalSources.values.forEach { it.cancel() }
        }
    }
}
