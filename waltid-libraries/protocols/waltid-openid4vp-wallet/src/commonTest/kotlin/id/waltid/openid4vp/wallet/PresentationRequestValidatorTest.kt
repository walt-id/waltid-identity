package id.waltid.openid4vp.wallet

import id.walt.crypto.keys.KeyType
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.CredentialSetQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.NoMeta
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.waltid.openid4vp.wallet.request.AuthenticatedClientFacts
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import id.waltid.openid4vp.wallet.request.RequestObjectAuthentication
import id.walt.openid4vp.clientidprefix.prefixes.PreRegistered
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalSerializationApi::class)
class PresentationRequestValidatorTest {
    private val p256Capabilities = WalletPresentationFormatRegistry.capabilitiesFromKeyTypes(setOf(KeyType.secp256r1))
    private val ed25519Capabilities = WalletPresentationFormatRegistry.capabilitiesFromKeyTypes(setOf(KeyType.Ed25519))

    @Test
    fun validRequestReturnsDecodedTransactionData() {
        val result = validate(
            request(transactionData = listOf(transactionData("payment"))),
            transactionDataTypes = TransactionDataTypeRegistry("payment"),
        )

        assertEquals(1, assertIs<PresentationRequestValidationResult.Valid>(result).transactionData.size)
    }

    @Test
    fun unsupportedTransactionDataReturnsProtocolError() {
        val result = validate(
            request(transactionData = listOf(transactionData("unsupported"))),
            transactionDataTypes = TransactionDataTypeRegistry("payment"),
        )

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.INVALID_TRANSACTION_DATA,
            assertIs<PresentationRequestValidationResult.Invalid>(result).error.code,
        )
    }

    @Test
    fun unsupportedVerifierFormatsReturnProtocolError() {
        val result = validate(
            request(
                clientMetadata = ClientMetadata(
                    vpFormatsSupported = mapOf("ac_vp" to JsonObject(emptyMap())),
                ),
            ),
        )

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.VP_FORMATS_NOT_SUPPORTED,
            assertIs<PresentationRequestValidationResult.Invalid>(result).error.code,
        )
    }

    @Test
    fun unsupportedDcqlCredentialFormatReturnsProtocolError() {
        val result = validate(
            request(dcqlQuery = DcqlQuery(credentials = listOf(credentialQuery(CredentialFormat.AC_VP)))),
        )

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.VP_FORMATS_NOT_SUPPORTED,
            assertIs<PresentationRequestValidationResult.Invalid>(result).error.code,
        )
    }

    @Test
    fun dcApiTransportReportsFormatErrorsWithoutHttpDestinationBinding() {
        val request = request(
            responseMode = OpenID4VPResponseMode.DC_API,
            responseUri = null,
            clientMetadata = ClientMetadata(
                vpFormatsSupported = mapOf(
                    "dc+sd-jwt" to buildJsonObject {
                        put("kb-jwt_alg_values", JsonArray(listOf(JsonPrimitive("EdDSA"))))
                    },
                ),
            ),
        )

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.VP_FORMATS_NOT_SUPPORTED,
            assertIs<PresentationRequestValidationResult.Invalid>(
                PresentationRequestValidator.validate(
                    resolvedRequest = ResolvedAuthorizationRequest.Plain(
                        authorizationRequest = request,
                        client = id.waltid.openid4vp.wallet.request.AuthenticatedClientFacts(
                            effectiveClientMetadata = request.clientMetadata,
                            responseDestinationAuthenticated = true,
                            boundResponseDestination = "https://verifier.example",
                        ),
                    ),
                    transactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
                    formatCapabilities = { p256Capabilities },
                    transport = PresentationValidationTransport.DigitalCredentialsApi,
                ),
            ).error.code,
        )
    }

    @Test
    fun incompatibleHolderAlgorithmsReturnProtocolError() {
        val result = validate(
            request(
                clientMetadata = ClientMetadata(
                    vpFormatsSupported = mapOf(
                        "dc+sd-jwt" to buildJsonObject {
                            put("kb-jwt_alg_values", JsonArray(listOf(JsonPrimitive("EdDSA"))))
                        },
                    ),
                ),
            ),
        )

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.VP_FORMATS_NOT_SUPPORTED,
            assertIs<PresentationRequestValidationResult.Invalid>(result).error.code,
        )
    }

    @Test
    fun incompatibleJwtVpHolderAlgorithmReturnsProtocolError() {
        val result = validate(
            request(
                dcqlQuery = DcqlQuery(credentials = listOf(credentialQuery(CredentialFormat.JWT_VC_JSON))),
                clientMetadata = ClientMetadata(
                    vpFormatsSupported = mapOf(
                        "jwt_vc_json" to buildJsonObject {
                            put("alg_values", JsonArray(listOf(JsonPrimitive("EdDSA"))))
                        },
                    ),
                ),
            ),
        )

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.VP_FORMATS_NOT_SUPPORTED,
            assertIs<PresentationRequestValidationResult.Invalid>(result).error.code,
        )
    }

    @Test
    fun compatibleJwtVpHolderAlgorithmIsAccepted() {
        val result = validate(
            request(
                dcqlQuery = DcqlQuery(credentials = listOf(credentialQuery(CredentialFormat.JWT_VC_JSON))),
                clientMetadata = ClientMetadata(
                    vpFormatsSupported = mapOf(
                        "jwt_vc_json" to buildJsonObject {
                            put("alg_values", JsonArray(listOf(JsonPrimitive("ES256"))))
                        },
                    ),
                ),
            ),
        )

        assertIs<PresentationRequestValidationResult.Valid>(result)
    }

    @Test
    fun mdocEs256HolderAlgorithmIsAcceptedWhenAdvertisedByVerifier() {
        val result = validate(
            request(
                dcqlQuery = DcqlQuery(credentials = listOf(credentialQuery(CredentialFormat.MSO_MDOC))),
                clientMetadata = ClientMetadata(
                    vpFormatsSupported = mapOf(
                        "mso_mdoc" to buildJsonObject {
                            put(
                                "issuerauth_alg_values",
                                JsonArray(listOf(JsonPrimitive(-7), JsonPrimitive(-35), JsonPrimitive(-36))),
                            )
                            put(
                                "deviceauth_alg_values",
                                JsonArray(listOf(JsonPrimitive(-7), JsonPrimitive(-35), JsonPrimitive(-36))),
                            )
                        },
                    ),
                ),
            ),
        )

        assertIs<PresentationRequestValidationResult.Valid>(result)
    }

    @Test
    fun mdocEsp256OnlyHolderAlgorithmIsAcceptedForP256Wallet() {
        val result = validate(
            request(
                dcqlQuery = DcqlQuery(credentials = listOf(credentialQuery(CredentialFormat.MSO_MDOC))),
                clientMetadata = ClientMetadata(
                    vpFormatsSupported = mapOf(
                        "mso_mdoc" to buildJsonObject {
                            put("deviceauth_alg_values", JsonArray(listOf(JsonPrimitive(-9))))
                        },
                    ),
                ),
            ),
        )

        assertIs<PresentationRequestValidationResult.Valid>(result)
    }

    @Test
    fun mdocEs384OnlyHolderAlgorithmIsRejectedForP256Wallet() {
        val result = validate(
            request(
                dcqlQuery = DcqlQuery(credentials = listOf(credentialQuery(CredentialFormat.MSO_MDOC))),
                clientMetadata = ClientMetadata(
                    vpFormatsSupported = mapOf(
                        "mso_mdoc" to buildJsonObject {
                            put("deviceauth_alg_values", JsonArray(listOf(JsonPrimitive(-35))))
                        },
                    ),
                ),
            ),
        )

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.VP_FORMATS_NOT_SUPPORTED,
            assertIs<PresentationRequestValidationResult.Invalid>(result).error.code,
        )
    }

    @Test
    fun mdocEdDsaHolderAlgorithmIsAcceptedWhenAdvertisedByVerifier() {
        val request = request(
            dcqlQuery = DcqlQuery(credentials = listOf(credentialQuery(CredentialFormat.MSO_MDOC))),
            clientMetadata = ClientMetadata(
                vpFormatsSupported = mapOf(
                    "mso_mdoc" to buildJsonObject {
                        put("deviceauth_alg_values", JsonArray(listOf(JsonPrimitive(-8))))
                    },
                ),
            ),
        )

        val result = PresentationRequestValidator.validate(
            resolvedRequest = ResolvedAuthorizationRequest.UnsignedRequestObject(
                authorizationRequest = request,
                requestObject = "authenticated.request.object",
            ),
            transactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
            formatCapabilities = { ed25519Capabilities },
        )

        assertIs<PresentationRequestValidationResult.Valid>(result)
    }

    @Test
    fun verifierAndQueryMustShareTheSameSupportedFormat() {
        val result = validate(
            request(
                dcqlQuery = DcqlQuery(credentials = listOf(credentialQuery(CredentialFormat.MSO_MDOC))),
                clientMetadata = ClientMetadata(
                    vpFormatsSupported = mapOf("dc+sd-jwt" to JsonObject(emptyMap())),
                ),
            ),
        )

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.VP_FORMATS_NOT_SUPPORTED,
            assertIs<PresentationRequestValidationResult.Invalid>(result).error.code,
        )
    }

    @Test
    fun issuerAlgorithmConstraintsDoNotDescribeWalletKeySupport() {
        val result = validate(
            request(
                clientMetadata = ClientMetadata(
                    vpFormatsSupported = mapOf(
                        "dc+sd-jwt" to buildJsonObject {
                            put("sd-jwt_alg_values", JsonArray(listOf(JsonPrimitive("EdDSA"))))
                        },
                    ),
                ),
            ),
        )

        assertIs<PresentationRequestValidationResult.Valid>(result)
    }

    @Test
    fun transactionDataRequiresAnAvailableReferencedCredential() {
        val validation = assertIs<PresentationRequestValidationResult.Valid>(
            validate(
                request(transactionData = listOf(transactionData("payment"))),
                transactionDataTypes = TransactionDataTypeRegistry("payment"),
            )
        )

        val error = PresentationRequestValidator.validateTransactionDataCredentialAvailability(
            transactionData = validation.transactionData,
            availableCredentialQueryIds = emptySet(),
        )

        assertEquals(WalletPresentFunctionality2.OID4VPErrorCode.INVALID_TRANSACTION_DATA, error?.code)
    }

    @Test
    fun transactionDataAcceptsOneAvailableReferencedCredential() {
        val validation = assertIs<PresentationRequestValidationResult.Valid>(
            validate(
                request(transactionData = listOf(transactionData("payment"))),
                transactionDataTypes = TransactionDataTypeRegistry("payment"),
            )
        )

        val error = PresentationRequestValidator.validateTransactionDataCredentialAvailability(
            transactionData = validation.transactionData,
            availableCredentialQueryIds = setOf("pid"),
        )

        assertEquals(null, error)
    }

    @Test
    fun unsupportedResponseTypeReturnsProtocolErrorWhenDestinationIsUsable() {
        val result = validate(
            request(
                responseType = OpenID4VPResponseType.CODE,
                responseMode = OpenID4VPResponseMode.QUERY,
                responseUri = null,
                redirectUri = "https://verifier.example/callback",
            ),
        )

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.UNSUPPORTED_RESPONSE_TYPE,
            assertIs<PresentationRequestValidationResult.Invalid>(result).error.code,
        )
    }

    @Test
    fun missingNonceReturnsInvalidRequestWhenDestinationIsUsable() {
        val result = validate(request().copy(nonce = null))

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST,
            assertIs<PresentationRequestValidationResult.Invalid>(result).error.code,
        )
    }

    @Test
    fun missingDcqlQueryReturnsInvalidRequest() {
        val result = validate(request(dcqlQuery = null))

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST,
            assertIs<PresentationRequestValidationResult.Invalid>(result).error.code,
        )
    }

    @Test
    fun emptyDcqlQueryReturnsInvalidRequest() {
        val result = validate(request(dcqlQuery = DcqlQuery(credentials = emptyList())))

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST,
            assertIs<PresentationRequestValidationResult.Invalid>(result).error.code,
        )
    }

    @Test
    fun unavailableRequiredCredentialCombinationReturnsAccessDenied() {
        val query = DcqlQuery(
            credentials = listOf(credentialQuery()),
            credentialSets = listOf(CredentialSetQuery(options = listOf(listOf("pid")))),
        )

        val error = PresentationRequestValidator.validateCredentialAvailability(
            query = query,
            availableCredentialQueryIds = emptySet(),
        )

        assertEquals(WalletPresentFunctionality2.OID4VPErrorCode.ACCESS_DENIED, error?.code)
    }

    @Test
    fun oneAvailableCredentialSetAlternativeSatisfiesTheRequest() {
        val query = DcqlQuery(
            credentials = listOf(credentialQuery(), credentialQuery(id = "mdl")),
            credentialSets = listOf(
                CredentialSetQuery(options = listOf(listOf("mdl"), listOf("pid"))),
            ),
        )

        val error = PresentationRequestValidator.validateCredentialAvailability(
            query = query,
            availableCredentialQueryIds = setOf("pid"),
        )

        assertEquals(null, error)
    }

    @Test
    fun unsupportedScopeReturnsProtocolError() {
        val result = validate(request(dcqlQuery = null, scope = "unknown_scope"))

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.INVALID_SCOPE,
            assertIs<PresentationRequestValidationResult.Invalid>(result).error.code,
        )
    }

    @Test
    fun missingClientIdRemainsLocalBecauseResponseIsUnsafe() {
        assertFailsWith<IllegalArgumentException> {
            validate(request(clientId = null))
        }
    }

    @Test
    fun missingResponseDestinationRemainsLocal() {
        assertFailsWith<IllegalArgumentException> {
            validate(request(responseUri = null))
        }
    }

    @Test
    fun redirectModesRejectAmbiguousDestinations() {
        val callback = "https://verifier.example/callback"
        val modes = listOf(null, OpenID4VPResponseMode.FRAGMENT, OpenID4VPResponseMode.QUERY, OpenID4VPResponseMode.FORM_POST)
        for (mode in modes) {
            val ambiguous = request(redirectUri = callback).copy(responseMode = mode)
            assertFailsWith<IllegalArgumentException>("mode=$mode") { validate(ambiguous) }
        }
    }

    @Test
    fun invalidCallbacksCannotBeApprovedOrUsedToReportAnError() {
        val callback = request(responseMode = OpenID4VPResponseMode.QUERY, responseUri = null)
        val invalid = listOf(
            "relative/path", "demo:/return#", "demo:/bad%2", "demo:/a b", "javascript:alert(1)",
            "https:/no-host", "https://:443/return", "https://user@example.org", "https://example.org:65536",
            "https://[:::1]/return", "demo:/return?%73tate=old", "demo:/return?x=1&vp_token",
            "demo:/return?id_token=old", "demo:/return?error=denied", "demo:/return?error_description=x",
            "demo:/return?error_uri=x",
        )
        for (target in invalid) {
            val request = callback.copy(redirectUri = target)
            val resolved = ResolvedAuthorizationRequest.Plain(request, AuthenticatedClientFacts.redirectUriBound(request))
            assertFailsWith<IllegalArgumentException>(target) { validate(request, resolvedRequest = resolved) }
            val failure = assertFailsWith<UnsafePresentationErrorResponseException>(target) {
                val malformed = request.copy(nonce = null)
                validate(malformed, resolvedRequest = resolved.copy(authorizationRequest = malformed))
            }
            assertEquals(WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST, failure.error.code)
        }
    }

    @Test
    fun aRegisteredResponseUriCannotAuthorizeAnotherRedirect() = runTest {
        val registered = "https://registered.example/return"
        val trust = ClientIdTrustConfiguration(
            preRegisteredClients = mapOf("verifier" to ClientMetadata(redirectUris = listOf(registered))),
        )
        suspend fun resolve(target: String, responseUri: String?) = AuthorizationRequestResolver.resolve(
            requestUrl = request(
                clientId = "verifier",
                responseMode = OpenID4VPResponseMode.FRAGMENT,
                redirectUri = target,
                responseUri = responseUri,
            ).toHttpUrl(),
            fetchRequestUri = { _, _ -> error("Expected an inline request") },
            trustConfiguration = trust,
        )

        val valid = resolve(registered, null)
        assertIs<PresentationRequestValidationResult.Valid>(validate(valid.authorizationRequest, resolvedRequest = valid))
        val other = "https://other.example/return"
        assertFailsWith<IllegalArgumentException> { resolve(other, registered) }

        val changed = valid.authorizationRequest.copy(redirectUri = other)
        val stale = ResolvedAuthorizationRequest.Plain(changed, valid.client)
        assertFailsWith<IllegalArgumentException> { validate(changed, resolvedRequest = stale) }
        assertFailsWith<IllegalArgumentException> { PresentationRequestValidator.requireErrorResponseCanBeSent(stale) }

        val request = changed.copy(responseUri = registered)
        assertFailsWith<IllegalArgumentException> {
            WalletPresentFunctionality2.sendAuthorizationResponse(request, vpToken = "token").getOrThrow()
        }
        assertFailsWith<IllegalArgumentException> { WalletPresentFunctionality2.walletRejectHandling(request).getOrThrow() }
    }

    @Test
    fun stepwiseResolutionChecksTheCallbackEvenForTheDefaultFragmentMode() = runTest {
        suspend fun resolve(target: String) = WalletPresentFunctionality2.resolveAuthorizationRequest(
            request(clientId = "redirect_uri:$target", responseMode = null, responseUri = null).toHttpUrl(),
        )

        val target = "org.example.wallet:/return?via=%2Fapp"
        val resolved = resolve(target)
        assertEquals(target, resolved.redirectUri)
        assertEquals("$target#vp_token=a%2Bb", WalletPresentFunctionality2.sendAuthorizationResponse(resolved, "a+b").getOrThrow().getUrl)
        assertFailsWith<IllegalArgumentException> { resolve("$target#fragment") }
    }

    @Test
    fun directPostWithRedirectCanOnlyReportInvalidRequestToABoundResponseUri() {
        for (mode in OpenID4VPResponseMode.DIRECT_POST_RESPONSES) {
            val request = request(responseMode = mode, redirectUri = "https://verifier.example/other")
            val invalid = assertIs<PresentationRequestValidationResult.Invalid>(validate(request))
            assertEquals(WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST, invalid.error.code)
            assertFailsWith<UnsafePresentationErrorResponseException> {
                validate(request, resolvedRequest = ResolvedAuthorizationRequest.Plain(request))
            }
        }
    }

    @Test
    fun copiedRequestMustStillUseTheBoundDestinationForApprovalAndRefusal() {
        val original = request()
        val client = AuthenticatedClientFacts.registered(
            ClientMetadata(redirectUris = listOf(requireNotNull(original.responseUri))),
            original,
        )
        val changed = original.copy(responseUri = "https://verifier.example/other")
        val resolved = ResolvedAuthorizationRequest.Plain(changed, client)
        assertFailsWith<IllegalArgumentException> { validate(changed, resolvedRequest = resolved) }
        assertFailsWith<IllegalArgumentException> { PresentationRequestValidator.requireErrorResponseCanBeSent(resolved) }
    }

    @Test
    fun boundPlainRedirectRequestCanReturnAnErrorSafely() {
        val request = request(
            clientId = "redirect_uri:https://verifier.example/callback",
            responseMode = OpenID4VPResponseMode.FRAGMENT,
            responseUri = null,
            redirectUri = "https://verifier.example/callback",
            nonce = null,
        )

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST,
            assertIs<PresentationRequestValidationResult.Invalid>(
                validate(
                    request,
                    resolvedRequest = ResolvedAuthorizationRequest.Plain(
                        request,
                        id.waltid.openid4vp.wallet.request.AuthenticatedClientFacts.redirectUriBound(request),
                    ),
                ),
            ).error.code,
        )
    }

    @Test
    fun invalidCallbacksCannotBeApprovedOrUsedToReportAnError() {
        val callback = request(responseMode = OpenID4VPResponseMode.QUERY, responseUri = null)
        val invalid = listOf(
            "relative/path", "demo:/return#", "demo:/bad%2", "demo:/a b", "javascript:alert(1)",
            "https:/no-host", "https://:443/return", "https://user@example.org", "https://example.org:65536",
            "https://%2F/return", "https://%00/return", "http://%25/return", "https://%C0/return",
            "https://[:::1]/return", "demo:/return?%73tate=old", "demo:/return?x=1&vp_token",
            "demo:/return?id_token=old", "demo:/return?error=denied", "demo:/return?error_description=x",
            "demo:/return?error_uri=x",
        )
        for (target in invalid) {
            val request = callback.copy(redirectUri = target)
            val resolved = ResolvedAuthorizationRequest.Plain(request, AuthenticatedClientFacts.redirectUriBound(request))
            assertFailsWith<IllegalArgumentException>(target) { validate(request, resolvedRequest = resolved) }
            val failure = assertFailsWith<UnsafePresentationErrorResponseException>(target) {
                val malformed = request.copy(nonce = null)
                validate(malformed, resolvedRequest = resolved.copy(authorizationRequest = malformed))
            }
            assertEquals(WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST, failure.error.code)
        }
    }

    @Test
    fun aRegisteredResponseUriCannotAuthorizeAnotherRedirect() = runTest {
        val registered = "https://registered.example/return"
        val trust = ClientIdTrustConfiguration(
            preRegisteredClients = mapOf("verifier" to ClientMetadata(redirectUris = listOf(registered))),
        )
        suspend fun resolve(target: String, responseUri: String?) = AuthorizationRequestResolver.resolve(
            requestUrl = request(
                clientId = "verifier",
                responseMode = OpenID4VPResponseMode.FRAGMENT,
                redirectUri = target,
                responseUri = responseUri,
            ).toHttpUrl(),
            fetchRequestUri = { _, _ -> error("Expected an inline request") },
            trustConfiguration = trust,
        )

        val valid = resolve(registered, null)
        assertIs<PresentationRequestValidationResult.Valid>(validate(valid.authorizationRequest, resolvedRequest = valid))
        val other = "https://other.example/return"
        assertFailsWith<IllegalArgumentException> { resolve(other, registered) }

        val changed = valid.authorizationRequest.copy(redirectUri = other)
        val stale = ResolvedAuthorizationRequest.Plain(changed, valid.client)
        assertFailsWith<IllegalArgumentException> { validate(changed, resolvedRequest = stale) }
        assertFailsWith<IllegalArgumentException> { PresentationRequestValidator.requireErrorResponseCanBeSent(stale) }

        val request = changed.copy(responseUri = registered)
        assertFailsWith<IllegalArgumentException> {
            WalletPresentFunctionality2.sendAuthorizationResponse(request, vpToken = "token").getOrThrow()
        }
        assertFailsWith<IllegalArgumentException> { WalletPresentFunctionality2.walletRejectHandling(request).getOrThrow() }
    }

    @Test
    fun stepwiseResolutionChecksTheCallbackEvenForTheDefaultFragmentMode() = runTest {
        suspend fun resolve(target: String) = WalletPresentFunctionality2.resolveAuthorizationRequest(
            request(clientId = "redirect_uri:$target", responseMode = null, responseUri = null).toHttpUrl(),
        )

        val target = "org.example.wallet:/return?via=%2Fapp"
        val resolved = resolve(target)
        assertEquals(target, resolved.redirectUri)
        assertEquals("$target#vp_token=a%2Bb", WalletPresentFunctionality2.sendAuthorizationResponse(resolved, "a+b").getOrThrow().getUrl)
        for (invalid in listOf("$target#fragment", "https://%2F/return", "https://%00/return")) {
            val failure = assertFailsWith<IllegalArgumentException>(invalid) { resolve(invalid) }
            assertTrue(failure.message.orEmpty().contains("redirect_uri must be an absolute callback"))
        }
    }

    @Test
    fun mismatchedPlainRedirectRequestRemainsLocal() {
        val request = request(
            clientId = "redirect_uri:https://attacker.example/callback",
            responseMode = OpenID4VPResponseMode.FRAGMENT,
            responseUri = null,
            redirectUri = "https://verifier.example/callback",
            nonce = null,
        )

        assertFailsWith<IllegalArgumentException> {
            validate(request, resolvedRequest = ResolvedAuthorizationRequest.Plain(request))
        }
    }

    @Test
    fun validUnboundPlainDirectPostRequestCanProceedButCannotReturnAnError() {
        val request = request()
        val resolvedRequest = ResolvedAuthorizationRequest.Plain(request)

        assertIs<PresentationRequestValidationResult.Valid>(
            validate(request, resolvedRequest = resolvedRequest),
        )
        assertFailsWith<IllegalArgumentException> {
            PresentationRequestValidator.requireErrorResponseCanBeSent(resolvedRequest)
        }
    }

    @Test
    fun invalidPlainDirectPostRequestRemainsLocal() {
        val request = request(nonce = null)

        assertFailsWith<IllegalArgumentException> {
            validate(request, resolvedRequest = ResolvedAuthorizationRequest.Plain(request))
        }
    }

    @Test
    fun registeredPlainClientCanSendRejection() {
        val request = request(clientId = "verifier2", nonce = null)
        val resolvedRequest = ResolvedAuthorizationRequest.Plain(
            request,
            id.waltid.openid4vp.wallet.request.AuthenticatedClientFacts.registered(
                metadata = ClientMetadata(redirectUris = listOf("https://verifier.example/response")),
                request = request,
            ),
        )

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST,
            assertIs<PresentationRequestValidationResult.Invalid>(
                validate(request, resolvedRequest = resolvedRequest),
            ).error.code,
        )
    }

    @Test
    fun responseBoundPlainDirectPostRequestCanReturnAnErrorSafely() {
        val responseUri = "https://verifier.example/response"
        val request = request(
            clientId = "redirect_uri:$responseUri",
            responseUri = responseUri,
            nonce = null,
        )

        assertEquals(
            WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST,
            assertIs<PresentationRequestValidationResult.Invalid>(
                validate(
                    request,
                    resolvedRequest = ResolvedAuthorizationRequest.Plain(
                        request,
                        id.waltid.openid4vp.wallet.request.AuthenticatedClientFacts.redirectUriBound(request),
                    ),
                ),
            ).error.code,
        )
    }

    @Test
    fun protocolErrorsArePreservedAcrossResponseTrustStates() {
        val cases = listOf(
            request(nonce = null) to WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST,
            request(dcqlQuery = null) to WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST,
            request(dcqlQuery = null, scope = "unknown") to WalletPresentFunctionality2.OID4VPErrorCode.INVALID_SCOPE,
            request(responseType = OpenID4VPResponseType.CODE) to WalletPresentFunctionality2.OID4VPErrorCode.UNSUPPORTED_RESPONSE_TYPE,
            request(dcqlQuery = DcqlQuery(credentials = emptyList())) to WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST,
            request(dcqlQuery = DcqlQuery(credentials = listOf(credentialQuery(CredentialFormat.AC_VP)))) to
                WalletPresentFunctionality2.OID4VPErrorCode.VP_FORMATS_NOT_SUPPORTED,
            request(transactionData = listOf(transactionData("unknown"))) to
                WalletPresentFunctionality2.OID4VPErrorCode.INVALID_TRANSACTION_DATA,
        )
        for ((request, code) in cases) {
            val authenticated = ResolvedAuthorizationRequest.AuthenticatedRequestObject(
                authorizationRequest = request,
                requestObject = "verified.request.object",
                authentication = RequestObjectAuthentication(PreRegistered("verifier"), "ES256", null),
            )
            val expected = assertIs<PresentationRequestValidationResult.Invalid>(
                validate(request, resolvedRequest = authenticated),
            ).error
            assertEquals(code, expected.code)
            val unbound = ResolvedAuthorizationRequest.Plain(request)
            val failure = assertFailsWith<UnsafePresentationErrorResponseException> {
                validate(request, resolvedRequest = unbound)
            }
            assertEquals(expected, failure.error)
            assertEquals(
                "An Authorization Request must bind its response destination before an error response can be sent safely",
                failure.responseSafetyFailure.message,
            )
            assertSame(failure.responseSafetyFailure, failure.cause)
            assertTrue(requireNotNull(failure.message).contains(expected.message))
            assertTrue(requireNotNull(failure.message).contains(requireNotNull(failure.responseSafetyFailure.message)))
            assertFailsWith<IllegalArgumentException> {
                PresentationRequestValidator.requireErrorResponseCanBeSent(unbound)
            }
            val bound = request.copy(clientId = "redirect_uri:${request.responseUri}")
            assertEquals(expected, assertIs<PresentationRequestValidationResult.Invalid>(
                validate(bound, resolvedRequest = ResolvedAuthorizationRequest.Plain(
                    bound, AuthenticatedClientFacts.redirectUriBound(bound),
                )),
            ).error)
        }
    }

    @Test
    fun unusableResponseChannelsDoNotMaskMissingNonce() {
        val cases = listOf(
            request(clientId = null),
            request(responseMode = OpenID4VPResponseMode.FRAGMENT, responseUri = null),
            request(responseMode = OpenID4VPResponseMode.DC_API, responseUri = null),
            request().copy(responseMode = null, responseType = null),
        )
        for (request in cases) {
            val failure = assertFailsWith<UnsafePresentationErrorResponseException> {
                validate(request.copy(nonce = null))
            }
            assertEquals(WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST, failure.error.code)
            assertEquals("Authorization Request nonce is required", failure.error.message)
            assertTrue(requireNotNull(failure.responseSafetyFailure.message).isNotBlank())
        }
    }

    @Test
    fun credentialAvailabilityErrorIsRetainedWhenReportingIsUnsafe() {
        val error = requireNotNull(PresentationRequestValidator.validateCredentialAvailability(
            query = requireNotNull(request().dcqlQuery), availableCredentialQueryIds = emptySet(),
        ))
        val failure = assertFailsWith<UnsafePresentationErrorResponseException> {
            PresentationRequestValidator.requireErrorResponseCanBeSent(ResolvedAuthorizationRequest.Plain(request()), error)
        }
        assertSame(error, failure.error)
        assertEquals(WalletPresentFunctionality2.OID4VPErrorCode.ACCESS_DENIED, failure.error.code)
    }

    private fun validate(
        request: AuthorizationRequest,
        transactionDataTypes: TransactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
        resolvedRequest: ResolvedAuthorizationRequest = ResolvedAuthorizationRequest.UnsignedRequestObject(
            authorizationRequest = request,
            requestObject = "authenticated.request.object",
        ),
    ): PresentationRequestValidationResult = PresentationRequestValidator.validate(
        resolvedRequest = resolvedRequest,
        transactionDataTypeRegistry = transactionDataTypes,
        formatCapabilities = { p256Capabilities },
    )

    private fun request(
        clientId: String? = "did:jwk:verifier",
        responseType: OpenID4VPResponseType = OpenID4VPResponseType.VP_TOKEN,
        responseMode: OpenID4VPResponseMode? = OpenID4VPResponseMode.DIRECT_POST,
        responseUri: String? = "https://verifier.example/response",
        redirectUri: String? = null,
        nonce: String? = "nonce",
        dcqlQuery: DcqlQuery? = DcqlQuery(credentials = listOf(credentialQuery())),
        scope: String? = null,
        clientMetadata: ClientMetadata? = null,
        transactionData: List<String>? = null,
    ) = AuthorizationRequest(
        clientId = clientId,
        responseType = responseType,
        responseMode = responseMode,
        responseUri = responseUri,
        redirectUri = redirectUri,
        nonce = nonce,
        dcqlQuery = dcqlQuery,
        scope = scope,
        clientMetadata = clientMetadata,
        transactionData = transactionData,
    )

    private fun credentialQuery(
        format: CredentialFormat = CredentialFormat.DC_SD_JWT,
        id: String = "pid",
    ) = CredentialQuery(
        id = id,
        format = format,
        meta = NoMeta,
    )

    private fun transactionData(type: String): String = buildJsonObject {
        put("type", type)
        put("credential_ids", JsonArray(listOf(JsonPrimitive("pid"))))
    }.toString().encodeToByteArray().encodeToBase64Url()
}
