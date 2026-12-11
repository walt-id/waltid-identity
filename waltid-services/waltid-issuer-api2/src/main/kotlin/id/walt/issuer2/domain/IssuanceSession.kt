package id.walt.issuer2.domain

import id.walt.mdoc.dataelement.json.JsonObjectToCborMappingConfig
import id.walt.issuer2.notifications.IssuanceNotifications
import id.walt.mdoc.issuance.MsoData
import id.walt.mdoc.issuance.MdlBirthYear
import id.walt.openid4vci.offers.AuthenticationMethod
import id.walt.openid4vci.offers.CredentialOffer
import id.walt.openid4vci.requests.notification.IssuedCredentialNotification
import id.walt.sdjwt.SDMap
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.Instant

@Serializable
enum class IssuanceSessionStatus {
    ACTIVE,
    SUCCESSFUL,
    UNSUCCESSFUL,
    REJECTED_BY_USER,
    EXPIRED,
}

@Serializable
data class IssuanceRequest(
    val credentialIdentifier: String,
    val profileId: String,
    val credentialConfigurationId: String,
    val issuerKey: JsonObject,
    /** Ordered proof keys pinned for an issuance retry; one configured key applies to every proof. */
    val expectedCredentialProofKeyJwks: List<JsonObject>? = null,
    val credentialData: JsonObject,
    val mapping: JsonObject? = null,
    val selectiveDisclosure: SDMap? = null,
    val idTokenClaimsMapping: Map<String, String>? = null,
    val mDocNameSpacesDataMappingConfig: Map<String, JsonObjectToCborMappingConfig>? = null,
    /** OpenID4VP transaction_data types the issued key may sign, embedded in the mdoc MSO. */
    val authorizedTransactionDataTypes: List<String>? = null,
    val msoData: MsoData? = null,
    val mdlBirthYear: MdlBirthYear? = null,
    val x5Chain: List<String>? = null,
    val issuerDid: String? = null,
    val credentialStatus: JsonElement? = null,
    @Transient
    val crypto2IssuerStoredKey: String? = null,
)

@Serializable
data class IssuanceResult(
    val issuedCredentialFormat: String,
    val walletNotification: IssuedCredentialNotification? = null,
)

@Serializable
data class ExternalLoginVisit(val expiresAt: Instant, val state: String? = null)

@Serializable
data class IssuanceSession(
    val sessionId: String,
    val authenticationMethod: AuthenticationMethod,
    val issuanceRequests: List<IssuanceRequest>,
    val issuanceResults: Map<String, IssuanceResult> = emptyMap(),
    val credentialOffer: CredentialOffer? = null,
    val authorizationRequest: id.walt.openid4vci.requests.authorization.DefaultAuthorizationRequest? = null,
    val externalAuthorizationState: String? = null,
    val authorizationClaims: JsonObject? = null,
    val expiresAt: Instant,
    val status: IssuanceSessionStatus = IssuanceSessionStatus.ACTIVE,
    val statusReason: String? = null,
    val notifications: IssuanceNotifications? = null,
    val isClosed: Boolean = false,
    val failure: IssuanceSessionFailure? = null,
    /** Established issuance selection; independent of any later token narrowing. */
    val authorizedCredentialIdentifiers: List<String>? = null,
    val deferredStatus: id.walt.openid4vci.deferred.DeferredStatus? = null,
    val deferredState: id.walt.openid4vci.deferred.DeferredIssuanceState? = null,
    /** Ownership of an immediate credential request while the session remains visible to notifications. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    internal val issuanceClaimId: String? = null,
    /** Private checkpoints for immediate issuance with preallocated credential status. */
    val credentialStatusIssuance: CredentialStatusIssuanceState? = null,
    /** Whether the stored authorization request has already started external login. */
    internal val externalLoginStarted: Boolean = externalAuthorizationState != null || authorizationClaims != null,
    /** Only explicitly invited sessions can issue a grant on first retrieval. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    internal val preAuthorizedInvitationId: String? = null,
    /** An unused grant can expire before its invitation's renewal window closes. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val invitedCodeExpiresAt: Instant? = null,
    /** Accepted PAR visits, each with a one-use login reference and its own upstream OAuth state. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    internal val externalLoginVisits: Map<String, ExternalLoginVisit> = emptyMap(),
    val deferredCompletion: id.walt.issuer2.models.DeferredOfferCompletion? = null,
) {
    /** All items in a session must respect the same persistent processing fence. */
    val requiresCredentialStatusLease: Boolean
        get() = credentialStatusIssuance != null ||
            issuanceRequests.any { CredentialStatusConfiguration.isPreallocated(it.credentialStatus) }

    init {
        require(issuanceRequests.isNotEmpty()) { "issuanceRequests must not be empty" }
        require(issuanceRequests.map { it.credentialIdentifier }.distinct().size == issuanceRequests.size) {
            "credentialIdentifier values must be unique within an issuance session"
        }
        require(
            authorizedCredentialIdentifiers == null ||
                (authorizedCredentialIdentifiers.distinct().size == authorizedCredentialIdentifiers.size &&
                        authorizedCredentialIdentifiers.all { id -> issuanceRequests.any { it.credentialIdentifier == id } })
        ) {
            "authorizedCredentialIdentifiers must be unique identifiers from this session"
        }
        require(issuanceResults.keys.all { resultId ->
            issuanceRequests.any { it.credentialIdentifier == resultId }
        }) { "issuanceResults must reference issuanceRequests in the same session" }
    }
}
