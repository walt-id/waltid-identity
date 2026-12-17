package id.walt.policies2.vc

import id.walt.policies2.vc.policies.CredentialVerificationPolicy2
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@OptIn(ExperimentalSerializationApi::class, ExperimentalVersionOverloading::class)
@Serializable
data class CredentialPolicyResult(
    val policy: CredentialVerificationPolicy2,
    val success: Boolean,
    var result: JsonElement? = null,
    val error: String? = null,
    @SerialName("query_id")
    val queryId: String? = null,
    @SerialName("credential_index")
    val credentialIndex: Int? = null,
    /** The verifier omitted the provider's denial body to meet the session retention limit. */
    @IntroducedAt("2")
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("result_truncated")
    val resultTruncated: Boolean = false,
)
