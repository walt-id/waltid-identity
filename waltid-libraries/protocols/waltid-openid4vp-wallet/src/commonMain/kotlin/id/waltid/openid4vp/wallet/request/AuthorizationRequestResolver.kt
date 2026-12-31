@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.waltid.openid4vp.wallet.request

import id.walt.credentials.utils.JwtUtils.isJwt
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.crypto.utils.UuidUtils
import id.walt.crypto.utils.JwsUtils.decodeJws
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.errors.HttpStatusError
import id.walt.openid4vp.clientidprefix.ClientIdError
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.clientidprefix.ClientIdPrefix
import id.walt.openid4vp.clientidprefix.ClientIdPrefixAuthenticator
import id.walt.openid4vp.clientidprefix.ClientIdPrefixParser
import id.walt.openid4vp.clientidprefix.ClientValidationResult
import id.walt.openid4vp.clientidprefix.RequestContext
import id.walt.openid4vp.clientidprefix.prefixes.ClientId
import id.walt.openid4vp.clientidprefix.prefixes.PreRegistered
import id.walt.openid4vp.clientidprefix.prefixes.RedirectUri
import id.walt.openid4vp.clientidprefix.prefixes.Unsupported
import id.walt.x509.platformSupportsPkixCertificatePathValidation
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.models.authorization.RequestUriHttpMethod
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.walt.webdatafetching.WebDataFetcher
import id.waltid.openid4vp.wallet.DcApiRequestObjectTypeException
import id.waltid.openid4vp.wallet.DcApiRequestProtocol
import id.waltid.openid4vp.wallet.WalletPresentationFormatRegistry
import id.waltid.openid4vp.wallet.isDirectPostModeValue
import io.github.oshai.kotlinlogging.KotlinLogging
import id.waltid.openid4vp.wallet.walletResponseMode
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.longOrNull
import kotlin.time.Clock

object AuthorizationRequestResolver {
    private val log = KotlinLogging.logger { }
    private const val REQUEST_OBJECT_TYPE = "oauth-authz-req+jwt"
    const val DEFAULT_REQUEST_OBJECT_AUDIENCE = "https://self-issued.me/v2"

    // The JOSE layer models Ed448. The wallet's platform crypto providers do not support it.
    private val requestObjectSigningAlgorithmsSupported = JwsAlgorithm.entries
        .filterNot { it == JwsAlgorithm.ED448 }
        .map { it.identifier }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        isLenient = true
    }

    /**
     * The request could not be authenticated. A rejected request is a client error (400); an unavailable trust
     * source ([ClientIdError.X509TrustSourceUnavailable]) is not the request's fault and answers 503.
     */
    class SignedAuthorizationRequestValidationException(
        val clientIdError: ClientIdError,
    ) : IllegalArgumentException(
        "Could not verify signed AuthorizationRequest with client id prefix: ${clientIdError::class.simpleName} - ${clientIdError.message}",
    ), HttpStatusError {
        val errorCode: String
            get() = when (clientIdError) {
                is ClientIdError.InvalidClient,
                is ClientIdError.PreRegisteredClientNotFound,
                -> "invalid_client"
                ClientIdError.X509TrustSourceUnavailable -> "temporarily_unavailable"
                else -> "invalid_request"
            }

        override val status: Int
            get() = when (clientIdError) {
                ClientIdError.X509TrustSourceUnavailable -> HttpStatusCode.ServiceUnavailable.value
                else -> HttpStatusCode.BadRequest.value
            }
    }

    data class RequestUriFetchResponse(
        val status: HttpStatusCode,
        val contentType: ContentType?,
        val body: String,
        val walletNonce: String? = null,
    )

    /**
     * Policy for unsigned OpenID4VP Authorization Requests (JSON from `request_uri`, query
     * parameters, or `alg: none` JWTs).
     *
     * [ALLOW_UNSIGNED] is the default: signed Request Objects with a signable client ID prefix
     * (`x509_san_dns`, `x509_hash`, DID, attestation, pre-registered) are accepted, and unsigned
     * JSON / `alg: none` / query requests are accepted for `redirect_uri` and for a
     * `pre-registered` client that the Wallet already holds with matching `redirect_uris`.
     * [REQUIRE_SIGNED] rejects unsigned encodings and the `redirect_uri` prefix; reserved for a
     * future HAIP profile.
     */
    enum class UnsignedRequestObjectPolicy {
        ALLOW_UNSIGNED,
        REQUIRE_SIGNED,
    }

    class UnsignedAuthorizationRequestNotAllowedException(
        message: String = "Unsigned Authorization Request is not allowed for this client identifier",
    ) : IllegalArgumentException(message)

    /** [missing] is true only when the protected header omits `typ`. */
    class InvalidRequestObjectTypeException(val missing: Boolean) :
        IllegalArgumentException("Authorization Request Object typ must be '$REQUEST_OBJECT_TYPE'")

    /** The outer client ID and the nonblank string in the Request Object disagree. */
    class RequestObjectClientIdMismatchException :
        IllegalArgumentException("Authorization Request client_id mismatch between outer request and Request Object")

    /** A declared HTTP destination differs from the one bound to the redirect_uri client ID. */
    class ResponseDestinationMismatchException(message: String) : IllegalArgumentException(message)

    private object RequestUriPostWalletMetadata {
        val default: String by lazy {
            build(WalletPresentationFormatRegistry.buildVpFormatsSupported())
        }

        private val unsupportedResponseTypes = setOf(
            // Authorization Code flow requires a wallet token endpoint; this flow only submits VP token responses.
            OpenID4VPResponseType.CODE,
        )

        private val responseTypesSupported = (OpenID4VPResponseType.entries - unsupportedResponseTypes)
            .map { it.responseType }

        // DC API response modes are protocol values, but this wallet flow does not submit through DC API yet.
        private val unsupportedResponseModes = OpenID4VPResponseMode.DC_API_RESPONSES

        private val responseModesSupported = (OpenID4VPResponseMode.entries - unsupportedResponseModes)
            .map { json.encodeToJsonElement(OpenID4VPResponseMode.serializer(), it).jsonPrimitive.content }

        private val unsupportedClientIdPrefixes = setOf(
            // OpenID Federation parsing exists, but trust chain resolution is not implemented yet.
            ClientIdPrefix.OPENID_FEDERATION,
        )

        fun build(
            vpFormatsSupported: JsonObject,
            trustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
            unsignedRequestObjectPolicy: UnsignedRequestObjectPolicy = UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        ): String = json.encodeToString(
            serializer = JsonObject.serializer(),
            value = buildJsonObject {
                put("issuer", DEFAULT_REQUEST_OBJECT_AUDIENCE)
                put("response_types_supported", responseTypesSupported.toJsonArray())
                put("response_modes_supported", responseModesSupported.toJsonArray())
                val unsupported = unsupportedClientIdPrefixes + buildSet {
                    if (trustConfiguration.preRegisteredClients.isEmpty()) {
                        add(ClientIdPrefix.PRE_REGISTERED)
                    }
                    if (unsignedRequestObjectPolicy == UnsignedRequestObjectPolicy.REQUIRE_SIGNED) {
                        add(ClientIdPrefix.REDIRECT_URI)
                    }
                    if (!trustConfiguration.supportsX509ClientIdPrefixes()) {
                        add(ClientIdPrefix.X509_SAN_DNS)
                        add(ClientIdPrefix.X509_HASH)
                    }
                    if (trustConfiguration.trustedVerifierAttestationIssuers.isEmpty()) {
                        add(ClientIdPrefix.VERIFIER_ATTESTATION)
                    }
                }
                val supportedClientIdPrefixes = ClientIdPrefix.entries - unsupported
                put("client_id_prefixes_supported", supportedClientIdPrefixes.map { it.value }.toJsonArray())
                if (supportedClientIdPrefixes.any { it != ClientIdPrefix.REDIRECT_URI }) {
                    put("request_object_signing_alg_values_supported", requestObjectSigningAlgorithmsSupported.toJsonArray())
                }
                put("vp_formats_supported", vpFormatsSupported)
                put("authorization_encryption_alg_values_supported", JsonArray(listOf(JsonPrimitive("ECDH-ES"))))
                put(
                    "authorization_encryption_enc_values_supported",
                    JsonArray(listOf(JsonPrimitive("A128GCM"), JsonPrimitive("A256GCM"))),
                )
            },
        )

        private fun Iterable<String>.toJsonArray(): JsonArray =
            JsonArray(map(::JsonPrimitive))
    }

    val defaultRequestUriPostWalletMetadata: String
        get() = RequestUriPostWalletMetadata.default

    fun buildRequestUriPostWalletMetadata(
        vpFormatsSupported: JsonObject,
        trustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        unsignedRequestObjectPolicy: UnsignedRequestObjectPolicy = UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
    ): String = RequestUriPostWalletMetadata.build(
        vpFormatsSupported,
        trustConfiguration,
        unsignedRequestObjectPolicy,
    )

    /**
     * Shared transport mapping for retrieving Authorization Requests via `request_uri`.
     * POST metadata includes a fresh public encryption key. The private key lives only for
     * this exchange; a JWE response is unwrapped before the resolver authenticates its signed JWT.
     * Caller-supplied encryption keys and request-encryption algorithms are replaced by this
     * exchange's capabilities; other wallet metadata, including an explicit issuer, is retained.
     * Missing issuer metadata uses [DEFAULT_REQUEST_OBJECT_AUDIENCE].
     * Keeps GET/POST behavior and response conversion centralized for all wallet callers.
     */
    suspend fun fetchRequestUriWithWebDataFetcher(
        webResolveAuthReq: WebDataFetcher,
        requestUri: String,
        requestUriMethod: RequestUriHttpMethod?,
        requestUriPostWalletMetadata: String? = null,
        sendWalletMetadata: Boolean = true,
    ): RequestUriFetchResponse = fetchRequestUriWithWebDataFetcher(
        webResolveAuthReq, requestUri, requestUriMethod, requestUriPostWalletMetadata,
        sendWalletMetadata, unsignedRequestObjectPolicy = UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
    )

    /**
     * Advertises the same wallet issuer that the caller requires as the Request Object audience.
     * A caller-supplied metadata issuer is replaced so it cannot contradict audience validation.
     */
    suspend fun fetchRequestUriWithWebDataFetcher(
        webResolveAuthReq: WebDataFetcher,
        requestUri: String,
        requestUriMethod: RequestUriHttpMethod?,
        requestUriPostWalletMetadata: String? = null,
        sendWalletMetadata: Boolean = true,
        expectedRequestObjectAudience: String,
    ): RequestUriFetchResponse = fetchRequestUriWithWebDataFetcher(
        webResolveAuthReq, requestUri, requestUriMethod, requestUriPostWalletMetadata,
        sendWalletMetadata, unsignedRequestObjectPolicy = UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        expectedRequestObjectAudience = expectedRequestObjectAudience,
    )

    /** Use the resolver's signing policy when negotiating the request object representation. */
    suspend fun fetchRequestUriWithWebDataFetcher(
        webResolveAuthReq: WebDataFetcher,
        requestUri: String,
        requestUriMethod: RequestUriHttpMethod?,
        requestUriPostWalletMetadata: String? = null,
        sendWalletMetadata: Boolean = true,
        unsignedRequestObjectPolicy: UnsignedRequestObjectPolicy,
        expectedRequestObjectAudience: String? = null,
    ): RequestUriFetchResponse {
        if (requestUriMethod == RequestUriHttpMethod.POST) {
            val url = Url(requestUri)
            // Section 5.10 mandates HTTPS. Explicit fetcher HTTP configuration is for development only.
            val httpAllowed = webResolveAuthReq.dataFetcherConfiguration.url?.protocols?.allowHttp == true
            require(url.protocol == URLProtocol.HTTPS || (url.protocol == URLProtocol.HTTP && httpAllowed)) {
                "request_uri_method=post requires HTTPS"
            }
            if (url.protocol == URLProtocol.HTTP) {
                log.warn {
                    "Fetching request_uri over HTTP with request_uri_method=post because allowHttp is enabled. " +
                        "OpenID4VP 1.0 Section 5.10 requires HTTPS; use this only for development."
                }
            }
        }
        val walletNonce = requestUriMethod
            .takeIf { it == RequestUriHttpMethod.POST }
            ?.let { UuidUtils.randomUUIDString().replace("-", "") }

        val encryption = if (requestUriMethod == RequestUriHttpMethod.POST && sendWalletMetadata) {
            RequestObjectEncryption.create()
        } else null
        val walletMetadata = encryption?.walletMetadata(
            buildJsonObject {
                put("issuer", DEFAULT_REQUEST_OBJECT_AUDIENCE)
                Json.parseToJsonElement(requestUriPostWalletMetadata ?: defaultRequestUriPostWalletMetadata)
                    .jsonObject.forEach { (name, value) -> put(name, value) }
                expectedRequestObjectAudience?.let { put("issuer", it) }
            }.toString(),
        )

        val requestObjectType = "application/$REQUEST_OBJECT_TYPE"
        val acceptsJson = requestUriMethod != RequestUriHttpMethod.POST &&
            unsignedRequestObjectPolicy == UnsignedRequestObjectPolicy.ALLOW_UNSIGNED
        val response = webResolveAuthReq.rawFetch(requestUri) {
            headers[HttpHeaders.Accept] = if (acceptsJson) "$requestObjectType, application/json;q=0.9" else requestObjectType
            if (requestUriMethod == RequestUriHttpMethod.POST) {
                method = HttpMethod.Post
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(
                    buildRequestUriPostBody(
                        walletNonce = requireNotNull(walletNonce),
                        walletMetadata = walletMetadata ?: requestUriPostWalletMetadata ?: defaultRequestUriPostWalletMetadata,
                        sendWalletMetadata = sendWalletMetadata,
                    )
                )
            }
        }

        val body = response.bodyAsText()
        val requestObject = if (response.status.isSuccess() &&
            response.contentType()?.match("application/oauth-authz-req+jwt") == true && body.count { it == '.' } == 4
        ) {
            requireNotNull(encryption) { "No request-encryption key was advertised for this exchange" }.decrypt(body)
        } else body
        return RequestUriFetchResponse(
            status = response.status,
            contentType = response.contentType(),
            body = requestObject,
            walletNonce = walletNonce,
        )
    }

    internal fun buildRequestUriPostBody(
        walletNonce: String,
        walletMetadata: String,
        sendWalletMetadata: Boolean,
    ): String = Parameters.build {
        if (sendWalletMetadata) append("wallet_metadata", walletMetadata)
        append("wallet_nonce", walletNonce)
    }.formUrlEncode()

    suspend fun resolve(
        requestUrl: Url,
        unsignedRequestObjectPolicy: UnsignedRequestObjectPolicy = UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        enforceFinalRequestObject: Boolean = true,
        fetchRequestUri: suspend (requestUri: String, requestUriMethod: RequestUriHttpMethod?) -> RequestUriFetchResponse,
    ): ResolvedAuthorizationRequest = resolve(
        requestUrl = requestUrl,
        unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
        enforceFinalRequestObject = enforceFinalRequestObject,
        fetchRequestUri = fetchRequestUri,
        trustConfiguration = ClientIdTrustConfiguration(),
    )

    suspend fun resolve(
        requestUrl: Url,
        unsignedRequestObjectPolicy: UnsignedRequestObjectPolicy = UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        enforceFinalRequestObject: Boolean = true,
        fetchRequestUri: suspend (requestUri: String, requestUriMethod: RequestUriHttpMethod?) -> RequestUriFetchResponse,
        trustConfiguration: ClientIdTrustConfiguration,
        expectedRequestObjectAudience: String = DEFAULT_REQUEST_OBJECT_AUDIENCE,
    ): ResolvedAuthorizationRequest {
        val parameters = authorizationRequestParameters(requestUrl)
        val requestUri = parameters["request_uri"]
        val requestObject = parameters["request"]
        if (enforceFinalRequestObject) {
            require(requestUri == null || requestObject == null) {
                "Authorization Request must not contain both request and request_uri"
            }
            require(requestUri != null || parameters["request_uri_method"] == null) {
                "request_uri_method must not be present without request_uri"
            }
        }
        if (requestUri != null) {
            return resolveFromRequestUri(
                requestUri = requestUri,
                requestUriMethod = parameters["request_uri_method"],
                outerClientId = parameters["client_id"],
                enforceFinalRequestObject = enforceFinalRequestObject,
                unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
                fetchRequestUri = fetchRequestUri,
                trustConfiguration = trustConfiguration,
                expectedRequestObjectAudience = expectedRequestObjectAudience,
            ).let { it.validateRegistrationCertificates(trustConfiguration) }
        }

        if (requestObject != null) return resolveFromRequestObject(
            requestObject = requestObject,
            outerClientId = parameters["client_id"],
            enforceFinalRequestObject = enforceFinalRequestObject,
            unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
            trustConfiguration = trustConfiguration,
            expectedRequestObjectAudience = expectedRequestObjectAudience,
            requireOuterClientId = true,
        ).let { it.validateRegistrationCertificates(trustConfiguration) }

        if (!enforceFinalRequestObject) {
            return ResolvedAuthorizationRequest.Plain(parseParametersLegacy(parameters))
                .let { it.validateRegistrationCertificates(trustConfiguration) }
        }
        requireUnsignedRequestObjectAllowed(
            clientId = parameters["client_id"],
            policy = unsignedRequestObjectPolicy,
            trustConfiguration = trustConfiguration,
        )
        val authenticated = parsePlainRequest(parameters, trustConfiguration)
        return ResolvedAuthorizationRequest.Plain(
            authorizationRequest = authenticated.request,
            client = authenticated.client,
        ).let { it.validateRegistrationCertificates(trustConfiguration) }
    }

    /**
     * Query parameters of an Authorization Request, decoding `+` as a literal plus sign.
     *
     * [Url.parameters] applies `application/x-www-form-urlencoded` rules, where `+` denotes a space.
     * That reading is defensible - OAuth 2.0 Section 3.1 does say the endpoint query is built that way,
     * which would oblige a Verifier to send `%2B` - but RFC 3986 Section 3.4 equally allows a bare `+`
     * in a query component, where it means itself, and that is what implementations send.
     *
     * The conflict is not academic: several OpenID4VP Credential Format Identifiers contain a `+`
     * (`dc+sd-jwt`, `jwt_vc_json`+..., `vc+sd-jwt`). Form-decoding a verifier's
     * `client_metadata={"vp_formats_supported":{"dc+sd-jwt":...}}` yields the format `dc sd-jwt`, which
     * matches nothing and fails the request outright. The conformance suite sends the bare `+`, so
     * form-decoding here made every SD-JWT VC presentation over `request_method=url_query` impossible
     * while ISO mdoc - whose `mso_mdoc` identifier has no `+` - was unaffected.
     *
     * Reading `+` literally is therefore the interoperable choice, and it loses nothing: a Verifier
     * that means a space has `%20` available, and no OpenID4VP parameter carries a meaningful space.
     */
    internal fun authorizationRequestParameters(requestUrl: Url): Parameters =
        Parameters.build {
            parseQueryString(requestUrl.encodedQuery, decode = false).forEach { name, values ->
                val decodedName = name.decodeURLQueryComponent(plusIsSpace = false)
                require(values.size <= 1) {
                    "Authorization Request parameter '$decodedName' must not be repeated"
                }
                values.forEach { value ->
                    append(decodedName, value.decodeURLQueryComponent(plusIsSpace = false))
                }
            }
        }

    fun parseParameters(parameters: Parameters): AuthorizationRequest {
        log.trace { "Resolving AuthorizationRequest from direct request parameters" }
        return json.decodeFromJsonElement(
            AuthorizationRequest.serializer(),
            applyRedirectUriPrefixBinding(
                buildJsonObject {
                    singleValuedEntries(parameters).forEach { (key, value) ->
                        put(key, AuthorizationRequestParameterCodec.parse(json, value))
                    }
                }
            ),
        )
    }

    private fun singleValuedEntries(parameters: Parameters): List<Pair<String, String>> =
        parameters.entries().map { (key, values) ->
            require(values.size <= 1) {
                "Authorization Request parameter '$key' must not be repeated"
            }
            key to requireNotNull(values.singleOrNull()) {
                "Authorization Request parameter '$key' is missing a value"
            }
        }

    /**
     * Plain requests are authenticated by the `redirect_uri` client identifier, or by a
     * pre-registered client that the Wallet already holds (including URL-shaped ids present in
     * [ClientIdTrustConfiguration.preRegisteredClients]). Other prefixes require a signed Request
     * Object.
     */
    private data class AuthenticatedPlainRequest(
        val request: AuthorizationRequest,
        val client: AuthenticatedClientFacts,
    )

    private suspend fun parsePlainRequest(
        parameters: Parameters,
        trustConfiguration: ClientIdTrustConfiguration,
    ): AuthenticatedPlainRequest {
        val clientId = requireNotNull(parameters["client_id"]) {
            "client_id is required in an Authorization Request"
        }
        val client = ClientIdPrefixParser.parse(clientId).getOrElse { error ->
            throw IllegalArgumentException("Could not parse client_id prefix: $clientId", error)
        }
        if (client is RedirectUri) {
            val embeddedUri = client.rawValue.substringAfter(':')
            val responseMode = parameters["response_mode"]
            val deliveryParameter = if (responseMode.isDirectPostModeValue()) {
                "response_uri"
            } else {
                "redirect_uri"
            }
            requireBoundDestination(deliveryParameter, parameters[deliveryParameter], embeddedUri)
            val request = parseParameters(Parameters.build {
                appendAll(parameters)
                if (parameters[deliveryParameter] == null) append(deliveryParameter, embeddedUri)
            })
            return AuthenticatedPlainRequest(request, AuthenticatedClientFacts.redirectUriBound(request))
        }
        require(isPreRegisteredClientId(client, trustConfiguration)) {
            "Client Identifier '$clientId' cannot be authenticated as a plain request"
        }
        val request = parseParameters(parameters)
        val metadata = requireNotNull(authenticatePreRegisteredAuthorizationRequest(request, trustConfiguration)) {
            "Client Identifier '$clientId' cannot be authenticated as a plain request"
        }
        return AuthenticatedPlainRequest(request, AuthenticatedClientFacts.registered(metadata, request))
    }

    private fun parseParametersLegacy(parameters: Parameters): AuthorizationRequest =
        json.decodeFromJsonElement(
            AuthorizationRequest.serializer(),
            buildJsonObject {
                singleValuedEntries(parameters).forEach { (key, value) ->
                    put(key, AuthorizationRequestParameterCodec.parse(json, value))
                }
            },
        )

    private suspend fun resolveFromRequestUri(
        requestUri: String,
        requestUriMethod: String?,
        outerClientId: String?,
        enforceFinalRequestObject: Boolean,
        unsignedRequestObjectPolicy: UnsignedRequestObjectPolicy,
        fetchRequestUri: suspend (requestUri: String, requestUriMethod: RequestUriHttpMethod?) -> RequestUriFetchResponse,
        trustConfiguration: ClientIdTrustConfiguration,
        expectedRequestObjectAudience: String,
    ): ResolvedAuthorizationRequest {
        log.trace { "Resolving AuthorizationRequest via request_uri" }

        val requestUriMethod = requestUriMethod?.let(::parseRequestUriMethod)
        log.trace { "Fetching AuthorizationRequest from request_uri using method ${requestUriMethod?.method ?: "get"}" }
        val response = fetchRequestUri(requestUri, requestUriMethod)
        require(response.status.isSuccess()) {
            "AuthorizationRequest cannot be retrieved (${response.status}) from $requestUri: ${response.body}"
        }

        if (requestUriMethod == RequestUriHttpMethod.POST) {
            requireNotNull(response.walletNonce) {
                "request_uri_method=post response is missing the wallet_nonce binding"
            }
        }

        val contentType = requireNotNull(response.contentType) { "AuthorizationRequest response does not define a content type" }
        if (requestUriMethod == RequestUriHttpMethod.POST) {
            require(contentType.match("application/oauth-authz-req+jwt")) {
                "request_uri_method=post requires application/oauth-authz-req+jwt"
            }
        }
        log.trace { "Resolved AuthorizationRequest response with content type $contentType" }

        return when {
            contentType.match("application/oauth-authz-req+jwt") -> resolveFromRequestObject(
                requestObject = response.body,
                outerClientId = outerClientId,
                enforceFinalRequestObject = enforceFinalRequestObject || requestUriMethod == RequestUriHttpMethod.POST,
                unsignedRequestObjectPolicy = if (requestUriMethod == RequestUriHttpMethod.POST) {
                    UnsignedRequestObjectPolicy.REQUIRE_SIGNED
                } else unsignedRequestObjectPolicy,
                expectedWalletNonce = response.walletNonce,
                trustConfiguration = trustConfiguration,
                expectedRequestObjectAudience = expectedRequestObjectAudience,
                requireOuterClientId = true,
            )
            contentType.match(ContentType.Application.Json) -> resolveFromUnsignedJson(
                body = response.body,
                outerClientId = outerClientId,
                enforceFinalRequestObject = enforceFinalRequestObject,
                unsignedRequestObjectPolicy = unsignedRequestObjectPolicy,
                trustConfiguration = trustConfiguration,
            )
            else -> throw IllegalArgumentException("Unsupported AuthorizationRequest content type: $contentType")
        }
    }

    /**
     * Authenticates a compact Request Object that was not fetched from `request_uri`.
     *
     * Digital Credentials API signed requests carry only the JWT in `data.request`, with no outer
     * `client_id` query parameter. HTTP JAR still requires the outer `client_id` to match.
     */
    suspend fun resolveInlineRequestObject(
        requestObject: String,
        trustConfiguration: ClientIdTrustConfiguration,
        expectedRequestObjectAudience: String = DEFAULT_REQUEST_OBJECT_AUDIENCE,
        requireOuterClientId: Boolean = false,
        outerClientId: String? = null,
    ): ResolvedAuthorizationRequest = resolveInlineRequestObject(
        requestObject, trustConfiguration, expectedRequestObjectAudience, requireOuterClientId, outerClientId, {},
    )

    /** Runs platform checks on authenticated facts before registration status traffic. */
    suspend fun resolveInlineRequestObject(
        requestObject: String,
        trustConfiguration: ClientIdTrustConfiguration,
        expectedRequestObjectAudience: String = DEFAULT_REQUEST_OBJECT_AUDIENCE,
        requireOuterClientId: Boolean = false,
        outerClientId: String? = null,
        validateAuthenticatedRequest: (ResolvedAuthorizationRequest) -> Unit,
    ): ResolvedAuthorizationRequest = resolveFromRequestObject(
        requestObject = requestObject,
        outerClientId = outerClientId,
        enforceFinalRequestObject = true,
        unsignedRequestObjectPolicy = UnsignedRequestObjectPolicy.REQUIRE_SIGNED,
        trustConfiguration = trustConfiguration,
        expectedRequestObjectAudience = expectedRequestObjectAudience,
        requireOuterClientId = requireOuterClientId,
    ).also(validateAuthenticatedRequest).let { it.validateRegistrationCertificates(trustConfiguration) }

    private suspend fun resolveFromRequestObject(
        requestObject: String,
        outerClientId: String?,
        enforceFinalRequestObject: Boolean,
        unsignedRequestObjectPolicy: UnsignedRequestObjectPolicy,
        expectedWalletNonce: String? = null,
        trustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        expectedRequestObjectAudience: String = DEFAULT_REQUEST_OBJECT_AUDIENCE,
        requireOuterClientId: Boolean = true,
    ): ResolvedAuthorizationRequest {
        log.trace { "Resolving AuthorizationRequest via inline request object" }
        require(requestObject.isJwt()) { "AuthorizationRequest object must be a JWT" }

        val authReqJws = requestObject.decodeJws()
        val jwtAlg = authReqJws.header["alg"]?.jsonPrimitive?.contentOrNull
        val isUnsigned = jwtAlg.equals("none", ignoreCase = true)
        if (enforceFinalRequestObject) {
            val typ = authReqJws.header["typ"]?.let {
                if (it !is JsonPrimitive || !it.isString) throw InvalidRequestObjectTypeException(missing = false)
                it.content
            }
            requireRequestObjectType(typ, isUnsigned)
            requireRequestObjectClientId(authReqJws.payload, outerClientId, requireOuterClientId)
            // `aud` (and the JAR typ check above) bind a *signed* Request Object to this wallet.
            // An `alg: none` object cannot steal another party's signature, and the conformance
            // suite's `SerializeRequestObjectWithNullAlgorithm` emits exactly `{"alg":"none"}`
            // with no `aud`. Requiring the default self-issued audience there rejects every
            // `request_method=request_uri_unsigned` happy path after the request_uri fetch,
            // so the suite waits forever for response_uri. Time claims are still checked when
            // present.
            if (isUnsigned) {
                validateRequestObjectTimeClaims(authReqJws.payload)
            } else {
                validateCommonRequestObjectClaims(
                    payload = authReqJws.payload,
                    expectedAudience = expectedRequestObjectAudience,
                )
            }
        }
        expectedWalletNonce?.let { nonce ->
            val walletNonceClaim = authReqJws.payload["wallet_nonce"]?.jsonPrimitive?.contentOrNull
            require(walletNonceClaim == nonce) {
                "AuthorizationRequest object wallet_nonce mismatch for request_uri_method=post"
            }
        }
        if (isUnsigned) {
            requireUnsignedRequestObjectAllowed(
                clientId = authReqJws.payload["client_id"]?.jsonPrimitive?.contentOrNull,
                policy = unsignedRequestObjectPolicy,
                trustConfiguration = trustConfiguration,
            )
            val authorizationRequest = json.decodeFromJsonElement(
                deserializer = AuthorizationRequest.serializer(),
                element = applyRedirectUriPrefixBinding(authReqJws.payload),
            )
            val registeredMetadata = authenticatePreRegisteredAuthorizationRequest(authorizationRequest, trustConfiguration)
            return ResolvedAuthorizationRequest.UnsignedRequestObject(
                authorizationRequest = authorizationRequest,
                requestObject = requestObject,
                client = AuthenticatedClientFacts.unsignedRequestObject(registeredMetadata, authorizationRequest),
            )
        }

        val authentication = authenticateSignedRequestObject(requestObject, authReqJws.header, authReqJws.payload, trustConfiguration)
        return decodeSignedRequestObject(requestObject, authReqJws.payload, authentication)
    }

    private fun JsonObject.string(name: String): String =
        requireNotNull((this[name] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content) {
            "Missing or invalid JWS $name"
        }

    // RFC 7515 §7.2.1 allows unknown members at both levels. Reject misplaced request parameters.
    private fun JsonObject.multisignedSignatures(): JsonArray {
        require(keys.none { it in requestParameters || it in flattenedJwsMembers }) {
            "Misplaced parameter in multisigned JWS envelope"
        }
        val signatures = this["signatures"] as? JsonArray
        require(!signatures.isNullOrEmpty()) { "Expected at least one JWS signature" }
        return signatures
    }

    private fun JsonElement.compactSignature(payload: String): String {
        require(this is JsonObject) { "Expected a JWS signature object" }
        require("header" !in this && keys.none { it in requestParameters }) {
            "Unprotected JWS headers and unsigned request parameters are not supported"
        }
        // Preserve the original protected header and payload bytes for verification.
        return "${string("protected")}.$payload.${string("signature")}"
    }

    private fun requestPayloadObject(bytes: ByteArray, multisigned: Boolean): JsonObject {
        val payload = try {
            Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
                ?: throw IllegalArgumentException("Expected a JWS payload object")
        } catch (e: CharacterCodingException) {
            throw IllegalArgumentException("Invalid UTF-8 in the JWS payload", e)
        }
        require(payload.keys.none { it == "request" || it == "request_uri" || (multisigned && it in signerParameters) }) {
            if (multisigned) "Invalid multisigned request payload" else "Invalid signed request payload"
        }
        return payload
    }

    private fun supportedSignatureShape(compact: String, algorithm: JwsAlgorithm): Boolean {
        if (algorithm.identifier !in requestObjectSigningAlgorithmsSupported) return false
        // CompactJws checks ECDSA lengths. Ed448 is unsupported and RSA requires at least 2048 bits.
        return when (algorithm) {
            JwsAlgorithm.EDDSA, JwsAlgorithm.ED25519 -> compact.substringAfterLast('.').decodeFromBase64Url().size == 64
            JwsAlgorithm.RS256, JwsAlgorithm.RS384, JwsAlgorithm.RS512,
            JwsAlgorithm.PS256, JwsAlgorithm.PS384, JwsAlgorithm.PS512 ->
                compact.substringAfterLast('.').decodeFromBase64Url().size >= 256
            else -> true
        }
    }

    /**
     * Inspect only the JWS structure before processing claims. Leave malformed envelopes, mixed
     * failures and any candidate with a valid type to normal resolution.
     */
    internal fun dcApiRequestTypeError(
        data: JsonObject,
        protocol: DcApiRequestProtocol,
        origin: String,
    ): DcApiRequestObjectTypeException? {
        if ("header" in data || protocol == DcApiRequestProtocol.OPENID4VP_V1_UNSIGNED) return null
        val request = data["request"]
        var missing: Boolean? = null
        try {
            val multisigned = protocol == DcApiRequestProtocol.OPENID4VP_V1_MULTISIGNED
            val candidates = if (multisigned) {
                if (request !is JsonObject) return null
                val payload = request.string("payload")
                request.multisignedSignatures().asSequence().map { it.compactSignature(payload) }
            } else {
                if (request !is JsonPrimitive || !request.isString) return null
                sequenceOf(request.content)
            }
            for (compact in candidates) {
                val jws = CompactJws.decodeUnverified(compact)
                val header = jws.protectedHeader
                val typ = header["typ"]
                if (typ != null && (typ !is JsonPrimitive || !typ.isString || typ.content == REQUEST_OBJECT_TYPE)) return null
                if (missing != null && missing != (typ == null)) return null
                if (!supportedSignatureShape(compact, jws.algorithm)) return null
                // All signatures share one payload. Check its structure without evaluating any claims.
                if (missing == null) requestPayloadObject(jws.payload, multisigned)
                if ("kid" in header) header.string("kid")
                if (multisigned) {
                    header.string("client_id")
                    if (header.keys.any { it in sharedParameters }) return null
                }
                missing = typ == null
            }
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: CharacterCodingException) {
            return null
        }
        return missing?.let { DcApiRequestObjectTypeException(it, protocol, origin) }
    }

    /**
     * OpenID4VP A.3.2.2. Each signature independently authenticates the same encoded payload.
     * Only the selected protected header contributes a client identity and verifier information.
     */
    internal suspend fun resolveMultisignedRequestObject(
        request: JsonObject,
        trustConfiguration: ClientIdTrustConfiguration,
    ): ResolvedAuthorizationRequest.AuthenticatedRequestObject {
        val encodedPayload = request.string("payload")
        val signatures = request.multisignedSignatures()
        val payload = requestPayloadObject(encodedPayload.decodeFromBase64Url(), multisigned = true)
        validateCommonRequestObjectClaims(payload, DEFAULT_REQUEST_OBJECT_AUDIENCE)

        var failure: IllegalArgumentException? = null
        for (entry in signatures) {
            val compact: String
            val claims: JsonObject
            val authentication = try {
                compact = entry.compactSignature(encodedPayload)
                val header = try {
                    CompactJws.decodeUnverified(compact).protectedHeader
                } catch (e: CharacterCodingException) {
                    throw IllegalArgumentException("Invalid UTF-8 in the JWS header", e)
                }
                requireRequestObjectType(if ("typ" in header) header.string("typ") else null, isUnsigned = false)
                if ("kid" in header) header.string("kid")
                require(header.keys.none { it in sharedParameters }) { "Shared parameters must be in the JWS payload" }
                claims = buildJsonObject {
                    payload.forEach { (name, value) -> put(name, value) }
                    put("client_id", header.string("client_id"))
                    header["verifier_info"]?.let { put("verifier_info", it) }
                }
                authenticateSignedRequestObject(compact, header, claims, trustConfiguration)
            } catch (e: IllegalArgumentException) {
                // A failed signature cannot prevent an independently trusted signer from succeeding.
                // A later malformed header must not hide an authentication or trust failure.
                if (failure !is SignedAuthorizationRequestValidationException ||
                    (e is SignedAuthorizationRequestValidationException &&
                        failure.clientIdError != ClientIdError.X509TrustSourceUnavailable)
                ) failure = e
                continue
            }
            // A malformed authenticated verifier_info must not fall through to a less restrictive signer.
            return decodeSignedRequestObject(compact, claims, authentication)
        }
        throw requireNotNull(failure)
    }

    private val signerParameters = setOf("client_id", "verifier_info", "trust_chain", "x5c", "jwt")
    private val sharedParameters = setOf(
        "response_type", "response_mode", "client_metadata", "nonce", "dcql_query", "expected_origins",
        "transaction_data", "request", "request_uri", "aud", "exp", "nbf",
    )
    private val requestParameters = signerParameters + sharedParameters
    private val flattenedJwsMembers = setOf("protected", "header", "signature")

    private fun decodeSignedRequestObject(
        requestObject: String,
        payload: JsonObject,
        authentication: SignedRequestAuthentication,
    ): ResolvedAuthorizationRequest.AuthenticatedRequestObject {
        val authorizationRequest = json.decodeFromJsonElement(
            deserializer = AuthorizationRequest.serializer(),
            element = applyRedirectUriPrefixBinding(payload),
        )
        return ResolvedAuthorizationRequest.AuthenticatedRequestObject(
            authorizationRequest = authorizationRequest,
            requestObject = requestObject,
            authentication = authentication.result,
            client = AuthenticatedClientFacts.signed(authentication.clientMetadata, authorizationRequest),
        )
    }

    private fun validateCommonRequestObjectClaims(
        payload: JsonObject,
        expectedAudience: String,
    ) {
        val audience = payload["aud"]?.let { element ->
            when (element) {
                is JsonPrimitive -> listOfNotNull(element.contentOrNull)
                is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                else -> emptyList()
            }
        }.orEmpty()
        require(expectedAudience in audience) {
            "Authorization Request Object aud must contain '$expectedAudience'"
        }

        validateRequestObjectTimeClaims(payload)
    }

    private fun validateRequestObjectTimeClaims(payload: JsonObject) {
        fun numericDate(name: String): Long? = payload[name]?.let {
            (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.longOrNull
                ?: throw IllegalArgumentException("Authorization Request Object $name must be a NumericDate")
        }
        requireRequestTime(numericDate("exp"), numericDate("nbf"), Clock.System.now())
    }

    private data class SignedRequestAuthentication(
        val result: RequestObjectAuthentication,
        val clientMetadata: ClientMetadata?,
    )

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun authenticateSignedRequestObject(
        requestObject: String,
        header: JsonObject,
        payload: JsonObject,
        trustConfiguration: ClientIdTrustConfiguration,
    ): SignedRequestAuthentication {
        log.trace { "Authenticating signed AuthorizationRequest object" }
        val algorithm = requireNotNull(header["alg"]?.jsonPrimitive?.contentOrNull) { "Signed AuthorizationRequest is missing alg" }
        val keyId = header["kid"]?.jsonPrimitive?.contentOrNull
        val clientId = requireNotNull(payload["client_id"]?.jsonPrimitive?.contentOrNull) {
            "Missing client_id for signed AuthorizationRequest"
        }
        val parsedClientId = ClientIdPrefixParser.parse(clientId)
            .getOrElse { error -> throw IllegalArgumentException("Could not parse client_id prefix: $clientId", error) }
        val clientMetadata = payload["client_metadata"]?.let {
            ClientMetadata.fromJson(it)
                .getOrElse { error -> throw IllegalArgumentException("Could not parse client metadata", error) }
        }

        val directPost = payload["response_mode"]?.jsonPrimitive?.contentOrNull.isDirectPostModeValue()
        val context = RequestContext(
            clientId = clientId,
            clientMetadata = clientMetadata,
            requestObjectJws = requestObject,
            // The signed response_uri is the only destination relevant to direct post authentication.
            redirectUri = if (directPost) null else payload["redirect_uri"]?.jsonPrimitive?.contentOrNull,
            responseUri = payload["response_uri"]?.jsonPrimitive?.contentOrNull,
        )

        val establishedClient = when (val validationResult = ClientIdPrefixAuthenticator.authenticate(
            parsedClientId,
            context,
            preRegisteredMetadataProvider = { clientId ->
                trustConfiguration.preRegisteredClients[clientId]?.let {
                    json.encodeToString(ClientMetadata.serializer(), it)
                }
            },
            trustConfiguration = trustConfiguration,
        )) {
            is ClientValidationResult.Success -> {
                log.trace { "Signed AuthorizationRequest authentication succeeded for client_id scheme ${parsedClientId::class.simpleName}" }
                validationResult
            }

            is ClientValidationResult.Failure -> throw SignedAuthorizationRequestValidationException(validationResult.error)
        }
        return SignedRequestAuthentication(
            result = RequestObjectAuthentication(
                // A registered URL has an unrecognized prefix but was verified against its registration.
                clientId = if (parsedClientId is Unsupported) PreRegistered(clientId) else parsedClientId,
                algorithm = algorithm,
                keyId = keyId,
                relyingParty = establishedClient.relyingParty,
            ),
            clientMetadata = establishedClient.clientMetadata,
        )
    }

    private fun parseRequestUriMethod(value: String): RequestUriHttpMethod = when (value) {
        RequestUriHttpMethod.GET.method -> RequestUriHttpMethod.GET
        RequestUriHttpMethod.POST.method -> RequestUriHttpMethod.POST
        else -> throw IllegalArgumentException("invalid_request_uri_method: $value is neither 'get' nor 'post'")
    }

    /**
     * Unsigned JSON from `request_uri` is the Verifier2 bootstrap path. It is accepted when the
     * Client Identifier is `redirect_uri`, or a pre-registered client the Wallet already holds.
     * Signed-only wallets ([UnsignedRequestObjectPolicy.REQUIRE_SIGNED]) reject it.
     */
    private suspend fun resolveFromUnsignedJson(
        body: String,
        outerClientId: String?,
        enforceFinalRequestObject: Boolean,
        unsignedRequestObjectPolicy: UnsignedRequestObjectPolicy,
        trustConfiguration: ClientIdTrustConfiguration,
    ): ResolvedAuthorizationRequest {
        if (!enforceFinalRequestObject) {
            return ResolvedAuthorizationRequest.Plain(json.decodeFromString(body))
        }
        requireUnsignedRequestObjectAllowed(outerClientId, unsignedRequestObjectPolicy, trustConfiguration)
        val payload = json.parseToJsonElement(body)
        require(payload is JsonObject) {
            "Unsigned authorization request from request_uri must be a JSON object"
        }
        requireRequestObjectClientId(payload, outerClientId)
        val authorizationRequest = json.decodeFromJsonElement(
            deserializer = AuthorizationRequest.serializer(),
            element = applyRedirectUriPrefixBinding(payload),
        )
        val registeredMetadata = authenticatePreRegisteredAuthorizationRequest(authorizationRequest, trustConfiguration)
        val client = if (registeredMetadata != null) {
            AuthenticatedClientFacts.registered(registeredMetadata, authorizationRequest)
        } else {
            AuthenticatedClientFacts.redirectUriBound(authorizationRequest)
        }
        return ResolvedAuthorizationRequest.Plain(authorizationRequest, client)
    }

    /**
     * Unsigned Authorization Requests are JSON from `request_uri`, query parameters, or `alg: none`
     * JWTs. They are accepted when [UnsignedRequestObjectPolicy.ALLOW_UNSIGNED] is set **and** the
     * Client Identifier Prefix yields a request-to-destination binding without a signature:
     * `redirect_uri`, or `pre-registered` when the Wallet holds that id (including a URL-shaped id
     * present in [ClientIdTrustConfiguration.preRegisteredClients]).
     *
     * Signed Request Objects remain accepted under either policy.
     * [UnsignedRequestObjectPolicy.REQUIRE_SIGNED] rejects unsigned encodings entirely because
     * `redirect_uri` cannot carry a signature and unsigned pre-registered is out of profile.
     *
     * Unsigned JSON or `alg: none` for a signable prefix (`x509_san_dns`, DID, attestation, …) is
     * always refused. Accepting it would let anyone claim, say, `x509_san_dns:bank.example.com`.
     */
    private fun requireUnsignedRequestObjectAllowed(
        clientId: String?,
        policy: UnsignedRequestObjectPolicy,
        trustConfiguration: ClientIdTrustConfiguration,
    ) {
        if (policy != UnsignedRequestObjectPolicy.ALLOW_UNSIGNED) {
            throw UnsignedAuthorizationRequestNotAllowedException(
                "Unsigned Authorization Request is not allowed",
            )
        }
        val parsed = clientId?.let { ClientIdPrefixParser.parse(it).getOrNull() }
        val allowed = parsed is RedirectUri || isPreRegisteredClientId(parsed, trustConfiguration)
        if (!allowed) {
            throw UnsignedAuthorizationRequestNotAllowedException(
                "Unsigned Authorization Request is only allowed for the redirect_uri client identifier prefix " +
                    "or a pre-registered client the Wallet already holds",
            )
        }
    }

    private fun isPreRegisteredClientId(
        clientId: ClientId?,
        trustConfiguration: ClientIdTrustConfiguration,
    ): Boolean = clientId is PreRegistered ||
        (clientId is Unsupported && clientId.rawValue in trustConfiguration.preRegisteredClients)

    private suspend fun authenticatePreRegisteredAuthorizationRequest(
        request: AuthorizationRequest,
        trustConfiguration: ClientIdTrustConfiguration,
        requestObjectJws: String? = null,
    ): ClientMetadata? {
        val clientId = request.clientId ?: return null
        val parsed = ClientIdPrefixParser.parse(clientId).getOrNull() ?: return null
        if (!isPreRegisteredClientId(parsed, trustConfiguration)) return null
        val context = RequestContext(
            clientId = clientId,
            clientMetadata = request.clientMetadata,
            requestObjectJws = requestObjectJws,
            redirectUri = request.redirectUri,
            responseUri = request.responseUri,
        )
        return when (
            val validationResult = ClientIdPrefixAuthenticator.authenticate(
                parsed,
                context,
                preRegisteredMetadataProvider = { id ->
                    trustConfiguration.preRegisteredClients[id]?.let {
                        json.encodeToString(ClientMetadata.serializer(), it)
                    }
                },
                trustConfiguration = trustConfiguration,
            )
        ) {
            is ClientValidationResult.Success -> validationResult.clientMetadata
            is ClientValidationResult.Failure -> throw SignedAuthorizationRequestValidationException(validationResult.error)
        }
    }

    /**
     * Enforce the identity the `redirect_uri` Client Identifier Prefix asserts, and fill in the
     * destination when the Verifier left it out.
     *
     * OpenID4VP 1.0 Section 5.9.3: "This prefix value indicates that the original Client Identifier
     * part (without the prefix `redirect_uri:`) **is** the Verifier's Redirect URI (or Response URI
     * when Response Mode `direct_post` is used). The Verifier MAY omit the `redirect_uri`
     * Authorization Request parameter (or `response_uri` when Response Mode `direct_post` is used)."
     *
     * Two consequences, and this prefix has no signature to lean on for either:
     * - Omitted: the destination is derived from the Client Identifier. Requiring it to be present
     *   instead rejected every Verifier that exercises the carve-out.
     * - Present but different: the request is claiming an identifier it does not own, and would have
     *   the wallet post a Presentation somewhere the Client Identifier does not authorise. Refused.
     *   Without this the wallet posted the VP Token to whatever `response_uri` it was handed, which is
     *   exactly the leak Section 14.3.1 requires the wallet to prevent.
     */
    private fun applyRedirectUriPrefixBinding(payload: JsonObject): JsonObject {
        val clientId = payload["client_id"]?.jsonPrimitive?.contentOrNull ?: return payload
        if (ClientIdPrefixParser.parse(clientId).getOrNull() !is RedirectUri) return payload
        val boundDestination = clientId.removePrefix("${ClientIdPrefix.REDIRECT_URI.value}:")

        // Response Mode direct_post (and direct_post.jwt, which builds on it) answers to response_uri;
        // every other mode answers to redirect_uri. Applied before deserialization because
        // AuthorizationRequest itself rejects a direct_post request whose response_uri is absent, so a
        // derived value has to be in place by then.
        val responseMode = payload["response_mode"]?.let { mode ->
            runCatching { json.decodeFromJsonElement(OpenID4VPResponseMode.serializer(), mode) }.getOrNull()
        }
        val destinationParameter =
            if (responseMode in OpenID4VPResponseMode.DIRECT_POST_RESPONSES) "response_uri" else "redirect_uri"
        val declared = payload[destinationParameter]?.jsonPrimitive?.contentOrNull
        requireBoundDestination(destinationParameter, declared, boundDestination)
        if (declared != null) return payload
        return JsonObject(payload + (destinationParameter to JsonPrimitive(boundDestination)))
    }

    private fun requireBoundDestination(parameter: String, declared: String?, bound: String) {
        if (declared != null && declared != bound) {
            throw ResponseDestinationMismatchException(
                "Authorization Request $parameter does not match the redirect_uri client_id"
            )
        }
    }

    private fun requireRequestObjectClientId(
        payload: JsonObject,
        outerClientId: String?,
        requireOuterClientId: Boolean = true,
    ) {
        val innerClientId = payload["client_id"] as? JsonPrimitive
        require(innerClientId != null && innerClientId.isString && innerClientId.content.isNotBlank()) {
            "Authorization Request Object client_id is required"
        }
        if (!requireOuterClientId) return
        require(!outerClientId.isNullOrBlank()) {
            "client_id is required alongside request or request_uri"
        }
        if (innerClientId.content != outerClientId) throw RequestObjectClientIdMismatchException()
    }

    /**
     * Check the Request Object's `typ` header.
     *
     * OpenID4VP 1.0 Section 5: "Verifiers MUST include the typ Header Parameter in Request Objects
     * with the value oauth-authz-req+jwt [...] Wallets MUST NOT process Request Objects where the typ
     * Header Parameter is not present or does not have the value oauth-authz-req+jwt."
     *
     * Enforced as written for signed Request Objects. For an unsigned one ([isUnsigned], `alg: none`)
     * an *absent* `typ` is tolerated, because the conformance suite emits exactly `{"alg":"none"}` for
     * `request_method=request_uri_unsigned` - see `AbstractSignClaimsWithNullAlgorithm` - and the suite
     * is treated as the arbiter of interoperability where it disagrees with the prose. A `typ` that is
     * present but wrong is still rejected in both cases.
     *
     * Confining the carve-out to unsigned objects keeps the requirement where it does real work. The
     * `typ` header guards against cross-JWT confusion, i.e. replaying a JWT that some other party
     * legitimately signed in a different context. An `alg: none` object carries no signature to
     * borrow - anyone can mint one with any `typ` - so demanding the header there buys nothing.
     */
    private fun requireRequestObjectType(typ: String?, isUnsigned: Boolean) {
        if (typ == null && isUnsigned) return
        if (typ != REQUEST_OBJECT_TYPE) throw InvalidRequestObjectTypeException(missing = typ == null)
    }

}

// Allow the existing one-minute start-time skew. Never release a response at or after exp.
internal fun requireRequestTime(expiresAt: Long?, notBefore: Long?, now: kotlin.time.Instant) {
    require(expiresAt == null || now.epochSeconds < expiresAt) { "Authorization Request Object is expired" }
    require(notBefore == null || notBefore <= now.epochSeconds + 60L) { "Authorization Request Object is not yet valid" }
}

/**
 * Whether the wallet can authenticate `x509_san_dns` / `x509_hash` Request Objects. A trust registry does the path
 * validation itself, so it works on every platform; static anchors need local PKIX, which some platforms (JS) lack.
 */
internal fun ClientIdTrustConfiguration.supportsX509ClientIdPrefixes(
    pkixAvailable: Boolean = platformSupportsPkixCertificatePathValidation,
): Boolean = x509TrustRegistry != null || (hasX509Trust && pkixAvailable)
