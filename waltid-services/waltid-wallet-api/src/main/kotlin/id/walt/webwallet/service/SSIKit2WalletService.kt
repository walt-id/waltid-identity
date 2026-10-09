package id.walt.webwallet.service

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.util.Base64URL
import id.walt.commons.config.ConfigManager
import id.walt.commons.config.list.TransactionDataProfilesConfig
import id.walt.commons.featureflag.FeatureManager.whenFeature
import id.walt.commons.web.ConflictException
import id.walt.commons.web.UnsupportedMediaTypeException
import id.walt.commons.web.WebException
import id.walt.credentials.CredentialParser
import id.walt.credentials.formats.SdJwtCredential
import id.walt.crypto.keys.*
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.JsonUtils.toJsonObject
import id.walt.did.dids.DidService
import id.walt.did.dids.registrar.LocalRegistrar
import id.walt.did.dids.registrar.dids.DidCheqdCreateOptions
import id.walt.did.dids.registrar.dids.DidJwkCreateOptions
import id.walt.did.dids.registrar.dids.DidKeyCreateOptions
import id.walt.did.dids.registrar.dids.DidWebCreateOptions
import id.walt.did.dids.resolver.LocalResolver
import id.walt.did.utils.EnumUtils.enumValueIgnoreCase
import id.walt.oid4vc.data.CredentialFormat
import id.walt.oid4vc.data.CredentialOffer
import id.walt.oid4vc.data.ResponseMode
import id.walt.oid4vc.errors.AuthorizationError
import id.walt.oid4vc.providers.CredentialWalletConfig
import id.walt.oid4vc.providers.OpenIDClientConfig
import id.walt.oid4vc.requests.AuthorizationRequest
import id.walt.oid4vc.requests.CredentialOfferRequest
import id.walt.oid4vc.responses.AuthorizationErrorCode
import id.walt.oid4vc.responses.TokenResponse
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.openid4vp.clientidprefix.ClientIdError
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.webwallet.config.TrustedCAConfig
import id.walt.credentials.signatures.sdjwt.SdJwtSelectiveDisclosure
import id.walt.dcql.DcqlDisclosure
import id.walt.dcql.DcqlMatcher
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.webwallet.FeatureCatalog
import id.walt.webwallet.config.KeyGenerationDefaultsConfig
import id.walt.webwallet.config.RegistrationDefaultsConfig
import id.walt.webwallet.db.models.*
import id.walt.webwallet.service.category.CategoryService
import id.walt.webwallet.service.credentials.CredentialFilterObject
import id.walt.webwallet.service.credentials.CredentialsService
import id.walt.webwallet.service.dids.DidsService
import id.walt.webwallet.service.dto.LinkedWalletDataTransferObject
import id.walt.webwallet.service.dto.WalletDataTransferObject
import id.walt.webwallet.service.events.EventDataNotAvailable
import id.walt.webwallet.service.events.EventService
import id.walt.webwallet.service.events.EventType
import id.walt.webwallet.service.exchange.IssuanceService
import id.walt.webwallet.service.exchange.OpenId4VpPresentationService
import id.walt.webwallet.service.keys.KeysService
import id.walt.webwallet.service.keys.SingleKeyResponse
import id.walt.webwallet.service.oidc4vc.TestCredentialWallet
import id.walt.webwallet.service.oidc4vc.VPresentationSession
import id.walt.webwallet.service.report.ReportRequestParameter
import id.walt.webwallet.service.report.ReportService
import id.walt.webwallet.service.settings.SettingsService
import id.walt.webwallet.service.settings.WalletSetting
import id.walt.webwallet.usecase.event.EventLogUseCase
import id.walt.webwallet.utils.StringUtils.couldBeJsonObject
import id.walt.webwallet.utils.StringUtils.parseAsJsonObject
import id.walt.webwallet.web.controllers.exchange.PresentationRequestParameter
import id.walt.webwallet.web.parameter.CredentialRequestParameter
import id.walt.verifier.openid.models.authorization.AuthorizationRequest as OpenId4VpAuthorizationRequest
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import io.klogging.Klogging
import io.ktor.client.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.plugins.*
import io.ktor.util.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.net.URI
import java.util.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaInstant
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

class SSIKit2WalletService(
    tenant: String,
    accountId: Uuid,
    walletId: Uuid,
    private val categoryService: CategoryService,
    private val settingsService: SettingsService,
    private val eventUseCase: EventLogUseCase,
    private val http: HttpClient,
) : WalletService(tenant, accountId, walletId), Klogging {
    private val credentialService = CredentialsService()
    private val eventService = EventService()
    private val credentialReportsService = ReportService.Credentials(credentialService, eventService)
    private val openId4VpPresentationService = OpenId4VpPresentationService(
        credentialService,
        clientIdTrustConfiguration = clientIdTrustConfiguration,
    )

    companion object {
        val defaultGenerationConfig by lazy { ConfigManager.getConfig<RegistrationDefaultsConfig>() }

        // PTRID-753: OpenId4VpPresentationService defaults to ClientIdTrustConfiguration(x509TrustAnchors = null),
        // which fails every x509_san_dns Verifier with MissingX509TrustAnchors regardless of the "trusted-ca"
        // feature/config -- nothing in this codebase wires TrustedCAConfig into it (X5CAccountStrategy is the
        // only other TrustedCAConfig consumer, and that's an unrelated account-login strategy). Falls back to
        // the same empty default when "trusted-ca" isn't enabled/configured, so this is a no-op for any
        // deployment that doesn't need x509_san_dns.
        private val clientIdTrustConfiguration by lazy {
            runCatching { ConfigManager.getConfig<TrustedCAConfig>() }
                .getOrNull()
                ?.takeIf { it.certificates.isNotEmpty() }
                ?.let { config ->
                    ClientIdTrustConfiguration(
                        x509TrustAnchors = InMemoryTrustStore(
                            config.certificates.map { X509CertificateUtil.Default.parseCertificatePem(it) }
                        )
                    )
                }
                ?: ClientIdTrustConfiguration()
        }

        init {
            runBlocking {
                DidService.apply {
                    registerResolver(LocalResolver())
                    updateResolversForMethods()
                    registerRegistrar(LocalRegistrar())
                    updateRegistrarsForMethods()
                }
            }
        }

        val testCIClientConfig = OpenIDClientConfig("test-client", null, redirectUri = "http://blank")

        fun getCredentialWallet(account: Uuid, wallet: Uuid, did: String): TestCredentialWallet =
            transaction {
                AccountWalletMappings.selectAll()
                    .andWhere { AccountWalletMappings.accountId eq account }
                    .andWhere { AccountWalletMappings.wallet eq wallet.toJavaUuid() }
                    .map { row ->
                        TestCredentialWallet(
                            row[AccountWalletMappings.accountId],
                            row[AccountWalletMappings.wallet].value.toKotlinUuid(),
                            CredentialWalletConfig("http://blank"),
                            did
                        )
                    }.first()
            }
    }

    override fun listCredentials(filter: CredentialFilterObject): List<WalletCredential> =
        credentialService.list(walletId, filter)

    override suspend fun listRawCredentials(): List<String> =
        credentialService.list(walletId, CredentialFilterObject.default).map {
            it.document
        }

    override suspend fun importCredential(credential: String, associatedDid: String): WalletCredential {
        val isSdJwt = credential.contains("~")
       
        val (jwtPart, disclosuresList) = if (isSdJwt) {
            val parts = credential.split("~")
            val jwt = parts.first()
            val disclosures = parts.drop(1).filter { it.isNotEmpty() && !it.startsWith("ey") }
            jwt to disclosures
        } else {
            credential to emptyList()
        }

        // Validate JWT format (must have 3 dot-separated segments)
        if (jwtPart.split('.').size != 3) {
            throw BadRequestException("Invalid JWT format: must contain 3 segments")
        }

        val jws = runCatching { JWSObject.parse(jwtPart) }
            .getOrElse { throw BadRequestException("Invalid JWT: ${it.message}") }

        val payloadJson = runCatching {
            Json.parseToJsonElement(jws.payload.toString()).jsonObject
        }.getOrElse { throw BadRequestException("JWT payload is not valid JSON") }

      
        val vc = payloadJson["vc"]?.jsonObject ?: payloadJson

        
        val headerTyp = jws.header?.type?.toString()?.lowercase()
        val credentialFormat = when {
            isSdJwt || headerTyp == "vc+sd-jwt" || headerTyp == "dc+sd-jwt" -> CredentialFormat.sd_jwt_vc
            headerTyp == "jwt" || headerTyp == null -> CredentialFormat.jwt_vc_json
            else -> CredentialFormat.jwt_vc_json
        }

        if (credentialFormat == CredentialFormat.jwt_vc_json) {
            val hasCredentialSubject = vc["credentialSubject"] != null
            val hasType = vc["type"] != null
            if (!(hasCredentialSubject && hasType)) {
                throw BadRequestException("JWT VC payload must contain vc.credentialSubject and vc.type (or top-level).")
            }
        } else if (credentialFormat == CredentialFormat.sd_jwt_vc) {
            val hasVct = payloadJson["vct"] != null
            val hasSdClaims = payloadJson["_sd"] != null || payloadJson["_sd_alg"] != null
            if (!hasVct && !hasSdClaims) {
                val hasCredentialSubject = vc["credentialSubject"] != null
                val hasType = vc["type"] != null
                if (!(hasCredentialSubject && hasType)) {
                    throw BadRequestException("SD-JWT VC payload must contain vct claim or _sd claims, or W3C VC structure.")
                }
            }
        }

        val candidateId = payloadJson["jti"]?.jsonPrimitive?.content
            ?: vc["id"]?.jsonPrimitive?.content
            ?: computeHash(credential)

        if (credentialService.get(walletId, candidateId) != null) {
            throw ConflictException("Credential with id: $candidateId already exists in this wallet")
        }
        
        DidsService.get(walletId, associatedDid)
            ?: throw NotFoundException("Associated DID not found in this wallet: $associatedDid")
        
        val subjectId = when (val cs = vc["credentialSubject"]) {
            is JsonObject -> cs["id"]?.jsonPrimitive?.content
            is JsonArray -> cs.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.content
            else -> null
        }
        val subClaim = payloadJson["sub"]?.jsonPrimitive?.content

        val effectiveSubject = subjectId ?: subClaim

        if (effectiveSubject != null && effectiveSubject != associatedDid) {
            throw BadRequestException(
                "DID mismatch: credential subject '$effectiveSubject' does not match associated DID '$associatedDid'. " +
                "The credential must be bound to a DID owned by this wallet."
            )
        }

        payloadJson["nbf"]?.jsonPrimitive?.longOrNull?.let { nbf ->
            if (nbf > System.currentTimeMillis() / 1000) {
                throw BadRequestException("Credential not yet valid (nbf=$nbf)")
            }
        }
        payloadJson["exp"]?.jsonPrimitive?.longOrNull?.let { exp ->
            if (exp < System.currentTimeMillis() / 1000) {
                throw BadRequestException("Credential expired (exp=$exp)")
            }
        }

        runCatching {
            val issuer = payloadJson["iss"]?.jsonPrimitive?.content
            if (issuer != null && issuer.startsWith("did:")) {
                val key = DidService.resolveToKey(issuer).getOrNull()
                    ?: throw BadRequestException("Cannot resolve issuer DID to a key: $issuer")

                val verifyResult = key.verifyJws(jwtPart)

                if (verifyResult.isSuccess) {
                    logger.info { "Issuer DID verified: $issuer" }
                } else {
                    logger.warn { "Signature verification failed for issuer DID $issuer: ${verifyResult.exceptionOrNull()?.message}" }
                    throw BadRequestException("Signature verification failed for issuer DID $issuer: ${verifyResult.exceptionOrNull()?.message}")
                }
            } else {
                throw BadRequestException("Issuer (iss) claim missing or not a DID: $issuer")
            }
        }.onFailure {
            logger.warn(it) { "Signature verification attempt failed: ${it.message}" }
            throw it
        }

        val disclosuresString = if (disclosuresList.isNotEmpty()) {
            disclosuresList.joinToString("~")
        } else {
            null
        }

        val walletCredential = WalletCredential(
            wallet = walletId,
            id = candidateId,
            document = jwtPart,
            disclosures = disclosuresString,
            addedOn = Clock.System.now(),
            manifest = null,
            deletedOn = null,
            pending = false,
            format = credentialFormat,
        )

        credentialService.add(walletId, walletCredential)
        return walletCredential
    }

    private fun computeHash(data: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val digest = md.digest(data.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    override suspend fun deleteCredential(id: String, permanent: Boolean) = let {
        credentialService.get(walletId, id)?.run {
            eventUseCase.log(
                action = EventType.Credential.Delete,
                originator = "wallet",
                tenant = tenant,
                accountId = accountId,
                walletId = walletId,
                data = eventUseCase.credentialEventData(this),
                credentialId = this.id
            )
        }
        credentialService.delete(walletId, id, permanent)
    }

    override suspend fun restoreCredential(id: String): WalletCredential =
        credentialService.restore(walletId, id) ?: throw NotFoundException("Credential with id $id not found")

    override suspend fun getCredential(credentialId: String): WalletCredential =
        credentialService.get(walletId, credentialId)
            ?: throw NotFoundException("WalletCredential not found for credentialId: $credentialId")

    override suspend fun attachCategory(credentialId: String, categories: List<String>): Boolean =
        credentialService.categoryService.add(
            wallet = walletId, credentialId = credentialId, category = categories.toTypedArray()
        ) == categories.size

    override suspend fun detachCategory(credentialId: String, categories: List<String>): Boolean =
        credentialService.categoryService.delete(walletId, credentialId, *categories.toTypedArray()) > 0

    override suspend fun renameCategory(oldName: String, newName: String): Boolean =
        categoryService.rename(walletId, oldName, newName) > 0

    override suspend fun acceptCredential(parameter: CredentialRequestParameter): Boolean =
        credentialService.get(walletId, parameter.credentialId)?.takeIf { it.deletedOn == null }?.let {
            credentialService.setPending(walletId, parameter.credentialId, false) > 0
        } ?: throw NotFoundException("Credential not found: ${parameter.credentialId}")

    override suspend fun rejectCredential(parameter: CredentialRequestParameter): Boolean =
        credentialService.delete(walletId, parameter.credentialId, true)

    /* SIOP */
    @Serializable
    data class PresentationResponse(
        val vp_token: String,
        val presentation_submission: String,
        val id_token: String?,
        val state: String?,
        val fulfilled: Boolean,
        val rp_response: String?,
    )

    @Serializable
    data class SIOPv2Response(
        val vp_token: String,
        val presentation_submission: String,
        val id_token: String?,
        val state: String?,
    )

    data class PresentationError(override val message: String, val redirectUri: String?) :
        IllegalArgumentException(message)


    /**
     * @return redirect uri
     */
    override suspend fun usePresentationRequest(parameter: PresentationRequestParameter): Result<String?> {
        val resolvedV1 = resolveOpenId4VpAuthorizationRequest(parameter.request)
        if (resolvedV1 != null) {
            return useOpenId4VpPresentationRequest(parameter, resolvedV1)
        }

        val credentialWallet = getCredentialWallet(accountId, walletId, parameter.did)

        val authorizationRequest =
            AuthorizationRequest.fromHttpParametersAuto(
                parseQueryString(Url(parameter.request).encodedQuery).toMap()
            )
        logger.debug { "Authorization Request $authorizationRequest" }

        logger.debug { "Using presentation request, selected credentials: ${parameter.selectedCredentials}" }

        val presentationSession =
            credentialWallet.initializeAuthorization(
                authorizationRequest = authorizationRequest,
                expiresIn = 60.seconds,
                selectedCredentials = parameter.selectedCredentials.toSet()
            )
        logger.debug { "Initialized authorization (VPPresentationSession): $presentationSession" }

        logger.debug { "Resolved presentation definition: ${presentationSession.authorizationRequest!!.presentationDefinition!!.toJSONString()}" }

        SessionAttributes.HACK_outsideMappedSelectedCredentialsPerSession[
            presentationSession.authorizationRequest!!.state + presentationSession.authorizationRequest.presentationDefinition?.id
        ] =
            parameter.selectedCredentials

        if (parameter.disclosures != null) {
            SessionAttributes.HACK_outsideMappedSelectedDisclosuresPerSession[
                presentationSession.authorizationRequest.state + presentationSession.authorizationRequest.presentationDefinition?.id
            ] =
                parameter.disclosures
        }

        val tokenResponse =
            credentialWallet.processImplicitFlowAuthorization(presentationSession.authorizationRequest)

        if (tokenResponse.vpToken!!.jsonPrimitive.content.contains("~"))
            require(tokenResponse.vpToken!!.jsonPrimitive.content.last() != '~') {
                "SD-JWT VC Presentations with Key Binding must not end with '~'"
            }

        val submitFormParams = getFormParameters(
            authorizationRequest = presentationSession.authorizationRequest,
            tokenResponse = tokenResponse,
            presentationSession = presentationSession
        )

        val resp = this.http.submitForm(
            url = presentationSession.authorizationRequest.responseUri
                ?: presentationSession.authorizationRequest.redirectUri
                ?: throw AuthorizationError(
                    authorizationRequest = presentationSession.authorizationRequest,
                    errorCode = AuthorizationErrorCode.invalid_request,
                    message = "No response_uri or redirect_uri found on authorization request"
                ),
            formParameters = parameters {
                submitFormParams.forEach { entry ->
                    entry.value.forEach { append(entry.key, it) }
                }
            }
        )

        val httpResponseBody = runCatching { resp.bodyAsText() }.getOrNull()

        val isResponseRedirectUrl = httpResponseBody != null && httpResponseBody.take(10).lowercase().let {
            @Suppress("HttpUrlsUsage")
            it.startsWith("http://") || it.startsWith("https://")
        }
        logger.debug { "HTTP Response: $resp, body: $httpResponseBody" }

        var redirectFromBody: String? = null
        var errorUriFromBody: String? = null
        if (httpResponseBody != null && httpResponseBody.couldBeJsonObject()) {
            val bodyJson = httpResponseBody.parseAsJsonObject().getOrNull()
            val bodyRedirect = bodyJson?.get("redirect_uri")?.jsonPrimitive?.contentOrNull
            val bodyError = bodyJson?.get("error_uri")?.jsonPrimitive?.contentOrNull
            @Suppress("HttpUrlsUsage")
            if (bodyRedirect != null && bodyRedirect.isUrl()) {
                redirectFromBody = bodyRedirect
            }
            @Suppress("HttpUrlsUsage")
            if (bodyError != null && bodyError.isUrl()) {
                errorUriFromBody = bodyError
            }
        } else if (isResponseRedirectUrl) {
            redirectFromBody = httpResponseBody
        }

        if (redirectFromBody != null) {
            return Result.success(redirectFromBody)
        }
        if (errorUriFromBody != null) {
            return Result.failure(
                PresentationError(
                    message = "Presentation failed - redirecting to error page",
                    redirectUri = errorUriFromBody
                )
            )
        }

        parameter.selectedCredentials.forEach {
            credentialService.get(walletId, it)?.run {
                eventUseCase.log(
                    action = EventType.Credential.Present,
                    originator = presentationSession.authorizationRequest.clientMetadata?.clientName
                        ?: EventDataNotAvailable,
                    tenant = tenant,
                    accountId = accountId,
                    walletId = walletId,
                    data = eventUseCase.credentialEventData(
                        credential = this,
                        subject = eventUseCase.subjectData(this),
                        organization = eventUseCase.verifierData(authorizationRequest),
                        type = null
                    ),
                    credentialId = this.id,
                    note = parameter.note,
                )
            }
        }

        val isRedirect = resp.status.value == 302
        val isErrorInLocationHeader = resp.headers["location"].toString().contains("error")
        val isSuccess = resp.status.isSuccess()

        if ((isRedirect && !isErrorInLocationHeader) || isSuccess) {
            return Result.success(null)
        }

        logger.debug { "Presentation failed, return = $httpResponseBody" }
        return Result.failure(
            exception = PresentationError(
                message =
                    httpResponseBody?.let {
                        if (it.couldBeJsonObject()) it.parseAsJsonObject().getOrNull()
                            ?.get("message")?.jsonPrimitive?.content
                            ?: "Presentation failed"
                        else it
                    } ?: "Presentation failed",
                redirectUri = ""
            )
        )
    }

    fun String.isUrl() = runCatching {
        val url = URI.create(this).toURL()
        url.protocol in listOf("http", "https") && url.host.isNotEmpty()
    }.getOrDefault(false)

    override suspend fun resolvePresentationRequest(request: String): String {
        val resolvedV1 = resolveOpenId4VpAuthorizationRequest(request)
        if (resolvedV1 != null) {
            return openId4VpPresentationService.buildWalletPresentationRequest(
                request = request,
                resolvedRequest = resolvedV1,
            ).toString()
        }

        val credentialWallet = getCredentialWallet(accountId, walletId, "did:test:test")
        return Url(request)
            .protocolWithAuthority
            .plus("?")
            .plus(credentialWallet.parsePresentationRequest(request).toHttpQueryString())
    }

    override suspend fun matchCredentialsForPresentationRequest(request: String): List<WalletCredential> =
        openId4VpPresentationService.matchCredentialsForPresentationRequest(walletId, request)

    suspend fun useOfferRequest(
        offer: String, did: String, requireUserInput: Boolean,
    ): List<WalletCredential> {
        val addableCredentials =
            IssuanceService.useOfferRequest(
                offer,
                getCredentialWallet(accountId, walletId, did),
                testCIClientConfig.clientID
            ).map {
                WalletCredential(
                    wallet = walletId,
                    id = it.id,
                    document = it.document,
                    disclosures = it.disclosures,
                    addedOn = Clock.System.now(),
                    manifest = it.manifest,
                    deletedOn = null,
                    pending = requireUserInput,
                    format = it.format
                ).also { credential ->
                    eventUseCase.log(
                        action = EventType.Credential.Receive,
                        originator = "", //parsedOfferReq.credentialOffer!!.credentialIssuer,
                        tenant = tenant,
                        accountId = accountId,
                        walletId = walletId,
                        data = eventUseCase.credentialEventData(credential = credential, type = it.type),
                        credentialId = credential.id,
                    )
                }
            }
        credentialService.add(
            wallet = walletId, credentials = addableCredentials.toTypedArray()
        )
        return addableCredentials
    }

    override suspend fun resolveVct(vct: String) = IssuanceService.resolveVct(vct)

    override suspend fun resolveCredentialOffer(
        offerRequest: CredentialOfferRequest,
    ): CredentialOffer {
        return getCredentialWallet(accountId, walletId, "did:test:test").resolveCredentialOffer(offerRequest)
    }

    /* DIDs */

    override suspend fun createDid(method: String, args: Map<String, JsonPrimitive>): String {
        val keyId = args["keyId"]?.content?.takeIf { it.isNotEmpty() } ?: generateKey(
            ({ defaultGenerationConfig.defaultKeyConfig } whenFeature FeatureCatalog.registrationDefaultsFeature)
                ?: throw IllegalArgumentException("No valid keyId provided and no default key available."))
        val key = getKey(keyId)
        val result = DidService.registerDefaultDidMethodByKey(method, key, args)

        DidsService.add(
            wallet = walletId,
            did = result.did,
            document = result.didDocument.toString(),
            alias = args["alias"]?.content,
            keyId = keyId
        )
        eventUseCase.log(
            action = EventType.Did.Create,
            originator = "wallet",
            tenant = tenant,
            accountId = accountId,
            walletId = walletId,
            data = eventUseCase.didEventData(result.did, result.didDocument)
        )
        return result.did
    }

    override suspend fun listDids() = DidsService.list(walletId)

    override suspend fun importDid(did: String, key: Any?, alias: String?): String {
        if (!did.startsWith("did:")) throw BadRequestException("Invalid DID: must start with 'did:'")
        val method = did.substringAfter("did:").substringBefore(":")
        val supported = setOf("key", "web", "jwk", "cheqd")
        if (method !in supported) throw BadRequestException("Unsupported DID method: did:$method")

        val didDoc = DidService.resolve(did).getOrElse { ex ->
            throw BadRequestException("Failed to resolve DID: ${ex.message}")
        }

        val provided = key ?: throw BadRequestException("key is required (PEM or JWK)")

        val providedKeyString = when (provided) {
            is JsonObject -> provided.toString()
            is String -> provided
            else -> throw BadRequestException("Unsupported key type , must be string (PEM/JWK JSON) or object (JWK)")
        }
        val providedKey = runCatching {
            val type = getKeyType(providedKeyString)
            when (type) {
                "pem" -> JWKKey.importPEM(providedKeyString).getOrThrow()
                "jwk" -> JWKKey.importJWK(providedKeyString).getOrThrow()
                else -> throw UnsupportedMediaTypeException("Unknown key type: $type")
            }
        }.getOrElse { throw BadRequestException("Failed to parse provided key: ${it.message}", it) }
        val providedPublicJwk = providedKey.getPublicKey().exportJWKObject()

        val vm = didDoc["verificationMethod"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw BadRequestException("DID document missing verificationMethod")
        val didDocPubJwk = vm["publicKeyJwk"]?.jsonObject
            ?: throw BadRequestException("DID document missing publicKeyJwk for method did:$method")

        fun jwkComparable(j: JsonObject): Map<String, String> {
            val kty = j["kty"]?.jsonPrimitive?.content
            return when (kty) {
                "OKP" -> mapOf(
                    "kty" to kty,
                    "crv" to (j["crv"]?.jsonPrimitive?.content ?: ""),
                    "x" to (j["x"]?.jsonPrimitive?.content ?: "")
                )

                "EC" -> mapOf(
                    "kty" to kty,
                    "crv" to (j["crv"]?.jsonPrimitive?.content ?: ""),
                    "x" to (j["x"]?.jsonPrimitive?.content ?: ""),
                    "y" to (j["y"]?.jsonPrimitive?.content ?: "")
                )

                "RSA" -> mapOf(
                    "kty" to kty,
                    "n" to (j["n"]?.jsonPrimitive?.content ?: ""),
                    "e" to (j["e"]?.jsonPrimitive?.content ?: "")
                )

                else -> j.mapValues { it.value.jsonPrimitive.contentOrNull ?: it.value.toString() }
            }
        }

        val match = jwkComparable(providedPublicJwk) == jwkComparable(didDocPubJwk)
        if (!match) {
            throw BadRequestException("Provided private key does not match DID's key")
        }

        val keyId: String = try {
            importKey(providedKeyString, alias)
        } catch (e: ConflictException) {
            val candidateKid = runCatching {
                if (providedKeyString.trim().startsWith("{"))
                    Json.parseToJsonElement(providedKeyString).jsonObject["kid"]?.jsonPrimitive?.content
                else null
            }.getOrNull()
            candidateKid ?: throw e
        }

        try {
            DidsService.add(wallet = walletId, did = did, document = didDoc.toString(), keyId = keyId, alias = alias)
        } catch (e: ConflictException) {
            throw ConflictException("DID already exists")
        }

        eventUseCase.log(
            action = EventType.Did.Import,
            originator = "wallet",
            tenant = tenant,
            accountId = accountId,
            walletId = walletId,
            data = eventUseCase.didEventData(did, didDoc.toString())
        )

        return did
    }

    override suspend fun loadDid(did: String): JsonObject =
        DidsService.get(walletId, did)?.let { Json.parseToJsonElement(it.document).jsonObject }
            ?: throw NotFoundException("The DID ($did) could not be found for Wallet ID: $walletId")

    override suspend fun deleteDid(did: String): Boolean {
        DidsService.get(walletId, did).also {
            eventUseCase.log(
                action = EventType.Did.Delete,
                originator = "wallet",
                tenant = tenant,
                accountId = accountId,
                walletId = walletId,
                data = eventUseCase.didEventData(
                    did = it?.did ?: did, document = it?.document ?: EventDataNotAvailable
                ),
            )
        }
        return DidsService.delete(walletId, did)
    }

    override suspend fun setDefault(did: String) = DidsService.makeDidDefault(walletId, did)

    /* Keys */

    private suspend fun getKey(keyId: String) = KeysService.get(walletId, keyId)?.let {
        KeyManager.resolveSerializedKey(it.document)
    } ?: throw NotFoundException("Key not found: $keyId")

    private suspend fun findKey(alias: String): Key? {

        val resolveSerializedKey: suspend (String) -> Key? = { kid ->
            KeysService.get(walletId, kid)?.let {
                KeyManager.resolveSerializedKey(it.document)
            }
        }

        val resolveSerializedKeyFromDid: suspend (WalletDid) -> Key? = { did ->
            DidService.resolveToKey(did.did).getOrNull()?.let { k ->
                resolveSerializedKey(k.getKeyId())
            }
        }

        // Try to resolve alias as keyId
        resolveSerializedKey(alias)?.let {
            logger.info { "Found key by kid: $alias" }
            return it
        }

        // Try to resolve alias as did
        val match = DidsService.list(walletId).firstOrNull { it.did == alias }
        match?.let {
            logger.info { "Found key by did: $alias" }
            return resolveSerializedKeyFromDid(it)
        }

        // Try to resolve alias as verificationMethod.id
        DidsService.list(walletId).firstNotNullOfOrNull { did ->
            val doc = Json.parseToJsonElement(did.document).jsonObject
            val methods = doc["verificationMethod"]?.jsonArray.orEmpty()
            val match = methods.firstOrNull { it.jsonObject["id"]?.jsonPrimitive?.content == alias }
            match?.let {
                logger.info { "Found key by verificationMethod: $alias" }
                return resolveSerializedKeyFromDid(did)
            }
        }
        return null
    }

    suspend fun getKeyByDid(did: String): Key =
        DidService.resolveToKey(did)
            .fold(onSuccess = { getKey(it.getKeyId()) }, onFailure = { throw it })

    override suspend fun exportKey(alias: String, format: String, private: Boolean): String = let {
        runCatching {
            getKey(alias).also {
                eventUseCase.log(
                    action = EventType.Key.Export,
                    originator = "wallet",
                    tenant = tenant,
                    accountId = accountId,
                    walletId = walletId,
                    data = eventUseCase.keyEventData(it, EventDataNotAvailable)
                )
            }
        }
            .fold(
                onSuccess = {
                    when (format.lowercase()) {
                        "jwk" -> if (private) it.exportJWK() else it.getPublicKey().exportJWK()
                        "pem" -> if (private) it.exportPEM() else it.getPublicKey().exportPEM()
                        else -> throw IllegalArgumentException("Unknown format: $format")
                    }
                },
                onFailure = { throw it })
    }

    override suspend fun loadKey(alias: String): JsonObject = getKey(alias).exportJWKObject()
    override suspend fun getKeyMeta(alias: String): JsonObject =
        Json.encodeToJsonElement(getKey(alias).getMeta()).jsonObject

    override suspend fun listKeys(): List<SingleKeyResponse> =
        KeysService.list(walletId).map {
            val key = KeyManager.resolveSerializedKey(it.document)

            SingleKeyResponse(
                keyId = SingleKeyResponse.KeyId(it.keyId),
                algorithm = key.keyType.name,
                cryptoProvider = key.toString(),
                keyPair = JsonObject(emptyMap()),
                keysetHandle = JsonNull,
                name = it.name
            )
        }

    override suspend fun generateKey(request: KeyGenerationRequest): String = let {
        if (request.config == null) {
            ConfigManager.getConfig<KeyGenerationDefaultsConfig>().getConfigForBackend(request.backend)?.let {
                request.config = it
            }
        }

        KeyManager.createKey(request)
            .also {
                logger.trace { "Generated key: $it" }
                KeysService.add(walletId, it.getKeyId(), KeySerialization.serializeKey(it), request.name)
                eventUseCase.log(
                    action = EventType.Key.Create,
                    originator = "wallet",
                    tenant = tenant,
                    accountId = accountId,
                    walletId = walletId,
                    data = eventUseCase.keyEventData(it, "jwk")
                )
            }.getKeyId()
    }

    private fun getKeyType(jwkOrPem: String): String {
        return when {
            jwkOrPem.trim().startsWith("{") -> "jwk"
            jwkOrPem.trim().startsWith("-----BEGIN ") -> "pem"
            else -> throw UnsupportedMediaTypeException("Unknown key format")
        }
    }


    override suspend fun importKey(jwkOrPem: String, alias: String?): String {
        return runCatching {
            val keyType = getKeyType(jwkOrPem)
            val key = when (keyType) {
                "pem" -> JWKKey.importPEM(jwkOrPem)
                "jwk" -> JWKKey.importJWK(jwkOrPem)
                else -> throw UnsupportedMediaTypeException("Unknown key type: $keyType")
            }.getOrThrow()

            val keyId = key.getKeyId()

            if (KeysService.exists(walletId, keyId)) {
                throw ConflictException("Key with ID $keyId already exists in the database")
            }

            runBlocking {
                eventUseCase.log(
                    action = EventType.Key.Import,
                    originator = "wallet",
                    tenant = tenant,
                    accountId = accountId,
                    walletId = walletId,
                    data = eventUseCase.keyEventData(key, EventDataNotAvailable)
                )
            }

            KeysService.add(walletId, keyId, KeySerialization.serializeKey(key), alias)
            keyId
        }.getOrElse { throwable ->
            when (throwable) {
                is IllegalArgumentException -> throw throwable
                is UnsupportedMediaTypeException -> throw throwable
                is ConflictException -> throw throwable
                is IllegalStateException -> throw throwable
                else -> throw BadRequestException("Unexpected error occurred: ${throwable.message}", throwable)
            }
        }
    }

    override suspend fun deleteKey(alias: String): Boolean =
        performKeyDelete(alias = alias, isTotalDelete = true).getOrThrow().first


    override suspend fun removeKey(alias: String): Boolean =
        performKeyDelete(alias = alias, isTotalDelete = false).getOrThrow().first


    private suspend fun performKeyDelete(alias: String, isTotalDelete: Boolean) = runCatching {
        val key = getKey(alias)

        val canDeleteFromStorage = isTotalDelete && key.deleteKey() || !isTotalDelete
        val operationSucceeded = canDeleteFromStorage && KeysService.delete(walletId, alias)

        if (isTotalDelete && !operationSucceeded) throw WebException(
            HttpStatusCode.BadRequest.value,
            "Failed to delete remote key : $alias"
        )
        Pair(operationSucceeded, key)
    }.onSuccess { result ->
        val (operationSucceeded, key) = result
        if (operationSucceeded) {
            eventUseCase.log(
                action = (if (isTotalDelete) EventType.Key.Delete else EventType.Key.Remove),
                originator = "wallet",
                tenant = tenant,
                accountId = accountId,
                walletId = walletId,
                data = eventUseCase.keyEventData(
                    id = alias,
                    algorithm = key.keyType.name,
                    kmsType = EventDataNotAvailable
                )
            )
        } else {
            logger.warn { "Key delete operation not performed for alias: $alias" }
            throw WebException(HttpStatusCode.BadRequest.value, "Failed to delete key: $alias")
        }
    }.onFailure {
        val errorMessage = "Failed to delete key: ${it.message}"
        logger.error(it) { errorMessage }
        throw WebException(HttpStatusCode.BadRequest.value, errorMessage)
    }

    override suspend fun sign(alias: String, data: JsonElement): String {
        val key = findKey(alias) ?: throw NotFoundException("Key not found: $alias")

        // Check whether the given data is a partially initialized Flattened JWS+Json object
        // https://datatracker.ietf.org/doc/html/rfc7515#section-7.2.2
        val jwsObj = (data as? JsonObject)
            ?.takeIf { it.keys == setOf("protected", "payload") }
            ?.let {
                val headerB64 = it["protected"]?.jsonPrimitive?.content
                val payloadB64 = it["payload"]?.jsonPrimitive?.content
                if (!headerB64.isNullOrBlank() && !payloadB64.isNullOrBlank()) {
                    val header = JWSHeader.parse(Base64URL.from(headerB64))
                    JWSObject(header, Payload(Base64.getUrlDecoder().decode(payloadB64)))
                } else null
            }

        // For JWS+Json we take the header as given and add 'kid' when needed
        //
        val signature = if (jwsObj != null) {
            // Proof JWT headers must contain either jwk or kid
            var headers = Json.decodeFromString<JsonObject>(jwsObj.header.toString())
            when {
                headers.containsKey("kid") -> {
                    val kid = headers.getValue("kid").jsonPrimitive.content
                    if (kid != alias) throw IllegalArgumentException("JWT headers.kid must match alias: $alias")
                }

                headers.containsKey("jwk") -> {
                    val jwk = headers.getValue("jwk").jsonObject
                    val kid = jwk["kid"]?.jsonPrimitive?.content
                    if (kid != null && kid != alias)
                        throw IllegalArgumentException("JWT headers.jwk.kid must match alias: $alias")
                }

                else -> {
                    headers = JsonObject(headers + ("kid" to JsonPrimitive(alias)))
                }
            }
            val dataBytes = jwsObj.payload.toString().toByteArray(Charsets.UTF_8)
            key.signJws(dataBytes, headers.toJsonObject())
        }

        // Otherwise, we generate the header and use the given alias as kid
        else {
            val headers = linkedMapOf(
                "typ" to JOSEObjectType.JWT.type,
                "kid" to alias
            ).toJsonObject()
            val dataBytes = data.toString().toByteArray(Charsets.UTF_8)
            key.signJws(dataBytes, headers)
        }

        eventUseCase.log(
            action = EventType.Key.Sign,
            originator = "wallet",
            tenant = tenant,
            accountId = accountId,
            walletId = walletId,
            data = eventUseCase.keyEventData(
                id = alias,
                algorithm = key.keyType.name,
                kmsType = EventDataNotAvailable
            )
        )

        return signature
    }

    override suspend fun verify(jwk: String, signature: String): Boolean {
        val key = JWKKey.importJWK(jwk).getOrNull() ?: throw IllegalArgumentException("Key import failed")

        val verify = key.verifyJws(signature)
        eventUseCase.log(
            action = EventType.Key.Verify,
            originator = "wallet",
            tenant = tenant,
            accountId = accountId,
            walletId = walletId,
            data = eventUseCase.keyEventData(
                id = jwk,
                algorithm = key.keyType.name,
                kmsType = EventDataNotAvailable
            )
        )
        return verify.isSuccess
    }

    override fun getHistory(limit: Int, offset: Long): List<WalletOperationHistory> =
        WalletOperationHistories.selectAll()
            .where { WalletOperationHistories.wallet eq walletId.toJavaUuid() }
            .orderBy(WalletOperationHistories.timestamp)
            .limit(10)
            .map { row -> WalletOperationHistory(row) }

    override suspend fun addOperationHistory(operationHistory: WalletOperationHistory) {
        transaction {
            WalletOperationHistories.insert {
                it[tenant] = operationHistory.tenant
                it[accountId] = operationHistory.account
                it[wallet] = operationHistory.wallet.toJavaUuid()
                it[timestamp] = operationHistory.timestamp.toJavaInstant()
                it[operation] = operationHistory.operation
                it[data] = Json.encodeToString(operationHistory.data)
            }
        }
    }

    override suspend fun linkWallet(
        wallet: WalletDataTransferObject,
    ): LinkedWalletDataTransferObject = Web3WalletService.link(tenant, walletId, wallet)

    override suspend fun unlinkWallet(wallet: Uuid) =
        Web3WalletService.unlink(tenant, walletId, wallet)

    override suspend fun getLinkedWallets(): List<LinkedWalletDataTransferObject> =
        Web3WalletService.getLinked(tenant, walletId)

    override suspend fun connectWallet(walletId: Uuid) =
        Web3WalletService.connect(tenant, this.walletId, walletId)

    override suspend fun disconnectWallet(wallet: Uuid) =
        Web3WalletService.disconnect(tenant, walletId, wallet)

    override fun getCredentialsByIds(credentialIds: List<String>): List<WalletCredential> {
        // todo: select by SQL
        return listCredentials(CredentialFilterObject.default).filter { it.id in credentialIds }
    }

    override suspend fun listCategories(): List<WalletCategoryData> = categoryService.list(walletId)

    override suspend fun addCategory(name: String): Boolean = categoryService.add(walletId, name) == 1

    override suspend fun deleteCategory(name: String): Boolean = categoryService.delete(walletId, name) == 1
    override suspend fun getFrequentCredentials(parameter: ReportRequestParameter): List<WalletCredential> =
        credentialReportsService.frequent(parameter)

    override suspend fun getSettings(): WalletSetting = settingsService.get(walletId)

    override suspend fun setSettings(settings: JsonObject): Boolean = settingsService.set(walletId, settings) > 0

    private fun getDidOptions(method: String, args: Map<String, JsonPrimitive>) =
        when (method.lowercase()) {
            "key" ->
                DidKeyCreateOptions(
                    args["key"]?.let { enumValueIgnoreCase<KeyType>(it.content) } ?: KeyType.Ed25519,
                    args["useJwkJcsPub"]?.content?.toBoolean() == true)

            "jwk" -> DidJwkCreateOptions()
            "web" ->
                DidWebCreateOptions(
                    domain = args["domain"]?.content ?: "", path = args["path"]?.content ?: ""
                )

            "cheqd" ->
                DidCheqdCreateOptions(
                    network = args["network"]?.content ?: "testnet",
                )

            else -> throw IllegalArgumentException("Did method not supported: $method")
        }

    private fun getFormParameters(
        authorizationRequest: AuthorizationRequest,
        tokenResponse: TokenResponse,
        presentationSession: VPresentationSession
    ) = if (authorizationRequest.responseMode == ResponseMode.direct_post_jwt) {
        directPostJwtParameters(authorizationRequest, tokenResponse, presentationSession)
    } else tokenResponse.toHttpParameters()

    private fun directPostJwtParameters(
        authorizationRequest: AuthorizationRequest,
        tokenResponse: TokenResponse,
        presentationSession: VPresentationSession
    ): Map<String, List<String>> {
        val encKey = authorizationRequest.clientMetadata?.jwks?.get("keys")?.jsonArray?.first { jwk ->
            JWK.parse(jwk.toString()).keyUse?.equals(KeyUse.ENCRYPTION) == true
        }?.jsonObject ?: throw Exception("No ephemeral reader key found")
        val ephemeralWalletKey = runBlocking { KeyManager.createKey(KeyGenerationRequest(keyType = KeyType.secp256r1)) }
        return tokenResponse.toDirectPostJWTParameters(
            encKey,
            alg = authorizationRequest.clientMetadata!!.authorizationEncryptedResponseAlg!!,
            enc = authorizationRequest.clientMetadata!!.authorizationEncryptedResponseEnc!!,
            mapOf(
                "epk" to runBlocking { ephemeralWalletKey.getPublicKey().exportJWKObject() },
                "apu" to JsonPrimitive(Base64URL.encode(presentationSession.nonce).toString()),
                "apv" to JsonPrimitive(Base64URL.encode(authorizationRequest.nonce!!).toString())
            )
        )
    }

    private suspend fun resolveOpenId4VpAuthorizationRequest(request: String) =
        openId4VpPresentationService.tryResolveAuthorizationRequest(request, walletId)
            .fold(
                onSuccess = { it.takeIf { resolved -> resolved.authorizationRequest.dcqlQuery != null } },
                onFailure = { error ->
                    if (shouldFallBackToLegacyDraftRequest(error)) return@fold null
                    if (OpenId4VpPresentationService.isOpenId4VpRequestCandidate(request)) throw error
                    null
                },
            )

    private fun shouldFallBackToLegacyDraftRequest(error: Throwable): Boolean =
        error is AuthorizationRequestResolver.SignedAuthorizationRequestValidationException &&
            when (val clientIdError = error.clientIdError) {
                is ClientIdError.UnsupportedPrefix -> clientIdError.prefix in setOf("http", "https")
                is ClientIdError.PreRegisteredClientNotFound -> true
                else -> false
            }

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun useOpenId4VpPresentationRequest(
        parameter: PresentationRequestParameter,
        resolvedRequest: ResolvedAuthorizationRequest,
    ): Result<String?> {
        if (resolvedRequest.authorizationRequest.responseMode == OpenID4VPResponseMode.FORM_POST) {
            return Result.failure(IllegalArgumentException("OpenID4VP response_mode=form_post is not supported by wallet-api"))
        }

        val walletCredentials = credentialService.list(walletId, CredentialFilterObject.default)
        val presentationBinding = resolveOpenId4VpPresentationBinding(
            selectedCredentials = walletCredentials,
            selectedCredentialIds = parameter.selectedCredentials.toSet(),
            fallbackDid = parameter.did,
        )
        var selectedMatches: Map<String, List<DcqlMatcher.DcqlMatchResult>>? = null

        return WalletPresentFunctionality2.walletPresentHandling(
            holderKey = presentationBinding.key,
            holderDid = presentationBinding.did,
            presentationRequestUrl = openId4VpPresentationService.buildWalletPresentationRequest(
                request = parameter.request,
                resolvedRequest = resolvedRequest,
            ),
            selectCredentialsForQuery = { query ->
                openId4VpPresentationService.matchCredentialResults(
                    query = query,
                    credentials = walletCredentials,
                    selectedCredentialIds = parameter.selectedCredentials.toSet(),
                ).let { applyUserSelectedDisclosures(it, parameter.disclosures) }
                    .also { selectedMatches = it }
                    .ifEmpty { throw IllegalArgumentException("No matching credentials found for the presentation request") }
            },
            holderPoliciesToRun = null,
            runPolicies = null,
            transactionDataTypeRegistry = ConfigManager.getConfig<TransactionDataProfilesConfig>().toTypeRegistry(),
            // PTRID-753: the (holderKey: Key, ...) overload this used to resolve to has no
            // clientIdTrustConfiguration parameter at all -- it can never see the x509_san_dns trust
            // anchors set up above, independently of the OpenId4VpPresentationService fix. Passing
            // holderCrypto2Key selects the overload that does; no Crypto2Key is available here, same
            // as before this fix.
            holderCrypto2Key = null,
            clientIdTrustConfiguration = clientIdTrustConfiguration,
        ).mapCatching { result ->
            val redirect = extractRedirect(result)
            logPresentedCredentials(
                resolvedRequest = resolvedRequest.authorizationRequest,
                note = parameter.note,
                walletCredentials = walletCredentials,
                selectedMatches = selectedMatches,
            )
            redirect
        }
    }

    /**
     * Narrows the DCQL-selected SD-JWT disclosures to the ones the user ticked in the wallet UI
     * (`disclosures`: credentialId -> encoded disclosures). `null` keeps the DCQL selection as is.
     * Never adds anything: it can only drop disclosures the verifier's query had selected.
     * Disclosures are compared by claim name, since the UI re-encodes the JSON array (bytes may
     * differ from the issuer's encoding) and DCQL matches may carry only the name.
     */
    private fun applyUserSelectedDisclosures(
        matches: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
        userDisclosures: Map<String, List<String>>?,
    ): Map<String, List<DcqlMatcher.DcqlMatchResult>> {
        if (userDisclosures == null) return matches

        val namesByCredential = userDisclosures.mapValues { (_, encoded) ->
            encoded.mapNotNullTo(mutableSetOf()) { disclosure ->
                runCatching {
                    val bytes = Base64.getUrlDecoder().decode(disclosure.replace('+', '-').replace('/', '_'))
                    Json.parseToJsonElement(bytes.decodeToString()).jsonArray[1].jsonPrimitive.content
                }.getOrNull()
            }
        }

        return matches.mapValues { (_, results) ->
            results.map { result ->
                val credentialId = result.credential.id
                val allowedNames = namesByCredential[credentialId]
                val selected = result.selectedDisclosures
                if (allowedNames == null || selected == null) result
                else result.copy(
                    selectedDisclosures = selected.filterValues { value ->
                        when (value) {
                            is SdJwtSelectiveDisclosure -> value.name in allowedNames
                            is DcqlDisclosure -> value.name in allowedNames
                            else -> true
                        }
                    }
                )
            }
        }
    }

    private fun extractRedirect(result: WalletPresentFunctionality2.WalletPresentResult): String? =
        when {
            result.getUrl != null -> result.getUrl
            result.redirectTo != null -> result.redirectTo
            result.transmissionSuccess == false -> throw IllegalStateException("OpenID4VP presentation transmission failed")
            result.formPostHtml != null -> throw UnsupportedOperationException("OpenID4VP form_post is not supported by wallet-api")
            else -> null
        }

    private suspend fun resolveOpenId4VpPresentationBinding(
        selectedCredentials: List<WalletCredential>,
        selectedCredentialIds: Set<String>,
        fallbackDid: String,
    ): PresentationBinding {
        val fallbackBinding = PresentationBinding(
            key = getKeyByDid(fallbackDid),
            did = fallbackDid,
        )

        val selectedHolderBindings = buildList {
            for (credential in selectedCredentials) {
                if (credential.id !in selectedCredentialIds) continue
                credential.resolveSdJwtHolderBindingOrNull()?.let(::add)
            }
        }.distinctBy { binding -> jwkComparable(binding.publicJwk) }

        if (selectedHolderBindings.isEmpty()) {
            return fallbackBinding
        }

        require(selectedHolderBindings.size == 1) {
            "Selected credentials require different holder bindings and cannot be presented together."
        }

        return resolveWalletBindingForPublicJwk(selectedHolderBindings.single().publicJwk)
            ?: throw IllegalArgumentException("No wallet key matches the selected credential holder binding.")
    }

    private suspend fun resolveWalletBindingForPublicJwk(publicJwk: JsonObject): PresentationBinding? {
        val comparableJwk = jwkComparable(publicJwk)

        for (walletDid in DidsService.list(walletId)) {
            val key = runCatching { getKey(walletDid.keyId) }.getOrNull() ?: continue
            val publicKeyJwk = runCatching { key.getPublicKey().exportJWKObject() }.getOrNull() ?: continue
            if (jwkComparable(publicKeyJwk) == comparableJwk) {
                return PresentationBinding(
                    key = key,
                    did = walletDid.did,
                )
            }
        }

        return null
    }

    private suspend fun WalletCredential.resolveSdJwtHolderBindingOrNull(): CredentialHolderBinding? {
        val credential = runCatching { CredentialParser.parseOnly(buildRawCredential()) }.getOrNull() as? SdJwtCredential
            ?: return null
        val holderKey = credential.getHolderKey() ?: return null
        return CredentialHolderBinding(holderKey.getPublicKey().exportJWKObject())
    }

    private fun WalletCredential.buildRawCredential(): String =
        document + disclosures
            ?.takeIf { it.isNotBlank() }
            ?.let { "~$it" }
            .orEmpty()

    private fun jwkComparable(j: JsonObject): Map<String, String> {
        val kty = j["kty"]?.jsonPrimitive?.content ?: return emptyMap()
        return when (kty) {
            "OKP" -> mapOf(
                "kty" to kty,
                "crv" to (j["crv"]?.jsonPrimitive?.content ?: ""),
                "x" to (j["x"]?.jsonPrimitive?.content ?: "")
            )

            "EC" -> mapOf(
                "kty" to kty,
                "crv" to (j["crv"]?.jsonPrimitive?.content ?: ""),
                "x" to (j["x"]?.jsonPrimitive?.content ?: ""),
                "y" to (j["y"]?.jsonPrimitive?.content ?: "")
            )

            "RSA" -> mapOf(
                "kty" to kty,
                "n" to (j["n"]?.jsonPrimitive?.content ?: ""),
                "e" to (j["e"]?.jsonPrimitive?.content ?: "")
            )

            else -> j.mapValues { it.value.jsonPrimitive.contentOrNull ?: it.value.toString() }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun logPresentedCredentials(
        resolvedRequest: OpenId4VpAuthorizationRequest,
        note: String?,
        walletCredentials: List<WalletCredential>,
        selectedMatches: Map<String, List<DcqlMatcher.DcqlMatchResult>>?,
    ) {
        val presentedCredentialIds = selectedMatches
            ?.values
            ?.asSequence()
            ?.flatten()
            ?.mapTo(mutableSetOf()) { it.credential.id }
            .orEmpty()

        if (presentedCredentialIds.isEmpty()) return

        walletCredentials
            .asSequence()
            .filter { it.id in presentedCredentialIds }
            .forEach { credential ->
                eventUseCase.log(
                    action = EventType.Credential.Present,
                    originator = resolvedRequest.clientMetadata?.clientName ?: EventDataNotAvailable,
                    tenant = tenant,
                    accountId = accountId,
                    walletId = walletId,
                    data = eventUseCase.credentialEventData(
                        credential = credential,
                        subject = eventUseCase.subjectData(credential),
                        organization = eventUseCase.verifierData(resolvedRequest),
                        type = null,
                    ),
                    credentialId = credential.id,
                    note = note,
                )
            }
    }
    private data class CredentialHolderBinding(
        val publicJwk: JsonObject,
    )

    private data class PresentationBinding(
        val key: Key,
        val did: String?,
    )
}
