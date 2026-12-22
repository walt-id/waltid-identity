package id.walt.issuer2.service

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.credentials.issuance.InstantClock
import id.walt.credentials.issuance.MdlAgeValidation
import id.walt.credentials.issuance.currentIssuanceClock
import id.walt.issuer2.config.Issuer2ServiceConfig
import id.walt.issuer2.config.issuer2MdocValidityPolicy
import id.walt.issuer2.domain.IssuanceRequest
import id.walt.issuer2.domain.IssuanceSession
import id.walt.issuer2.domain.IssuanceSessionStatus
import id.walt.issuer2.models.CredentialOfferCreateRequest
import id.walt.issuer2.models.CredentialOfferCreateResponse
import id.walt.issuer2.models.CredentialOfferRuntimeOverrides
import id.walt.issuer2.models.DEFAULT_ISSUANCE_SESSION_LIFETIME
import id.walt.issuer2.models.MultiCredentialOfferCreateRequest
import id.walt.issuer2.models.MultiCredentialOfferCreateResponse
import id.walt.issuer2.models.asMultiCredentialOfferRequest
import id.walt.issuer2.notifications.IssuanceNotificationService
import id.walt.issuer2.notifications.IssuanceNotifications
import id.walt.issuer2.notifications.IssuanceSessionEvent
import id.walt.issuer2.service.openid4vci.IssuerTypeMetadataCatalogue
import id.walt.issuer2.utils.JsonObjectPathMapper
import id.walt.mdoc.issuance.MdlBirthYear
import id.walt.mdoc.issuance.MdocDataMapping.validateNamespaceMappingShape
import id.walt.mdoc.issuance.MsoData
import id.walt.mdoc.issuance.MsoDataMapping
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.DefaultSession
import id.walt.openid4vci.offers.AuthenticationMethod
import id.walt.openid4vci.offers.CredentialOffer
import id.walt.openid4vci.offers.CredentialOfferRequest
import id.walt.openid4vci.offers.CredentialOfferValueMode
import id.walt.openid4vci.offers.IssuerStateMode
import id.walt.openid4vci.preauthorized.InvalidPreAuthorizedCodeLifetimeException
import id.walt.openid4vci.preauthorized.PreAuthorizedCodeIssueRequest
import id.walt.openid4vci.preauthorized.PreAuthorizedCodeIssuer
import id.walt.sdjwt.metadata.type.validateIssuanceInput
import io.ktor.http.URLBuilder
import io.ktor.server.plugins.BadRequestException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

class CredentialOfferService(
    private val profileService: CredentialProfileService,
    private val sessionService: IssuanceSessionService,
    private val preAuthorizedCodeIssuer: PreAuthorizedCodeIssuer,
    private val config: Issuer2ServiceConfig,
    private val notificationService: IssuanceNotificationService,
    private val typeMetadata: IssuerTypeMetadataCatalogue,
) {
    suspend fun createCredentialOffer(
        request: CredentialOfferCreateRequest,
        requestId: String,
    ): CredentialOfferCreateResponse {
        val receipt = createCredentialOffer(request.asMultiCredentialOfferRequest(), requestId)
        return CredentialOfferCreateResponse(
            offerId = receipt.offerId,
            profileId = request.profileId,
            authMethod = receipt.authMethod,
            issuerStateMode = receipt.issuerStateMode,
            expiresAt = receipt.expiresAt,
            txCodeValue = receipt.txCodeValue,
            credentialOffer = receipt.credentialOffer,
        )
    }

    private suspend fun resolveCredentials(
        request: MultiCredentialOfferCreateRequest,
    ): Pair<List<IssuanceRequest>, IssuanceNotifications?> {
        val resolvedCredentials = request.credentials.map { credential ->
            val profile = profileService.resolveProfile(credential.profileId)
            val overrides = credential.runtimeOverrides
            profileService.requireMsoDataOnlyForMdoc(profile.credentialConfigurationId, overrides?.msoData)
            val issuerKey = overrides?.issuerKey ?: profile.issuerKey
            require(issuerKey.isNotEmpty()) { "issuerKey must not be empty" }
            require(issuerKey["type"] != null) { "issuerKey must contain a key type" }
            val mergedData = profile.credentialData.mergeCredentialDataOverride(overrides?.credentialData)
            val idTokenClaimsMapping = overrides?.idTokenClaimsMapping ?: profile.idTokenClaimsMapping
            val mapping = overrides?.mapping ?: profile.mapping
            val msoData = (profile.msoData ?: MsoData()).merge(overrides?.msoData).takeUnless { it.isEmpty() }
            val canUseLoginClaims = request.authMethod == AuthenticationMethod.AUTHORIZED
            val loginClaimDestinations = if (canUseLoginClaims) idTokenClaimsMapping.orEmpty().values else emptyList()
            val mdlBirthYear = if (profileService.isMdl(profile.credentialConfigurationId)) {
                MdlAgeValidation.birthYearOrigin(mergedData, overrides?.credentialData, mapping, loginClaimDestinations)
            } else null
            val credentialData = try {
                val resolvedData = if (mdlBirthYear == MdlBirthYear.Inherited) {
                    MdlAgeValidation.reconcileInheritedBirthYear(mergedData, mapping, loginClaimDestinations)
                } else {
                    mergedData
                }
                profileService.validateMdlAge(
                    profile.credentialConfigurationId, resolvedData, mapping, idTokenClaimsMapping, msoData,
                    canUseLoginClaims = canUseLoginClaims,
                    explicitBirthYear = (mdlBirthYear as? MdlBirthYear.Explicit)?.value,
                )
                resolvedData
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message ?: "Invalid mDL age configuration", e)
            }
            val credentialStatus = try {
                profileService.statusForIssuance(profile, overrides?.credentialStatus, overrides?.mapping)
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message ?: "Invalid credentialStatus configuration", e)
            }
            idTokenClaimsMapping?.let { claimsMapping ->
                JsonObjectPathMapper.validateJsonObjectContainsPaths(
                    jsonObject = profileService.claimsDestination(profile.credentialConfigurationId, credentialData, claimsMapping),
                    jsonPathList = claimsMapping.values.toList(),
                )
            }
            val issuanceRequest = IssuanceRequest(
                credentialIdentifier = UUID.randomUUID().toString(),
                profileId = profile.profileId,
                credentialConfigurationId = profile.credentialConfigurationId,
                issuerKey = issuerKey,
                expectedCredentialProofKeyJwks = overrides?.expectedCredentialProofKeyJwk?.let(::listOf),
                credentialData = credentialData,
                mapping = mapping,
                selectiveDisclosure = overrides?.selectiveDisclosure ?: profile.selectiveDisclosure,
                idTokenClaimsMapping = idTokenClaimsMapping,
                mDocNameSpacesDataMappingConfig =
                    overrides?.mDocNameSpacesDataMappingConfig ?: profile.mDocNameSpacesDataMappingConfig,
                authorizedTransactionDataTypes = overrides?.authorizedTransactionDataTypes
                    ?: profile.authorizedTransactionDataTypes,
                msoData = msoData,
                mdlBirthYear = mdlBirthYear,
                x5Chain = overrides?.x5Chain ?: profile.x5Chain,
                issuerDid = overrides?.issuerDid ?: profile.issuerDid,
                credentialStatus = credentialStatus,
            )
            issuanceRequest to (overrides?.notifications ?: profile.notifications)
        }
        val offeredAt = currentIssuanceClock().now()
        val lifetimeSeconds = request.expiresInSeconds ?: when (request.authMethod) {
            AuthenticationMethod.PRE_AUTHORIZED -> config.preAuthorizedCode.defaultLifetimeSeconds
            AuthenticationMethod.AUTHORIZED -> DEFAULT_ISSUANCE_SESSION_LIFETIME.inWholeSeconds
        }
        for ((issuance, _) in resolvedCredentials) {
            val configuration = typeMetadata.credentialConfigurations[issuance.credentialConfigurationId] ?: continue
            if (configuration.format == CredentialFormat.MSO_MDOC) {
                val chain = issuance.x5Chain
                if (chain.isNullOrEmpty()) throw BadRequestException("mdoc x5Chain must contain a document signer certificate")
                val signerValidity = try {
                    chain.map { X509CertificateUtil.parseCertificatePem(it) }.first().data.validity
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    throw BadRequestException("mdoc x5Chain contains an invalid certificate")
                }
                try {
                    issuance.mapping?.let(::validateNamespaceMappingShape)
                    val earliestSigning = maxOf(offeredAt, signerValidity.notBefore)
                    require(lifetimeSeconds == -1L || earliestSigning - offeredAt < lifetimeSeconds.seconds) {
                        "Document signer must be valid before the offer expires"
                    }
                    MsoDataMapping.validateOfferValidity(
                        issuance.msoData, signerValidity, InstantClock(earliestSigning), issuer2MdocValidityPolicy,
                    )
                } catch (e: IllegalArgumentException) {
                    throw BadRequestException(e.message ?: "Invalid mdoc offer configuration", e)
                }
            }
            typeMetadata.resolve(configuration)?.use { context ->
                context.resolved.validateIssuanceInput(
                    issuance.credentialData, issuance.selectiveDisclosure,
                    issuance.mapping.orEmpty().keys + setOf("iss", "cnf", "vct", "vct#integrity", "_sd_alg", "display", "status") +
                        if (issuance.idTokenClaimsMapping.isNullOrEmpty()) emptySet() else issuance.credentialData.keys,
                )
            }
        }
        val notifications = resolvedCredentials.first().second
        require(resolvedCredentials.all { it.second == notifications }) {
            "All credentials in an issuance session must resolve to the same notification configuration"
        }
        return resolvedCredentials.map { it.first } to notifications
    }

    suspend fun createCredentialOffer(
        request: MultiCredentialOfferCreateRequest,
        requestId: String,
    ): MultiCredentialOfferCreateResponse {
        val (issuanceRequests, notifications) = resolveCredentials(request)
        val sessionId = request.sessionId ?: UUID.randomUUID().toString()
        val issuerStateMode = when (request.authMethod) {
            AuthenticationMethod.PRE_AUTHORIZED -> null
            AuthenticationMethod.AUTHORIZED -> request.issuerStateMode ?: if (request.deferred) IssuerStateMode.INCLUDE else IssuerStateMode.OMIT
        }
        val preAuthorizedCode = if (request.authMethod == AuthenticationMethod.PRE_AUTHORIZED) {
            try {
                preAuthorizedCodeIssuer.issue(
                    PreAuthorizedCodeIssueRequest(
                        txCode = request.txCode,
                        txCodeValue = request.txCodeValue,
                        session = DefaultSession(subject = sessionId),
                        issuanceSessionId = sessionId,
                        lifetimeSeconds = request.expiresInSeconds,
                    )
                )
            } catch (e: InvalidPreAuthorizedCodeLifetimeException) {
                throw BadRequestException(e.message.orEmpty(), e)
            }
        } else null
        val expiresAt = preAuthorizedCode?.expiresAt ?: authorizedOfferExpiresAt(request.expiresInSeconds)
        val credentialConfigurationIds = issuanceRequests
            .map { it.credentialConfigurationId }
            .distinct()
        val credentialOffer = when (request.authMethod) {
            AuthenticationMethod.PRE_AUTHORIZED -> {
                CredentialOffer.withPreAuthorizedCodeGrant(
                    credentialIssuer = issuerBaseUrl(),
                    credentialConfigurationIds = credentialConfigurationIds,
                    preAuthorizedCode = checkNotNull(preAuthorizedCode).code,
                    txCode = request.txCode,
                )
            }

            AuthenticationMethod.AUTHORIZED ->
                CredentialOffer.withAuthorizationCodeGrant(
                    credentialIssuer = issuerBaseUrl(),
                    credentialConfigurationIds = credentialConfigurationIds,
                    issuerState = sessionId.takeIf { issuerStateMode == IssuerStateMode.INCLUDE },
                )
        }

        val session = IssuanceSession(
            sessionId = sessionId,
            authenticationMethod = request.authMethod,
            issuanceRequests = issuanceRequests,
            credentialOffer = credentialOffer,
            expiresAt = expiresAt,
            notifications = notifications,
            deferredStatus = if (request.deferred) id.walt.openid4vci.deferred.DeferredStatus.PENDING else null,
            deferredState = if (request.deferred) id.walt.openid4vci.deferred.DeferredIssuanceState() else null,
        )
        sessionService.createSession(session)
        // BY_VALUE offers are never dereferenced, so this is their only offer-stage event.
        notificationService.notify(
            requestId = requestId,
            session = session,
            event = IssuanceSessionEvent.CREDENTIAL_OFFER_CREATED,
        )

        val offerRequest = when (request.valueMode) {
            CredentialOfferValueMode.BY_VALUE -> CredentialOfferRequest(credentialOffer = credentialOffer)
            CredentialOfferValueMode.BY_REFERENCE -> CredentialOfferRequest(
                credentialOfferUri = "${issuerBaseUrl()}/credential-offer?id=$sessionId",
            )
        }

        return MultiCredentialOfferCreateResponse(
            offerId = sessionId,
            authMethod = request.authMethod,
            issuerStateMode = issuerStateMode,
            expiresAt = expiresAt.toEpochMilliseconds(),
            txCodeValue = preAuthorizedCode?.txCodeValue,
            credentialOffer = offerRequest.toUrl(),
        )
    }

    /** Stage the validated issuance snapshot without creating a redeemable grant. */
    suspend fun createPreAuthorizedInvitation(
        profileId: String,
        overrides: CredentialOfferRuntimeOverrides,
        sessionId: String?,
        validitySeconds: Long,
        invitationEndpoint: String,
    ): CredentialOfferCreateResponse {
        require(validitySeconds > 0 && validitySeconds.seconds.isFinite())
        val request = CredentialOfferCreateRequest(
            profileId = profileId,
            authMethod = AuthenticationMethod.PRE_AUTHORIZED,
            runtimeOverrides = overrides,
            expiresInSeconds = validitySeconds,
        )
        val (credentials, notifications) = resolveCredentials(request.asMultiCredentialOfferRequest())
        val invitationSecret = ByteArray(32)
        SecureRandom().nextBytes(invitationSecret)
        val invitation = sessionService.createSession(IssuanceSession(
            sessionId = sessionId ?: UUID.randomUUID().toString(),
            authenticationMethod = AuthenticationMethod.PRE_AUTHORIZED,
            issuanceRequests = credentials,
            expiresAt = Clock.System.now() + validitySeconds.seconds,
            notifications = notifications,
            preAuthorizedInvitationId = Base64.getUrlEncoder().withoutPadding().encodeToString(invitationSecret),
        ))
        return checkNotNull(preAuthorizedInvitation(invitation, invitationEndpoint))
    }

    /** Reconstruct the same reference after an interrupted creation or an idempotent retry. */
    fun preAuthorizedInvitation(session: IssuanceSession, invitationEndpoint: String): CredentialOfferCreateResponse? {
        val invitationId = session.preAuthorizedInvitationId ?: return null
        val uri = URLBuilder(invitationEndpoint).apply {
            parameters.append("id", session.sessionId)
            parameters.append("invitation", invitationId)
        }.buildString()
        return CredentialOfferCreateResponse(
            offerId = session.sessionId,
            profileId = session.issuanceRequests.single().profileId,
            authMethod = AuthenticationMethod.PRE_AUTHORIZED,
            expiresAt = session.expiresAt.toEpochMilliseconds(),
            credentialOffer = CredentialOfferRequest(credentialOfferUri = uri).toUrl(),
        )
    }

    suspend fun resolvePreAuthorizedInvitation(
        sessionId: String,
        invitationId: String,
        codeLifetimeSeconds: Long,
    ): CredentialOffer? {
        suspend fun currentInvitation(): IssuanceSession? {
            val session = sessionService.getSessionOrNull(sessionId) ?: return null
            val expected = session.preAuthorizedInvitationId ?: return null
            if (!MessageDigest.isEqual(expected.encodeToByteArray(), invitationId.encodeToByteArray())) return null
            val deadline = session.invitedCodeExpiresAt ?: session.expiresAt
            return session.takeIf { !it.isClosed && it.status == IssuanceSessionStatus.ACTIVE && deadline > Clock.System.now() }
        }

        val session = currentInvitation() ?: return null
        session.credentialOffer?.let { return it }
        val remaining = (session.expiresAt - Clock.System.now()).inWholeSeconds
        if (remaining < 1) return null
        val grant = preAuthorizedCodeIssuer.issue(PreAuthorizedCodeIssueRequest(
            session = DefaultSession(subject = sessionId),
            issuanceSessionId = sessionId,
            lifetimeSeconds = minOf(codeLifetimeSeconds, config.preAuthorizedCode.defaultLifetimeSeconds, remaining),
        ))
        val offer = CredentialOffer.withPreAuthorizedCodeGrant(
            credentialIssuer = issuerBaseUrl(),
            credentialConfigurationIds = listOf(session.issuanceRequests.single().credentialConfigurationId),
            preAuthorizedCode = grant.code,
        )
        // Concurrent readers can only receive the grant installed on the current session.
        if (sessionService.publishInvitedOffer(session, offer, grant.expiresAt)) {
            return offer.takeIf { grant.expiresAt > Clock.System.now() }
        }
        return currentInvitation()?.credentialOffer
    }

    suspend fun getCredentialOffer(sessionId: String, requestId: String): CredentialOffer? {
        val session = sessionService.getSessionOrNull(sessionId) ?: return null
        if (session.invitedCodeExpiresAt?.let { it <= Clock.System.now() } == true) return null
        val credentialOffer = session.credentialOffer ?: return null
        notificationService.notify(
            requestId = requestId,
            session = session,
            event = IssuanceSessionEvent.CREDENTIAL_OFFER_RETRIEVED,
        )
        return credentialOffer
    }

    suspend fun getIssuanceSession(sessionId: String): IssuanceSession? = sessionService.getSessionOrNull(sessionId)

    suspend fun removeIssuanceSession(sessionId: String) = sessionService.removeSession(sessionId)

    private fun issuerBaseUrl(): String = config.openId4VciBaseUrl()

    private fun authorizedOfferExpiresAt(expiresInSeconds: Long?): Instant =
        when (expiresInSeconds) {
            -1L -> Instant.DISTANT_FUTURE
            else -> Clock.System.now() + (expiresInSeconds?.seconds ?: DEFAULT_ISSUANCE_SESSION_LIFETIME)
        }

}
