package id.walt.policies2.vc.policies

import id.walt.credentials.formats.DigitalCredential
import id.walt.policies2.vc.policies.status.StatusPolicyImplementation.verifyWithAttributes
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.model.StatusPolicyArgument
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import id.walt.policies2.vc.policies.status.signature.delegatedStatusSignerAuthorizer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement


@Serializable
@SerialName("credential-status")
class StatusPolicy(
    private val argument: StatusPolicyArgument,
) : CredentialVerificationPolicy2() {

    override val id: String = "credential-status"

    override suspend fun verify(
        credential: DigitalCredential,
        context: PolicyExecutionContext
    ): Result<JsonElement> = verifyWithIssuingCas(credential, context, emptyList())

    suspend fun verifyWithIssuingCas(
        credential: DigitalCredential,
        context: PolicyExecutionContext,
        verifiedIssuingCas: List<String>,
    ): Result<JsonElement> {
        val configured = context.getService<StatusListSignerAuthorizer>(PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER)
        if (argument !is IETFStatusPolicyAttribute || verifiedIssuingCas.isEmpty()) {
            return verifyWithAttributes(credential, argument, configured)
        }
        val delegates = verifiedIssuingCas.map(::delegatedStatusSignerAuthorizer)
        return verifyWithAttributes(credential, argument) { request ->
            configured?.authorize(request) == true || delegates.any { it.authorize(request) }
        }
    }
}
