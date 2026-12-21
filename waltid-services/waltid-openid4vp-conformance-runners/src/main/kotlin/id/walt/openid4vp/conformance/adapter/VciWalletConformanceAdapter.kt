package id.walt.openid4vp.conformance.adapter

import id.walt.openid4vp.conformance.config.ConformanceConfig
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.testplans.keys.ClientAttestationTestAuthority
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import java.net.URI
import id.walt.wallet2.handlers.WalletIssuanceSessionService
import id.walt.wallet2.handlers.WalletIssuanceSessionRequest
import id.walt.wallet2.handlers.WalletIssuanceAuthorizationCallback
import id.walt.wallet2.handlers.ReceiveCredentialResult
import id.walt.wallet2.handlers.ReceiveCredentialsResult
import id.walt.wallet2.handlers.WalletIssuanceErrorCode
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletCredentialSelection
import id.walt.wallet2.handlers.CredentialHolderBinding
import id.waltid.openid4vci.wallet.authorization.AuthorizationResponseParser
import id.waltid.openid4vci.wallet.metadata.AuthorizationServerIssuerMismatchException
import id.waltid.openid4vci.wallet.metadata.IssuerMetadataResolver
import id.waltid.openid4vci.wallet.offer.CredentialOfferParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException

/**
 * VCI Wallet Conformance Test Adapter
 *
 * Bridges the OpenID conformance suite (acting as credential issuer) with wallet-api2.
 *
 * ## Flow
 *
 * 1. Conformance suite POSTs credential offer to `/credential-offer`
 * 2. Adapter parses offer and determines grant type (pre-auth or auth code)
 * 3. For pre-auth: directly calls wallet-api2 `/receive` endpoint
 * 4. For auth code: initiates OAuth flow via `/receive/authorization-url`
 * 5. The runner follows the suite's authorization redirects
 * 6. Validate the complete redirect to `/callback` before wallet token exchange and credential fetch
 *
 * ## Endpoints
 *
 * - `POST /credential-offer` - Receives credential offers from conformance suite
 * - `GET /callback` - OAuth authorization callback
 * - `GET /health` - Health check
 *
 * ## Loopback-only controls
 *
 * - `POST /issuance-session` - Local SDK session driver
 * - `POST /wallet-instance-attestation/jwk` - Wallet2 test attester
 *
 * ## Configuration
 *
 * - Default wallet-api2 URL: `http://127.0.0.1:7005`
 * - Default adapter port: 7007
 * - Only the suite listener binds to 0.0.0.0 for Docker container accessibility
 *
 * @param walletApiUrl Base URL of wallet-api2 service
 * @param adapterPort Port to listen on
 * @param walletId Optional existing wallet ID (auto-creates if null)
 * @param testDid Optional DID to use for credential requests
 * @param testKeyId Registered client key, also the holder key in single-copy mode
 * @param attestationAuthority Test attester for plans using attestation-based client authentication
 * @param useScope Authorize the offered configuration by scope, as HAIP requires
 * @param batchHolderKeyIds Two distinct stored holder keys for batch modules; empty for single-copy plans
 * @param batchVerifier Reads and presents the exact returned IDs before a full-plan batch can qualify
 * @param issuanceSessions In-process SDK session resolver for FAPI VCI modules
 * @param deferredTimeoutMillis Maximum polling budget for retained deferred issuance
 * @param controlPort Loopback port for the session driver and test attester
 * @param executionMode Full plans need wallet-scoped continuations even for a single credential
 */
class VciWalletConformanceAdapter(
    private val walletApiUrl: String = "http://127.0.0.1:7005",
    private val adapterPort: Int = ConformanceConfig.VCI_WALLET_ADAPTER_PORT,
    private var walletId: String? = null,
    private val testDid: String? = null,
    private val testKeyId: String? = null,
    private val attestationAuthority: ClientAttestationTestAuthority? = null,
    private val useScope: Boolean = false,
    private val batchHolderKeyIds: List<String> = emptyList(),
    private val issuanceSessions: (suspend (String) -> WalletIssuanceSessionService)? = null,
    private val deferredTimeoutMillis: Long = ConformanceConfig.HTTP_REQUEST_TIMEOUT_MS - 5_000L,
    private val controlPort: Int = ConformanceConfig.VCI_WALLET_CONTROL_PORT,
    private val executionMode: ConformanceExecutionMode = ConformanceExecutionMode.current,
    private val batchVerifier: VciBatchHolderVerifier? = null,
) {
    init {
        require(deferredTimeoutMillis > 0) { "Deferred polling budget must be positive" }
        require(batchHolderKeyIds.isEmpty() ||
            (batchHolderKeyIds.size == 2 && batchHolderKeyIds.all(String::isNotBlank) && batchHolderKeyIds.distinct().size == 2)) {
            "The batch conformance adapter requires two distinct stored holder keys"
        }
    }

    private var server: EmbeddedServer<*, *>? = null
    private var controlServer: EmbeddedServer<*, *>? = null
    private var httpClient: HttpClient? = null

    /** Get the credential offer endpoint URL for conformance suite configuration */
    fun getCredentialOfferEndpoint(): String = "http://127.0.0.1:$adapterPort/credential-offer"

    /** Get the redirect URI for OAuth callbacks */
    fun getRedirectUri(): String = "http://127.0.0.1:$adapterPort/callback"

    /**
     * Start the adapter server.
     *
     * @param client HTTP client for wallet-api2 calls
     */
    suspend fun start(client: HttpClient) {
        this.httpClient = client

        println("[VCI Adapter] Starting on port $adapterPort")

        // Setup wallet with static key if not provided
        if (walletId == null) {
            walletId = setupTestWallet(client)
        }

        try {
            // A tunnel to the suite listener can itself originate on loopback. Keep the
            // private routes off that listener regardless of source address or headers.
            if (issuanceSessions != null || attestationAuthority != null) {
                controlServer = embeddedServer(CIO, port = controlPort, host = ConformanceConfig.VCI_WALLET_CONTROL_HOST) {
                    routing {
                        post(ConformanceConfig.VCI_WALLET_SESSION_PATH) { handleIssuanceSession(call) }
                        post(WALLET_INSTANCE_ATTESTATION_PATH) { handleWalletInstanceAttestation(call) }
                    }
                }.start(wait = false)
            }

            server = embeddedServer(CIO, port = adapterPort, host = "0.0.0.0") {
                routing {
                    get("/health") {
                        call.respondText("VCI Wallet Conformance Adapter is running")
                    }
                    post("/credential-offer") { handleCredentialOfferApi(call) }
                    get("/callback") { handleAuthCallback(call) }
                }
            }.start(wait = false)
        } catch (failure: Throwable) {
            stop()
            throw failure
        }

        println("[VCI Adapter] Started successfully")
    }

    /** Stop the adapter server */
    fun stop() {
        println("[VCI Adapter] Stopping...")
        try {
            server?.stop(1000, 2000)
        } finally {
            server = null
            controlServer?.stop(1000, 2000)
            controlServer = null
        }
        httpClient = null
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Request Handlers
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * POST /credential-offer - API endpoint for programmatic access
     */
    private suspend fun handleCredentialOfferApi(call: ApplicationCall) {
        val client = httpClient ?: run {
            call.respond(HttpStatusCode.InternalServerError, "HTTP client not initialized")
            return
        }

        val requestBatch = call.request.queryParameters["batch"]?.toBooleanStrictOrNull()
            ?: batchHolderKeyIds.isNotEmpty()
        val detailed = requestBatch || executionMode == ConformanceExecutionMode.FULL_PLAN ||
            call.request.queryParameters["deferred"]?.toBooleanStrictOrNull() == true

        try {
            println("[VCI Adapter] Received credential offer")

            // A probe may carry no offer. Never choose between multiple offers.
            if (!call.request.queryParameters.hasSingleSource("credential_offer", "credential_offer_uri", optional = true)) {
                return call.respond(HttpStatusCode.BadRequest, "Ambiguous or empty credential offer")
            }
            val offer = extractOffer(call)
            if (offer == null) {
                println("[VCI Adapter] No offer provided - availability check")
                call.respond(HttpStatusCode.OK, "Credential offer endpoint ready")
                return
            }

            val offerJson = parseOfferJson(offer)
            val grants = offerJson?.get("grants")?.jsonObject
            val result = when {
                // A reference does not expose its grants until resolved.
                offerJson == null ->
                    if (call.request.queryParameters["grant_type"] == "authorization_code")
                        claimCredentialAuthCode(client, offer, requestBatch, detailed)
                    else claimCredentialPreAuth(client, offer, requestBatch, detailed)
                grants?.containsKey(PRE_AUTHORIZED_CODE_GRANT) == true ->
                    claimCredentialPreAuth(client, offer, requestBatch, detailed)
                grants?.containsKey("authorization_code") == true ->
                    claimCredentialAuthCode(client, offer, requestBatch, detailed)
                else -> ClaimResult.Failed("No supported grant type in offer")
            }
            when (result) {
                is ClaimResult.Failed -> call.respondText(result.message, status = HttpStatusCode.BadRequest)
                is ClaimResult.Stored -> call.respondReceipt(storageReceipt(call.invocationId(), result.ids, requestBatch))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("[VCI Adapter] Offer processing failed: ${e::class.simpleName}")
            call.respondText("Offer processing failed", status = HttpStatusCode.InternalServerError)
        }
    }

    /** Drive either VCI flow through the retained SDK used by native wallets. */
    private suspend fun handleIssuanceSession(call: ApplicationCall) {
        // An issuer-initiated session carries only its offer. If that parameter
        // disappears in transit, there is no issuer field to fall back to.
        val parameters = call.request.queryParameters
        if (!parameters.hasSingleSource("credential_issuer", "offer_url")) {
            return call.respond(HttpStatusCode.BadRequest, "Expected exactly one VCI initiation source")
        }
        val service = issuanceSessions?.invoke(requireNotNull(walletId))
        if (service == null) {
            call.respond(HttpStatusCode.ServiceUnavailable, "Wallet SDK session driver is not configured")
            return
        }
        val client = requireNotNull(httpClient)
        val format = when (val selected = parameters["format"]) {
            "sd_jwt_vc" -> "dc+sd-jwt"
            "mdoc" -> "mso_mdoc"
            else -> selected
        }
        var stage = "prepare request"
        try {
            val offerUrl = parameters["offer_url"]
            val request = if (offerUrl != null) {
                // The suite targets our HTTP adapter; native SDK sessions accept the
                // actual inline offer or an openid-credential-offer deep link.
                val parsed = CredentialOfferParser.parseFromQueryParams(offerUrl)
                val inline = parsed.credentialOffer?.let { Json.encodeToJsonElement(it).jsonObject }
                val reference = parsed.credentialOfferUri?.let {
                    Url("openid-credential-offer://?" + Parameters.build {
                        append("credential_offer_uri", it)
                    }.formUrlEncode())
                }
                WalletIssuanceSessionRequest(offerJson = inline, offerUrl = reference, keyId = testKeyId,
                    clientId = CLIENT_ID, redirectUri = Url(getRedirectUri()))
            } else {
                val issuer = requireNotNull(parameters["credential_issuer"])
                val metadata = IssuerMetadataResolver(client).resolveCredentialIssuerMetadata(issuer).metadata
                val configuration = metadata.credentialConfigurationsSupported.entries.firstOrNull { (_, value) ->
                    value.format.value == format
                }?.key ?: error("Issuer offers no configuration for requested format")
                WalletIssuanceSessionRequest(credentialIssuer = issuer, credentialConfigurationIds = listOf(configuration),
                    keyId = testKeyId, clientId = CLIENT_ID, redirectUri = Url(getRedirectUri()))
            }
            stage = "resolve offer"
            val session = service.start(request)
            try {
                stage = "begin authorization"
                val batch = call.request.queryParameters["batch"]?.toBooleanStrictOrNull() == true
                require(!batch || batchHolderKeyIds.size == 2) { "Batch requires two configured holder keys" }
                val selections = if (batch) session.offer.credentials.map { credential ->
                    WalletCredentialSelection(credential.configurationId,
                        holderBindings = batchHolderKeyIds.map { CredentialHolderBinding(keyId = it) })
                } else null
                val authorization = service.beginAuthorization(session.id, selections)
                stage = "follow authorization"
                val callback = followAuthorizationRedirect(client, authorization.url)
                stage = "continue authorization"
                val initial = service.continueAuthorization(WalletIssuanceAuthorizationCallback(session.id, callback.toString()))
                stage = "finish issuance"
                require(initial.sessionId == session.id)
                val outcome = completeSessionIssuance(initial, deferredTimeoutMillis) { id -> service.resumeDeferred(id) }
                val requestedCount = if (batch) batchHolderKeyIds.size * session.offer.credentials.size else 1
                call.respondReceipt(sessionReceipt(call.invocationId(), outcome, requestedCount, batch))
            } finally {
                service.cancel(session.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The suite decides whether rejection was expected. Do not turn SDK rejection into success.
            println("[VCI Adapter] SDK failure during $stage: ${e::class.simpleName}")
            call.respondReceipt(VciWalletReceipt.fromFailure(call.invocationId(), e))
        }
    }

    internal suspend fun sessionReceipt(
        invocationId: String,
        outcome: WalletIssuanceOutcome?,
        requestedCount: Int,
        batch: Boolean,
    ): VciWalletReceipt? {
        val receipt = VciWalletReceipt.from(invocationId, outcome, requestedCount)
        return if (receipt is VciWalletReceipt.Stored && outcome is WalletIssuanceOutcome.Stored)
            storageReceipt(invocationId, outcome.credentialIds.toSet(), batch)
        else receipt
    }

    private suspend fun storageReceipt(invocationId: String, ids: Set<String>, batch: Boolean): VciWalletReceipt {
        if (!batch || executionMode != ConformanceExecutionMode.FULL_PLAN) return VciWalletReceipt.Stored(invocationId, ids.size)
        if (batchVerifier?.verify(ids, batchHolderKeyIds) != true) return VciWalletReceipt.UnverifiedBatch(invocationId)
        return VciWalletReceipt.Stored(invocationId, ids.size, batchVerified = true)
    }

    // A public readiness probe has no invocation. Only echo the runner's opaque UUID.
    private fun ApplicationCall.invocationId(): String =
        request.headers.getAll(INVOCATION_HEADER)?.singleOrNull()
            ?.takeIf { it.matches(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) }.orEmpty()

    private suspend fun ApplicationCall.respondReceipt(receipt: VciWalletReceipt?) {
        if (receipt == null) return respondText("Issuance failed", status = HttpStatusCode.InternalServerError)
        val status = when (receipt) {
            is VciWalletReceipt.Stored -> HttpStatusCode.OK
            is VciWalletReceipt.Rejected -> HttpStatusCode.BadRequest
            is VciWalletReceipt.UnverifiedBatch -> HttpStatusCode.InternalServerError
        }
        respondText(Json.encodeToString(receipt), ContentType.Application.Json, status)
    }

    /** Keep the raw callback intact and never follow a code to another server or path. */
    private suspend fun followAuthorizationRedirect(client: HttpClient, authorizationUrl: String): URI {
        val start = URI(authorizationUrl)
        var current = start
        client.config { followRedirects = false }.use { browser ->
            repeat(MAX_AUTHORIZATION_REDIRECTS) {
                val response = browser.get(current.toString())
                require(response.status.value in setOf(301, 302, 303, 307, 308))
                val location = response.headers.getAll(HttpHeaders.Location)?.singleOrNull()
                    ?: error("Expected one authorization redirect")
                val target = resolveAuthorizationRedirect(current.toString(), location)
                if (target.toString().substringBefore('?') == getRedirectUri()) return target

                // Only same-origin browser steps may precede the registered callback.
                require(target.scheme == start.scheme && target.rawAuthority == start.rawAuthority)
                require(target.rawFragment == null && Url(target.toString()).parameters.names().none {
                    it in setOf("code", "iss", "error", "error_description", "error_uri")
                })
                current = target
            }
        }
        error("Authorization exceeded redirect budget")
    }

    /** A public browser visit acknowledges delivery only. The driver validates its own redirect. */
    private suspend fun handleAuthCallback(call: ApplicationCall) {
        println("[VCI Adapter] Auth callback received")
        val parameters = call.request.queryParameters
        if ("error" in parameters || listOf("code", "state").any { parameters.getAll(it)?.singleOrNull().isNullOrBlank() }) {
            return call.respondText("Invalid authorization callback", status = HttpStatusCode.BadRequest)
        }
        call.respondText("Authorization code received")
    }

    /**
     * Stand in for the wallet's attester, minting a client attestation for the key the wallet presents.
     *
     * Hosted here rather than as a separate service because the wallet reaches its attester over HTTP
     * ([GenericHttpWalletAttestationProvider]), so exercising the real configuration path means
     * something must actually serve that URL. Only the HAIP plan configures an attester, so this stays
     * unused - and unreachable - for the other plans.
     */
    private suspend fun handleWalletInstanceAttestation(call: ApplicationCall) {
        val authority = attestationAuthority
        if (authority == null) {
            call.respondText("No attestation authority configured", status = HttpStatusCode.NotFound)
            return
        }
        val instancePublicJwk = runCatching {
            Json.parseToJsonElement(call.receiveText()).jsonObject.getValue(PUBLIC_JWK_FIELD).jsonObject
        }.getOrElse {
            call.respondText("Body must carry a '$PUBLIC_JWK_FIELD' JWK object", status = HttpStatusCode.BadRequest)
            return
        }

        println("[VCI Adapter] Issuing wallet instance attestation")
        // respondText rather than respond: the adapter's Ktor server installs no ContentNegotiation.
        call.respondText(
            text = buildJsonObject {
                put(WALLET_INSTANCE_ATTESTATION_FIELD, authority.issueAttestationJwt(instancePublicJwk))
            }.toString(),
            contentType = ContentType.Application.Json,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Wallet API Calls
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * The stateless REST endpoints accept a code alone. Bind the browser response to this
     * invocation's authorization request using the same parser as WalletIssuanceSessionService.
     */
    private suspend fun claimCredentialAuthCode(
        client: HttpClient, offer: String, requestBatch: Boolean, detailed: Boolean,
    ): ClaimResult {
        if (requestBatch && batchHolderKeyIds.size != 2) return ClaimResult.Failed("Batch requires two configured holder keys")
        val offerSource = buildOfferSource(offer)

        // 1. Endpoints the wallet needs back on the final call; authorization-url does not return them.
        val resolveResponse = client.post("$walletApiUrl/wallet/$walletId/credentials/receive/resolve-offer") {
            contentType(ContentType.Application.Json)
            setBody(offerSource.toString())
        }
        if (!resolveResponse.status.isSuccess()) {
            return ClaimResult.Failed("resolve-offer HTTP ${resolveResponse.status.value}")
        }
        val resolved = Json.parseToJsonElement(resolveResponse.bodyAsText()).jsonObject
        val credentialIssuer = resolved.nonBlankString("credentialIssuer")
            ?: return ClaimResult.Failed("resolve-offer returned no credentialIssuer")
        val credentialEndpoint = resolved.nonBlankString("credentialEndpoint")
            ?: return ClaimResult.Failed("resolve-offer returned no credentialEndpoint")
        val nonceEndpoint = resolved["nonceEndpoint"]?.jsonPrimitive?.contentOrNull

        // The REST summary omits the AS issuer and its iss policy. Use Wallet2's discovery
        // and server selection before PAR, including when a separate AS is declared.
        val server = try {
            val resolver = IssuerMetadataResolver(client)
            val issuer = resolver.resolveCredentialIssuerMetadata(credentialIssuer).metadata
            require(issuer.credentialEndpoint == credentialEndpoint)
            resolver.resolveAuthorizationServerMetadataWithFallback(issuer).also {
                require(it.tokenEndpoint != null && it.tokenEndpoint == resolved.nonBlankString("tokenEndpoint"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return ClaimResult.Failed("Cannot verify authorization server metadata")
        }

        // 2. Authorization URL, PKCE verifier and state.
        val batchSuffix = if (requestBatch) "/batch" else ""
        // The released scope endpoint authorizes one configuration; the batch receive endpoint
        // then requests its explicit holder copies under that same authorization.
        val authorizationSuffix = if (useScope) "" else batchSuffix
        val authUrlResponse = client.post("$walletApiUrl/wallet/$walletId/credentials/receive/authorization-url$authorizationSuffix") {
            contentType(ContentType.Application.Json)
            setBody(
                buildJsonObject {
                    offerSource.entries.forEach { (key, value) -> put(key, value) }
                    put("clientId", CLIENT_ID)
                    put("redirectUri", getRedirectUri())
                    put("usePkce", true)
                    if (useScope) put("useScope", true)
                }.toString()
            )
        }
        if (!authUrlResponse.status.isSuccess()) {
            return ClaimResult.Failed("authorization-url HTTP ${authUrlResponse.status.value}")
        }
        val authorization = Json.parseToJsonElement(authUrlResponse.bodyAsText()).jsonObject
        val authorizationUrl = authorization.nonBlankString("authorizationUrl")
            ?: return ClaimResult.Failed("authorization-url returned no authorizationUrl")
        val state = authorization.nonBlankString("state")
            ?: return ClaimResult.Failed("authorization-url returned no state")
        if (authorization.nonBlankString("credentialIssuerBaseUrl") != credentialIssuer ||
            authorizationUrl.substringBefore('?') != server.authorizationEndpoint?.substringBefore('?')) {
            return ClaimResult.Failed("Authorization request does not match the resolved issuer")
        }
        val codeVerifier = authorization["codeVerifier"]?.jsonPrimitive?.contentOrNull
        val configurationIds = if (!requestBatch || useScope) {
            listOf(authorization["credentialConfigurationId"]?.jsonPrimitive?.content
                ?: return ClaimResult.Failed("authorization-url returned no credentialConfigurationId"))
        } else authorization.getValue("credentialConfigurationIds").jsonArray.map { it.jsonPrimitive.content }

        // 3. Validate before any redemption or polling, including the batch path.
        println("[VCI Adapter] Following authorization request")
        val code = try {
            val callback = followAuthorizationRedirect(client, authorizationUrl)
            val parsed = AuthorizationResponseParser.parseAuthorizationResponse(
                redirectUri = callback.authorizationResponseUri(),
                expectedState = state,
                expectedRedirectUri = getRedirectUri(),
                expectedIssuer = server.issuer,
                requireIssuer = server.authorizationResponseIssParameterSupported == true,
            )
            require(parsed.code.isNotBlank() && parsed.code.all { it in ' '..'~' })
            parsed.code
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return ClaimResult.Failed("Invalid authorization callback")
        }

        // 4. Everything after the redirect is the wallet's job.
        // The released single result has only issuer transaction IDs. The detailed endpoint
        // accepts the same single selection and returns the wallet's own continuation ID.
        val receiveSuffix = if (detailed) "/batch" else ""
        val url = "$walletApiUrl/wallet/$walletId/credentials/receive/authorized$receiveSuffix"
        val response = client.post(url) {
            contentType(ContentType.Application.Json)
            setBody(
                buildJsonObject {
                    put("code", code)
                    codeVerifier?.let { put("codeVerifier", it) }
                    put("credentialIssuer", credentialIssuer)
                    put("credentialEndpoint", credentialEndpoint)
                    if (detailed) put("credentials", selections(configurationIds, requestBatch))
                    else put("credentialConfigurationId", configurationIds.single())
                    nonceEndpoint?.let { put("nonceEndpoint", it) }
                    put("clientId", CLIENT_ID)
                    put("redirectUri", getRedirectUri())
                    testDid?.let { put("did", it) }
                    testKeyId?.let { put("keyId", it) }
                    // The suite drives sender_constrain=dpop and requires a DPoP proof at both the
                    // token and credential endpoints. Opt in explicitly: the wallet defaults to off,
                    // because an authorization server advertising DPoP does not imply the Credential
                    // Issuer's credential endpoint accepts DPoP-bound tokens.
                    put("useDpop", true)
                }.toString()
            )
        }
        return finishIssuance(client, response, detailed,
            if (requestBatch) batchHolderKeyIds.size * configurationIds.size else 1)
    }

    private fun JsonObject.nonBlankString(field: String): String? =
        (get(field) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content

    /**
     * The SDK parser treats extensions as registered redirect parameters. After matching
     * the exact raw target, ignore unrelated CI extensions only. Check the original fields
     * before URL parsing can drop a valueless parameter or merge duplicate encoded names.
     */
    private fun URI.authorizationResponseUri(): String {
        require(rawFragment == null)
        val seen = mutableSetOf<String>()
        val fields = requireNotNull(rawQuery).split('&')
        val response = fields.filter { field ->
            require(field.indexOf('=') > 0)
            val name = field.substringBefore('=').decodeURLQueryComponent()
            require(seen.add(name))
            when (name) {
                "code", "state", "iss", "error" -> true
                "error_description", "error_uri" -> error("Authorization error")
                else -> executionMode != ConformanceExecutionMode.CI
            }
        }
        return if (response.size == fields.size) toString()
        else toString().substringBefore('?') + "?" + response.joinToString("&")
    }

    private suspend fun claimCredentialPreAuth(
        client: HttpClient, offer: String, requestBatch: Boolean, detailed: Boolean,
    ): ClaimResult {
        if (requestBatch && batchHolderKeyIds.size != 2) return ClaimResult.Failed("Batch requires two configured holder keys")
        return try {
            val url = "$walletApiUrl/wallet/$walletId/credentials/receive"

            val configurationIds = if (!detailed) emptyList() else {
                val resolved = client.post("$walletApiUrl/wallet/$walletId/credentials/receive/resolve-offer") {
                    contentType(ContentType.Application.Json)
                    setBody(buildOfferSource(offer).toString())
                }
                check(resolved.status.isSuccess()) { "resolve-offer HTTP ${resolved.status.value}" }
                Json.parseToJsonElement(resolved.bodyAsText()).jsonObject
                    .getValue("credentialConfigurationIds").jsonArray.map { it.jsonPrimitive.content }
            }
            val requestBody = buildJsonObject {
                buildOfferRequest(offer).entries.forEach { (key, value) -> put(key, value) }
                if (detailed) put("credentials", selections(configurationIds, requestBatch))
            }
            val response = client.post(url) {
                contentType(ContentType.Application.Json)
                setBody(requestBody.toString())
            }

            finishIssuance(client, response, detailed,
                if (requestBatch) batchHolderKeyIds.size * configurationIds.size else configurationIds.size.coerceAtLeast(1))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ClaimResult.Failed("Credential receipt failed")
        }
    }

    // CredentialTargetExecutor uses each initial REST handle as its session ID. A successor
    // can change its handle and polling interval, but must still belong to that session.
    private data class PendingCredential(val sessionId: String, val intervalSeconds: Long)

    /** A released 409 carries detailed pending work. A 207 always means the wallet stopped on a failure. */
    private suspend fun finishIssuance(
        client: HttpClient,
        response: HttpResponse,
        detailed: Boolean,
        requestedCount: Int,
    ): ClaimResult {
        val conflict = response.status == HttpStatusCode.Conflict
        if (!conflict && response.status != HttpStatusCode.OK) {
            return ClaimResult.Failed("Issuance HTTP ${response.status.value}")
        }
        val body = response.bodyAsText()
        val pending = linkedMapOf<String, PendingCredential>()
        val ids = if (detailed || conflict) {
            val result = Json.decodeFromString<ReceiveCredentialsResult>(body)
            if (result.failure != null || result.storageOutcome != null || conflict && result.deferredCredentials.isEmpty()) {
                return ClaimResult.Failed("Incomplete issuance")
            }
            for (target in result.deferredCredentials) {
                val id = target.deferredCredentialId
                if (id.isNullOrBlank() || id in pending) return ClaimResult.Failed("Missing or duplicate wallet continuation")
                pending[id] = PendingCredential(id, target.intervalSeconds)
            }
            result.credentialIds
        } else {
            val result = Json.decodeFromString<ReceiveCredentialResult>(body)
            if (result.deferredTransactionIds.isNotEmpty()) return ClaimResult.Failed("Missing wallet continuation")
            result.credentialIds
        }
        val stored = ids.toMutableSet()
        fun completed(): ClaimResult = when {
            stored.isEmpty() -> ClaimResult.Failed("No credentials were stored")
            stored.any(String::isBlank) || requestedCount < 1 || stored.size < requestedCount ->
                ClaimResult.Failed("Invalid stored credential count")
            else -> ClaimResult.Stored(stored)
        }
        if (pending.isEmpty()) return completed()
        return withTimeoutOrNull(deferredTimeoutMillis) {
            while (pending.isNotEmpty()) {
                val (id, handle) = pending.entries.first()
                val seconds = handle.intervalSeconds
                require(seconds >= 0) { "Invalid deferred polling interval" }
                delay(Math.multiplyExact(seconds, 1_000L))
                val resumed = client.post("$walletApiUrl/wallet/$walletId/credentials/receive/deferred") {
                    url { appendPathSegments(id, encodeSlash = true) }
                }
                if (resumed.status != HttpStatusCode.OK) return@withTimeoutOrNull ClaimResult.Failed("Deferred resume failed")
                val outcome = Json.decodeFromString<WalletIssuanceOutcome>(resumed.bodyAsText())
                if (outcome.sessionId != handle.sessionId) return@withTimeoutOrNull ClaimResult.Failed("Unrelated deferred issuance")
                pending.remove(id)
                when (outcome) {
                    is WalletIssuanceOutcome.Stored -> {
                        if (outcome.credentialIds.isEmpty()) {
                            return@withTimeoutOrNull ClaimResult.Failed("No credentials were stored by deferred issuance")
                        }
                        stored.addAll(outcome.credentialIds)
                    }
                    is WalletIssuanceOutcome.Deferred -> {
                        require(outcome.credentials.isNotEmpty())
                        stored.addAll(outcome.storedCredentialIds)
                        for (next in outcome.credentials) {
                            if (next.id.isBlank() || next.id in pending) {
                                return@withTimeoutOrNull ClaimResult.Failed("Missing or duplicate wallet continuation")
                            }
                            pending[next.id] = handle.copy(intervalSeconds = next.intervalSeconds ?: handle.intervalSeconds)
                        }
                    }
                    else -> return@withTimeoutOrNull ClaimResult.Failed("Deferred issuance did not store credentials")
                }
            }
            completed()
        } ?: ClaimResult.Failed("Deferred issuance exceeded polling budget")
    }

    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * Setup a test wallet with static key for conformance testing.
     *
     * Wallets need a static key for signing credential proofs. This method
     * checks for existing wallets with static keys or creates a new one.
     */
    private suspend fun setupTestWallet(client: HttpClient): String {
        println("[VCI Adapter] Setting up test wallet...")

        // Check for existing wallet with static key
        val walletsResponse = client.get("$walletApiUrl/wallet")
        val wallets = Json.parseToJsonElement(walletsResponse.bodyAsText()).jsonArray

        for (wallet in wallets) {
            val id = wallet.jsonPrimitive.content
            val infoResponse = client.get("$walletApiUrl/wallet/$id")
            val info = Json.parseToJsonElement(infoResponse.bodyAsText()).jsonObject
            if (info["hasStaticKey"]?.jsonPrimitive?.booleanOrNull == true) {
                println("[VCI Adapter] Using existing wallet")
                return id
            }
        }

        // Create new wallet with embedded EC P-256 static key
        println("[VCI Adapter] Creating new wallet with static key...")
        val createRequest = """
            {
                "staticKey": {
                    "type": "jwk",
                    "jwk": {
                        "kty": "EC",
                        "crv": "P-256",
                        "x": "d5KVpCdze-46QteHfgAswRurlSYUylJ1JntvcbaZ__Y",
                        "y": "uqvaPeOm7SGsdXr34frqkJGAz8tHmR0EmpsSbfqgwDA",
                        "d": "c6TUFwkoQ8QMiz1wZ-4BqJJzvD56RRlcgn0R-XKqQjk",
                        "kid": "wallet-static-key"
                    }
                }
            }
        """.trimIndent()

        val createResponse = client.post("$walletApiUrl/wallet") {
            contentType(ContentType.Application.Json)
            setBody(createRequest)
        }
        val createResult = Json.parseToJsonElement(createResponse.bodyAsText()).jsonObject
        val newWalletId = createResult["walletId"]?.jsonPrimitive?.content
            ?: throw IllegalStateException("Failed to create wallet (HTTP ${createResponse.status.value})")

        println("[VCI Adapter] Created wallet")

        // Generate the signing key and a DID. "backend" is the sealed-class discriminator of
        // TypedKeyGenerationRequest - without it the wallet answers 400 and, since these responses
        // were previously unchecked, the wallet silently ended up with no key at all.
        val keyResponse = client.post("$walletApiUrl/wallet/$newWalletId/keys/generate") {
            contentType(ContentType.Application.Json)
            setBody("""{"backend": "jwk", "keyType": "secp256r1"}""")
        }
        check(keyResponse.status.isSuccess()) {
            "Failed to generate wallet key (HTTP ${keyResponse.status.value})"
        }

        val didResponse = client.post("$walletApiUrl/wallet/$newWalletId/dids/create") {
            contentType(ContentType.Application.Json)
            setBody("""{"method": "key"}""")
        }
        check(didResponse.status.isSuccess()) {
            "Failed to create wallet DID (HTTP ${didResponse.status.value})"
        }

        return newWalletId
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Helpers
    // ─────────────────────────────────────────────────────────────────────────────

    private fun Parameters.hasSingleSource(first: String, second: String, optional: Boolean = false): Boolean {
        val names = listOf(first, second).filter { contains(it) }
        if (names.isEmpty()) return optional
        return names.size == 1 && !getAll(names.single())?.singleOrNull().isNullOrBlank()
    }

    private suspend fun extractOffer(call: ApplicationCall): String? {
        return call.request.queryParameters["credential_offer"]
            ?: call.request.queryParameters["credential_offer_uri"]?.let { reference ->
                "openid-credential-offer://?" + Parameters.build {
                    append("credential_offer_uri", reference)
                }.formUrlEncode()
            }
            ?: call.receiveText().takeIf { it.isNotBlank() }
    }

    private fun parseOfferJson(offer: String): JsonObject? {
        return if (offer.trimStart().startsWith("{")) {
            Json.parseToJsonElement(offer).jsonObject
        } else null
    }

    /**
     * Just the offer source, as `resolve-offer` and `authorization-url` accept it.
     *
     * Both reject unknown fields, so the key/DID/tx-code extras that [buildOfferRequest] adds for
     * `credentials/receive` must not be sent here.
     */
    private fun buildOfferSource(offer: String): JsonObject = buildJsonObject {
        val offerJsonObject = parseOfferJson(offer)
        if (offerJsonObject != null) put("offerJson", offerJsonObject) else put("offerUrl", offer)
    }

    private fun selections(configurationIds: List<String>, batch: Boolean): JsonElement =
        Json.encodeToJsonElement(configurationIds.map { id ->
            if (batch) WalletCredentialSelection(id, holderBindings = batchHolderKeyIds.map { CredentialHolderBinding(keyId = it) })
            else WalletCredentialSelection(id)
        })

    private fun buildOfferRequest(offer: String, includeAuthParams: Boolean = false): JsonObject {
        val offerJsonObject = parseOfferJson(offer)
        return buildJsonObject {
            if (offerJsonObject != null) {
                put("offerJson", offerJsonObject)
            } else {
                put("offerUrl", offer)
            }
            put("clientId", CLIENT_ID)
            put("redirectUri", getRedirectUri())
            if (includeAuthParams) {
                put("usePkce", true)
            }
            testDid?.let { put("did", it) }
            testKeyId?.let { put("keyId", it) }
            offerJsonObject?.let(::extractTransactionCode)?.let { put("txCode", it) }
        }
    }

    /**
     * Transaction code (PIN) for the pre-authorized code grant.
     *
     * OpenID4VCI carries only the code's *shape* in `tx_code`, never its value - a real user reads
     * the value from the issuer out of band. The conformance suite embeds it in the human-readable
     * description ("Input the one-time code: <123456> for testing purposes") precisely so that an
     * automated wallet can recover it, so parsing the description is the intended automation and
     * survives the suite replacing its currently hardcoded value.
     */
    private fun extractTransactionCode(offer: JsonObject): String? =
        offer["grants"]?.jsonObject
            ?.get(PRE_AUTHORIZED_CODE_GRANT)?.jsonObject
            ?.get("tx_code")?.jsonObject
            ?.get("description")?.jsonPrimitive?.contentOrNull
            ?.let { TX_CODE_IN_DESCRIPTION.find(it)?.groupValues?.get(1) }

    private sealed interface ClaimResult {
        class Stored(val ids: Set<String>) : ClaimResult
        class Failed(val message: String) : ClaimResult
    }

    private companion object {
        /** Client identifier the VCI wallet plans register with the conformance suite. */
        const val CLIENT_ID = ConformanceConfig.VCI_WALLET_CLIENT_ID

        /** Attester path the HAIP plan's wallet configuration points at. */
        const val WALLET_INSTANCE_ATTESTATION_PATH = ConformanceConfig.VCI_WALLET_ATTESTATION_PATH

        /** Request field carrying the wallet instance's public JWK; see the wallet's request template. */
        const val PUBLIC_JWK_FIELD = "jwk"

        /** Response field [GenericHttpWalletAttestationProvider] reads the attestation from. */
        const val WALLET_INSTANCE_ATTESTATION_FIELD = "walletInstanceAttestation"

        /** Redirects tolerated on the authorization leg before concluding interaction is required. */
        const val MAX_AUTHORIZATION_REDIRECTS = 5

        /** OpenID4VCI 1.0 pre-authorized code grant key in a credential offer's `grants` object. */
        const val PRE_AUTHORIZED_CODE_GRANT = "urn:ietf:params:oauth:grant-type:pre-authorized_code"

        /** Matches the `<code>` the conformance suite embeds in its `tx_code` description. */
        val TX_CODE_IN_DESCRIPTION = Regex("<([^>]+)>")
    }
}

/** Resolve one browser redirect without carrying parameters from the preceding request. */
internal fun resolveAuthorizationRedirect(current: String, location: String): URI =
    URI(current).resolve(location)

/** Finish only this SDK transition's deferred handles, respecting each returned interval. */
internal suspend fun completeSessionIssuance(
    initial: WalletIssuanceOutcome,
    timeoutMillis: Long,
    resume: suspend (String) -> WalletIssuanceOutcome,
): WalletIssuanceOutcome? {
    if (initial !is WalletIssuanceOutcome.Deferred) return initial
    if (initial.credentials.isEmpty()) return null
    return withTimeoutOrNull(timeoutMillis) {
        val pending = initial.credentials.associateBy { it.id }.toMutableMap()
        val stored = initial.storedCredentialIds.toMutableSet()
        while (pending.isNotEmpty()) {
            val (id, credential) = pending.entries.first()
            if (id.isBlank()) return@withTimeoutOrNull null
            val interval = credential.intervalSeconds ?: 0L
            require(interval >= 0) { "Invalid deferred polling interval" }
            delay(Math.multiplyExact(interval, 1_000L))
            val outcome = resume(id)
            if (outcome.sessionId != initial.sessionId) return@withTimeoutOrNull null
            when (outcome) {
                is WalletIssuanceOutcome.Stored -> {
                    if (outcome.credentialIds.isEmpty()) return@withTimeoutOrNull null
                    stored.addAll(outcome.credentialIds)
                    pending.remove(id)
                }
                is WalletIssuanceOutcome.Deferred -> {
                    if (outcome.credentials.isEmpty()) return@withTimeoutOrNull null
                    stored.addAll(outcome.storedCredentialIds)
                    pending.remove(id)
                    outcome.credentials.forEach { pending[it.id] = it }
                }
                else -> return@withTimeoutOrNull outcome
            }
        }
        WalletIssuanceOutcome.Stored(initial.sessionId, stored.toList())
    }
}

/** Both wallet drivers return only the action and the per-dispatch correlation ID. */
@Serializable
internal sealed interface VciWalletReceipt {
    val invocationId: String

    @Serializable
    @SerialName("stored")
    data class Stored(override val invocationId: String, val count: Int, val batchVerified: Boolean = false) : VciWalletReceipt

    @Serializable
    @SerialName("batch_binding_unverified")
    data class UnverifiedBatch(override val invocationId: String) : VciWalletReceipt

    @Serializable
    @SerialName("rejected")
    data class Rejected(override val invocationId: String, val code: WalletIssuanceErrorCode) : VciWalletReceipt

    companion object {
        fun fromFailure(invocationId: String, error: Exception): Rejected? = when (error) {
            is AuthorizationServerIssuerMismatchException -> Rejected(invocationId, WalletIssuanceErrorCode.ISSUER_METADATA)
            else -> null
        }

        fun from(invocationId: String, outcome: WalletIssuanceOutcome?, requestedCount: Int = 1): VciWalletReceipt? =
            when (outcome) {
                is WalletIssuanceOutcome.Stored -> {
                    val count = outcome.credentialIds.toSet().size
                    Stored(invocationId, count).takeIf {
                        requestedCount > 0 && count >= requestedCount && outcome.credentialIds.none(String::isBlank)
                    }
                }
                is WalletIssuanceOutcome.Failed -> Rejected(invocationId, outcome.error.code)
                else -> null
            }
    }
}

/** Neither readiness nor a receipt from an earlier dispatch is a wallet action for this attempt. */
internal suspend fun observedIssuanceOutcome(
    response: HttpResponse,
    invocationId: String,
    batch: Boolean,
    sdkSession: Boolean,
    executionMode: ConformanceExecutionMode = ConformanceExecutionMode.current,
): String {
    val receipt = try {
        Json.decodeFromString<VciWalletReceipt>(response.bodyAsText())
    } catch (_: kotlinx.serialization.SerializationException) {
        return "ERROR"
    }
    if (invocationId.isBlank() || receipt.invocationId != invocationId) return "ERROR"
    return when (receipt) {
        is VciWalletReceipt.Stored -> when {
            response.status != HttpStatusCode.OK || receipt.count < (if (batch) 2 else 1) -> "ERROR"
            batch && executionMode == ConformanceExecutionMode.FULL_PLAN &&
                (!receipt.batchVerified || receipt.count != 2) -> "BATCH_BINDING_UNVERIFIED"
            else -> "STORED"
        }
        is VciWalletReceipt.UnverifiedBatch -> if (batch && response.status == HttpStatusCode.InternalServerError)
            "BATCH_BINDING_UNVERIFIED" else "ERROR"
        is VciWalletReceipt.Rejected -> if (sdkSession && response.status == HttpStatusCode.BadRequest)
            receipt.code.name else "ERROR"
    }
}
