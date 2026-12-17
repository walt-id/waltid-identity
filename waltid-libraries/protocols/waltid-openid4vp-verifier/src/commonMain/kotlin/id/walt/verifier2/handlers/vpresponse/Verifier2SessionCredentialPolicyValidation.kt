package id.walt.verifier2.handlers.vpresponse

import id.walt.credentials.formats.DigitalCredential
import id.walt.crypto.utils.MAX_STORED_JSON_TEXT
import id.walt.policies2.vc.WebhookPolicyException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.policies2.vc.policies.CredentialVerificationPolicy2
import id.walt.policies2.vc.policies.ETSITrustListPolicy
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.policies2.vc.policies.PolicyServiceKey
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.RevocationPolicy
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import id.walt.policies2.vc.policies.status.signature.delegatedStatusSignerAuthorizer
import kotlinx.coroutines.CancellationException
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
        // Trust results are scoped to this credential and its general/specific policies.
        val trustChecks = policies.filterIsInstance<ETSITrustListPolicy>().distinct().associateWith { policy ->
            async {
                var issuingCa: String? = null
                val result = policy.verifyWithIssuingCa(credential, context) { issuingCa = it }
                result to issuingCa.takeIf { result.isSuccess }
            }
        }
        val configured = context.getService<StatusListSignerAuthorizer>(PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER)
        val statusContext = if (trustChecks.isEmpty()) context else PolicyExecutionContext(
            context.services + (PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER to StatusListSignerAuthorizer { request ->
                configured?.authorize(request) == true || trustChecks.values.any { check ->
                    check.await().second?.let { delegatedStatusSignerAuthorizer(it).authorize(request) } == true
                }
            }),
        )
        policies.map { policy ->
            async {
                val result = try {
                    when (policy) {
                        is ETSITrustListPolicy -> trustChecks.getValue(policy).await().first
                        is StatusPolicy, is RevocationPolicy -> policy.verify(credential, statusContext)
                        else -> policy.verify(credential, context)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (cause: Exception) {
                    Result.failure(cause)
                }
                val cause = result.exceptionOrNull()
                if (cause is CancellationException) throw cause
                if (cause is Error) throw cause
                val denial = (cause as? WebhookPolicyException)?.response
                val error = if (cause is WebhookPolicyException) {
                    listOf("reason", "message", "error").firstNotNullOfOrNull { field ->
                        val value = (denial as? JsonObject)?.get(field) as? JsonPrimitive
                        value?.takeIf { it.isString && it.content.isNotBlank() }?.content
                            ?.take(MAX_STORED_JSON_TEXT)?.trimEnd { it.isHighSurrogate() }
                    } ?: "Credential did not pass the '${policy.id}' policy"
                } else cause?.message
                CredentialPolicyResult(policy, result.isSuccess, result.getOrNull() ?: denial, error, queryId, index)
            }
        }.awaitAll()
    }
}
