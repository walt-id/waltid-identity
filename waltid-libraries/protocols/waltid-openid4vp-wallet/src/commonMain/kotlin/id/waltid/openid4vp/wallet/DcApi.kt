package id.waltid.openid4vp.wallet

import kotlin.time.Instant
import kotlin.time.Clock
import id.waltid.openid4vp.wallet.presentation.requireCurrentPresentationReview
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.waltid.openid4vp.wallet.presentation.requireCurrentRegistration
import id.waltid.openid4vp.wallet.request.AuthenticatedClientFacts
import id.waltid.openid4vp.wallet.request.validateRegistrationCertificates
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import id.waltid.openid4vp.wallet.response.ResponseEncryption
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive

/**
 * OpenID4VP 1.0 Appendix A exchange protocol values accepted by this wallet.
 */
public enum class DcApiRequestProtocol(public val value: String) {
    OPENID4VP_V1_UNSIGNED("openid4vp-v1-unsigned"),
    OPENID4VP_V1_SIGNED("openid4vp-v1-signed"),
    OPENID4VP_V1_MULTISIGNED("openid4vp-v1-multisigned"),
    ;

    public companion object {
        public fun fromValue(value: String): DcApiRequestProtocol =
            entries.firstOrNull { it.value == value }
                ?: throw UnsupportedDcApiProtocolException(value)
    }
}

public class UnsupportedDcApiProtocolException(protocol: String) :
    IllegalArgumentException("Unsupported Digital Credentials API protocol: $protocol")

/** A signed request did not bind the caller's platform origin. Never return a protocol response. */
public class DcApiOriginMismatchException internal constructor(message: String) : IllegalArgumentException(message)

/**
 * All protected headers lack `typ` or all have the wrong type. No signer or claim has been authenticated.
 * [origin] and [protocol] identify only the calling platform interaction. Never use a request-supplied
 * destination or response mode to report this error.
 */
public class DcApiRequestObjectTypeException internal constructor(
    public val missing: Boolean,
    public val protocol: DcApiRequestProtocol,
    public val origin: String,
) : IllegalArgumentException(if (missing) "Missing DC API Request Object typ" else "Invalid DC API Request Object typ")

/** Missing request nonce after platform origin, signed request authentication and response mode checks. */
public class DcApiMissingNonceException internal constructor(public val responseMode: OpenID4VPResponseMode) :
    IllegalArgumentException("DC API Authorization Request nonce is required")

/**
 * A platform-authenticated DC API request after OpenID4VP request validation.
 *
 * [origin] is supplied by the operating system adapter and is never taken from request JSON.
 */
public data class ResolvedDcApiRequest(
    public val protocol: DcApiRequestProtocol,
    public val origin: String,
    public val authorizationRequest: AuthorizationRequest,
    public val effectiveClientMetadata: ClientMetadata? = null,
    public val registrationExpiresAt: Instant? = null,
    public val recheckRegistrationStatus: (suspend () -> Unit)? = null,
    public val authenticatedRequest: ResolvedAuthorizationRequest? = null,
) {
    internal fun observedRequest(): ResolvedAuthorizationRequest = authenticatedRequest ?: ResolvedAuthorizationRequest.Plain(
        authorizationRequest, AuthenticatedClientFacts(effectiveClientMetadata = effectiveClientMetadata,
            responseDestinationAuthenticated = true, boundResponseDestination = origin),
    )

    /** Preserve the published constructor and its Kotlin default-argument entry point. */
    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        protocol: DcApiRequestProtocol,
        origin: String,
        authorizationRequest: AuthorizationRequest,
        effectiveClientMetadata: ClientMetadata? = null,
    ) : this(protocol, origin, authorizationRequest, effectiveClientMetadata, null, null)

    /** Preserve registration evidence when a consumer compiled against the older API copies a request. */
    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        protocol: DcApiRequestProtocol = this.protocol,
        origin: String = this.origin,
        authorizationRequest: AuthorizationRequest = this.authorizationRequest,
        effectiveClientMetadata: ClientMetadata? = this.effectiveClientMetadata,
    ): ResolvedDcApiRequest = copy(
        protocol, origin, authorizationRequest, effectiveClientMetadata,
        registrationExpiresAt, recheckRegistrationStatus, authenticatedRequest,
    )

    public val holderBindingAudience: String = "origin:$origin"

    public val encryptionMetadata: ClientMetadata?
        get() = effectiveClientMetadata ?: authorizationRequest.clientMetadata
}

/** A DigitalCredential response returned to the operating system. */
@OptIn(ExperimentalVersionOverloading::class)
@Serializable
public data class DcApiCredentialResponse(
    public val protocol: String,
    public val data: JsonObject,
    /** Pass to the platform before this instant. Local only. Never included in the protocol envelope. */
    @IntroducedAt("2") @kotlinx.serialization.Transient
    public val deliverBefore: Instant? = null,
)

/**
 * OpenID4VP 1.0 Appendix A request and response semantics independent of any OS API.
 */
public object DcApiWallet {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    private const val ANDROID_APP_ORIGIN_PREFIX = "android:apk-key-hash:"

    /** base64url, unpadded - the encoding Credential Manager uses for the signing certificate hash. */
    private val ANDROID_APP_ORIGIN_HASH = Regex("[A-Za-z0-9_-]+")

    /**
     * Resolves a DC API request using the origin authenticated by the platform adapter.
     *
     * For [DcApiRequestProtocol.OPENID4VP_V1_UNSIGNED], request-supplied `client_id` and
     * `expected_origins` are ignored: the platform-asserted origin is the sole requester identity.
     *
     * For [DcApiRequestProtocol.OPENID4VP_V1_SIGNED], `data.request` is a compact Request Object.
     * For [DcApiRequestProtocol.OPENID4VP_V1_MULTISIGNED], it is a General JSON JWS object.
     * Both require an authenticated signature and the platform origin in `expected_origins`.
     *
     * @throws DcApiRequestObjectTypeException if every structurally supported signature omits
     * `typ` or all supply an incorrect type. Only the platform interaction is known at this point.
     */
    public suspend fun resolveRequest(
        protocol: String,
        data: JsonObject,
        origin: String,
        trustConfiguration: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
    ): ResolvedDcApiRequest {
        val validatedOrigin = canonicalizePlatformOrigin(origin)
        val requestProtocol = DcApiRequestProtocol.fromValue(protocol)
        val resolved = when (requestProtocol) {
            DcApiRequestProtocol.OPENID4VP_V1_UNSIGNED -> {
                val authorizationRequest = resolveUnsignedRequest(data)
                ResolvedAuthorizationRequest.Plain(authorizationRequest).validateRegistrationCertificates(trustConfiguration)
                ResolvedDcApiRequest(
                    protocol = requestProtocol,
                    origin = validatedOrigin,
                    authorizationRequest = authorizationRequest,
                    effectiveClientMetadata = authorizationRequest.clientMetadata,
                )
            }
            DcApiRequestProtocol.OPENID4VP_V1_SIGNED,
            DcApiRequestProtocol.OPENID4VP_V1_MULTISIGNED -> resolveSignedRequest(
                protocol = requestProtocol,
                data = data,
                origin = validatedOrigin,
                trustConfiguration = trustConfiguration,
            )
        }

        validateAuthorizationRequest(resolved.authorizationRequest)
        return resolved
    }

    /**
     * Builds the successful DigitalCredential payload. No network transport is performed.
     *
     * For `response_mode=dc_api.jwt` the members are wrapped in a single `response` JWE encrypted to
     * the verifier's `client_metadata` key, so the platform and the calling website relay ciphertext
     * they cannot read. For `dc_api` they are returned in the clear.
     */
    public suspend fun buildResponse(
        request: ResolvedDcApiRequest,
        vpToken: String,
        idToken: String? = null,
    ): DcApiCredentialResponse = buildResponse(request, vpToken, idToken, Clock.System)

    internal suspend fun buildResponse(
        request: ResolvedDcApiRequest,
        vpToken: String,
        idToken: String?,
        clock: Clock,
    ): DcApiCredentialResponse {
        requireCurrentRegistration(request.registrationExpiresAt, clock.now())
        request.recheckRegistrationStatus?.invoke()
        val authorizationRequest = request.authorizationRequest
        val checkRelease = authorizationRequest.releaseCheck(clock)
        val members = buildJsonObject {
            put("vp_token", Json.parseToJsonElement(vpToken))
            idToken?.let { put("id_token", JsonPrimitive(it)) }
        }
        val data = when (val responseMode = authorizationRequest.responseMode) {
            OpenID4VPResponseMode.DC_API -> members
            OpenID4VPResponseMode.DC_API_JWT -> {
                // The same encryption metadata the mdoc session transcript was thumbprinted with, so
                // the verifier reconstructs a transcript matching the key it decrypts with.
                val encryption = requireNotNull(
                    ResponseEncryption.resolveCrypto2(authorizationRequest, request.encryptionMetadata)
                ) {
                    "response_mode=dc_api.jwt requires client_metadata response-encryption keys"
                }
                buildJsonObject {
                    put(
                        "response",
                        JsonPrimitive(
                            WalletPresentFunctionality2.encryptDirectPostResponse(
                                payload = members,
                                recipientPublicKey = encryption.recipientPublicKey,
                                contentEncryption = encryption.contentEncryption,
                            ),
                        ),
                    )
                }
            }
            else -> throw IllegalArgumentException(
                "DC API response builder cannot handle response_mode=$responseMode",
            )
        }
        checkRelease()
        requireCurrentRegistration(request.registrationExpiresAt, clock.now())
        request.recheckRegistrationStatus?.invoke()
        checkRelease()
        requireCurrentRegistration(request.registrationExpiresAt, clock.now())
        requireCurrentPresentationReview()
        currentCoroutineContext().ensureActive()
        return DcApiCredentialResponse(protocol = request.protocol.value, data = data, deliverBefore = listOfNotNull(checkRelease(), request.registrationExpiresAt).minOrNull())
    }

    /** OpenID4VP protocol errors are fulfilled DC API responses, not transport failures. */
    public fun buildErrorResponse(
        protocol: DcApiRequestProtocol,
        error: WalletPresentFunctionality2.OID4VPErrorCode,
    ): DcApiCredentialResponse = DcApiCredentialResponse(
        protocol = protocol.value,
        data = buildJsonObject { put("error", JsonPrimitive(error.code)) },
    )

    public fun encodeResponse(response: DcApiCredentialResponse): String =
        json.encodeToString(DcApiCredentialResponse.serializer(), response)

    /**
     * The single origin canonicalizer for every DC API platform adapter.
     *
     * The result is hashed into the mdoc session transcript, which the verifier reconstructs from its
     * own `expected_origins` entry without ever receiving the wallet's copy. Two adapters that
     * normalize differently - one lowercasing the host, one not - therefore produce a device
     * signature no verifier can reproduce, and the failure surfaces as an opaque `device-auth`
     * rejection. So platform code must pass the raw OS-asserted value straight to this function and
     * use what it returns; it must not pre-normalize.
     *
     * @return the canonical origin: an Android app origin verbatim, or a web origin as
     *   `scheme://lowercased-host[:non-default-port]`.
     */
    public fun canonicalizePlatformOrigin(origin: String): String {
        require(origin.isNotBlank() && origin == origin.trim()) {
            "The platform-asserted origin must be a non-blank, untrimmed-free string"
        }
        if (origin.startsWith(ANDROID_APP_ORIGIN_PREFIX)) {
            require(origin.removePrefix(ANDROID_APP_ORIGIN_PREFIX).matches(ANDROID_APP_ORIGIN_HASH)) {
                "Android app origin must contain one base64url signing-certificate hash"
            }
            return origin
        }

        val url = runCatching { Url(origin) }.getOrElse {
            throw IllegalArgumentException("The platform-asserted web origin is invalid", it)
        }
        require(url.protocol == URLProtocol.HTTPS || isLocalhostHttp(url)) {
            "The platform-asserted web origin must be HTTPS or an HTTP localhost origin"
        }
        require(
            url.user == null &&
                url.password == null &&
                url.fragment.isEmpty() &&
                url.parameters.isEmpty() &&
                (url.encodedPath.isEmpty() || url.encodedPath == "/")
        ) { "The platform-asserted origin must not contain credentials, a path, query, or fragment" }
        // ktor preserves host case, so this lowercasing is what makes the result canonical rather
        // than merely validated. It is also why callers must not lowercase beforehand: an IPv6
        // literal keeps the brackets ktor's `host` reports, and `Url` would reject a mangled one.
        return URLBuilder().apply {
            protocol = url.protocol
            host = url.host.lowercase()
            if (url.port != url.protocol.defaultPort) port = url.port
        }.buildString().removeSuffix("/")
    }

    /**
     * Validates the Appendix A request members shared by unsigned and signed protocols.
     *
     * Unsigned requester identity is the platform-asserted origin alone. Signed requester identity
     * is the authenticated Request Object `client_id`, bound to that origin via `expected_origins`.
     */
    internal fun validateAuthorizationRequest(request: AuthorizationRequest) {
        require(request.responseType?.responseType?.contains("vp_token") == true) {
            "DC API Authorization Request must request vp_token"
        }
        require(request.responseMode in OpenID4VPResponseMode.DC_API_RESPONSES) {
            "DC API Authorization Request response_mode must be dc_api or dc_api.jwt"
        }
        if (request.nonce.isNullOrBlank()) throw DcApiMissingNonceException(requireNotNull(request.responseMode))
        val query = requireNotNull(request.dcqlQuery) { "DC API Authorization Request must contain dcql_query" }
        query.precheck()
    }

    private fun resolveUnsignedRequest(data: JsonObject): AuthorizationRequest {
        require(data["request"] == null || data["request"] == JsonNull) {
            "openid4vp-v1-unsigned must contain request parameters, not a Request Object"
        }
        val effectiveData = JsonObject(
            data.filterKeys { it != "client_id" && it != "expected_origins" && it != "request" },
        )
        return json.decodeFromJsonElement(AuthorizationRequest.serializer(), effectiveData)
    }

    private suspend fun resolveSignedRequest(
        protocol: DcApiRequestProtocol,
        data: JsonObject,
        origin: String,
        trustConfiguration: ClientIdTrustConfiguration,
    ): ResolvedDcApiRequest {
        fun validatePlatformRequest(resolved: ResolvedAuthorizationRequest) {
            requireExpectedOrigin(resolved.authorizationRequest, origin)
            validateAuthorizationRequest(resolved.authorizationRequest)
        }

        require(data["request_uri"] == null || data["request_uri"] == JsonNull) {
            "Signed DC API requests must not fetch a Request Object from request_uri"
        }
        AuthorizationRequestResolver.dcApiRequestTypeError(data, protocol, origin)?.let { throw it }
        val resolved = if (protocol == DcApiRequestProtocol.OPENID4VP_V1_MULTISIGNED) {
            // Once a signer is authenticated, a failed registration must not select a different signer.
            AuthorizationRequestResolver.resolveMultisignedRequestObject(
                request = requireNotNull(data["request"] as? JsonObject) { "Expected a General JSON JWS object" },
                trustConfiguration = trustConfiguration,
            ).also(::validatePlatformRequest).validateRegistrationCertificates(trustConfiguration)
        } else {
            val requestObject = data["request"]?.jsonPrimitive?.contentOrNull
            require(!requestObject.isNullOrBlank()) {
                "openid4vp-v1-signed must contain a Request Object"
            }
            AuthorizationRequestResolver.resolveInlineRequestObject(
                requestObject = requestObject,
                trustConfiguration = trustConfiguration,
                validateAuthenticatedRequest = ::validatePlatformRequest,
            )
        }
        return ResolvedDcApiRequest(
            protocol = protocol,
            origin = origin,
            authorizationRequest = resolved.authorizationRequest,
            effectiveClientMetadata = resolved.effectiveClientMetadata,
            registrationExpiresAt = resolved.client.registrationExpiresAt,
            recheckRegistrationStatus = resolved.client.recheckRegistrationStatus,
            authenticatedRequest = resolved,
        )
    }

    /**
     * OpenID4VP 1.0 Appendix A.3.2: the wallet must verify that the platform-asserted origin is
     * listed in the signed Request Object's `expected_origins`.
     */
    private fun requireExpectedOrigin(request: AuthorizationRequest, origin: String) {
        val expectedOrigins = request.expectedOrigins.orEmpty()
        if (expectedOrigins.isEmpty()) {
            throw DcApiOriginMismatchException("Signed DC API requests require expected_origins")
        }
        val canonicalExpected = expectedOrigins.mapNotNull { candidate ->
            runCatching { canonicalizePlatformOrigin(candidate) }.getOrNull()
        }
        if (origin !in canonicalExpected) {
            throw DcApiOriginMismatchException("Platform origin is not listed in expected_origins")
        }
    }

    /**
     * Loopback origins browsers treat as secure contexts, so a local development verifier works.
     *
     * `[::1]` carries the brackets because that is how ktor's [Url.host] reports an IPv6 literal;
     * comparing against a bare `::1` silently never matches.
     */
    private fun isLocalhostHttp(url: Url): Boolean {
        if (url.protocol != URLProtocol.HTTP) return false
        val host = url.host.lowercase()
        return host == "localhost" || host == "127.0.0.1" || host == "[::1]" || host.endsWith(".localhost")
    }
}
