package id.walt.openid4vci.responses.credential

import id.walt.openid4vci.responses.OpenId4VciResponseHeaders
import id.walt.openid4vci.errors.CredentialError
import id.walt.openid4vci.requests.credential.encryption.CredentialEncryptionProfile
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * Credential response per OpenID4VCI credential endpoint.
 * Fields match the specification response body.
 */
@Serializable
data class CredentialResponse(
    val credentials: List<IssuedCredential>? = null,
    @SerialName("transaction_id") val transactionId: String? = null,
    val interval: Long? = null,
    @SerialName("notification_id") val notificationId: String? = null,
    /** Response-creation output; ciphertext is never persisted in a credential checkpoint. */
    @kotlinx.serialization.Transient internal val preparedBody: CredentialResponseBody? = null,
) {
    val isDeferred: Boolean
        get() = transactionId != null && credentials == null
}

@Serializable
data class IssuedCredential(
    val credential: JsonElement,
)

fun CredentialResponse.toJsonObject(): JsonObject = buildJsonObject {
    credentials?.let { issued ->
        put(
            "credentials",
            buildJsonArray {
                issued.forEach { credentialEntry ->
                    add(
                        JsonObject(
                            mapOf("credential" to credentialEntry.credential)
                        )
                    )
                }
            }
        )
    }
    transactionId?.let { put("transaction_id", JsonPrimitive(it)) }
    interval?.let { put("interval", JsonPrimitive(it)) }
    notificationId?.let { put("notification_id", JsonPrimitive(it)) }
}

sealed interface CredentialResponseBody {
    data class Json(val payload: Map<String, JsonElement>) : CredentialResponseBody
    data class EncryptedJwt(
        val value: String,
        val contentType: String = CredentialEncryptionProfile.MEDIA_TYPE_JWT,
    ) : CredentialResponseBody
}

data class CredentialResponseHttp(
    val status: Int,
    val body: CredentialResponseBody,
    val headers: Map<String, String> = OpenId4VciResponseHeaders.NO_STORE_WITH_PRAGMA,
    /** Service-side outcome metadata; never encoded in the HTTP response body. */
    val retryable: Boolean = false,
) {
    constructor(
        status: Int,
        payload: Map<String, JsonElement>,
        headers: Map<String, String> = OpenId4VciResponseHeaders.NO_STORE_WITH_PRAGMA,
        retryable: Boolean = false,
    ) : this(status, CredentialResponseBody.Json(payload), headers, retryable)

    val payload: Map<String, JsonElement>
        get() = when (body) {
            is CredentialResponseBody.Json -> body.payload
            is CredentialResponseBody.EncryptedJwt -> emptyMap()
        }

    val encryptedJwt: String?
        get() = (body as? CredentialResponseBody.EncryptedJwt)?.value

    val contentType: String?
        get() = (body as? CredentialResponseBody.EncryptedJwt)?.contentType
}

sealed class CredentialResponseResult {
    data class Success(
        val response: CredentialResponse,
        /**
         * The wallet attestations the request was accepted with. The provider sets it on a response that issues
         * credentials, from `createCredentialResponse` or from `createDeferredCredentialResponse` when it delivers a
         * deferred transaction's credentials. Null when the request carried no attestation and on a response that
         * only defers issuance.
         */
        val attestationEvidence: CredentialAttestationEvidence? = null,
    ) : CredentialResponseResult()

    data class Failure(val error: CredentialError) : CredentialResponseResult()

    fun isSuccess(): Boolean = this is Success
}
