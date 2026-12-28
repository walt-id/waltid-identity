@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.verifier2.handlers.vpresponse

import id.walt.mdoc.encoding.validateMdocCbor
import id.walt.mdoc.encoding.requireSupportedMdocVersion
import kotlin.time.TimeSource
import id.walt.cose.coseCompliantCbor
import id.walt.crypto.keys.DirectSerializedKey
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJwe
import id.walt.crypto2.jose.JweContentEncryption
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.StoredKeyCodec
import id.walt.dcql.DcqlCredential
import id.walt.dcql.models.TrustedAuthoritiesQuery
import id.walt.iso18013.annexc.AnnexCResponseVerifier
import id.walt.mdoc.objects.deviceretrieval.DeviceResponse
import id.walt.policies2.vc.policies.AuthenticatedStatusRejection
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier2.data.*
import id.walt.verifier2.data.Verification2Session.VerificationSessionStatus.FAILED
import id.walt.verifier2.data.Verification2Session.VerificationSessionStatus.SUCCESSFUL
import id.walt.verifier2.utils.JsonUtils.parseAsJsonObject
import id.walt.verifier2.verification2.PresentationVerificationEngine
import id.walt.verifier2.verification2.SelfIssuedIdTokenValidationException
import id.walt.verifier2.verification2.SelfIssuedIdTokenValidator
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.*
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToHexString
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

object Verifier2VPDirectPostHandler {

    private val log = KotlinLogging.logger {}
    private val crypto2Runtime = CryptoRuntime(defaultSoftwareKeyProviders())

    /**
     * Optional callback for `trusted_authorities` verification per OID4VP §6.1.1.
     * Set this from JVM code to enable AKI-based trust chain checking, e.g.:
     *   `Verifier2VPDirectPostHandler.trustedAuthoritiesChecker = DcqlTrustedAuthoritiesChecker.checker`
     * Defaults to null — trusted_authorities constraints are not enforced unless set.
     */
    var trustedAuthoritiesChecker: ((DcqlCredential, List<TrustedAuthoritiesQuery>) -> Boolean)? = null

    /** Extracts a presentation and its state. Use [handleDirectPost] to process wallet errors as well. */
    suspend fun parseResponseBody(
        responseMode: OpenID4VPResponseMode?,
        responseData: DirectPostResponse,
        session: Verification2Session,
        ephemeralDecryptionKey: DirectSerializedKey?,
        crypto2EphemeralDecryptionKey: String? = session.crypto2EphemeralDecryptionKey,
    ): Pair<String, String?> {
        val decoded = decodeResponse(responseMode, responseData, session, ephemeralDecryptionKey, crypto2EphemeralDecryptionKey)
        check(decoded is Presentation) { "Wallet error responses must be handled before parsing vp_token data" }
        return decoded.vpToken to decoded.state
    }

    private sealed interface DecodedResponse
    private data class Presentation(val vpToken: String, val state: String?, val idToken: String? = null) : DecodedResponse
    private data class WalletError(val response: ErrorResponseDirectPost) : DecodedResponse

    private suspend fun decodeResponse(
        responseMode: OpenID4VPResponseMode?,
        responseData: DirectPostResponse,
        session: Verification2Session,
        ephemeralDecryptionKey: DirectSerializedKey?,
        crypto2EphemeralDecryptionKey: String?,
    ): DecodedResponse = when (responseData) {
        is ErrorResponseDirectPost -> WalletError(responseData)

        is DcApiJsonDirectPostResponse -> {
            val setup = session.setup
            if (setup is DcApiAnnexCFlowSetup) {
                // Annex C handling
                val encryptionInfoB64 = session.data?.jsonObject["data"]?.jsonObject["encryptionInfo"]?.jsonPrimitive?.content
                    ?: throw IllegalArgumentException("Missing encryption info data")

                val encryptedResponseB64 = (responseData.jsonBody["response"]
                    ?: responseData.jsonBody["data"]?.jsonObject?.get("response"))?.jsonPrimitive?.content
                    ?: throw IllegalArgumentException("Missing 'response' attribute in Annex C JSON response from wallet")
                val plaintext = decryptAnnexCResponse(
                    encryptedResponseB64 = encryptedResponseB64,
                    encryptionInfoB64 = encryptionInfoB64,
                    origin = setup.origin,
                    legacyKey = ephemeralDecryptionKey,
                    crypto2StoredKey = crypto2EphemeralDecryptionKey,
                )

                validateMdocCbor(plaintext)
                val deviceResponse = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(plaintext)
                requireSupportedMdocVersion(deviceResponse.version)
                require(deviceResponse.status == 0u) { "DeviceResponse reported failure status: ${deviceResponse.status}" }
                requireNotNull(deviceResponse.documents) { "Missing 'documents' in DeviceResponse!" }

                val virtualVpToken = deviceResponse.documents!!
                    .groupBy { it.docType }
                    .mapValues { (_, docs) -> docs.map { doc -> coseCompliantCbor.encodeToHexString(doc) } }

                Presentation(Json.encodeToString(virtualVpToken), null)
            } else {
                require(responseMode in OpenID4VPResponseMode.DC_API_RESPONSES) { "Used body response, but responseMode is not for DC API" }
                val bodyJson = responseData.jsonBody
                //val protocol = bodyJson["protocol"].jsonPrimitive.content

                /*when (protocol) {
                    "openid4vp-v1-signed"
                    else -> NotImplementedError("Protocol \"$protocol\" is not supported.")
                }*/

                val bodyData = bodyJson["data"] ?: bodyJson["credential"]?.jsonObject["data"]
                ?: throw IllegalArgumentException("Missing $.data/$.credential.data in posted JSON body of DC API response")

                val vpToken = bodyData.jsonObject["vp_token"]?.jsonObject?.toString()
                val response = bodyData.jsonObject["response"]?.jsonPrimitive?.content

                if (vpToken == null && response == null) {
                    throw IllegalArgumentException("Missing $.data.vp_token or response in posted JSON body of DC API response")
                }

                if (vpToken != null) {
                    Presentation(vpToken, null)
                } else if (response != null) {
                    val (vpToken, state) = parseResponseBody(
                        responseMode = responseMode,
                        responseData = EncryptedResponseStringDirectPostResponse(response),
                        session = session,
                        ephemeralDecryptionKey = ephemeralDecryptionKey,
                        crypto2EphemeralDecryptionKey = crypto2EphemeralDecryptionKey,
                    )
                    Presentation(vpToken, state)
                } else {
                    throw IllegalArgumentException("Missing any response content")
                }
            }

        }

        is EncryptedResponseStringDirectPostResponse -> {

            require(responseMode in OpenID4VPResponseMode.ENCRYPTED_RESPONSES) {
                "Called encrypted flow, but responseMode is not for encrypted response"
            }

            val payload = responseData.decryptPayload(ephemeralDecryptionKey, crypto2EphemeralDecryptionKey)
            val refusal = payload.walletError()
            if (refusal != null) {
                require(responseMode == OpenID4VPResponseMode.DIRECT_POST_JWT) { "Unexpected encrypted wallet error" }
                require(refusal.error.isOAuthErrorValue() && refusal.errorDescription?.isOAuthErrorValue() != false) {
                    "Invalid OAuth error fields"
                }
                WalletError(refusal)
            } else {
                Presentation(
                    vpToken = requireNotNull(payload["vp_token"]) { "Missing vp_token in encrypted response" }.toString(),
                    state = payload.stringField("state"),
                    idToken = payload.idToken(),
                )
            }
        }

        is CleartextDirectPostResponse -> {
            require(responseMode in OpenID4VPResponseMode.CLEARTEXT_NORMAL_RESPONSES) {
                "Called cleartext flow, but responseMode is for different (e.g. encrypted, DC API) response"
            }

            Presentation(responseData.vpToken, responseData.state, responseData.idToken)
        }
    }

    private suspend fun EncryptedResponseStringDirectPostResponse.decryptPayload(
        legacyKey: DirectSerializedKey?,
        crypto2StoredKey: String?,
    ): JsonObject {
        val plaintext = decryptDirectPostJwe(responseParameter, legacyKey, crypto2StoredKey).decodeToString()
        // Check decoded response parameter names as they are read, before the map collapses repeats.
        val uniqueParameterName = object : KSerializer<String> by String.serializer() {
            private val seen = mutableSetOf<String>()

            override fun deserialize(decoder: Decoder): String = decoder.decodeString().also {
                require(seen.add(it)) { "Duplicate member in encrypted response" }
            }
        }
        return try {
            JsonObject(Json.decodeFromString(MapSerializer(uniqueParameterName, JsonElement.serializer()), plaintext))
        } catch (_: SerializationException) {
            // JSON decoder exceptions can include decrypted content.
            throw MalformedEncryptedResponse()
        }
    }

    private class MalformedEncryptedResponse : IllegalArgumentException("Invalid JSON in encrypted response")

    // RFC 6749 Appendix A.7 and A.8 allow printable ASCII except double quote and backslash.
    private fun String.isOAuthErrorValue() = isNotEmpty() && all { it in ' '..'~' && it != '"' && it != '\\' }

    private fun JsonObject.stringField(name: String): String? = get(name)?.let {
        require(it is JsonPrimitive && it.isString) { "$name must be a string" }
        it.content
    }

    private fun JsonObject.idToken(): String? = (get("id_token") as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.walletError(): ErrorResponseDirectPost? {
        require("error_description" !in this || "error" in this) { "Missing wallet error code" }
        val error = stringField("error") ?: return null
        require("vp_token" !in this && "id_token" !in this && "response" !in this && "data" !in this && "credential" !in this) {
            "A wallet error cannot include presentation data"
        }
        return ErrorResponseDirectPost(error, stringField("error_description"), stringField("state"))
    }

    internal suspend fun decryptAnnexCResponse(
        encryptedResponseB64: String,
        encryptionInfoB64: String,
        origin: String,
        legacyKey: DirectSerializedKey?,
        crypto2StoredKey: String?,
    ): ByteArray {
        val crypto2Key = crypto2StoredKey?.let { crypto2Runtime.restore(StoredKeyCodec.decodeFromString(it)) }
        return if (crypto2Key != null) {
            AnnexCResponseVerifier.decryptToDeviceResponse(
                encryptedResponseB64 = encryptedResponseB64,
                encryptionInfoB64 = encryptionInfoB64,
                origin = origin,
                recipientPrivateKey = crypto2Key,
            )
        } else {
            AnnexCResponseVerifier.decryptToDeviceResponse(
                encryptedResponseB64 = encryptedResponseB64,
                encryptionInfoB64 = encryptionInfoB64,
                origin = origin,
                recipientPrivateKey = legacyKey?.key as? JWKKey
                    ?: error("Missing ephemeral decryption key for Annex C"),
            )
        }
    }

    /**
     * Extracts the `id_token` from a [DirectPostResponse] for `vp_token id_token` flows.
     * Returns null if no `id_token` is present (e.g., plain `vp_token` flow).
     */
    suspend fun extractIdToken(
        responseData: DirectPostResponse,
        session: Verification2Session,
        ephemeralDecryptionKey: DirectSerializedKey?,
        crypto2EphemeralDecryptionKey: String? = session.crypto2EphemeralDecryptionKey,
    ): String? = when (responseData) {
        is CleartextDirectPostResponse -> responseData.idToken
        is EncryptedResponseStringDirectPostResponse -> {
            // id_token may also appear in the encrypted JWE payload
            try {
                val payload = responseData.decryptPayload(ephemeralDecryptionKey, crypto2EphemeralDecryptionKey)
                if (payload.walletError() == null) payload.idToken() else null
            } catch (cause: CancellationException) {
                throw cause
            } catch (_: Exception) {
                null
            }
        }

        else -> null
    }

    suspend fun RoutingCall.parseHttpRequestToDirectPostResponse(): DirectPostResponse {

        val providedContentType = this.request.contentType()

        return when {
            providedContentType.match(ContentType.Application.Json) -> {
                val bodyText = this.receiveText()

                val bodyJsonObject = bodyText.parseAsJsonObject("Could not parse provided body text as JSON object for DC API flow")

                bodyJsonObject.walletError() ?: DcApiJsonDirectPostResponse(bodyJsonObject)
            }

            else -> {
                val urlParameters = this.receiveParameters()
                val responseString = urlParameters["response"]
                val vpTokenString = urlParameters["vp_token"]
                val idTokenString = urlParameters["id_token"]
                val receivedState = urlParameters["state"]
                val errorCode = urlParameters["error"]

                for (name in listOf("response", "vp_token", "id_token", "state", "error", "error_description")) {
                    require(urlParameters.getAll(name).orEmpty().size <= 1) { "Repeated $name parameter" }
                }
                require("error_description" !in urlParameters || errorCode != null) { "Missing wallet error code" }
                require(responseString == null || (errorCode == null && vpTokenString == null && idTokenString == null)) {
                    "Encrypted and plain responses cannot be combined"
                }
                require(errorCode == null || (vpTokenString == null && idTokenString == null)) {
                    "A wallet error cannot include presentation data"
                }


                when {
                    errorCode != null -> ErrorResponseDirectPost(
                        error = errorCode,
                        errorDescription = urlParameters["error_description"],
                        state = receivedState,
                    )

                    responseString != null -> EncryptedResponseStringDirectPostResponse(
                        responseParameter = responseString
                    )

                    vpTokenString != null -> CleartextDirectPostResponse(
                        vpToken = vpTokenString,
                        state = receivedState ?: Verifier2Response.Verifier2Error.MISSING_STATE_PARAMETER.throwAsError(),
                        idToken = idTokenString,
                    )

                    else -> throw IllegalArgumentException("No presentation data was included in request")
                }
            }
        }
    }

    suspend fun RoutingCall.respondHandleDirectPostResponse(
        verificationSession: Verification2Session?,
        updateSessionCallback: suspend (session: Verification2Session, event: SessionEvent, block: Verification2Session.() -> Unit) -> Unit,
        failSessionCallback: suspend (session: Verification2Session, event: SessionEvent, updateSession: suspend (Verification2Session, SessionEvent, block: Verification2Session.() -> Unit) -> Unit) -> Unit,
        policyContext: PolicyExecutionContext = PolicyExecutionContext.Empty,
        beforeRespond: suspend (rejected: Boolean) -> Unit = {},
        ephemeralDecryptionKey: DirectSerializedKey? = verificationSession?.ephemeralDecryptionKey,
        crypto2EphemeralDecryptionKey: String? = verificationSession?.crypto2EphemeralDecryptionKey,
        presentationId: String = Uuid.random().toString(),
    ) = respondHandleDirectPostResponseWithOutcome(
        verificationSession, updateSessionCallback, failSessionCallback, policyContext,
        beforeRespond = { failure -> beforeRespond(failure != null) },
        ephemeralDecryptionKey = ephemeralDecryptionKey,
        crypto2EphemeralDecryptionKey = crypto2EphemeralDecryptionKey,
        presentationId = presentationId,
    )

    /** The same response handler, carrying the processing failure to operation and audit recording. */
    suspend fun RoutingCall.respondHandleDirectPostResponseWithOutcome(
        verificationSession: Verification2Session?,
        updateSessionCallback: suspend (session: Verification2Session, event: SessionEvent, block: Verification2Session.() -> Unit) -> Unit,
        failSessionCallback: suspend (session: Verification2Session, event: SessionEvent, updateSession: suspend (Verification2Session, SessionEvent, block: Verification2Session.() -> Unit) -> Unit) -> Unit,
        policyContext: PolicyExecutionContext = PolicyExecutionContext.Empty,
        beforeRespond: suspend (failure: Throwable?) -> Unit = {},
        ephemeralDecryptionKey: DirectSerializedKey? = verificationSession?.ephemeralDecryptionKey,
        crypto2EphemeralDecryptionKey: String? = verificationSession?.crypto2EphemeralDecryptionKey,
        presentationId: String = Uuid.random().toString(),
    ) {
        val call = this

        if (verificationSession == null) {
            Verifier2Response.Verifier2Error.UNKNOWN_VERIFICATION_SESSION.throwAsError()
        }

        verificationSession.expirationDate?.let { expirationDate ->
            if (expirationDate < Clock.System.now()) {
                Verifier2Response.Verifier2Error.EXPIRED_VERIFICATION_SESSION.throwAsError()
            }
        }

        var processingResponse = true
        try {
            // Phase timings: this call is 74% of the enterprise verification response handler (46.6ms of
            // 63ms), so attributing it is what makes optimisation here a measured decision. Logged as one
            // debug line rather than reported through a framework type, to keep the library standalone.
            val started = TimeSource.Monotonic.markNow()
            val responseData = call.parseHttpRequestToDirectPostResponse()
            val afterParse = started.elapsedNow()
            val result = handleDirectPost(
                verificationSession = verificationSession,
                responseData = responseData,
                updateSessionCallback = updateSessionCallback,
                failSessionCallback = failSessionCallback,
                policyContext = policyContext,
                ephemeralDecryptionKey = ephemeralDecryptionKey,
                crypto2EphemeralDecryptionKey = crypto2EphemeralDecryptionKey,
                presentationId = presentationId,
            )
            val afterHandle = started.elapsedNow()

            processingResponse = false
            beforeRespond(null)
            call.respond(result)
            log.debug {
                "Direct post phases: parse=$afterParse, handle=${afterHandle - afterParse}, " +
                    "respond=${started.elapsedNow() - afterHandle}"
            }
        } catch (e: PresentationRejectionException) {
            // OID4VP 1.0 §8.2 / §response_mode_post: the verifier signals rejection with a 4xx
            // response so the wallet knows the presentation was not accepted.
            // Per §1298, the response body MAY also include a redirect_uri for the error page
            // so the wallet can redirect the user to an appropriate error page on the verifier's site.
            log.debug { "Presentation rejected for session ${verificationSession.id}, responding 400" }
            val errorBody = buildMap {
                put("error", "invalid_request")
                put("error_description", "Invalid presentation response")
                verificationSession.redirects?.errorRedirectUri?.let { put("redirect_uri", it.toString()) }
            }
            beforeRespond(e)
            call.respond(HttpStatusCode.BadRequest, errorBody)
        } catch (e: PresentationVerificationUnavailableException) {
            // The presentation was not rejected - the verifier could not reach something it needs.
            // OAuth 2.0 already has the right code for this (RFC 6749 temporarily_unavailable), and
            // 503 tells the wallet the same request is worth retrying. Reporting this as 400
            // invalid_request, as this handler previously did for every internal failure, blames the
            // wallet for the verifier's outage and forecloses the retry.
            // The engine already logged the failure type under the errorId in e.message.
            log.warn { "Verification unavailable, responding 503 (errorId=${e.errorId})" }
            call.respondTemporarilyUnavailable(verificationSession, e, beforeRespond)
        } catch (e: Exception) {
            // Parsing failures are client errors. Keep parser classes and submitted values out of
            // the public response while preserving claim cleanup through the normal callback.
            if (!processingResponse || (e !is IllegalArgumentException && e !is BadRequestException)) throw e
            log.debug(e as? MalformedEncryptedResponse) { "Invalid presentation response" }
            beforeRespond(e)
            call.respond(HttpStatusCode.BadRequest, buildMap {
                put("error", "invalid_request")
                put("error_description", "Invalid presentation response")
                verificationSession.redirects?.errorRedirectUri?.let { put("redirect_uri", it.toString()) }
            })
        }
        // Any other exception is deliberately left to the caller. Enterprise relies on it escaping to roll the
        // session back and release the usage reservation, and the application's StatusPages answers it with a
        // generic 500. Classifying it here as a 503 would also misread a client's dropped connection
        // (an IOException while reading the body) as a verifier outage.
    }

    private suspend fun RoutingCall.respondTemporarilyUnavailable(
        verificationSession: Verification2Session,
        failure: PresentationVerificationUnavailableException,
        beforeRespond: suspend (failure: Throwable?) -> Unit,
    ) {
        val errorBody = buildMap {
            put("error", "temporarily_unavailable")
            // Constant on purpose: the cause is logged, and a dependency failure's message can name
            // hosts, ports or connection strings that must not reach the wallet.
            put("error_description", VERIFICATION_TEMPORARILY_UNAVAILABLE)
            verificationSession.redirects?.errorRedirectUri?.let { put("redirect_uri", it.toString()) }
        }
        beforeRespond(failure)
        response.headers.append("X-Error-Id", failure.errorId.toString())
        respond(HttpStatusCode.ServiceUnavailable, errorBody)
    }

    /** `error_description` of every 503 `temporarily_unavailable` response. */
    const val VERIFICATION_TEMPORARILY_UNAVAILABLE = "Verification temporarily unavailable"

    /** Thrown by [handleDirectPost] when the verifier rejects the presentation. */
    class PresentationRejectionException private constructor(
        message: String,
        cause: Throwable?,
        /** Authenticated revocations for this submission only. Never sent to the wallet or stored in the session. */
        val statusRejections: List<AuthenticatedStatusRejection>,
    ) : Exception(message, cause) {
        constructor(message: String, cause: Throwable? = null) : this(message, cause, emptyList())

        internal companion object {
            fun policyFailure(message: String, rejections: List<AuthenticatedStatusRejection>) =
                PresentationRejectionException(message, null, rejections)
        }
    }

    /**
     * Thrown when verification could not be completed because a dependency the verifier needs was
     * unavailable - a session store timeout, a socket failure, a status list host that cannot be
     * reached. The presentation may be perfectly valid, so this must not be reported to the wallet
     * as invalid_request: that is a client error the wallet cannot act on, and it makes a transient
     * condition terminal.
     */
    class PresentationVerificationUnavailableException(val errorId: Uuid, cause: Throwable? = null) :
        Exception("$VERIFICATION_TEMPORARILY_UNAVAILABLE (errorId=$errorId)", cause) {
        /** Older callers supplied free-form dependency diagnostics. Give those failures a fresh support ID. */
        @Suppress("UNUSED_PARAMETER")
        constructor(message: String, cause: Throwable? = null) : this(Uuid.random(), cause)
    }

    /**
     * Sealed (= limited option) interface to represent the different forms that
     * a direct post response can come in
     */
    sealed interface DirectPostResponse

    /** Custom DC API JSON Object structure */
    data class DcApiJsonDirectPostResponse(val jsonBody: JsonObject) : DirectPostResponse

    /** Encrypted response (Data is in JWT String in URL parameter 'response') */
    data class EncryptedResponseStringDirectPostResponse(val responseParameter: String) : DirectPostResponse

    /** Cleartext response (Data is directly passed as strings in URL parameter 'vp_token' and 'state') */
    data class CleartextDirectPostResponse(
        val vpToken: String,
        val state: String,
        /** Present when response_type=vp_token id_token (SIOPv2 combined flow) */
        val idToken: String? = null,
    ) : DirectPostResponse

    /**
     * OpenID4VP 1.0 §8.5 wallet error, received directly or decrypted from `direct_post.jwt`.
     * [handleDirectPost] checks the requested state before recording the failed attempt.
     */
    data class ErrorResponseDirectPost(
        val error: String,
        val errorDescription: String?,
        val state: String?,
    ) : DirectPostResponse

    /**
     * Here the receiving of credentials through the Verifiers endpoints
     * (e.g. direct_post endpoint) is handled
     */
    suspend fun handleDirectPost(
        verificationSession: Verification2Session,
        responseData: DirectPostResponse,
        updateSessionCallback: suspend (session: Verification2Session, event: SessionEvent, block: Verification2Session.() -> Unit) -> Unit,
        failSessionCallback: suspend (session: Verification2Session, event: SessionEvent, updateSession: suspend (Verification2Session, SessionEvent, block: Verification2Session.() -> Unit) -> Unit) -> Unit,
        policyContext: PolicyExecutionContext = PolicyExecutionContext.Empty,
        ephemeralDecryptionKey: DirectSerializedKey? = verificationSession.ephemeralDecryptionKey,
        crypto2EphemeralDecryptionKey: String? = verificationSession.crypto2EphemeralDecryptionKey,
        verificationTime: Instant = Clock.System.now(),
        presentationId: String = Uuid.random().toString(),
    ): Map<String, String> {
        suspend fun Verification2Session.updateSession(event: SessionEvent, block: Verification2Session.() -> Unit) =
            updateSessionCallback.invoke(this, event, block)

        suspend fun Verification2Session.failSession(event: SessionEvent) =
            failSessionCallback.invoke(this, event, updateSessionCallback)


        val session = verificationSession
        session.requireAvailable(verificationTime)
        val responseMode = session.authorizationRequest.responseMode

        val decoded = decodeResponse(
            responseMode = responseMode,
            responseData = responseData,
            session = session,
            ephemeralDecryptionKey = ephemeralDecryptionKey,
            crypto2EphemeralDecryptionKey = crypto2EphemeralDecryptionKey,
        )
        val (vpTokenString, receivedState, receivedIdToken) = when (decoded) {
            is WalletError -> return handleWalletErrorResponse(session, decoded.response, updateSessionCallback, presentationId)
            is Presentation -> decoded
        }

        if (receivedState != session.authorizationRequest.state) {
            Verifier2Response.Verifier2Error.INVALID_STATE_PARAMETER.throwAsError()
        }

        // Parse vp_token
        val phaseStart = TimeSource.Monotonic.markNow()
        val vpTokenContents = parseVpToken(vpTokenString)
        log.trace { "Parsed vp_token for session ${session.id} (chars=${vpTokenString.length}, queries=${vpTokenContents.size})" }
        val afterVpToken = phaseStart.elapsedNow()
        // Start the attempt before validation can emit any callback.
        session.updateSession(SessionEvent.attempted_presentation) {
            resetPresentationAttempt(presentationId)
            status = Verification2Session.VerificationSessionStatus.PROCESSING_FLOW
        }
        val afterSessionUpdate = phaseStart.elapsedNow()

        // For vp_token id_token (SIOPv2 combined flow): validate the Self-Issued ID Token.
        // Per SIOPv2 §7 and OID4VP §"Combining this specification with SIOPv2".
        if (session.authorizationRequest.responseType == OpenID4VPResponseType.VP_TOKEN_ID_TOKEN) {
            try {
                val idToken = receivedIdToken
                    ?: throw PresentationRejectionException("id_token is required for response_type=vp_token id_token but was absent")
                val allowedAlgorithms = session.authorizationRequest.clientMetadata
                    ?.idTokenSignedResponseAlg
                    ?: ClientMetadata.DEFAULT_ID_TOKEN_SIGNED_RESPONSE_ALG
                SelfIssuedIdTokenValidator.validate(
                    idToken = idToken,
                    expectedNonce = session.authorizationRequest.nonce!!,
                    expectedAudience = session.authorizationRequest.clientId!!,
                    allowedAlgorithms = setOf(JwsAlgorithm.parse(allowedAlgorithms)),
                )
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                // Only messages the verifier wrote are shown to the wallet: rejections raised above, and
                // the validator's own checks (nonce, audience, algorithm, signature). Matched by type, not
                // by IllegalArgumentException, which libraries also throw. Anything else may be an
                // internal failure whose message names hosts or driver state.
                val reason = when (cause) {
                    is PresentationRejectionException, is SelfIssuedIdTokenValidationException ->
                        "Self-Issued ID Token rejected: ${cause.message}"

                    else -> {
                        log.error { "Unexpected ${cause::class.simpleName} validating the Self-Issued ID Token of session ${session.id}" }
                        "Self-Issued ID Token validation failed"
                    }
                }
                session.updateSession(SessionEvent.presentation_validation_available) {
                    failure = SessionFailure.PresentationValidation(reason, emptyMap())
                }
                session.failSession(SessionEvent.presentation_validation_failed)
                throw PresentationRejectionException(reason, cause)
            }
            log.debug { "Self-Issued ID Token validated successfully for session ${session.id}" }
        }


        // Process

        // queryId: from original dcql_query
        // presented credential/presentation


        PresentationVerificationEngine.executeAllVerification(
            vpTokenContents,
            session,
            updateSessionCallback,
            failSessionCallback,
            policyContext,
            verificationTime,
            trustedAuthoritiesChecker,
        )
        // Phase timings for the dominant part of the verifier: this function is ~43ms of a 63ms request,
        // and the split between parsing, the session write and the verification engine is what tells an
        // optimisation where to go. Isolated costs for comparison: mdoc verify 1.4ms, raw ES256 verify
        // 0.7ms, so anything much larger here is surrounding work rather than credential or crypto work.
        log.debug {
            "handleDirectPost phases: vpTokenParse=$afterVpToken, " +
                "sessionUpdate=${afterSessionUpdate - afterVpToken}, " +
                "verification=${phaseStart.elapsedNow() - afterSessionUpdate}"
        }


        val optionalSuccessRedirectUrl = session.redirects?.successRedirectUri

        return if (optionalSuccessRedirectUrl != null) {
            // Per OID4VP 1.0 §1758 (session fixation prevention): append a fresh cryptographic
            // random response_code to the redirect URI. The wallet redirects the user browser to
            // this URI. The frontend then presents response_code + transaction-id to the Response
            // Endpoint to fetch the VP Token — only the browser that received the redirect can do this.
            // Assigned during credential_policy_results_available so this persist does not notify again.
            val responseCode = requireNotNull(session.responseCode) {
                "Success redirect is configured but response_code was not assigned"
            }

            val redirectUriWithCode = URLBuilder(optionalSuccessRedirectUrl)
                .apply { parameters.append("response_code", responseCode) }
                .buildString()

            log.trace { "Success redirect with response_code for session ${session.id}" }
            // Per OID4VP 1.0 §1298, the response body MUST contain redirect_uri when present.
            mapOf("redirect_uri" to redirectUriWithCode)
        } else {
            mapOf(
                "status" to "received",
                "message" to "Presentation received and is being processed."
            )
        }
    }

    internal suspend fun decryptDirectPostJwe(
        compactJwe: String,
        legacyKey: DirectSerializedKey?,
        crypto2StoredKey: String?,
    ): ByteArray {
        val crypto2Key = crypto2StoredKey?.let { crypto2Runtime.restore(StoredKeyCodec.decodeFromString(it)) }
        val expectedKeyId = crypto2Key?.id?.value
            ?: (legacyKey?.key as? JWKKey)?.getKeyId()
            ?: error("Missing decryption key for encrypted response flow")
        validateJweProtectedHeader(compactJwe, expectedKeyId)
        // Providers use different checked exceptions for authentication failures. Keep key loading
        // outside this boundary and propagate runtime failures, including coroutine cancellation.
        return try {
            if (crypto2Key != null) {
                CompactJwe.decrypt(
                    compactJwe = compactJwe,
                    recipientKey = crypto2Key,
                    allowedContentEncryptions = setOf(JweContentEncryption.A128GCM, JweContentEncryption.A256GCM),
                ).plaintext
            } else {
                (legacyKey!!.key as JWKKey).decryptJwe(compactJwe)
            }
        } catch (cause: RuntimeException) {
            throw cause
        } catch (cause: Exception) {
            throw IllegalArgumentException("Invalid encrypted response", cause)
        }
    }

    private fun validateJweProtectedHeader(compactJwe: String, expectedKeyId: String) {
        val encodedHeader = compactJwe.substringBefore('.', missingDelimiterValue = "")
        require(encodedHeader.isNotEmpty()) { "JWE protected header cannot be empty" }
        val header = Json.parseToJsonElement(
            Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
                .decode(encodedHeader)
                .decodeToString(),
        ).jsonObject
        require(header["alg"]?.jsonPrimitive?.content == "ECDH-ES") { "Unsupported JWE key-management algorithm" }
        require(
            JweContentEncryption.parse(requireNotNull(header["enc"]?.jsonPrimitive?.content)) in setOf(
                JweContentEncryption.A128GCM,
                JweContentEncryption.A256GCM,
            )
        ) { "JWE content-encryption algorithm is not allowed" }
        require(header["kid"]?.jsonPrimitive?.content == expectedKeyId) { "JWE kid does not match response decryption key" }
    }

    /**
     * Generates a fresh response_code per OID4VP 1.0 §1758.
     * Uses multiplatform UUID (backed by SecureRandom on JVM) for cryptographic randomness.
     */
    internal fun generateResponseCode(): String = Uuid.random().toHexString()

    fun parseVpToken(vpTokenString: String): ParsedVpToken = try {
        Json.Default.decodeFromString(vpTokenString)
    } catch (e: Exception) {
        log.info { "Could not parse vp_token (chars=${vpTokenString.length}, exception=${e::class.simpleName})" }
        Verifier2Response.Verifier2Error.MALFORMED_VP_TOKEN.throwAsError()
    }

    /** Clear the previous attempt's evidence before publishing the new attempt's identifier. */
    private fun Verification2Session.resetPresentationAttempt(presentationId: String) {
        this.presentationId = presentationId
        attempted = true
        statusReason = null
        failure = null
        policyResults = null
        presentationValidationResults = null
        presentedPresentations = null
        presentedCredentials = null
        presentedRawData = null
        responseCode = null
        responseCodeExpiresAt = null
    }

    /**
     * Handles an OID4VP 1.0 §8.5 wallet error response. Validates `state` echo, marks the
     * session as `FAILED` with a structured [SessionFailure.WalletErrorResponse], and emits
     * [SessionEvent.wallet_error_response_received].
     *
     * Each error admitted by requireAvailable() is a new attempt, including after a previous
     * failure or a reusable session's success. Consumed single-use sessions remain closed.
     */
    private suspend fun handleWalletErrorResponse(
        session: Verification2Session,
        responseData: ErrorResponseDirectPost,
        updateSessionCallback: suspend (session: Verification2Session, event: SessionEvent, block: Verification2Session.() -> Unit) -> Unit,
        presentationId: String,
    ): Map<String, String> {
        require(responseData.error.isNotBlank()) { "Missing wallet error code" }

        session.authorizationRequest.state
            ?.takeIf { it != responseData.state }
            ?.let { Verifier2Response.Verifier2Error.INVALID_STATE_PARAMETER.throwAsError() }

        log.info { "Wallet returned OID4VP §8.5 error for session ${session.id}" }
        updateSessionCallback(session, SessionEvent.wallet_error_response_received) {
            resetPresentationAttempt(presentationId)
            status = FAILED
            statusReason = "Wallet returned OID4VP error: ${responseData.error}"
            failure = SessionFailure.WalletErrorResponse(
                reason = "Wallet returned OID4VP error response per §8.5",
                error = responseData.error,
                errorDescription = responseData.errorDescription,
                state = responseData.state,
            )
        }

        return session.redirects?.errorRedirectUri
            ?.let { mapOf("redirect_uri" to it.toString()) }
            ?: mapOf(
                "status" to "acknowledged",
                "message" to "Wallet error response recorded.",
            )
    }

}
