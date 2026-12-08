package id.walt.issuer2.models

import id.walt.issuer2.domain.IssuanceRequest
import id.walt.issuer2.domain.IssuanceResult
import id.walt.openid4vci.requests.authorization.DefaultAuthorizationRequest
import id.walt.openid4vci.requests.notification.NotificationEvent
import id.walt.issuer2.domain.IssuanceSession
import id.walt.issuer2.domain.CredentialStatusConfiguration
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.descriptors.listSerialDescriptor
import kotlinx.serialization.descriptors.mapSerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*

/** Output-only view; persistence continues to serialize the internal session. */
@Serializable(with = PublicIssuanceSessionSerializer::class)
data class PublicIssuanceSession(val session: IssuanceSession)

private val publicIssuanceResultDescriptor: SerialDescriptor =
    buildClassSerialDescriptor("id.walt.issuer2.models.PublicIssuanceResult") {
        val result = IssuanceResult.serializer().descriptor
        for (index in 0 until result.elementsCount) {
            val name = result.getElementName(index)
            if (name != "walletNotification") element(name, result.getElementDescriptor(index), isOptional = result.isElementOptional(index))
        }
        element("walletNotificationId", String.serializer().nullable.descriptor, isOptional = true)
        element("walletNotificationEvent", NotificationEvent.serializer().nullable.descriptor, isOptional = true)
        element("walletNotificationEventDescription", String.serializer().nullable.descriptor, isOptional = true)
    }

private val publicIssuanceRequestDescriptor: SerialDescriptor =
    buildClassSerialDescriptor("id.walt.issuer2.models.PublicIssuanceRequest") {
        val request = IssuanceRequest.serializer().descriptor
        for (index in 0 until request.elementsCount) {
            val name = request.getElementName(index)
            if (name != "mdlBirthYear") element(
                name, request.getElementDescriptor(index), isOptional = request.isElementOptional(index),
            )
        }
    }

private val publicAuthorizationRequestDescriptor = buildClassSerialDescriptor("id.walt.issuer2.models.PublicAuthorizationRequest") {
    val request = DefaultAuthorizationRequest.serializer().descriptor
    for (index in 0 until request.elementsCount) {
        val name = request.getElementName(index)
        if (name != "pushedRequestId") element(name, request.getElementDescriptor(index), isOptional = request.isElementOptional(index))
    }
}.nullable

private val privateSessionFields = setOf(
    "deferredState", "issuanceClaimId", "credentialStatusIssuance", "externalLoginStarted", "externalLoginExpiresAt", "externalLoginVisits",
)

val multiIssuanceSessionDescriptor: SerialDescriptor =
    buildClassSerialDescriptor("id.walt.issuer2.models.MultiIssuanceSession") {
        val session = IssuanceSession.serializer().descriptor
        for (index in 0 until session.elementsCount) {
            val name = session.getElementName(index)
            if (name !in privateSessionFields) element(
                name,
                when (name) {
                    "authorizationRequest" -> publicAuthorizationRequestDescriptor
                    "issuanceRequests" -> listSerialDescriptor(publicIssuanceRequestDescriptor)
                    "issuanceResults" -> mapSerialDescriptor(String.serializer().descriptor, publicIssuanceResultDescriptor)
                    else -> session.getElementDescriptor(index)
                },
                isOptional = session.isElementOptional(index),
            )
        }
    }

/** Describes the flat public view without introducing a second persistence model. */
val singleIssuanceSessionDescriptor: SerialDescriptor =
    buildClassSerialDescriptor("id.walt.issuer2.models.SingleIssuanceSession") {
        val session = IssuanceSession.serializer().descriptor
        for (index in 0 until session.elementsCount) {
            val name = session.getElementName(index)
            if (name !in privateSessionFields && name !in setOf("issuanceRequests", "issuanceResults", "authorizedCredentialIdentifiers"))
                element(
                    name, if (name == "authorizationRequest") publicAuthorizationRequestDescriptor else session.getElementDescriptor(index),
                    isOptional = session.isElementOptional(index),
                )
        }
        val request = publicIssuanceRequestDescriptor
        for (index in 0 until request.elementsCount) {
            val name = request.getElementName(index)
            if (name != "credentialIdentifier") element(
                name,
                request.getElementDescriptor(index),
                isOptional = request.isElementOptional(index)
            )
        }
        element("expectedCredentialProofKeyJwk", JsonObject.serializer().nullable.descriptor, isOptional = true)
        element("issuedCredentialFormat", String.serializer().nullable.descriptor, isOptional = true)
        element("walletNotificationId", String.serializer().nullable.descriptor, isOptional = true)
        element("walletNotificationEvent", NotificationEvent.serializer().nullable.descriptor, isOptional = true)
        element("walletNotificationEventDescription", String.serializer().nullable.descriptor, isOptional = true)
    }

object PublicIssuanceSessionSerializer : KSerializer<PublicIssuanceSession> {
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor
    override fun serialize(encoder: Encoder, value: PublicIssuanceSession) {
        val jsonEncoder = encoder as JsonEncoder
        jsonEncoder.encodeJsonElement(value.session.toPublicJson(jsonEncoder.json))
    }

    override fun deserialize(decoder: Decoder): PublicIssuanceSession =
        error("PublicIssuanceSession is an output-only view")
}

fun IssuanceSession.toPublicJson(json: Json = Json): JsonObject {
    val publicRequests = issuanceRequests.map { it.copy(issuerKey = REDACTED_ISSUER_KEY) }
    val publicNotifications = notifications?.let {
        it.copy(webhook = it.webhook?.copy(signingSecret = null))
    }
    val publicSnapshot = copy(issuanceRequests = publicRequests, notifications = publicNotifications)
    val encoded = json.encodeToJsonElement(publicSnapshot).jsonObject.toMutableMap().apply {
        keys.removeAll(privateSessionFields)
        if (deferredStatus == null) remove("deferredStatus")
        (get("authorizationRequest") as? JsonObject)?.let { put("authorizationRequest", JsonObject(it - "pushedRequestId")) }
    }
    fun publicRequest(request: IssuanceRequest): JsonObject {
        val fields = json.encodeToJsonElement(request).jsonObject - "mdlBirthYear"
        return JsonObject(if (CredentialStatusConfiguration.isPreallocated(request.credentialStatus))
            fields - "credentialStatus" else fields)
    }
    if (publicRequests.size != 1) {
        val publicSession = JsonObject(encoded + ("issuanceRequests" to JsonArray(publicRequests.map(::publicRequest))))
        val results = encoded["issuanceResults"] as? JsonObject ?: return publicSession
        return JsonObject(publicSession + ("issuanceResults" to JsonObject(results.mapValues { (identifier, value) ->
            val fields = (value.jsonObject - "walletNotification").toMutableMap()
            val notification = issuanceResults[identifier]?.walletNotification
            fun putNotificationField(name: String, value: String?) {
                if (value != null) fields[name] = JsonPrimitive(value)
                else if (json.configuration.encodeDefaults && json.configuration.explicitNulls) fields[name] = JsonNull
            }
            putNotificationField("walletNotificationId", notification?.notificationId)
            putNotificationField("walletNotificationEvent", notification?.event?.wireValue)
            putNotificationField("walletNotificationEventDescription", notification?.eventDescription)
            JsonObject(fields)
        })))
    }
    val request = publicRequests.single()
    val fields = encoded
    fields.keys.removeAll(setOf("issuanceRequests", "issuanceResults", "authorizedCredentialIdentifiers", "deferredState"))
    fields.putAll(
        publicRequest(request) - setOf(
            "credentialIdentifier",
            "expectedCredentialProofKeyJwks"
        )
    )
    val keys = request.expectedCredentialProofKeyJwks
    when {
        keys?.size == 1 -> fields["expectedCredentialProofKeyJwk"] = keys.single()
        !keys.isNullOrEmpty() -> fields["expectedCredentialProofKeyJwks"] = JsonArray(keys)
        json.configuration.encodeDefaults && json.configuration.explicitNulls -> fields["expectedCredentialProofKeyJwk"] =
            JsonNull
    }
    val format = issuanceResults[request.credentialIdentifier]?.issuedCredentialFormat
    if (format != null) fields["issuedCredentialFormat"] = JsonPrimitive(format)
    else if (json.configuration.encodeDefaults && json.configuration.explicitNulls) fields["issuedCredentialFormat"] =
        JsonNull
    val result = issuanceResults[request.credentialIdentifier]
    result?.walletNotification?.notificationId?.let { fields["walletNotificationId"] = JsonPrimitive(it) }
    result?.walletNotification?.event?.let { fields["walletNotificationEvent"] = JsonPrimitive(it.wireValue) }
    result?.walletNotification?.eventDescription?.let { fields["walletNotificationEventDescription"] = JsonPrimitive(it) }
    return JsonObject(fields)
}
