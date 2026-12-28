package id.walt.policies2.vc.policies

import id.walt.credentials.formats.DigitalCredential
import id.walt.policies2.vc.policies.status.StatusPolicyImplementation.verifyRevocation
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement


@Serializable
@SerialName("revoked-status-list")
class RevocationPolicy : CredentialVerificationPolicy2() {

    override val id: String = "revoked-status-list"

    override suspend fun verify(
        credential: DigitalCredential,
        context: PolicyExecutionContext
    ): Result<JsonElement> =
        verifyRevocation(
            credential,
            context.getService<StatusListSignerAuthorizer>(PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER),
        )
}
