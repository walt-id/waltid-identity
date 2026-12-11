package id.walt.policies2.vc.policies

import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.SdJwtCredential
import id.walt.policies2.vc.policies.status.StatusPolicyImplementation.verifyWithAttributes
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.model.StatusPolicyArgument
import id.walt.policies2.vc.policies.status.signature.PidRevocationServiceAuthorizer
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import id.walt.policies2.vc.policies.status.signature.delegatedStatusSignerAuthorizer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive


@Serializable
@SerialName("credential-status")
class StatusPolicy(
    private val argument: StatusPolicyArgument,
) : CredentialVerificationPolicy2() {

    override val id: String = "credential-status"

    override suspend fun verify(
        credential: DigitalCredential,
        context: PolicyExecutionContext
    ): Result<JsonElement> = verifyWithStatusSignerTrust(credential, context, emptyList())

    suspend fun verifyWithStatusSignerTrust(
        credential: DigitalCredential,
        context: PolicyExecutionContext,
        trust: List<VerifiedStatusSignerTrust>,
    ): Result<JsonElement> {
        val configured = context.getService<StatusListSignerAuthorizer>(PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER)
        if (argument !is IETFStatusPolicyAttribute || trust.isEmpty()) {
            return verifyWithAttributes(credential, argument, configured)
        }
        if (credential is SdJwtCredential && credential.credentialData["vct"] == JsonPrimitive("urn:eudi:pid:de:1")) {
            return verifyWithAttributes(credential, argument, PidRevocationServiceAuthorizer { chain ->
                trust.any { it.verifyPidRevocationChain(chain) }
            })
        }
        val delegates = trust.mapNotNull { it.issuingCa }.distinct().map(::delegatedStatusSignerAuthorizer)
        if (delegates.isEmpty()) return verifyWithAttributes(credential, argument, configured)
        return verifyWithAttributes(credential, argument) { request ->
            configured?.authorize(request) == true || delegates.any { it.authorize(request) }
        }
    }
}
