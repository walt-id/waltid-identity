package id.walt.verifier2.status

import com.sun.net.httpserver.HttpServer
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.commons.config.ConfigManager
import id.walt.commons.testing.E2ETest
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.SdJwtCredential
import id.walt.crypto2.serialization.StoredKeyCodec
import id.walt.dcql.DcqlDisclosure
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.RawDcqlCredential
import id.walt.dcql.models.*
import id.walt.dcql.models.meta.MsoMdocMeta
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.clientidprefix.prefixes.X509Hash
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.*
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.verifier2.*
import id.walt.verifier2.data.*
import id.walt.verifier2.handlers.vpresponse.Verifier2SessionCredentialPolicyValidation
import id.walt.verifier2.handlers.sessioncreation.VerificationSessionCreationResponse
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import id.walt.webdatafetching.WebDataFetcherId
import id.walt.webdatafetching.WebDataFetcherManager
import id.walt.webdatafetching.config.AllowList
import id.walt.webdatafetching.config.url.UrlConfiguration
import id.walt.webdatafetching.config.url.UrlProtocols
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.http.Url
import io.ktor.server.application.Application
import io.ktor.server.routing.routing
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

/** Exercises the signed request and encrypted direct_post.jwt exchange with the reference wallet. */
class StatusListPresentationIntegrationTest {
    @Test
    fun pidProviderWithSeparateIssuanceAndRevocationAuthorities() = runPresentations(IssuanceProfile.GERMAN_PID) {
        throw CancellationException("Only the observer's own work was cancelled")
    }

    @Test
    fun separateStatusSigningLeafUnderTheCredentialAuthority() = runPresentations(IssuanceProfile.TENANT) {
        error("Private observer failure must not change the wallet response")
    }

    @Test
    fun observerSeesPersistedStatusRejectionAtCallbackEntry() {
        val repository = InMemoryVerificationSessionRepository()
        val observations = ConcurrentLinkedQueue<Pair<AuthenticatedStatusRejection, Verification2Session?>>()
        presentRevokedCredential(repository) { decision ->
            // Read the store's independent snapshot before returning control to the verifier.
            val stored = runBlocking { repository.get(decision.sessionId)?.session }
            observations.add(decision to stored)
        }
        val (decision, snapshot) = observations.single()
        val stored = assertNotNull(snapshot)
        assertEquals(decision.presentationId, stored.presentationId)
        assertEquals(Verification2Session.VerificationSessionStatus.FAILED, stored.status)
        val failure = assertIs<SessionFailure.VcPolicyViolations>(stored.failure)
        assertEquals(listOf("credential-status"), failure.violations.map { it.policy.id })
        assertEquals(failure.violations, assertNotNull(stored.policyResults).vcPolicies.filterNot { it.success })
    }

    @Test
    fun failedCredentialPolicyWriteDoesNotPublishStatusRejection() {
        val store = InMemoryVerificationSessionRepository()
        val writeAttempted = AtomicBoolean()
        val repository = object : VerificationSessionRepository by store {
            override suspend fun compareAndSet(
                sessionId: String, expectedVersion: Long, session: Verification2Session,
            ): VerificationSessionSnapshot {
                if (session.status == Verification2Session.VerificationSessionStatus.FAILED &&
                    session.failure is SessionFailure.VcPolicyViolations &&
                    session.policyResults?.vcPolicies?.any { it.policy.id == "credential-status" && !it.success } == true
                ) {
                    writeAttempted.set(true)
                    throw SocketTimeoutException("Credential policy write timed out")
                }
                return store.compareAndSet(sessionId, expectedVersion, session)
            }
        }
        val rejections = ConcurrentLinkedQueue<AuthenticatedStatusRejection>()
        presentRevokedCredential(repository, writeFails = true) { rejections.add(it) }
        assertTrue(writeAttempted.get(), "The credential-policy-results write was never attempted")
        assertTrue(rejections.isEmpty(), "A failed write must not produce authenticated rejection evidence")
    }

    private fun presentRevokedCredential(
        repository: VerificationSessionRepository, writeFails: Boolean = false, observer: StatusDecisionObserver,
    ) = withPresentations(
        IssuanceProfile.TENANT,
        listOf(Presentation(CredentialFormat.DC_SD_JWT, ListFormat.JWT, accepted = false, revoked = true)),
        module = {
            configurePlugins()
            routing { Verifier2Service.run { registerVerifierRoutes(repository) { observer } } }
        },
    ) { http, fixture, case, credential ->
        present(http, fixture, case, credential, writeFails = writeFails)
    }

    @Test
    fun leafOnlyMdocRequiresOneApplicableVicalAuthorityForItsCwt() = runTest {
        val fixture = StatusPresentationFixture(IssuanceProfile.TENANT)
        fixture.initialize()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val loopback = PrivateNetworkGuardSettings.allowLoopback
        val explicitLoopback = PrivateNetworkGuardSettings.allowLoopbackExplicit
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            val uri = "http://127.0.0.1:${server.address.port}/vical-status"
            val token = fixture.statusToken(ListFormat.CWT, uri, revoked = false, useIssuer = false)
            server.createContext("/vical-status") { exchange ->
                exchange.responseHeaders.add("Content-Type", ListFormat.CWT.mediaType)
                exchange.sendResponseHeaders(200, token.size.toLong())
                exchange.responseBody.use { it.write(token) }
            }
            server.start()
            val credential = fixture.mdoc(uri)
            suspend fun check(vical: VicalPolicy, issuerAccepted: Boolean, statusAccepted: Boolean) {
                val results = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
                    Verification2Session.DefinedVerificationPolicies(vc_policies = VCPolicyList(listOf(
                        vical, StatusPolicy(IETFStatusPolicyAttribute(value = 0u)),
                    ))),
                    mapOf("mdoc" to listOf(credential)),
                ).vcPolicies
                assertEquals(mapOf("vical" to issuerAccepted, "credential-status" to statusAccepted),
                    results.associate { it.policy.id to it.success })
            }
            val type = fixture.profile.docType
            check(fixture.vicalForDocumentAuthority(type), issuerAccepted = true, statusAccepted = true)
            check(fixture.vicalForDocumentAuthority("org.example.other"), issuerAccepted = false, statusAccepted = false)
            check(fixture.vicalForDocumentAuthority(type, includeRenewedCertificate = true), issuerAccepted = false, statusAccepted = false)
        } finally {
            server.stop(0)
            if (explicitLoopback) PrivateNetworkGuardSettings.allowLoopback = loopback
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }

    private data class Presentation(
        val format: CredentialFormat,
        val list: ListFormat,
        val accepted: Boolean,
        val revoked: Boolean = false,
        val useIssuer: Boolean = false,
    )

    private fun runPresentations(profile: IssuanceProfile, observerFailure: () -> Nothing) {
        val rejections = ConcurrentLinkedQueue<AuthenticatedStatusRejection>()
        val firstRequest = AtomicBoolean(true)
        withPresentations(
            profile,
            listOf(
                Presentation(CredentialFormat.DC_SD_JWT, ListFormat.JWT, accepted = true),
                Presentation(CredentialFormat.DC_SD_JWT, ListFormat.CWT, accepted = false),
                Presentation(CredentialFormat.MSO_MDOC, ListFormat.CWT, accepted = true),
                Presentation(CredentialFormat.MSO_MDOC, ListFormat.JWT, accepted = false),
                Presentation(CredentialFormat.DC_SD_JWT, ListFormat.JWT, accepted = false, revoked = true),
                Presentation(CredentialFormat.MSO_MDOC, ListFormat.CWT, accepted = false, revoked = true),
                // The same-key control from the support case is allowed only in the tenant setup.
                Presentation(CredentialFormat.DC_SD_JWT, ListFormat.JWT, accepted = profile == IssuanceProfile.TENANT, useIssuer = true),
            ),
            module = {
                verifierModuleWithStatusObserver {
                    // The initial valid presentation must succeed even if observer creation fails.
                    if (firstRequest.getAndSet(false)) observerFailure()
                    StatusDecisionObserver { decision ->
                        rejections.add(decision)
                        observerFailure()
                    }
                }
            },
        ) { http, fixture, case, credential ->
            val session = present(http, fixture, case, credential)
            if (case.revoked) {
                assertEquals(AuthenticatedStatusRejection(
                    session.id, assertNotNull(session.presentationId), "identity", 0,
                    AuthenticatedStatusRejection.Mechanism.STATUS_LIST,
                ), rejections.poll())
                // The same credential and token must pass when the verifier asks for the revoked value.
                present(http, fixture, case.copy(accepted = true), credential, expectedValue = 1u)
            }
            assertTrue(rejections.isEmpty(), "Only a disallowed authenticated revocation should be reported")
        }
    }

    private fun withPresentations(
        profile: IssuanceProfile, cases: List<Presentation>, module: Application.() -> Unit,
        verify: suspend (HttpClient, StatusPresentationFixture, Presentation, DigitalCredential) -> Unit,
    ) {
        val fixture = StatusPresentationFixture(profile)
        E2ETest("127.0.0.1", 0, failEarly = false).testBlock(
            features = listOf(OSSVerifier2FeatureCatalog),
            preload = {
                fixture.initialize()
                ConfigManager.preloadConfig("verifier-service", OSSVerifier2ServiceConfig(
                    clientId = X509Hash.clientIdForCertificate(fixture.reader.certificate.encodedDer.toByteArray()),
                    clientMetadata = ClientMetadata(clientName = "Test verifier"),
                    x5c = listOf(fixture.reader.leaf),
                    requestSigningStoredKey = StoredKeyCodec.encodeToString(fixture.reader.key.storedKey),
                    urlPrefix = "http://127.0.0.1/verification-session", urlHost = "openid4vp://authorize",
                ))
            },
            init = {},
            module = module,
        ) {
            useBoundVerifierAddress()
            val lists = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val fetcher = WebDataFetcherId.OPENID4VP_WALLET_RESOLVE_AUTHORIZATIONREQUEST.name
            val previous = WebDataFetcherManager.getConfigurationForId(fetcher, null)
            val local = Url(getBaseURL())
            val http = testHttpClient()
            lists.start()
            val loopback = PrivateNetworkGuardSettings.allowLoopback
            val explicitLoopback = PrivateNetworkGuardSettings.allowLoopbackExplicit
            try {
                PrivateNetworkGuardSettings.allowLoopback = true
                // The test verifier serves the wallet's signed Request Object on this ephemeral loopback port.
                val requestUrl = UrlConfiguration(
                    protocols = UrlProtocols(allowHttp = true),
                    hosts = AllowList(whitelist = listOf(local.host)),
                    ports = AllowList(whitelist = listOf(local.port)),
                )
                WebDataFetcherManager.appendConfiguration(fetcher, previous.copy(url = requestUrl))
                for ((index, case) in cases.withIndex()) test("$profile $case") {
                    val path = "/list/$index"
                    val uri = "http://127.0.0.1:${lists.address.port}$path"
                    val token = fixture.statusToken(case.list, uri, case.revoked, case.useIssuer)
                    val requestedType = AtomicReference<String>()
                    lists.createContext(path) { exchange ->
                        requestedType.set(exchange.requestHeaders.getFirst("Accept"))
                        exchange.responseHeaders.add("Content-Type", case.list.mediaType)
                        exchange.responseHeaders.add("Cache-Control", "no-store")
                        exchange.sendResponseHeaders(200, token.size.toLong())
                        exchange.responseBody.use { it.write(token) }
                    }
                    val credential = if (case.format == CredentialFormat.MSO_MDOC) fixture.mdoc(uri) else fixture.sdJwt(uri)
                    verify(http, fixture, case, credential)
                    val expectedType = if (case.format == CredentialFormat.MSO_MDOC) ListFormat.CWT else ListFormat.JWT
                    assertEquals(expectedType.mediaType, requestedType.get(), "Status list request Accept header")
                }
            } finally {
                WebDataFetcherManager.appendConfiguration(fetcher, previous)
                http.close()
                lists.stop(0)
                if (explicitLoopback) PrivateNetworkGuardSettings.allowLoopback = loopback
                else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
            }
        }
    }

    private suspend fun present(
        http: HttpClient, fixture: StatusPresentationFixture, case: Presentation, credential: DigitalCredential,
        expectedValue: UInt = 0u, writeFails: Boolean = false,
    ): Verification2Session {
        val isMdoc = case.format == CredentialFormat.MSO_MDOC
        val profile = fixture.profile
        val query = CredentialQuery(
            id = "identity", format = case.format,
            meta = if (isMdoc) MsoMdocMeta(doctypeValue = profile.docType) else SdJwtVcMeta(vctValues = listOf(profile.vct)),
            claims = listOf(ClaimsQuery(pathStrings = if (isMdoc) listOf(profile.docType, "family_name") else listOf("family_name"))),
        )
        val setup: VerificationSessionSetup = CrossDeviceFlowSetup(core = GeneralFlowConfig(
            signedRequest = true, encryptedResponse = true, dcqlQuery = DcqlQuery(listOf(query)),
            policies = Verification2Session.DefinedVerificationPolicies(vc_policies = VCPolicyList(listOf(
                CredentialSignaturePolicy(), ExpirationDatePolicy(), NotBeforePolicy(),
                fixture.trust, StatusPolicy(IETFStatusPolicyAttribute(value = expectedValue)),
            ))),
        ))
        val created = http.post("/verification-session/create") { setBody(setup) }.body<VerificationSessionCreationResponse>()
        val path = "/verification-session/${created.sessionId}/info"
        val request = http.get(path).body<Verification2Session>().authorizationRequest
        assertEquals(OpenID4VPResponseMode.DIRECT_POST_JWT, request.responseMode)

        val stored = RawDcqlCredential("stored", credential.format, credential.credentialData,
            disclosures = (credential as? SdJwtCredential)?.disclosures?.map { DcqlDisclosure(it.name, it.value) },
            originalCredential = credential)
        val sent = WalletPresentFunctionality2.walletPresentHandling(
            holderKey = fixture.holder, holderDid = null,
            presentationRequestUrl = assertNotNull(created.bootstrapAuthorizationRequestUrl),
            selectCredentialsForQuery = { DcqlMatcher.match(it, listOf(stored)).getOrThrow() },
            holderPoliciesToRun = null, runPolicies = null,
            transactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
            clientIdTrustConfiguration = ClientIdTrustConfiguration(x509TrustAnchors = InMemoryTrustStore(listOf(fixture.readerCa.certificate))),
            mdocHolderKeyResolver = { _, _ -> fixture.holder },
        ).getOrThrow()

        val session = http.get(path).body<Verification2Session>()
        if (writeFails) {
            assertFalse(session.failure is SessionFailure.VcPolicyViolations)
            assertEquals(503, sent.httpStatus)
            assertEquals("temporarily_unavailable", sent.verifierResponse?.jsonObject?.get("error")?.jsonPrimitive?.content)
            return session
        }
        val failedPresentationPolicies = session.presentationValidationResults.orEmpty().values
            .flatMap { results -> results.filterValues { it.errors.isNotEmpty() }.keys }
        val policies = assertNotNull(session.policyResults, "Presentation policies failed: $failedPresentationPolicies")
        val vpChecks = policies.vpPolicies.values.flatMap { it.values }
        val binding = if (isMdoc) "mso_mdoc/device-auth" else "dc+sd-jwt/kb-jwt_signature"
        assertTrue(vpChecks.any { it.policyExecuted.id == binding })
        assertTrue(vpChecks.all { it.success }, "Presentation and holder binding must pass")
        val checks = policies.vcPolicies.associateBy { it.policy.id }
        val expectedPolicies = mapOf(
            "signature" to true,
            "expiration" to true,
            "not-before" to true,
            "etsi-trust-list" to true,
            "credential-status" to case.accepted,
        )
        assertEquals(expectedPolicies, checks.mapValues { it.value.success })
        if (!case.accepted) {
            assertEquals(400, sent.httpStatus)
            assertEquals(buildJsonObject {
                put("error", "invalid_request")
                put("error_description", "Invalid presentation response")
            }, sent.verifierResponse)
            val rejection = checks.getValue("credential-status")
            assertEquals("Credential did not pass the 'credential-status' policy", rejection.error)
            assertNull(rejection.result)
        }
        val trust = assertNotNull(checks.getValue("etsi-trust-list").result).jsonObject
        assertEquals(profile.issuanceService, trust.getValue("matchedService").jsonObject.getValue("serviceType").jsonPrimitive.content)
        assertEquals(case.accepted, sent.transmissionSuccess)
        assertEquals(case.accepted, policies.overallSuccess)
        val expectedStatus = if (case.accepted) Verification2Session.VerificationSessionStatus.SUCCESSFUL
            else Verification2Session.VerificationSessionStatus.FAILED
        assertEquals(expectedStatus, session.status)
        return session
    }
}
