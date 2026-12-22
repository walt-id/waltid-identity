package id.walt.wallet2.server.handlers

import id.walt.wallet2.status.CredentialStatusReviewChangedException
import id.walt.wallet2.status.CredentialStatusReviewChangedResponse
import id.walt.wallet2.status.RefreshCredentialStatusesRequest
import id.walt.wallet2.status.StatusReviewedBuildVpTokenRequest
import id.walt.wallet2.status.StatusReviewedSendResponseRequest
import id.walt.wallet2.status.WalletCredentialMetadataResponse
import id.walt.wallet2.status.WalletCredentialResponse
import id.walt.wallet2.status.WalletCredentialStatusRefreshResponse
import id.walt.wallet2.status.WalletCredentialStatusSnapshotResponse
import id.walt.wallet2.status.toMetadataResponse
import id.walt.wallet2.status.toResponse
import id.walt.wallet2.server.WalletCredentialStatusRequests
import id.walt.errors.StatusException
import id.walt.crypto.keys.KeyManager
import id.walt.crypto.keys.TypedKeyGenerationRequest
import id.walt.did.dids.DidService
import id.walt.openid4vci.errors.CredentialError
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.wallet2.trust.IssuerNotTrustedException
import id.walt.wallet2.data.*
import id.walt.wallet2.handlers.*
import id.walt.wallet2.server.WalletResolver
import id.walt.wallet2.server.models.PresentationPreviewResponse
import id.walt.wallet2.server.models.ResolveBatchOfferResponse
import id.walt.wallet2.server.models.toBatchResponse
import id.walt.wallet2.server.models.ResolveOfferDetailedResponse
import id.walt.wallet2.server.models.toDetailedResponse
import id.walt.wallet2.server.models.toPreviewResponse
import id.walt.wallet2.server.openapi.Wallet2RequestExamples
import id.walt.wallet2.server.openapi.Wallet2OpenApiDocs
import id.waltid.openid4vci.wallet.attestation.ClientAttestationAssembler
import id.waltid.openid4vci.wallet.token.TokenRequestException
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.smiley4.ktoropenapi.config.descriptors.anyOf
import io.github.smiley4.ktoropenapi.config.descriptors.type
import io.github.smiley4.ktoropenapi.delete
import io.github.smiley4.ktoropenapi.get
import io.github.smiley4.ktoropenapi.post
import io.github.smiley4.ktoropenapi.put
import io.github.smiley4.ktoropenapi.route
import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.uuid.Uuid
import id.waltid.openid4vp.wallet.presentation.PresentationReviewGuard
import kotlinx.coroutines.currentCoroutineContext

private val log = KotlinLogging.logger {}

private const val MANUAL_TOKEN_ATTESTATION_DESCRIPTION =
    "Supply both OAuth-Client-Attestation and OAuth-Client-Attestation-PoP in tokenRequestHeaders " +
        "to use manual client authentication instead of automatic client authentication. " +
        "Header names are case-insensitive. Incomplete, blank or duplicate pairs return HTTP 400. " +
        "Issuer rejections do not switch authentication methods. Static manual proofs cannot be " +
        "regenerated for challenge or DPoP nonce retries. " +
        "Token headers do not authenticate PAR."

internal fun WalletInstanceAttestationRequiredException.toStatusException(): StatusException =
    StatusException(
        HttpStatusCode.BadRequest.value,
        message ?: "wallet_instance_attestation_required",
        cause = this,
    )

internal fun TokenRequestException.toStatusException(): StatusException {
    val status = if (statusCode in 400..499) statusCode else HttpStatusCode.BadGateway.value
    return StatusException(status, oauthError ?: "token_request_failed", cause = this)
}

// ---------------------------------------------------------------------------
// Wallet management request / response types
// ---------------------------------------------------------------------------

/**
 * Request body for POST /wallet.
 *
 * All fields are optional. Omitting store fields auto-creates one in-memory
 * store of each type. Providing explicit store IDs references named stores.
 * Providing staticKey/staticDid creates a store-less wallet for isolated flows.
 *
 * This same shape is accepted by both OSS and Enterprise backends.
 */
@Serializable
data class CreateWalletRequest(
    val keyStoreIds: List<String>? = null,
    val credentialStoreIds: List<String>? = null,
    val didStoreId: String? = null,
    /** Set true to explicitly create a wallet with no DID store. */
    val noDidStore: Boolean = false,
    /** Serialized static key, used when no key stores are attached. */
    val staticKey: JsonObject? = null,
    val staticDid: String? = null
)

@Serializable
data class WalletCreatedResponse(
    val walletId: String
)

@Serializable
data class WalletInfoResponse(
    val walletId: String,
    val keyStoreCount: Int,
    val credentialStoreCount: Int,
    val hasDidStore: Boolean,
    val hasStaticKey: Boolean,
    val hasStaticDid: Boolean,
    val keyStoreIds: List<String> = emptyList(),
    val credentialStoreIds: List<String> = emptyList(),
    val didStoreId: String? = null,
    val defaultKeyId: String? = null,
    val defaultDidId: String? = null,
)

@Serializable
data class ImportKeyRequest(
    val key: JsonObject
)

@Serializable
data class CreateDidRequest(
    val method: String,
    val keyId: String? = null,
    /**
     * Method-specific registrar arguments forwarded to [DidService.registerDefaultDidMethodByKey].
     *
     * Examples:
     * - did:web — `domain` (required), `path` (optional)
     * - did:key — `useJwkJcsPub` (optional boolean)
     */
    val options: Map<String, JsonPrimitive> = emptyMap(),
)

@Serializable
data class ImportDidRequest(
    val did: String,
    val document: String
)

// ---------------------------------------------------------------------------
// Route handler
// ---------------------------------------------------------------------------

/**
 * Shared Ktor route handler for the Wallet2 API.
 *
 * Deployments using descriptor-based wallet lifecycle provide their own [WalletResolver].
 * Enterprise keeps its resource-tree route adapter but delegates operation semantics to the
 * same framework-neutral Wallet2 handlers.
 */
object Wallet2RouteHandler {

    private const val WALLET_MANAGEMENT_TAG = "Wallet Management"
    private const val CREDENTIALS_TAG = "Credentials"

    fun Route.registerWallet2Routes(
        resolver: WalletResolver,
        /**
         * Optional: extract the authenticated account ID from the current call.
         * When provided, wallet routes check that the authenticated account owns
         * the requested wallet. When null, all wallets are accessible (dev / no-auth mode).
         */
        getAccountId: (suspend RoutingCall.() -> String?)? = null,
        attestationAssembler: ClientAttestationAssembler? = null,
    ) = registerWallet2Routes(
        resolver,
        getAccountId,
        attestationAssembler,
        ClientIdTrustConfiguration(),
    )

    fun Route.registerWallet2Routes(
        resolver: WalletResolver,
        getAccountId: (suspend RoutingCall.() -> String?)?,
        attestationAssembler: ClientAttestationAssembler?,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
    ) = registerWallet2Routes(
        resolver,
        getAccountId,
        attestationAssembler,
        clientIdTrustConfiguration,
        TransactionDataTypeRegistry(emptySet()),
    )

    fun Route.registerWallet2Routes(
        resolver: WalletResolver,
        getAccountId: (suspend RoutingCall.() -> String?)?,
        attestationAssembler: ClientAttestationAssembler?,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
    ) {
        route("/wallet", { tags = listOf(WALLET_MANAGEMENT_TAG) }) {
            registerWalletManagementRoutes(
                resolver = resolver,
                getAccountId = getAccountId,
                attestationAssembler = attestationAssembler,
                clientIdTrustConfiguration = clientIdTrustConfiguration,
                transactionDataTypeRegistry = transactionDataTypeRegistry,
            )
        }
        if (getAccountId == null) {
            route("/stores", { tags = listOf("Named Store Management") }) {
                registerNamedStoreRoutes(resolver)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Wallet CRUD
    // -------------------------------------------------------------------------

    internal fun Route.registerWalletManagementRoutes(
        resolver: WalletResolver,
        getAccountId: (suspend RoutingCall.() -> String?)?,
        attestationAssembler: ClientAttestationAssembler?,
        clientIdTrustConfiguration: ClientIdTrustConfiguration,
        transactionDataTypeRegistry: TransactionDataTypeRegistry,
    ) {
        val credentialStatuses = WalletCredentialStatusRequests()


        post("", Wallet2OpenApiDocs.createWallet()) {
            val body = call.receiveText()
            val req = if (body.isEmpty()) CreateWalletRequest() else Json.decodeFromString<CreateWalletRequest>(body)
            if (getAccountId != null &&
                (req.keyStoreIds != null || req.credentialStoreIds != null || req.didStoreId != null)
            ) {
                return@post call.respond(
                    HttpStatusCode.BadRequest,
                    "Authenticated wallets cannot attach global named stores",
                )
            }
            val id = Uuid.random().toString()

            // Auto-created stores are registered under a generated store ID so that:
            //  - resolveStoreId() can map the store instance back to an ID when storeWallet()
            //    serializes the Wallet to a WalletDescriptor (otherwise the descriptor would be
            //    persisted with no attached stores — see resolveStoreId default), and
            //  - the same store instance is resolvable later via resolveKeyStore()/etc.
            // Collect registered store IDs upfront when the user provides explicit IDs,
            // so we can validate them before calling resolveKeyStore() (which uses computeIfAbsent
            // and would silently create a new store for any unknown ID instead of rejecting it).
            val registeredKeyStoreIds = if (req.keyStoreIds != null) resolver.listKeyStoreIds().toList() else emptyList()
            val registeredCredentialStoreIds =
                if (req.credentialStoreIds != null) resolver.listCredentialStoreIds().toList() else emptyList()
            val registeredDidStoreIds = if (req.didStoreId != null) resolver.listDidStoreIds().toList() else emptyList()

            val keyStores: List<WalletKeyStore> = when {
                req.keyStoreIds != null ->
                    req.keyStoreIds.map { storeId ->
                        require(storeId in registeredKeyStoreIds) { "Key store '$storeId' not found" }
                        // Non-null: existence validated by require above
                        requireNotNull(resolver.resolveKeyStore(storeId)) { "Key store '$storeId' disappeared between validation and use" }
                    }

                req.staticKey != null -> emptyList()
                else -> listOf(resolver.createKeyStore("$id-keys"))
            }

            val credentialStores: List<WalletCredentialStore> = when {
                req.credentialStoreIds != null ->
                    req.credentialStoreIds.map { storeId ->
                        require(storeId in registeredCredentialStoreIds) { "Credential store '$storeId' not found" }
                        requireNotNull(resolver.resolveCredentialStore(storeId)) { "Credential store '$storeId' disappeared between validation and use" }
                    }

                else -> listOf(resolver.createCredentialStore("$id-credentials"))
            }

            val didStore: WalletDidStore? = when {
                req.noDidStore -> null
                req.didStoreId != null -> {
                    require(req.didStoreId in registeredDidStoreIds) { "DID store '${req.didStoreId}' not found" }
                    resolver.resolveDidStore(req.didStoreId)
                }

                req.staticDid != null -> null
                else -> resolver.createDidStore("$id-dids")
            }

            val staticKey = req.staticKey?.let { KeyManager.resolveSerializedKey(it.toString()) }

            val wallet = Wallet(
                id = id,
                keyStores = keyStores,
                credentialStores = credentialStores,
                didStore = didStore,
                staticKey = staticKey,
                staticDid = req.staticDid
            )
            resolver.storeWallet(wallet)
            // If auth is enabled, automatically link the new wallet to the requesting account
            if (getAccountId != null) {
                val accountId = call.getAccountId()
                if (accountId != null) {
                    resolver.linkWalletToAccount(accountId, id)
                }
            }
            log.info { "Created wallet $id (keyStores=${keyStores.size}, credentialStores=${credentialStores.size}, didStore=${didStore != null})" }
            call.respond(HttpStatusCode.Created, WalletCreatedResponse(walletId = id))
        }

        get("", {
            tags = listOf(WALLET_MANAGEMENT_TAG)
            summary = "List wallet IDs"
            description = "When auth is enabled, returns only wallets owned by the authenticated account, or an empty list if it owns none."
            response {
                HttpStatusCode.OK to {
                    body<List<String>>()
                    if (getAccountId != null) {
                        header<String>(HttpHeaders.CacheControl) { description = "no-store" }
                    }
                }
                if (getAccountId != null) {
                    HttpStatusCode.Unauthorized to { description = "Authentication required" }
                }
            }
        }) {
            val ids = if (getAccountId == null) {
                resolver.listWalletIds().toList()
            } else {
                val accountId = call.getAccountId()
                    ?: return@get call.respond(HttpStatusCode.Unauthorized, "Authentication required")
                call.response.header(HttpHeaders.CacheControl, "no-store")
                resolver.getWalletIdsForAccount(accountId).orEmpty()
            }
            call.respond(ids)
        }

        route("/{walletId}") {

            get("", {
                tags = listOf(WALLET_MANAGEMENT_TAG)
                summary = "Get wallet info"
                request { pathParameter<String>("walletId") }
                response {
                    HttpStatusCode.OK to {
                        body<WalletInfoResponse> {
                            example("Wallet with named stores") {
                                value = WalletInfoResponse(
                                    walletId = "9bbbc42d-8f3a-4b1c-9e2d-1a2b3c4d5e6f",
                                    keyStoreCount = 1,
                                    credentialStoreCount = 1,
                                    hasDidStore = true,
                                    keyStoreIds = listOf("main-kms"),
                                    credentialStoreIds = listOf("main-credentials"),
                                    didStoreId = "main-dids",
                                    hasStaticKey = false,
                                    hasStaticDid = false,
                                    defaultKeyId = "v_CW0xP256ExampleKeyId",
                                    defaultDidId = "did:key:z6MkhaXgBZDvotDkL5257faiztiGiC2QtKLGpbhnRFvvWUpK",
                                )
                            }
                        }
                    }
                    HttpStatusCode.NotFound to { description = "Wallet not found" }
                }
            }) {
                val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@get
                call.respond(wallet.toInfoResponse(resolver))
            }

            delete("", {
                tags = listOf(WALLET_MANAGEMENT_TAG)
                summary = "Delete a wallet"
                request { pathParameter<String>("walletId") }
                response {
                    HttpStatusCode.NoContent to { description = "Deleted" }
                    HttpStatusCode.NotFound to { description = "Wallet not found" }
                }
            }) {
                val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@delete
                resolver.deleteWallet(wallet.id)
                credentialStatuses.forget(WalletCredentialStatusRequests.Scope(resolver.walletStore, wallet.id))
                call.respond(HttpStatusCode.NoContent)
            }

            // -----------------------------------------------------------------
            // Key management
            // -----------------------------------------------------------------

            route("/keys", { tags = listOf("Key Management") }) {

                get("", {
                    summary = "List keys across all key stores"
                    request { pathParameter<String>("walletId") }
                    response { HttpStatusCode.OK to { body<List<WalletKeyInfo>>() } }
                }) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@get
                    call.respond(wallet.listAllKeys())
                }

                post("/generate", Wallet2OpenApiDocs.generateKey()) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                    val req = call.receive<TypedKeyGenerationRequest>()
                    val store = wallet.keyStores.firstOrNull()
                        ?: return@post call.respond(HttpStatusCode.BadRequest, "Wallet has no key stores")
                    val key = KeyManager.createKey(req)
                    val keyId = store.addKey(key)
                    call.respond(HttpStatusCode.Created, WalletKeyInfo(keyId = keyId, keyType = req.keyType.name))
                }

                post("/import", {
                    summary = "Import an existing key"
                    request { pathParameter<String>("walletId"); body<ImportKeyRequest>() }
                    response { HttpStatusCode.Created to { body<WalletKeyInfo>() } }
                }) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                    val req = call.receive<ImportKeyRequest>()
                    val key = KeyManager.resolveSerializedKey(req.key.toString())
                    val store = wallet.keyStores.firstOrNull()
                        ?: return@post call.respond(HttpStatusCode.BadRequest, "Wallet has no key stores")
                    val keyId = store.addKey(key)
                    call.respond(HttpStatusCode.Created, WalletKeyInfo(keyId = keyId, keyType = key.keyType.name))
                }

                route("/{keyId}") {

                    get("", {
                        summary = "Get key metadata"
                        request { pathParameter<String>("walletId"); pathParameter<String>("keyId") }
                        response {
                            HttpStatusCode.OK to { body<WalletKeyInfo>() }
                            HttpStatusCode.NotFound to { description = "Key not found" }
                        }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@get
                        val keyId = call.parameters["keyId"]!!
                        val key = wallet.findKey(keyId)
                            ?: return@get call.respond(HttpStatusCode.NotFound, "Key '$keyId' not found")
                        call.respond(WalletKeyInfo(keyId = keyId, keyType = key.keyType.name))
                    }

                    delete("", {
                        summary = "Delete a key"
                        request { pathParameter<String>("walletId"); pathParameter<String>("keyId") }
                        response { HttpStatusCode.NoContent to {}; HttpStatusCode.NotFound to {} }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@delete
                        val keyId = call.parameters["keyId"]!!
                        val removed = wallet.keyStores.any { it.removeKey(keyId) }
                        if (removed) call.respond(HttpStatusCode.NoContent)
                        else call.respond(HttpStatusCode.NotFound, "Key '$keyId' not found")
                    }

                    put("/set-default", {
                        summary = "Set this key as the default key for the wallet"
                        description = "After this call, issuance and presentation flows will use this key unless overridden per-request."
                        request { pathParameter<String>("walletId"); pathParameter<String>("keyId") }
                        response {
                            HttpStatusCode.NoContent to { description = "Default updated" }
                            HttpStatusCode.NotFound to { description = "Key not found in wallet" }
                        }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@put
                        val keyId = call.parameters["keyId"]!!
                        if (wallet.findKey(keyId) == null) {
                            return@put call.respond(HttpStatusCode.NotFound, "Key '$keyId' not found in wallet '${wallet.id}'")
                        }
                        resolver.setWalletDefaults(wallet.id, defaultKeyId = keyId, defaultDidId = null)
                        call.respond(HttpStatusCode.NoContent)
                    }
                }
            }

            // -----------------------------------------------------------------
            // DID management
            // -----------------------------------------------------------------

            route("/dids", { tags = listOf("DID Management") }) {

                get("", {
                    summary = "List DIDs"
                    request { pathParameter<String>("walletId") }
                    response { HttpStatusCode.OK to { body<List<WalletDidEntry>>() } }
                }) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@get
                    call.respond(wallet.didStore?.listDids()?.toList() ?: emptyList<WalletDidEntry>())
                }

                post("/create", Wallet2OpenApiDocs.createDid()) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                    val req = call.receive<CreateDidRequest>()
                    val didStore = wallet.didStore
                        ?: return@post call.respond(HttpStatusCode.BadRequest, "Wallet has no DID store")
                    val key = (req.keyId?.let { wallet.findKey(it) } ?: wallet.defaultKey())
                        ?: return@post call.respond(HttpStatusCode.BadRequest, "No key available for DID creation")
                    val did = DidService.registerDefaultDidMethodByKey(req.method, key, req.options)
                    val entry = WalletDidEntry(
                        did = did.did,
                        document = runCatching {
                            Json.parseToJsonElement(did.didDocument.toString()).jsonObject
                        }.getOrElse { JsonObject(emptyMap()) }
                    )
                    didStore.addDid(entry)
                    call.respond(HttpStatusCode.Created, entry)
                }

                post("/import", {
                    summary = "Import a DID and its document"
                    request { pathParameter<String>("walletId"); body<ImportDidRequest>() }
                    response {
                        HttpStatusCode.Created to { body<WalletDidEntry>() }
                        HttpStatusCode.BadRequest to {
                            description = "Invalid import request or missing DID store. The document field must be a string containing a JSON object."
                        }
                    }
                }) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                    val req = call.receive<ImportDidRequest>()
                    val didStore = wallet.didStore
                        ?: return@post call.respond(HttpStatusCode.BadRequest, "Wallet has no DID store")
                    val entry = WalletDidEntry(
                        did = req.did,
                        document = Json.parseToJsonElement(req.document).jsonObject
                    )
                    didStore.addDid(entry)
                    call.respond(HttpStatusCode.Created, entry)
                }

                route("/{did}") {

                    get("", {
                        summary = "Get a DID entry"
                        request { pathParameter<String>("walletId"); pathParameter<String>("did") }
                        response {
                            HttpStatusCode.OK to { body<WalletDidEntry>() }
                            HttpStatusCode.NotFound to {}
                        }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@get
                        val did = call.parameters["did"]!!
                        val entry = wallet.didStore?.getDid(did)
                            ?: return@get call.respond(HttpStatusCode.NotFound, "DID '$did' not found")
                        call.respond(entry)
                    }

                    delete("", {
                        summary = "Delete a DID"
                        request { pathParameter<String>("walletId"); pathParameter<String>("did") }
                        response { HttpStatusCode.NoContent to {}; HttpStatusCode.NotFound to {} }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@delete
                        val did = call.parameters["did"]!!
                        val removed = wallet.didStore?.removeDid(did) ?: false
                        if (removed) call.respond(HttpStatusCode.NoContent)
                        else call.respond(HttpStatusCode.NotFound, "DID '$did' not found")
                    }

                    put("/set-default", {
                        summary = "Set this DID as the default DID for the wallet"
                        description = "After this call, issuance and presentation flows will use this DID unless overridden per-request."
                        request { pathParameter<String>("walletId"); pathParameter<String>("did") }
                        response {
                            HttpStatusCode.NoContent to { description = "Default updated" }
                            HttpStatusCode.NotFound to { description = "DID not found in wallet" }
                        }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@put
                        val did = call.parameters["did"]!!
                        if (wallet.didStore?.getDid(did) == null) {
                            return@put call.respond(HttpStatusCode.NotFound, "DID '$did' not found in wallet '${wallet.id}'")
                        }
                        resolver.setWalletDefaults(wallet.id, defaultKeyId = null, defaultDidId = did)
                        call.respond(HttpStatusCode.NoContent)
                    }
                }
            }

            // -----------------------------------------------------------------
            // Credential management + issuance + presentation
            // -----------------------------------------------------------------

            route("/credential-status") {
                get("", {
                    tags = listOf(CREDENTIALS_TAG)
                    summary = "Read local credential status observations without contacting issuers"
                    request {
                        pathParameter<String>("walletId")
                        queryParameter<String>("statusContext") { required = false; description = "Optional active status review identifier" }
                    }
                    response {
                        HttpStatusCode.OK to { body<WalletCredentialStatusSnapshotResponse>() }
                        HttpStatusCode.Conflict to { body<CredentialStatusReviewChangedResponse>() }
                    }
                }) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@get
                    try {
                        call.response.header(HttpHeaders.CacheControl, "no-store")
                        call.respond(credentialStatuses.snapshot(wallet, statusScope(resolver, wallet), call.request.queryParameters["statusContext"]))
                    } catch (_: CredentialStatusReviewChangedException) { call.respond(HttpStatusCode.Conflict, CredentialStatusReviewChangedResponse()) }
                }
                post("/context", {
                    tags = listOf(CREDENTIALS_TAG)
                    summary = "Open a bounded active status review without contacting issuers"
                    description = "Retains detached nonpersistent evidence for five idle minutes. The identifier conveys no authorization; normal wallet ownership checks apply to every request."
                    request { pathParameter<String>("walletId") }
                    response {
                        HttpStatusCode.Created to { body<WalletCredentialStatusSnapshotResponse>() }
                        HttpStatusCode.TooManyRequests to { description = "Active review capacity exceeded" }
                    }
                }) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respond(HttpStatusCode.Created, credentialStatuses.createContext(wallet, statusScope(resolver, wallet)))
                }
                delete("/context/{contextId}", {
                    tags = listOf(CREDENTIALS_TAG)
                    summary = "Close an active status review"
                    request { pathParameter<String>("walletId"); pathParameter<String>("contextId") }
                    response { HttpStatusCode.NoContent to { description = "Closed or already absent" } }
                }) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@delete
                    credentialStatuses.closeContext(statusScope(resolver, wallet), requireNotNull(call.parameters["contextId"]))
                    call.respond(HttpStatusCode.NoContent)
                }
                post("/refresh", {
                    tags = listOf(CREDENTIALS_TAG)
                    summary = "Refresh status for stored credentials (bounded, advisory)"
                    description = "Uses authenticated status references in this wallet. At most 100 records per request; a 30-second per-wallet cooldown returns DEFERRED outcomes. No caller-supplied URL is accepted."
                    request { pathParameter<String>("walletId"); body<RefreshCredentialStatusesRequest>() }
                    response {
                        HttpStatusCode.OK to { body<List<WalletCredentialStatusRefreshResponse>>() }
                        HttpStatusCode.Conflict to { body<CredentialStatusReviewChangedResponse>() }
                        HttpStatusCode.TooManyRequests to { description = "Active review capacity exceeded" }
                    }
                }) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                    try {
                        call.response.header(HttpHeaders.CacheControl, "no-store")
                        call.respond(credentialStatuses.refresh(wallet, statusScope(resolver, wallet), call.receive()))
                    } catch (_: CredentialStatusReviewChangedException) { call.respond(HttpStatusCode.Conflict, CredentialStatusReviewChangedResponse()) }
                }
            }

            route("/credentials") {

                get("", {
                    tags = listOf(CREDENTIALS_TAG)
                    summary = "List credentials (metadata only, no raw credential data)"
                    request { pathParameter<String>("walletId") }
                    response { HttpStatusCode.OK to { body<List<WalletCredentialMetadataResponse>>() } }
                }) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@get
                    val credentials = credentialStatuses.reads(wallet).map { it.toMetadataResponse() }
                    call.respond(credentials)
                }

                post("/import", {
                    tags = listOf(CREDENTIALS_TAG)
                    summary = "Import a raw credential directly"
                    request { pathParameter<String>("walletId"); body<ImportCredentialRequest>() }
                    response { HttpStatusCode.Created to { body<StoredCredential>() } }
                }) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                    val req = call.receive<ImportCredentialRequest>()
                    call.respond(
                        HttpStatusCode.Created,
                        WalletCredentialHandler.importCredential(wallet, req),
                    )
                }

                route("/{credentialId}") {

                    get("", {
                        tags = listOf(CREDENTIALS_TAG)
                        summary = "Get a credential including raw credential data"
                        request { pathParameter<String>("walletId"); pathParameter<String>("credentialId") }
                        response {
                            HttpStatusCode.OK to { body<WalletCredentialResponse>() }
                            HttpStatusCode.NotFound to {}
                        }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@get
                        val credentialId = call.parameters["credentialId"]!!
                        val entry = credentialStatuses.read(wallet, credentialId)
                            ?: return@get call.respond(HttpStatusCode.NotFound, "Credential '$credentialId' not found")
                        call.respond(entry.toResponse())
                    }

                    delete("", {
                        tags = listOf(CREDENTIALS_TAG)
                        summary = "Delete a credential"
                        request { pathParameter<String>("walletId"); pathParameter<String>("credentialId") }
                        response { HttpStatusCode.NoContent to {}; HttpStatusCode.NotFound to {} }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@delete
                        val credentialId = call.parameters["credentialId"]!!
                        val removed = wallet.credentialStores.any { it.removeCredential(credentialId) }
                        if (removed) call.respond(HttpStatusCode.NoContent)
                        else call.respond(HttpStatusCode.NotFound, "Credential '$credentialId' not found")
                    }
                }

                registerIssuanceRoutes(resolver, getAccountId, attestationAssembler)

                // --- Presentation (OpenID4VP 1.0, DCQL only) ---

                route("/present", { tags = listOf("Presentation (OpenID4VP 1.0)") }) {

                    post("", {
                        summary = "Present credential(s) — full DCQL flow"
                        description =
                            "Resolves the VP request, DCQL-matches credentials from the wallet " +
                                    "stores, signs the presentation(s) and submits to the verifier."
                        request { pathParameter<String>("walletId"); body<PresentCredentialRequest>() }
                        response { HttpStatusCode.OK to { body<WalletPresentResult>() }; HttpStatusCode.ServiceUnavailable to { description = Wallet2OpenApiDocs.REQUEST_TRUST_SOURCE_UNAVAILABLE } }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                        val req = call.receive<PresentCredentialRequest>()
                        call.respond(
                            WalletPresentationHandler.presentCredentialWithTrust(
                                wallet = wallet,
                                request = req,
                                onEvent = {},
                                transactionDataTypeRegistry = transactionDataTypeRegistry,
                                clientIdTrustConfiguration = clientIdTrustConfiguration,
                            )
                        )
                    }

                    post("/isolated", {
                        summary = "Present credential(s) — stateless, inline credentials"
                        request { pathParameter<String>("walletId"); body<PresentCredentialIsolatedRequest>() }
                        response { HttpStatusCode.OK to { body<WalletPresentResult>() }; HttpStatusCode.ServiceUnavailable to { description = Wallet2OpenApiDocs.REQUEST_TRUST_SOURCE_UNAVAILABLE } }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                        val req = call.receive<PresentCredentialIsolatedRequest>()
                        call.respond(
                            WalletPresentationHandler.presentCredentialIsolatedWithTrust(
                                wallet = wallet,
                                request = req,
                                onEvent = {},
                                transactionDataTypeRegistry = transactionDataTypeRegistry,
                                clientIdTrustConfiguration = clientIdTrustConfiguration,
                            )
                        )
                    }

                    post("/resolve-request", {
                        summary = "Isolated: parse and resolve a VP authorization request"
                        request { pathParameter<String>("walletId"); body<ResolveVpRequestRequest>() }
                        response { HttpStatusCode.OK to { body<ResolveVpRequestResult>() }; HttpStatusCode.ServiceUnavailable to { description = Wallet2OpenApiDocs.REQUEST_TRUST_SOURCE_UNAVAILABLE } }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                        val req = call.receive<ResolveVpRequestRequest>()
                        call.respond(
                            WalletPresentationHandler.resolveRequestWithTrust(
                                wallet = wallet,
                                request = req,
                                clientIdTrustConfiguration = clientIdTrustConfiguration,
                            )
                        )
                    }

                    post("/match-credentials", {
                        summary = "Isolated: DCQL-match supplied credentials against a query"
                        description = "Stateless — caller provides credentials inline. " +
                                "Use /match-credentials-from-store to match against the wallet's own credential stores."
                        request { pathParameter<String>("walletId"); body<MatchCredentialsRequest>() }
                        response { HttpStatusCode.OK to { body<MatchCredentialsResult>() } }
                    }) {
                        call.resolveOrRespond(resolver, getAccountId) ?: return@post
                        val req = call.receive<MatchCredentialsRequest>()
                        call.respond(WalletPresentationHandler.matchCredentials(req))
                    }

                    post("/match-credentials-from-store", {
                        summary = "DCQL-match wallet's stored credentials against a query"
                        description = "Loads credentials from the wallet's credential stores and runs DCQL " +
                                "matching — no credentials need to be supplied inline. " +
                                "Use this for consent-preview UIs: show the user what will be shared before calling /present."
                        request { pathParameter<String>("walletId"); body<MatchCredentialsFromStoreRequest>() }
                        response { HttpStatusCode.OK to { body<MatchCredentialsResult>() } }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                        val req = call.receive<MatchCredentialsFromStoreRequest>()
                        call.respond(WalletPresentationHandler.matchCredentialsFromStore(wallet, req))
                    }

                    post("/build-vp-token/status-reviewed", {
                        summary = "Build a presentation against the credential status warnings actually reviewed"
                        request { pathParameter<String>("walletId"); body<StatusReviewedBuildVpTokenRequest>() }
                        response { HttpStatusCode.OK to { body<BuildVpTokenResult>() }; HttpStatusCode.Conflict to { body<CredentialStatusReviewChangedResponse>() }; HttpStatusCode.ServiceUnavailable to { description = Wallet2OpenApiDocs.REQUEST_TRUST_SOURCE_UNAVAILABLE } }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                        val req = call.receive<StatusReviewedBuildVpTokenRequest>()
                        val ids = resolveSelectedCredentialOptions(req.request.selectedCredentialOptions, req.request.selectedCredentialIds)
                            .mapTo(mutableSetOf()) { it.credentialId }
                        try {
                            call.respond(credentialStatuses.withReviewedStatus(wallet, statusScope(resolver, wallet), ids, req.reviewedStatus, req.statusContext) {
                                WalletPresentationHandler.buildVpToken(wallet, req.request, transactionDataTypeRegistry = transactionDataTypeRegistry,
                                    clientIdTrustConfiguration = clientIdTrustConfiguration).also {
                                    currentCoroutineContext()[PresentationReviewGuard]?.check()
                                }
                            })
                        } catch (_: CredentialStatusReviewChangedException) { call.respond(HttpStatusCode.Conflict, CredentialStatusReviewChangedResponse()) }
                    }
                    post("/send-response/status-reviewed", {
                        summary = "Deliver a presentation only if the selected local status warnings are unchanged"
                        request { pathParameter<String>("walletId"); body<StatusReviewedSendResponseRequest>() }
                        response { HttpStatusCode.OK to { body<WalletPresentResult>() }; HttpStatusCode.Conflict to { body<CredentialStatusReviewChangedResponse>() }; HttpStatusCode.ServiceUnavailable to { description = Wallet2OpenApiDocs.REQUEST_TRUST_SOURCE_UNAVAILABLE } }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                        val req = call.receive<StatusReviewedSendResponseRequest>()
                        try {
                            call.respond(credentialStatuses.withReviewedStatus(wallet, statusScope(resolver, wallet), req.selectedCredentialIds, req.reviewedStatus, req.statusContext) {
                                WalletPresentationHandler.sendAuthorizationResponse(wallet, req.request, transactionDataTypeRegistry = transactionDataTypeRegistry,
                                    clientIdTrustConfiguration = clientIdTrustConfiguration)
                            })
                        } catch (_: CredentialStatusReviewChangedException) { call.respond(HttpStatusCode.Conflict, CredentialStatusReviewChangedResponse()) }
                    }

                    post("/build-vp-token", {
                        summary = "Build VP token from selected credentials"
                        description =
                            "Re-resolves and revalidates the original requestUrl, then builds and signs " +
                                    "the vp_token from the credential options (and optional claim disclosures) " +
                                    "selected after /preview, or from selectedCredentialIds after " +
                                    "/match-credentials-from-store. Do not echo the preview authorizationRequest — " +
                                    "pass the same requestUrl used for /preview. " +
                                    "Pass the result to /send-response to complete the flow."
                        request { pathParameter<String>("walletId"); body<BuildVpTokenRequest>() }
                        response { HttpStatusCode.OK to { body<BuildVpTokenResult>() }; HttpStatusCode.ServiceUnavailable to { description = Wallet2OpenApiDocs.REQUEST_TRUST_SOURCE_UNAVAILABLE } }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                        val req = call.receive<BuildVpTokenRequest>()
                        call.respond(
                            WalletPresentationHandler.buildVpToken(
                                wallet = wallet,
                                request = req,
                                transactionDataTypeRegistry = transactionDataTypeRegistry,
                                clientIdTrustConfiguration = clientIdTrustConfiguration,
                            )
                        )
                    }

                    post("/send-response", {
                        summary = "Send authorization response to the verifier"
                        description =
                            "Re-resolves and revalidates the original requestUrl, then transmits the " +
                                    "vp_token (from /build-vp-token) to the verifier according to the " +
                                    "response_mode / response_uri / encryption from that freshly resolved request. " +
                                    "Do not echo the preview authorizationRequest."
                        request { pathParameter<String>("walletId"); body<SendAuthorizationResponseRequest>() }
                        response { HttpStatusCode.OK to { body<WalletPresentResult>() }; HttpStatusCode.ServiceUnavailable to { description = Wallet2OpenApiDocs.REQUEST_TRUST_SOURCE_UNAVAILABLE } }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                        val req = call.receive<SendAuthorizationResponseRequest>()
                        call.respond(
                            WalletPresentationHandler.sendAuthorizationResponse(
                                wallet = wallet,
                                request = req,
                                transactionDataTypeRegistry = transactionDataTypeRegistry,
                                clientIdTrustConfiguration = clientIdTrustConfiguration,
                            )
                        )
                    }

                    post("/preview", {
                        summary = "Preview an OpenID4VP request for consent"
                        description =
                            "Resolves and validates the VP request and returns the authorization request " +
                                    "(display-only), verifier metadata, transaction data, response-encryption " +
                                    "state, and the wallet credentials that satisfy each DCQL query with their " +
                                    "per-claim selective-disclosure options. Optional request keyId selects the " +
                                    "signing key for capability checks; Ready responses include that keyId. " +
                                    "Stateless: no preview handle is retained. Complete with /build-vp-token + " +
                                    "/send-response using the original requestUrl and the preview keyId " +
                                    "(do not echo authorizationRequest), or /reject with requestUrl. " +
                                    "If the request is invalid but a response can still be sent, the result has " +
                                    "valid=false and an error."
                        request {
                            pathParameter<String>("walletId")
                            queryParameter<Boolean>("includeDetails") {
                                description = "Distinguish additional immutable claims with requested=false; defaults to false for released-client compatibility."
                                required = false
                            }
                            body<PreviewPresentationRequest>()
                        }
                        response { HttpStatusCode.OK to { body<PresentationPreviewResponse>() }; HttpStatusCode.ServiceUnavailable to { description = Wallet2OpenApiDocs.REQUEST_TRUST_SOURCE_UNAVAILABLE } }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                        val req = call.receive<PreviewPresentationRequest>()
                        val result = WalletPresentationHandler.previewPresentationStateless(
                            wallet = wallet,
                            request = req,
                            transactionDataTypeRegistry = transactionDataTypeRegistry,
                            clientIdTrustConfiguration = clientIdTrustConfiguration,
                        )
                        call.respond(result.toPreviewResponse(includeDetails = call.request.queryParameters["includeDetails"] == "true"))
                    }

                    post("/reject", {
                        summary = "Reject a presentation request"
                        description =
                            "Re-resolves the OpenID4VP request from requestUrl and returns the wallet's error " +
                                    "response to the verifier when a response channel is available. No preview handle."
                        request { pathParameter<String>("walletId"); body<RejectPresentationByRequestUrlRequest>() }
                        response { HttpStatusCode.OK to { body<WalletPresentResult>() }; HttpStatusCode.ServiceUnavailable to { description = Wallet2OpenApiDocs.REQUEST_TRUST_SOURCE_UNAVAILABLE } }
                    }) {
                        val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                        val req = call.receive<RejectPresentationByRequestUrlRequest>()
                        call.respond(
                            WalletPresentationHandler.rejectPresentationByRequestUrl(
                                wallet = wallet,
                                request = req,
                                clientIdTrustConfiguration = clientIdTrustConfiguration,
                            )
                        )
                    }
                }
            }
        }
    }

    private fun Route.registerIssuanceRoutes(
        resolver: WalletResolver,
        getAccountId: (suspend RoutingCall.() -> String?)?,
        attestationAssembler: ClientAttestationAssembler?,
    ) {
        route("/receive", { tags = listOf("Issuance (OpenID4VCI 1.0)") }) {

            post("", {
                summary = "Receive credential(s) - full pre-authorized code flow"
                description =
                    "Resolves the offer, requests a token, signs proof-of-possession, " +
                            "fetches the credential(s) and stores them. " +
                            "Explicit credentials selections return ReceiveCredentialsResult; omitted selections retain the released ReceiveCredentialResult. Returns stored IDs and deferred targets; a failure includes prior progress and unattempted targets."
                request { pathParameter<String>("walletId"); body<ReceiveCredentialRequest> {
                    description = Wallet2RequestExamples.BATCH_DESCRIPTION
                    example("01 — Single instance (default)") { value = Wallet2RequestExamples.RECEIVE_SINGLE }
                    example("02 — Two instances, two holder keys") { value = Wallet2RequestExamples.RECEIVE_BATCH }
                    example("03 — Multiple configurations and a batch") { value = Wallet2RequestExamples.RECEIVE_MULTIPLE }
                } }
                response {
                    HttpStatusCode.OK to { body(anyOf(type<ReceiveCredentialResult>(), type<ReceiveCredentialsResult>())) }
                    HttpStatusCode.MultiStatus to { body<ReceiveCredentialsResult>(); description = "Partial progress or retained storageOutcome; resume its handle, do not redeem the grant again" }
                    HttpStatusCode.UnprocessableEntity to { body<ReceiveCredentialsResult>() }
                    HttpStatusCode.BadGateway to { body<ReceiveCredentialsResult>() }
                    HttpStatusCode.InternalServerError to { body<ReceiveCredentialsResult>() }
                    HttpStatusCode.Conflict to { body<ReceiveCredentialsResult>(); description = "Detailed deferred progress cannot fit the released transaction map; do not redeem the grant again" }
                    HttpStatusCode.BadRequest to { description = "Token request failed (e.g. wrong PIN / tx_code)" }
                }
            }) {
                val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                val req = call.receive<ReceiveCredentialRequest>()
                try {
                    val result = WalletIssuanceHandler.receiveCredentials(
                        wallet = wallet,
                        request = req,
                        attestationAssembler = attestationAssembler,
                    )
                    call.respondIssuanceResult(result, legacy = req.credentials == null)
                } catch (e: WalletInstanceAttestationRequiredException) {
                    throw e.toStatusException()
                } catch (e: TokenRequestException) {
                    throw e.toStatusException()
                }
            }

            for (batch in listOf(false, true)) {
                post("/resolve-offer${if (batch) "/batch" else ""}", {
                    summary = if (batch) "Batch: resolve offer and batch capability" else "Isolated: resolve a credential offer"
                    description =
                        "Resolves the credential offer and returns grant/endpoint summary together with " +
                                "issuer display metadata and offered-credential display/claims for a " +
                                "consent-first UI. Does not retain a preview handle; complete issuance by " +
                                "re-sending the offer to the pre-authorized or authorization-code endpoints. " +
                                "Set includeAuthorizationServerIssuer to true to inspect the authorization server discovered for this preview. " +
                                "For callback validation, request the issuer and support flag again when generating the authorization URL."
                    request { pathParameter<String>("walletId"); body<ResolveOfferRequest>() }
                    response { HttpStatusCode.OK to { if (batch) body<ResolveBatchOfferResponse>() else body<ResolveOfferDetailedResponse>() } }
                }) {
                    val req = call.receive<ResolveOfferRequest>()
                    val resolved = WalletIssuanceHandler.resolveOfferDetailed(req)
                    if (batch) call.respond(resolved.toBatchResponse()) else call.respond(resolved.toDetailedResponse())
                }
            }

            for (batch in listOf(false, true)) {
                post("/request-token${if (batch) "/batch" else ""}", {
                    summary = if (batch) "Batch: token and granted authorization details" else "Isolated: exchange pre-authorized code for access token"
                    description = "Supply credentialIssuer and credentialConfigurationIds to select authorization_details or scopes automatically from metadata. " +
                        "If known, supply authorizationServerIssuer with credentialIssuer to check only that declared server and its token endpoint. " +
                        "Supply credentialIssuer to validate explicit locations and identify the resource for credential scopes. " +
                        "Raw callers without issuer metadata must supply required locations themselves. " +
                        MANUAL_TOKEN_ATTESTATION_DESCRIPTION +
                        " Supply a fresh PoP for a new request with a valid pre-authorized code."
                    request { pathParameter<String>("walletId"); body<RequestTokenRequest> {
                        example("Automatic authorization for selected configurations") { value = Wallet2RequestExamples.REQUEST_TOKEN_AUTOMATIC }
                    } }
                    response {
                        HttpStatusCode.OK to { if (batch) body<RequestTokenDetailedResult>() else body<RequestTokenResult>() }
                        HttpStatusCode.BadRequest to { description = "Malformed manual attestation headers or token request rejected" }
                    }
                }) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                    val req = call.receive<RequestTokenRequest>()
                    try {
                        if (batch) {
                            call.respond(WalletIssuanceHandler.requestTokenDetailed(wallet, req, attestationAssembler))
                        } else {
                            call.respond(WalletIssuanceHandler.requestToken(wallet, req, attestationAssembler))
                        }
                    } catch (e: WalletInstanceAttestationRequiredException) {
                        throw e.toStatusException()
                    } catch (e: TokenRequestException) {
                        throw e.toStatusException()
                    }
                }
            }

            post("/request-nonce", {
                summary = "Isolated: obtain a fresh credential proof nonce"
                request { pathParameter<String>("walletId"); body<RequestNonceRequest>() }
                response { HttpStatusCode.OK to { body<RequestNonceResult>() } }
            }) {
                val req = call.receive<RequestNonceRequest>()
                call.respond(
                    WalletIssuanceHandler.requestNonce(request = req)
                )
            }

            post("/sign-proof", {
                summary = "Isolated: sign proof-of-possession JWTs"
                description = "Returns proofJwt for one proof, or proofs.jwt for multiple holder bindings. " +
                    "When issuer metadata lists nonce_endpoint, obtain a fresh issuer challenge with request-nonce and supply it as nonce."
                request { pathParameter<String>("walletId"); body<SignProofsRequest>() }
                response {
                    HttpStatusCode.OK to { body<SignProofsResult>() }
                    HttpStatusCode.BadRequest to { description = "Missing required credential issuer nonce or invalid proof request" }
                }
            }) {
                val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                val req = call.receive<SignProofsRequest>()
                call.respond(WalletIssuanceHandler.signProofs(wallet, req))
            }

            post("/fetch-credential", {
                summary = "Isolated: fetch a credential from the issuer's credential endpoint"
                description = "When storeInWallet is true the fetched credential(s) are automatically " +
                        "stored in the wallet. storageOutcome reports saved IDs and any retained local-save handle; " +
                        "resume that handle through the deferred-resume route instead of repeating the issuer fetch. " +
                        "Pass credentialIssuerBaseUrl when storing so issuer display metadata and labels " +
                        "are persisted like the full receive path. " +
                        "A JWT proof can carry a nested key_attestation for several expected public keys. " +
                        "Batch limits count proofs. holderBindings independently selects available wallet keys for storage. " +
                        "Before issuance, those selected keys must cover every expected proof key; incomplete selections are rejected locally. " +
                        "Every returned proof-bound credential must match the expected evidence and a selected wallet key. " +
                        "This wallet profile accepts fewer or reordered credentials, rejects repeated holder keys, " +
                        "and limits responses to distinct expected keys; the issuer authenticates the attestation. " +
                        "Copies require distinct public keys, and inline holder keys cannot be used for storage. " +
                        "For a single instance keyId may supply the default holder key. " +
                        "Requests using only released fields return rawCredentials on success. " +
                        "Providing proofs, non-default holderBindings, credentialIdentifier or DPoP context selects the detailed result. " +
                        "A legacy request that requires remote continuation returns HTTP 409; local-save failure returns HTTP 500 with complete progress. " +
                        "Structured issuer 4xx errors retain their status and CredentialError body, including 401 and 403; " +
                        "these issuer-originated errors are separate from wallet authentication failures. Other issuer 4xx statuses are relayed in the same way. " +
                        "If the issuer returns invalid_nonce, request a fresh nonce, sign the proof collection again, " +
                        "and repeat this isolated fetch step."
                request { pathParameter<String>("walletId"); body<FetchCredentialRequest>() }
                response {
                    HttpStatusCode.OK to { body(anyOf(type<FetchCredentialResult>(), type<FetchCredentialsResult>())) }
                    HttpStatusCode.Conflict to { body<FetchCredentialsResult>() }
                    HttpStatusCode.MultiStatus to { body<FetchCredentialsResult>() }
                    HttpStatusCode.InternalServerError to { body<FetchCredentialsResult>() }
                    HttpStatusCode.UnprocessableEntity to {
                        description = "Issuance trust refused the issuer (reason ISSUER_NOT_TRUSTED); no credentials from this issuer response were stored"
                        body<IssuerTrustErrorResponse>()
                    }
                    HttpStatusCode.BadGateway to {
                        description = "Issuance trust could not judge the issuer (reason ISSUER_TRUST_UNAVAILABLE); no credentials from this issuer response were stored"
                        body<IssuerTrustErrorResponse>()
                    }
                    HttpStatusCode.BadRequest to {
                        description = "The issuer rejected the credential request; preserves its error code and error_description"
                        body<CredentialError>()
                    }
                    HttpStatusCode.Unauthorized to {
                        description = "Issuer rejected the issuance access token; the CredentialError body identifies the issuer error"
                        body<CredentialError>()
                    }
                    HttpStatusCode.Forbidden to {
                        description = "Issuer denied the credential request; the CredentialError body identifies the issuer error"
                        body<CredentialError>()
                    }
                }
            }) {
                val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                val req = call.receive<FetchCredentialRequest>()
                try {
                    call.respondFetchCredentialResult(WalletIssuanceHandler.fetchCredentials(wallet, req), req)
                } catch (error: CredentialEndpointException) {
                    call.respondCredentialEndpointError(error)
                } catch (error: IssuerNotTrustedException) {
                    call.respondIssuerNotTrusted(error)
                }
            }

            post("/reject", {
                summary = "Isolated: reject a fetched credential"
                description =
                    "Posts OpenID4VCI credential_deleted for a credential fetched with " +
                            "storeInWallet=false. Pass notificationId and accessToken from fetch-credential " +
                            "plus either notificationEndpoint or credentialIssuerBaseUrl to resolve it. " +
                            "Use a Bearer access token. Delivery is best-effort: a missing issuer " +
                            "notification_endpoint is a no-op and still returns 204."
                request { pathParameter<String>("walletId"); body<RejectIssuedCredentialRequest>() }
                response { HttpStatusCode.NoContent to {} }
            }) {
                call.resolveOrRespond(resolver, getAccountId) ?: return@post
                val req = call.receive<RejectIssuedCredentialRequest>()
                WalletIssuanceHandler.rejectIssuedCredential(req)
                call.respond(HttpStatusCode.NoContent)
            }

            // Auth-code grant isolated steps

            post("/authorization-url", {
                summary = "Auth-code grant: generate authorization redirect URL"
                description =
                    "Resolves the offer and builds the OAuth authorization URL. " +
                            "Authorizes the first offered configuration; useScope selects scope-based authorization. " +
                            "Use S256 PKCE and check the returned state, redirect and issuer before accepting the code. " +
                            "The response includes continuation data for later token and credential requests." +
                            " Set includeAuthorizationServerIssuer to true to receive the expected callback issuer and its presence requirement with the state."
                request {
                    pathParameter<String>("walletId")
                    body<GenerateAuthorizationUrlRequest> {
                        description = "Set useDpop=true to bind required PAR to the default wallet signing key when it supports an advertised DPoP algorithm."
                        example("Authorization with DPoP") { value = Wallet2RequestExamples.AUTHORIZE_DPOP }
                    }
                }
                response { HttpStatusCode.OK to { body<GenerateAuthorizationUrlResult>() } }
            }) {
                // Wallet-aware overload: PAR is a client-authenticated endpoint, so the
                // authorization request can only be pushed when a signing key is available.
                // The assembler goes with it because a pushed request authenticates the client
                // just as the token request does, and under HAIP attestation is the only
                // client authentication the authorization server accepts.
                val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                val req = call.receive<GenerateAuthorizationUrlRequest>()
                call.respond(
                    WalletIssuanceHandler.generateAuthorizationUrl(wallet, req, attestationAssembler)
                )
            }

            post("/authorization-url/batch", {
                summary = "Auth-code grant: authorize selected credential configurations"
                description =
                    "Resolves the offer and builds the OAuth authorization URL. " +
                            "Selects authorization_details or scopes automatically from issuer metadata. " +
                            "Use S256 PKCE and check the returned state, redirect and issuer before accepting the code. " +
                            "The response includes continuation data for later token and credential requests." +
                            " Set includeAuthorizationServerIssuer to true to receive the expected callback issuer and its presence requirement with the state."
                request { pathParameter<String>("walletId"); body<GenerateBatchAuthorizationUrlRequest> {
                    description = "Set useDpop=true to bind required PAR to the default wallet signing key when it supports an advertised DPoP algorithm."
                    example("Multiple configurations without an offer") { value = Wallet2RequestExamples.AUTHORIZE_WITHOUT_OFFER }
                    example("Multiple configurations with DPoP") { value = Wallet2RequestExamples.AUTHORIZE_WITHOUT_OFFER.copy(useDpop = true) }
                } }
                response { HttpStatusCode.OK to { body<GenerateBatchAuthorizationUrlResult>() } }
            }) {
                // Wallet-aware overload: PAR is a client-authenticated endpoint, so the
                // authorization request can only be pushed when a signing key is available.
                // The assembler goes with it because a pushed request authenticates the client
                // just as the token request does, and under HAIP attestation is the only
                // client authentication the authorization server accepts.
                val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                val req = call.receive<GenerateBatchAuthorizationUrlRequest>()
                call.respond(
                    WalletIssuanceHandler.generateBatchAuthorizationUrl(wallet, req, attestationAssembler)
                )
            }

            for (batch in listOf(false, true)) {
                post("/exchange-code${if (batch) "/batch" else ""}", {
                    summary = if (batch) "Batch: token and granted authorization details" else "Auth-code grant: exchange authorization code for access token"
                    description =
                        "Exchanges the authorization code for an access token. " +
                                "Use the required PKCE verifier, credential issuer, effective client ID and redirect URI from this wallet’s authorization-url launch. " +
                                "Once submitted, the launch is spent. After a static proof challenge, authorize again and use the new code, verifier and fresh proof. " +
                                "If attestation is configured and supported by the issuer, the wallet key is used " +
                                "to create token endpoint client authentication headers. " + MANUAL_TOKEN_ATTESTATION_DESCRIPTION +
                                " For a DPoP-bound code, send a fresh proof for the issuer's token endpoint in tokenRequestHeaders.DPoP, signed with the original wallet PAR key. Manual proofs require a matching wallet signing key. " +
                                "An issuer configured to require DPoP also requires a proof for unbound codes."
                    request {
                        pathParameter<String>("walletId")
                        body<ExchangeCodeRequest> {
                            example("Code exchange with a DPoP proof") { value = Wallet2RequestExamples.EXCHANGE_CODE_DPOP }
                        }
                    }
                    response {
                        HttpStatusCode.OK to { if (batch) body<RequestTokenDetailedResult>() else body<RequestTokenResult>() }
                        HttpStatusCode.BadRequest to { description = "Malformed manual attestation headers or token request rejected" }
                    }
                }) {
                    val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                    val req = call.receive<ExchangeCodeRequest>()
                    try {
                        if (batch) {
                            call.respond(WalletIssuanceHandler.exchangeCodeDetailed(wallet, req, attestationAssembler))
                        } else {
                            call.respond(WalletIssuanceHandler.exchangeCode(wallet, req, attestationAssembler))
                        }
                    } catch (e: WalletInstanceAttestationRequiredException) {
                        throw e.toStatusException()
                    } catch (e: TokenRequestException) {
                        throw e.toStatusException()
                    }
                }
            }

            get("/deferred", {
                summary = "List wallet-scoped deferred issuance handles"
                description = "Returns retained handles without polling. Opt in to status and issuer display metadata with includeDetails=true."
                request {
                    pathParameter<String>("walletId")
                    queryParameter<Boolean>("includeDetails") {
                        description = "Include presentation status and issuer display metadata; defaults to false for released-client compatibility."
                        required = false
                    }
                }
                response { HttpStatusCode.OK to { body<List<WalletIssuanceContinuation>>() } }
            }) {
                val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@get
                val continuations = wallet.issuanceSessions().listIssuanceContinuations()
                call.respond(if (call.request.queryParameters["includeDetails"] == "true") continuations else continuations.map {
                    // Preserve the released wire shape, including handles whose configuration is unknown.
                    it.copy(status = WalletIssuanceContinuationStatus.UNRESOLVED, displayMetadataJson = null)
                })
            }
            post("/deferred/{deferredCredentialId}", {
                summary = "Resume retained deferred issuance"
                description = "Uses the opaque handle returned by full issuance. Tokens and sender-key context remain in the wallet."
                request { pathParameter<String>("walletId"); pathParameter<String>("deferredCredentialId") }
                response { HttpStatusCode.OK to { body<WalletIssuanceOutcome>() } }
            }) {
                val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                val outcome = wallet.issuanceSessions().resumeDeferred(call.parameters["deferredCredentialId"]!!)
                call.respond<WalletIssuanceOutcome>(outcome)
            }
            post("/deferred", {
                summary = "Poll deferred credential endpoint"
                description =
                    "Released-field requests return credentialIds and deferredTransactionIds on success. " +
                            "proofRequired=true, non-default holderBindings, credentialIdentifier or DPoP context selects detailed progress. " +
                            "Legacy pending responses return HTTP 409 and local-save failures return HTTP 500 with complete progress. " +
                            "Polls the issuer's deferred credential endpoint for a previously " +
                            "deferred credential. Returns a pending transaction and retry interval when issuance is not ready. " +
                            "A partial local save returns storageOutcome and a retained handle with HTTP 207; resume the handle instead of polling the issuer again. " +
                            "Structured issuer 4xx errors retain their status and CredentialError body, including error and optional error_description. " +
                            "Issuer-originated 401 and 403 errors are separate from wallet authentication or permission failures. " +
                            "Other issuer 4xx statuses are relayed in the same way; malformed errors and issuer 5xx use the existing exception handling. " +
                            "Pass credentialIssuerBaseUrl (and optionally credentialConfigurationId) so " +
                            "issuer display metadata and labels are stored like the full receive path. " +
                            "When the response can contain an mdoc, keyId must identify the exact wallet " +
                            "key used for the original credential request."
                request { pathParameter<String>("walletId"); body<PollDeferredRequest>() }
                response {
                    HttpStatusCode.OK to { body(anyOf(type<ReceiveCredentialResult>(), type<PollDeferredResult>())) }
                    HttpStatusCode.Conflict to { body<PollDeferredResult>() }
                    HttpStatusCode.MultiStatus to { body<PollDeferredResult>() }
                    HttpStatusCode.InternalServerError to { body<PollDeferredResult>() }
                    HttpStatusCode.UnprocessableEntity to {
                        description = "Issuance trust refused the issuer (reason ISSUER_NOT_TRUSTED); no credentials from this issuer response were stored"
                        body<IssuerTrustErrorResponse>()
                    }
                    HttpStatusCode.BadGateway to {
                        description = "Issuance trust could not judge the issuer (reason ISSUER_TRUST_UNAVAILABLE); no credentials from this issuer response were stored"
                        body<IssuerTrustErrorResponse>()
                    }
                    HttpStatusCode.BadRequest to {
                        description = "The issuer rejected the deferred request (for example credential_request_denied or invalid_transaction_id); preserves its error code and optional error_description"
                        body<CredentialError>()
                    }
                    HttpStatusCode.Unauthorized to {
                        description = "Issuer rejected the issuance access token, with a CredentialError body. Wallet authentication failures also use 401 with their normal wallet error response."
                        body<CredentialError>()
                    }
                    HttpStatusCode.Forbidden to {
                        description = "Issuer denied the deferred request, with a CredentialError body. Wallet permission failures also use 403 with their normal wallet error response."
                        body<CredentialError>()
                    }
                    HttpStatusCode.TooManyRequests to {
                        description = "Issuer refused the poll, with its CredentialError body and optional error_description"
                        body<CredentialError>()
                    }
                }
            }) {
                val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                val req = call.receive<PollDeferredRequest>()
                try {
                    call.respondPollDeferredResult(WalletIssuanceHandler.pollDeferred(wallet, req), req)
                } catch (error: CredentialEndpointException) {
                    call.respondCredentialEndpointError(error)
                } catch (error: IssuerNotTrustedException) {
                    call.respondIssuerNotTrusted(error)
                }
            }
            post("/authorized", {
                summary = "Complete the authorization-code grant"
                description =
                    "Exchanges an authorization code for an access token, builds the proof of " +
                            "possession, fetches the credential(s) and stores them - the " +
                            "authorization-code counterpart of POST /credentials/receive. Pass the " +
                            "code from the redirect callback plus the codeVerifier and endpoints " +
                            "returned by /credentials/receive/authorization-url."
                request {
                    pathParameter<String>("walletId")
                    body<ReceiveAuthorizedCredentialRequest> {
                        description = "Completes issuance for one credential configuration using the wallet holder key. " +
                                "Set useDpop=true for a bound code or when the issuer requires DPoP. For PAR binding, also enable it at authorization and keep the PAR signing key."
                        example("Receive with DPoP") { value = Wallet2RequestExamples.RECEIVE_AUTHORIZED_DPOP }
                    }
                }
                response {
                    HttpStatusCode.OK to { body<ReceiveCredentialResult>() }
                    HttpStatusCode.Conflict to { body<ReceiveCredentialsResult>(); description = "Detailed deferred progress cannot fit the released transaction map; do not redeem the grant again" }
                    HttpStatusCode.UnprocessableEntity to { body<ReceiveCredentialsResult>() }
                    HttpStatusCode.BadGateway to { body<ReceiveCredentialsResult>() }
                    HttpStatusCode.InternalServerError to { body<ReceiveCredentialsResult>() }
                }
            }) {
                val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                val req = call.receive<ReceiveAuthorizedCredentialRequest>()
                try {
                    call.respondIssuanceResult(
                        WalletIssuanceHandler.receiveCredentialAuthCode(
                            wallet = wallet,
                            request = req,
                            attestationAssembler = attestationAssembler,
                        )
                    )
                } catch (e: CredentialReceiveException) {
                    call.respondIssuanceResult(e.result, legacy = true)
                } catch (e: WalletInstanceAttestationRequiredException) {
                    throw e.toStatusException()
                } catch (e: TokenRequestException) {
                    throw e.toStatusException()
                }
            }

            post("/authorized/batch", {
                summary = "Complete authorization for accepted credential selections"
                description =
                    "Exchanges an authorization code for an access token, builds the proof of " +
                            "possession, fetches the credential(s) and stores them - the " +
                            "authorization-code counterpart of POST /credentials/receive. Pass the " +
                            "code from the redirect callback plus the codeVerifier and endpoints " +
                            "returned by /credentials/receive/authorization-url/batch."
                request {
                    pathParameter<String>("walletId")
                    body<ReceiveAuthorizedCredentialsRequest> {
                        description = Wallet2RequestExamples.BATCH_DESCRIPTION +
                                " Set useDpop=true for a bound code or when the issuer requires DPoP. For PAR binding, also enable it at authorization and keep the PAR signing key."
                        example("Batch after authorization") { value = Wallet2RequestExamples.RECEIVE_AUTHORIZED_BATCH }
                        example("Batch receive with DPoP") { value = Wallet2RequestExamples.RECEIVE_AUTHORIZED_BATCH.copy(useDpop = true) }
                    }
                }
                response {
                    HttpStatusCode.OK to { body<ReceiveCredentialsResult>() }
                    HttpStatusCode.MultiStatus to { body<ReceiveCredentialsResult>(); description = "Partial progress or retained storageOutcome; resume its handle, do not redeem the grant again" }
                    HttpStatusCode.UnprocessableEntity to { body<ReceiveCredentialsResult>() }
                    HttpStatusCode.BadGateway to { body<ReceiveCredentialsResult>() }
                    HttpStatusCode.InternalServerError to { body<ReceiveCredentialsResult>() }
                }
            }) {
                val wallet = call.resolveOrRespond(resolver, getAccountId) ?: return@post
                val req = call.receive<ReceiveAuthorizedCredentialsRequest>()
                try {
                    call.respondIssuanceResult(
                        WalletIssuanceHandler.receiveCredentialsAuthCode(
                            wallet = wallet,
                            request = req,
                            attestationAssembler = attestationAssembler,
                        )
                    )
                } catch (e: WalletInstanceAttestationRequiredException) {
                    throw e.toStatusException()
                } catch (e: TokenRequestException) {
                    throw e.toStatusException()
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Named store management routes  (POST/GET /stores/keys|credentials|dids)
    // -------------------------------------------------------------------------

    internal fun Route.registerNamedStoreRoutes(resolver: WalletResolver) {

        route("/keys") {
            get("", {
                summary = "List named key store IDs"
                response { HttpStatusCode.OK to { body<List<String>>() } }
            }) {
                call.respond(resolver.listKeyStoreIds().toList())
            }
            post("/{storeId}", {
                summary = "Create a named key store"
                request { pathParameter<String>("storeId") }
                response {
                    HttpStatusCode.Created to { description = "Store created" }
                    HttpStatusCode.Conflict to { description = "Store with this ID already exists" }
                }
            }) {
                val storeId = call.parameters["storeId"]!!
                if (resolver.listKeyStoreIds().toList().contains(storeId)) {
                    return@post call.respond(HttpStatusCode.Conflict, "Key store '$storeId' already exists")
                }
                resolver.createKeyStore(storeId)
                call.respond(HttpStatusCode.Created, mapOf("storeId" to storeId))
            }
        }

        route("/credentials") {
            get("", {
                summary = "List named credential store IDs"
                response { HttpStatusCode.OK to { body<List<String>>() } }
            }) {
                call.respond(resolver.listCredentialStoreIds().toList())
            }
            post("/{storeId}", {
                summary = "Create a named credential store"
                request { pathParameter<String>("storeId") }
                response {
                    HttpStatusCode.Created to { description = "Store created" }
                    HttpStatusCode.Conflict to { description = "Store with this ID already exists" }
                }
            }) {
                val storeId = call.parameters["storeId"]!!
                if (resolver.listCredentialStoreIds().toList().contains(storeId)) {
                    return@post call.respond(HttpStatusCode.Conflict, "Credential store '$storeId' already exists")
                }
                resolver.createCredentialStore(storeId)
                call.respond(HttpStatusCode.Created, mapOf("storeId" to storeId))
            }
        }

        route("/dids") {
            get("", {
                summary = "List named DID store IDs"
                response { HttpStatusCode.OK to { body<List<String>>() } }
            }) {
                call.respond(resolver.listDidStoreIds().toList())
            }
            post("/{storeId}", {
                summary = "Create a named DID store"
                request { pathParameter<String>("storeId") }
                response {
                    HttpStatusCode.Created to { description = "Store created" }
                    HttpStatusCode.Conflict to { description = "Store with this ID already exists" }
                }
            }) {
                val storeId = call.parameters["storeId"]!!
                if (resolver.listDidStoreIds().toList().contains(storeId)) {
                    return@post call.respond(HttpStatusCode.Conflict, "DID store '$storeId' already exists")
                }
                resolver.createDidStore(storeId)
                call.respond(HttpStatusCode.Created, mapOf("storeId" to storeId))
            }
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private suspend fun statusScope(resolver: WalletResolver, wallet: Wallet) = WalletCredentialStatusRequests.Scope(
        resolver.walletStore, wallet.id,
        storeConfiguration = resolver.walletStore.loadDescriptor(wallet.id)?.credentialStoreIds.orEmpty(),
    )

    private suspend fun RoutingCall.resolveOrRespond(
        resolver: WalletResolver,
        getAccountId: (suspend RoutingCall.() -> String?)?
    ): Wallet? {
        val walletId = parameters["walletId"]
            ?: run { respond(HttpStatusCode.BadRequest, "Missing walletId path parameter"); return null }
        // Auth enforcement: if auth is enabled, verify the account owns this wallet
        if (getAccountId != null) {
            val accountId = getAccountId() ?: run {
                respond(HttpStatusCode.Unauthorized, "Authentication required")
                return null
            }
            val ownedIds = resolver.getWalletIdsForAccount(accountId) ?: emptyList()
            if (walletId !in ownedIds) {
                respond(HttpStatusCode.Forbidden, "Wallet '$walletId' does not belong to this account")
                return null
            }
        }
        return resolver.resolveWallet(walletId)
            ?: run { respond(HttpStatusCode.NotFound, "Wallet '$walletId' not found"); return null }
    }

    private suspend fun Wallet.toInfoResponse(resolver: WalletResolver) = WalletInfoResponse(
        walletId = id,
        keyStoreCount = keyStores.size,
        credentialStoreCount = credentialStores.size,
        hasDidStore = didStore != null,
        keyStoreIds = keyStores.mapNotNull { resolver.resolveStoreId(it) },
        credentialStoreIds = credentialStores.mapNotNull { resolver.resolveStoreId(it) },
        didStoreId = didStore?.let { resolver.resolveStoreId(it) },
        hasStaticKey = staticKey != null,
        hasStaticDid = staticDid != null,
        defaultKeyId = defaultKeyId,
        defaultDidId = defaultDidId,
    )
}
