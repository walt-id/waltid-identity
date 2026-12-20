package id.walt.wallet2.mobile.digitalcredentials

import android.app.Activity
import android.content.Intent
import androidx.credentials.CreateDigitalCredentialRequest
import androidx.credentials.CreateDigitalCredentialResponse
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialUnknownException
import androidx.credentials.provider.PendingIntentHandler
import androidx.credentials.registry.provider.RegistryManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** One authenticated inline issuance offer. Keep it private and show the origin separately from the issuer. */
public class AndroidDigitalCredentialCreateRequest internal constructor(
    /**
     * Digital Credentials protocol identifier selected from the advertised OpenID4VCI create protocols
     * (`openid4vci-v1` first, then historical aliases).
     */
    public val protocol: String,
    /** Credential Offer JSON object extracted from the selected protocol alternative's `data` field. */
    public val offerJson: String,
    /** Canonical caller origin derived from Credential Manager caller authentication. */
    public val verifiedOrigin: String,
) {
    private val completed = AtomicBoolean()

    /** After accepting issuance, build one empty acknowledgement under the original protocol. */
    @OptIn(ExperimentalDigitalCredentialApi::class)
    public fun acknowledgment(): Intent = Intent().also {
        check(completed.compareAndSet(false, true)) { "Credential Manager request already acknowledged" }
        PendingIntentHandler.setCreateCredentialResponse(
            it, CreateDigitalCredentialResponse("""{"protocol":"$protocol","data":{}}"""),
        )
    }
}

/** Android Credential Manager boundary for holder issuance. */
@OptIn(ExperimentalDigitalCredentialApi::class)
public object AndroidDigitalCredentialCreateProvider {
    /**
     * Accepts a direct CREATE_CREDENTIAL launch from a trusted result recipient. Pass the original
     * activity. [trustedBrokers] maps each approved broker package to SHA-256 signing certificate
     * fingerprints in hex, optionally colon-separated. Android checks the installed signing lineage.
     * [privilegedAppsJson] separately authorizes browser packages and signers to assert web origins.
     * Refuse a failed check before opening the offer. Never accept broker policy from the intent.
     */
    public fun extract(
        activity: Activity,
        trustedBrokers: Map<String, Set<String>>,
        privilegedAppsJson: String,
    ): AndroidDigitalCredentialCreateRequest {
        val intent = activity.credentialIntent(RegistryManager.ACTION_CREATE_CREDENTIAL, trustedBrokers)
        val provider = requireNotNull(PendingIntentHandler.retrieveProviderCreateCredentialRequest(intent)) {
            "Missing ProviderCreateCredentialRequest"
        }
        val request = provider.callingRequest
        require(request is CreateDigitalCredentialRequest) { "A digital credential create request is required" }
        return resolveCreateRequest(request.requestJson, provider.callingAppInfo.verifiedOrigin(privilegedAppsJson))
    }

    /** Maps explicit user refusal to the platform cancellation exception. */
    public fun setCancellation(resultIntent: Intent) {
        PendingIntentHandler.setCreateCredentialException(
            resultIntent,
            CreateCredentialCancellationException(),
        )
    }

    /** Maps malformed, unsupported, or failed requests without leaking sensitive inputs. */
    public fun setFailure(resultIntent: Intent) {
        PendingIntentHandler.setCreateCredentialException(
            resultIntent,
            CreateCredentialUnknownException("Digital credential issuance failed"),
        )
    }

    /**
     * Resolves the first preferred OpenID4VCI protocol alternative from a standard create-request envelope.
     *
     * Only the Digital Credentials `requests` array shape is accepted. Selection follows
     * [OPENID4VCI_CREATE_PROTOCOLS] order so a dual-protocol request prefers `openid4vci-v1`.
     * Unsupported alternatives are skipped.
     */
    internal fun resolveCreateRequest(
        requestJson: String,
        verifiedOrigin: String,
    ): AndroidDigitalCredentialCreateRequest {
        val requestObject = Json.parseToJsonElement(requestJson).jsonObject
        val requests = requestObject["requests"] as? JsonArray
            ?: throw IllegalArgumentException("Digital credential create request must contain a requests array")
        require(requests.isNotEmpty()) { "At least one protocol request is required" }
        val protocolRequests = requests.map { it.jsonObject }
        val selected = OPENID4VCI_CREATE_PROTOCOLS.firstNotNullOfOrNull { protocol ->
            protocolRequests.firstOrNull { protocolRequest ->
                protocolRequest["protocol"]?.jsonPrimitive?.content == protocol
            }
        } ?: throw IllegalArgumentException(
            "No OpenID4VCI Digital Credentials create protocol was offered",
        )
        val data = selected["data"] as? JsonObject
            ?: throw IllegalArgumentException("Digital credential create request data must be an object")
        val protocol = requireNotNull(selected["protocol"]?.jsonPrimitive?.content) {
            "Digital credential create request protocol must be a string"
        }
        return AndroidDigitalCredentialCreateRequest(
            protocol = protocol,
            offerJson = Json.encodeToString(JsonObject.serializer(), data),
            verifiedOrigin = verifiedOrigin,
        )
    }
}
