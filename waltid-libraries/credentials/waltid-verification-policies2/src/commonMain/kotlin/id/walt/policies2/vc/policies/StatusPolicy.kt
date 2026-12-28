package id.walt.policies2.vc.policies

import id.walt.credentials.formats.DigitalCredential
import id.walt.policies2.vc.policies.status.StatusPolicyImplementation.verifyWithRevocationReport
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.model.StatusPolicyArgument
import id.walt.policies2.vc.policies.status.model.AutoStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.model.OptionalStatusPolicyArgumentSerializer
import id.walt.policies2.vc.policies.status.signature.PidRevocationServiceAuthorizer
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import id.walt.policies2.vc.policies.status.signature.delegatedStatusSignerAuthorizer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement


@Serializable
@SerialName("credential-status")
class StatusPolicy(
    @Serializable(with = OptionalStatusPolicyArgumentSerializer::class)
    private val argument: StatusPolicyArgument = AutoStatusPolicyAttribute(),
) : CredentialVerificationPolicy2() {

    override val id: String = "credential-status"

    val checksTokenStatusList: Boolean get() = argument is IETFStatusPolicyAttribute || argument is AutoStatusPolicyAttribute

    override suspend fun verify(
        credential: DigitalCredential,
        context: PolicyExecutionContext
    ): Result<JsonElement> = verifyWithStatusSignerTrust(credential, context, emptyList())

    suspend fun verifyWithStatusSignerTrust(
        credential: DigitalCredential,
        context: PolicyExecutionContext,
        trust: List<VerifiedStatusSignerTrust>,
    ): Result<JsonElement> = verifyAndReportRevocation(credential, context, trust) {}

    /** Reports only an authenticated revocation disallowed by this policy. */
    suspend fun verifyAndReportRevocation(
        credential: DigitalCredential,
        context: PolicyExecutionContext,
        trust: List<VerifiedStatusSignerTrust>,
        onRejected: (AuthenticatedStatusRejection.Mechanism) -> Unit,
    ): Result<JsonElement> {
        suspend fun check(
            ietfAuthorizer: StatusListSignerAuthorizer?,
            w3cAuthorizer: StatusListSignerAuthorizer? = ietfAuthorizer,
        ) = verifyWithRevocationReport(credential, argument, ietfAuthorizer, w3cAuthorizer, onRejected)

        val configured = context.getService<StatusListSignerAuthorizer>(PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER)
        if (!checksTokenStatusList || trust.isEmpty()) {
            return check(configured)
        }
        val pidTrust = trust.filterIsInstance<VerifiedStatusSignerTrust.PidProvider>()
        if (pidTrust.isNotEmpty()) {
            val pidAuthorizer = PidRevocationServiceAuthorizer { chain, explicitAnchor ->
                pidTrust.any { it.verifyRevocationChain(chain, explicitAnchor) }
            }
            return check(pidAuthorizer)
        }
        val delegates = trust.filterIsInstance<VerifiedStatusSignerTrust.IssuingCa>()
            .map { it.certificate }.distinct().map(::delegatedStatusSignerAuthorizer)
        if (delegates.isEmpty()) return check(configured)
        val ietfAuthorizer = StatusListSignerAuthorizer { request ->
            configured?.authorize(request) == true || delegates.any { it.authorize(request) }
        }
        return check(ietfAuthorizer, configured)
    }
}
