package id.walt.verifier2.handlers.vpresponse

import id.walt.credentials.formats.DigitalCredential
import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.policies2.vc.policies.CredentialVerificationPolicy2
import id.walt.policies2.vc.policies.ETSITrustListPolicy
import id.walt.policies2.vc.policies.VerifiedStatusSignerTrust
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.verifier2.data.Verification2Session
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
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

    private suspend fun evaluateCredential(
        queryId: String,
        index: Int,
        credential: DigitalCredential,
        policies: List<CredentialVerificationPolicy2>,
        context: PolicyExecutionContext,
    ): List<CredentialPolicyResult> = coroutineScope {
        // Only decisions for this credential and its applicable policies can supply its issuer.
        val trustChecks = policies.filterIsInstance<ETSITrustListPolicy>().distinct().associateWith { policy ->
            async {
                var trust: VerifiedStatusSignerTrust? = null
                val result = policy.verifyWithStatusSignerTrust(credential, context) { trust = it }
                result to trust.takeIf { result.isSuccess }
            }
        }
        policies.map { policy ->
            async {
                val result = try {
                    when (policy) {
                        is ETSITrustListPolicy -> trustChecks.getValue(policy).await().first
                        is StatusPolicy -> policy.verifyWithStatusSignerTrust(
                            credential, context, trustChecks.values.mapNotNull { it.await().second },
                        )
                        else -> policy.verify(credential, context)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    log.warn(e) { "Policy '${policy.id}' failed for '$queryId' credential#$index" }
                    Result.failure(e)
                }
                CredentialPolicyResult(policy, result.isSuccess, result.getOrNull(), result.exceptionOrNull()?.message, queryId, index)
            }
        }.awaitAll()
    }
}
