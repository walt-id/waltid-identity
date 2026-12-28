package id.walt.issuer2.controller.openapi

import id.walt.openid4vci.clientauth.attestation.ClientAttestationHeaders
import id.walt.openid4vci.errors.CredentialError
import id.walt.openid4vci.errors.NotificationError
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.metadata.issuer.CredentialIssuerMetadataJwt
import id.walt.openid4vci.metadata.oauth.AuthorizationServerMetadata
import id.walt.openid4vci.requests.credential.encryption.CredentialEncryptionProfile
import id.walt.openid4vci.responses.challenge.AttestationChallengeResponse
import id.walt.openid4vci.responses.par.PushedAuthorizationResponse
import io.github.smiley4.ktoropenapi.config.ResponseConfig
import io.github.smiley4.ktoropenapi.config.RouteConfig
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.swagger.v3.oas.models.media.ObjectSchema
import io.swagger.v3.oas.models.media.StringSchema
import kotlinx.serialization.json.JsonObject

object OpenId4VciRoutesDocs {
    internal val replayUnavailable: ResponseConfig.() -> Unit = {
        description = "Issuer2 could not record the DPoP proof. Retry with a fresh proof."
        body<OAuthError> {
            example("Replay protection unavailable") {
                value = OAuthError("temporarily_unavailable", "DPoP proof replay store is unavailable")
            }
        }
    }

    internal val protectedResourceUnauthorized: ResponseConfig.() -> Unit = {
        description = "Access token or DPoP proof is missing or invalid."
        header<String>(HttpHeaders.WWWAuthenticate) {
            description = """Bearer or DPoP authentication challenge. A reused proof returns DPoP error="invalid_dpop_proof"."""
        }
        body<OAuthError>()
    }

    // RFC 7636 Appendix B; examples only. Wallets generate a fresh verifier for each authorization.
    const val PKCE_VERIFIER_EXAMPLE = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
    val pkceAuthorizationExample: Map<String, List<String>> = mapOf(
        "response_type" to listOf("code"), "client_id" to listOf("wallet"),
        "redirect_uri" to listOf("https://example.com"),
        "code_challenge" to listOf("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"),
        "code_challenge_method" to listOf("S256"),
    )
    val pkceTokenExample: Map<String, List<String>> = mapOf(
        "grant_type" to listOf("authorization_code"), "client_id" to listOf("wallet"),
        "redirect_uri" to listOf("https://example.com"), "code" to listOf("<authorization-code>"),
        "code_verifier" to listOf(PKCE_VERIFIER_EXAMPLE),
    )

    const val OPENID4VCI_TAG = "Issuer Service API v2 - OpenID4VCI"

    fun credentialIssuerMetadata(): RouteConfig.() -> Unit = {
        tags = listOf(OPENID4VCI_TAG)
        summary = "Get Credential Issuer metadata"
        description = "Set issuerRegistrationCertificate in credential-issuer-metadata.conf to publish the registrar-issued " +
                "JWT in a top-level issuer_info entry with format registration_cert in both JSON and signed metadata."
        request {
            headerParameter<String>("Accept") {
                required = false
                description =
                    "Use application/jwt or application/openidvci-issuer-metadata+jwt for signed metadata; defaults to application/json."
            }
        }
        response {
            HttpStatusCode.OK to {
                description = "Unsigned JSON or signed OpenID4VCI Credential Issuer metadata"
                body<JsonObject> {
                    mediaTypes(ContentType.Application.Json)
                }
                body<String> {
                    mediaTypes(
                        ContentType.parse(CredentialIssuerMetadataJwt.MEDIA_TYPE),
                        ContentType.parse(CredentialIssuerMetadataJwt.TYPED_MEDIA_TYPE),
                    )
                }
            }
        }
    }

    fun authorizationServerMetadata(): RouteConfig.() -> Unit = {
        tags = listOf(OPENID4VCI_TAG)
        summary = "Get Authorization Server metadata"
        description = "Returns OAuth Authorization Server metadata as JSON. When metadata signing is enabled, " +
                "`signed_metadata` contains a signed JWT as defined by [RFC 8414 §2.1](https://www.rfc-editor.org/rfc/rfc8414.html#section-2.1). " +
                "The field is omitted when signing is not configured. challenge_endpoint is included when attestation challenges are enabled."
        response {
            HttpStatusCode.OK to {
                description = "OAuth Authorization Server metadata"
                body<AuthorizationServerMetadata> {
                    mediaTypes(ContentType.Application.Json)
                }
            }
            HttpStatusCode.InternalServerError to {
                description = "Metadata signing failed. No unsigned metadata fallback is returned."
            }
        }
    }

    fun jwtVcIssuerMetadata(): RouteConfig.() -> Unit = {
        tags = listOf(OPENID4VCI_TAG)
        summary = "Get SD-JWT VC issuer metadata"
        response {
            HttpStatusCode.OK to {
                description = "SD-JWT VC issuer metadata"
                body<JsonObject>()
            }
        }
    }

    fun vctTypeMetadata(): RouteConfig.() -> Unit = {
        tags = listOf(OPENID4VCI_TAG)
        summary = "Get SD-JWT VC type metadata"
        description = "Look up type metadata this issuer stores. Self-hosted HTTPS vct values are served at " +
                "`/.well-known/vct/{type}` and `/openid4vci/{type}`. A configured URN such as `urn:eudi:pid:1` " +
                "is served from those same routes by identifier. SD-JWT VC retrieves HTTPS type metadata from the " +
                "vct URL itself; this route is the issuer's lookup, not that resolution rule. Unknown types, " +
                "external HTTPS vct values, and reserved OpenID4VCI path names return 404."
        request {
            pathParameter<String>("type")
        }
        response {
            HttpStatusCode.OK to {
                description = "SD-JWT VC type metadata"
                body<JsonObject>()
            }
            HttpStatusCode.NotFound to {
                description = "The type is unknown, is an external HTTPS vct, or uses a reserved protocol path name."
            }
        }
    }

    fun jwks(): RouteConfig.() -> Unit = {
        summary = "Get issuer JWKS"
        response {
            HttpStatusCode.OK to {
                description = "Issuer public keys"
                body<JsonObject>()
            }
        }
    }

    fun credentialOffer(): RouteConfig.() -> Unit = {
        summary = "Get credential offer"
        description = "Resolve a credential offer by issuance session ID."
        request {
            queryParameter<String>("id")
        }
        response {
            HttpStatusCode.OK to {
                description = "Credential offer"
                body<JsonObject>()
            }
        }
    }

    private const val ATTESTATION_CHALLENGE_RETRY =
        " When challenges are enabled, include the challenge in a freshly signed client attestation PoP JWT. " +
        "HTTP 400 use_attestation_challenge returns a fresh value in OAuth-Client-Attestation-Challenge. " +
        "Retry the same request with a newly signed PoP (new jti) containing that value in its challenge claim. " +
        "A valid challenge is reusable across PAR, TOKEN and refresh until expiry; it is separate from c_nonce."

    fun challenge(): RouteConfig.() -> Unit = {
        summary = "Client attestation challenge"
        description = "Unauthenticated endpoint accepting an empty POST body. Enabled by the client-attestation " +
                "challenge configuration and advertised as challenge_endpoint in authorization server metadata."
        response {
            HttpStatusCode.OK to {
                description = "Signed attestation_challenge; Cache-Control: no-store"
                header<String>(HttpHeaders.CacheControl) { description = "no-store" }
                body<AttestationChallengeResponse> {
                    example("Attestation challenge") {
                        value = AttestationChallengeResponse("<signed-challenge>")
                    }
                }
            }
            HttpStatusCode.NotFound to { description = "Attestation challenges are disabled" }
            HttpStatusCode.InternalServerError to {
                description = "Challenge issuance failed (server_error)"
                body<OAuthError>()
            }
        }
    }

    fun pushedAuthorizationRequest(): RouteConfig.() -> Unit = {
        summary = "Pushed Authorization Request (PAR)"
        description = "Submit authorization parameters and receive a request_uri (RFC 9126). " +
                "To bind the code to a key, send dpop_jkt, a DPoP header proof for this endpoint, or both with the same key." +
                ATTESTATION_CHALLENGE_RETRY
        request {
            body(ObjectSchema().apply {
                addProperty("redirect_uri", StringSchema().minLength(1).pattern("""\S"""))
                required = listOf("redirect_uri")
                additionalProperties = StringSchema()
            }) {
                required = true
                description = "Form-encoded authorization parameters. Every pushed request must include a nonblank redirect_uri, " +
                        "even if the client has a registered callback. Optional dpop_jkt is an unpadded base64url-encoded SHA-256 JWK thumbprint."
                example("S256 PKCE authorization") { value = pkceAuthorizationExample.mapValues { it.value.single() } }
                example("Authorization with DPoP key binding") {
                    value = pkceAuthorizationExample.mapValues { it.value.single() } +
                            ("dpop_jkt" to "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs")
                }
                mediaTypes(ContentType.Application.FormUrlEncoded)
            }
            headerParameter<String>("DPoP") {
                required = false
                description = "RFC 9449 DPoP proof JWT for the PAR endpoint. When dpop_jkt is also sent, it must match the proof key."
            }
        }
        response {
            HttpStatusCode.Created to {
                description = "PAR response with request_uri"
                body<PushedAuthorizationResponse>()
            }
            HttpStatusCode.BadRequest to {
                description = "Invalid PAR request, or use_attestation_challenge with OAuth-Client-Attestation-Challenge header"
                header<String>(ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE) {
                    description = "Fresh challenge for a retry with a newly signed attestation PoP"
                }
                body<OAuthError> {
                    example("Retry with a fresh attestation PoP") {
                        value = OAuthError("use_attestation_challenge", "A valid client attestation challenge is required")
                    }
                }
            }
            HttpStatusCode.ServiceUnavailable to replayUnavailable
            HttpStatusCode.InternalServerError to {
                description = "PAR processing failed"
                body<OAuthError>()
            }
        }
    }

    fun authorize(): RouteConfig.() -> Unit = {
        summary = "Authorization endpoint"
        description =
            "When requirePkce is true in issuer-service.conf, authorization-code requests require S256 PKCE. " +
                "When enforcePushedAuthorizationRequests is true, use /par first, then /authorize?client_id=wallet&request_uri=urn:ietf:params:oauth:request_uri:example. " +
                "For PKCE, include code_challenge and code_challenge_method=S256 as shown in the PAR example and retain the verifier for /token. " +
                "For direct authorization, dpop_jkt can bind the code to a DPoP key. With request_uri, the binding comes from PAR. " +
                "An exact registeredParErrorCallbacks match can start external login for a rejected PAR visit. An ID token verified against idTokenTrust is required for the HTTP 303 error response. Only direct requests retain wallet state."
        response {
            HttpStatusCode.Found to {
                description = "Redirect containing authorization response parameters"
            }
            HttpStatusCode.BadRequest to {
                description = "Local OAuth error when registration or external login is unavailable"
            }
        }
    }

    fun externalOAuthCallback(): RouteConfig.() -> Unit = {
        hidden = true
    }

    fun externalLogin(): RouteConfig.() -> Unit = {
        hidden = true
    }

    fun token(): RouteConfig.() -> Unit = {
        summary = "Token endpoint"
        description = "A DPoP proof binds the issued access token to the proof key." +
                " A pre-authorized grant that reaches its transaction code attempt limit closes the issuance session." +
                ATTESTATION_CHALLENGE_RETRY
        request {
            body<Map<String, List<String>>> {
                description = "Token parameters (form-encoded). Include code_verifier when PKCE was used. A PKCE failure requires a new authorization code."
                mediaTypes(ContentType.Application.FormUrlEncoded)
                example("S256 authorization-code exchange") { value = pkceTokenExample }
            }
            headerParameter<String>("DPoP") {
                required = false
                description = "Fresh RFC 9449 proof JWT for /token. Required for every grant when requireDpop is true " +
                        "(default false), or when redeeming a DPoP-bound authorization code or refresh token. " +
                        "For a bound grant, use the key already associated with it."
            }
        }
        response {
            HttpStatusCode.OK to {
                description = "Access token response"
                body<JsonObject>()
            }
            HttpStatusCode.BadRequest to {
                description = "Invalid token request. For use_attestation_challenge, retry with a newly signed attestation PoP containing " +
                        "the challenge from the OAuth-Client-Attestation-Challenge response header. An invalid DPoP proof, or a missing " +
                        "proof with requireDpop=true, fails before grant consumption. A valid proof from the wrong key for a bound " +
                        "authorization code consumes the code. A missing proof for a bound code with requireDpop=false also consumes " +
                        "it. Start authorization again after either case."
                header<String>(ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE) {
                    description = "Fresh challenge for a retry with a newly signed attestation PoP"
                }
                body<OAuthError> {
                    example("Retry with a fresh attestation PoP") {
                        value = OAuthError("use_attestation_challenge", "A valid client attestation challenge is required")
                    }
                }
            }
            HttpStatusCode.Unauthorized to {
                description = "Client authentication failed"
                body<OAuthError>()
            }
            HttpStatusCode.ServiceUnavailable to replayUnavailable
            HttpStatusCode.InternalServerError to {
                description = "Token processing failed"
                body<OAuthError>()
            }
        }
    }

    fun credential(): RouteConfig.() -> Unit = {
        summary = "Credential endpoint"
        description = """
            Issue one or more credentials for a single credential target. Plaintext JSON and encrypted
            JWT requests are accepted.

            Select one authorized credential target using either `credential_identifier` or
            `credential_configuration_id`. All credentials returned by one request share that target's
            format and dataset. Send separate requests for different formats or datasets.

            When sending `proofs`, choose one proof type supported by the selected configuration's
            `proof_types_supported`; do not combine `jwt` and `attestation` in the same request.

            - `proofs.jwt`: an array of holder-signed JWTs with protected header `typ: openid4vci-proof+jwt`.
              The nested-attestation examples include the holder's public `jwk` (or DID URL `kid` for W3C) and the attester-signed
              compact JWT in the protected `key_attestation` header. The outer signing key must appear
              in that attestation's `attested_keys`. The outer payload has an integer `iat`, the issuer's
              `nonce`, and an `aud` string exactly matching the Credential Issuer Identifier; audience
              arrays are rejected. If `iss` is supplied, use the wallet's client ID; omit it for anonymous
              pre-authorized access. A nested attestation is required when JWT metadata includes
              `key_attestations_required`, and optional otherwise.
            - `proofs.attestation`: an array containing exactly one attester-signed key-attestation JWT.
              It has no outer holder signature. Its protected header has `typ: key-attestation+jwt`,
              and its payload contains `iat`, `nonce`, and a non-empty `attested_keys` array of public JWKs.
              The examples also include `exp`, which is required for nested key attestations.

            Obtain `c_nonce` from the advertised `nonce_endpoint` before requesting an attestation
            from the Wallet Provider, and put that value in the attestation's `nonce`. For nested
            attestations, the outer proof must also carry a valid issuer nonce. Use algorithms advertised
            for the selected proof type; both signatures in the nested examples use ES256.
            Both attestation approaches use `keyAttestationConfig` trust, independently of OAuth
            client-attestation trust. With X.509 trust, the attester supplies its leaf-first `x5c` chain.

            W3C JWT credentials require a verified holder DID for each selected key. The W3C examples
            put a DID verification method URL in each attested JWK's `kid`. This library convention
            is supported for both nested and standalone attestations; OpenID4VCI does not prescribe it.
            The issuer resolves each reference, checks the public key matches the attested JWK,
            and requires the DID method to be advertised in `cryptographic_binding_methods_supported`.
            The attestation's header `kid` or `x5c` identifies its signer and cannot supply a holder DID.

            For plain JWT proofs, each proof requests one credential; multiple proofs require
            `batch_credential_issuance` and must respect its advertised `batch_size`.
            For either attestation approach, this issuer selects each distinct attested holder key.
            The attestation examples carry two attested keys
            in one attestation and therefore request two credentials, including when nested in one JWT.

            Examples are illustrative and cannot be submitted unchanged. The attestation examples
            have decodable JWT headers and payloads, but placeholder signatures and an `x5c` certificate
            placeholder. Obtain a real signed attestation for your wallet keys, use fresh timestamps
            and nonces, replace the issuer URL and credential selector, and sign any outer JWT proof.
            A `credential_identifier` from the token response can replace `credential_configuration_id`.
            See [OpenID4VCI proof types](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0-final.html#appendix-F).

            Multiple proofs when batch issuance is disabled, or more proofs than the advertised limit,
            return `invalid_credential_request`. Invalid proof signatures return `invalid_proof`.
            If two credential copies would bind to the same holder key, the whole request
            returns `invalid_proof` before status reservation, signing, or
            deferred acceptance. The wallet can retry with distinct keys.
            A configured status object or flat W3C status array is shared by every copy, including
            repeated issuance. Shared references make those copies linkable and revoking one affects all.
            Flat SD-JWT VC/mdoc `credentialStatus` arrays provide one preallocated status object per copy;
            nested W3C arrays provide one complete status group per copy.
            After proof validation the issuer atomically reserves unused groups in verified binding order.
            Status reference uniqueness is shared across profiles using the same Redis consumption ledger;
            profile and operation ownership are retained internally, and retries recover their assignments.
            With insufficient groups, the Credential Request returns `invalid_credential_request` before
            signing and consumes no entries. A deferred poll returns `credential_request_denied` and
            invalidates the transaction ID. The wallet can send a new Credential Request for that item
            with fewer proofs.
            This requires Redis persistence and works with both offered and offerless profile-derived
            sessions. The caller remains responsible for allocating and managing the status entries.
            Different `credentials[]` items can supply different statuses, each used for its corresponding item.
            These rules apply to both single-profile and multi-credential offers.

            When several authorized datasets share a configuration, selecting it by
            `credential_configuration_id` is ambiguous and returns `invalid_credential_request`.
            Request `authorization_details` during authorization or token exchange to obtain dataset
            identifiers, then send a separate request using `credential_identifier` for each dataset.

            The mdoc and its document signer must both have time remaining at the actual issuance instant,
            even when the MSO records a rounded signing time. An exhausted window or an expiry beyond the
            signer's validity returns HTTP 400 with `credential_request_denied`.
            The same denial applies if the signer is not yet active or a fixed `validFrom` precedes
            the signing time recorded at redemption.
        """.trimIndent()
        request {
            headerParameter<String>("Authorization") {
                required = true
                description = "Bearer or DPoP access-token authorization"
            }
            headerParameter<String>("DPoP") {
                required = false
                description = "Required when presenting a DPoP-bound access token"
            }
            body<JsonObject> {
                description = "Credential request"
                mediaTypes(ContentType.Application.Json)
                example("[SD-JWT][jwt + key_attestation][two attested keys]") {
                    value = Issuer2RequestExamples.SD_JWT_CREDENTIAL_REQUEST_WITH_KEY_ATTESTATION
                }
                example("[mdoc][jwt + key_attestation][two attested keys]") {
                    value = Issuer2RequestExamples.MDOC_CREDENTIAL_REQUEST_WITH_KEY_ATTESTATION
                }
                example("[SD-JWT][attestation][two attested keys]") {
                    value = Issuer2RequestExamples.SD_JWT_CREDENTIAL_REQUEST_WITH_ATTESTATION_PROOF
                }
                example("[mdoc][attestation][two attested keys]") {
                    value = Issuer2RequestExamples.MDOC_CREDENTIAL_REQUEST_WITH_ATTESTATION_PROOF
                }
                example("[W3C][jwt + key_attestation][two holder DIDs]") {
                    value = Issuer2RequestExamples.W3C_CREDENTIAL_REQUEST_WITH_KEY_ATTESTATION
                }
                example("[W3C][attestation][two holder DIDs]") {
                    value = Issuer2RequestExamples.W3C_CREDENTIAL_REQUEST_WITH_ATTESTATION_PROOF
                }
                example("[batch][credential_configuration_id][two JWT proofs]") {
                    value = Issuer2RequestExamples.BATCH_CREDENTIAL_REQUEST_BY_CONFIGURATION_ID
                }
                example("[batch][credential_identifier][two JWT proofs]") {
                    value = Issuer2RequestExamples.BATCH_CREDENTIAL_REQUEST_BY_CREDENTIAL_IDENTIFIER
                }
            }
            body<String> {
                description = "Encrypted Credential Request as compact JWE"
                mediaTypes(ContentType.parse(CredentialEncryptionProfile.MEDIA_TYPE_JWT))
            }
        }
        response {
            HttpStatusCode.OK to {
                description = "Credential response"
                body<JsonObject> {
                    example("Batch credential response") {
                        value = Issuer2RequestExamples.BATCH_CREDENTIAL_RESPONSE
                    }
                }
                body<String> {
                    mediaTypes(ContentType.parse(CredentialEncryptionProfile.MEDIA_TYPE_JWT))
                }
            }
            HttpStatusCode.Accepted to {
                description = "Deferred issuance accepted; poll deferred_credential_endpoint using transaction_id after interval seconds"
                body<id.walt.openid4vci.responses.credential.CredentialResponse>()
                body<String> {
                    mediaTypes(ContentType.parse(CredentialEncryptionProfile.MEDIA_TYPE_JWT))
                }
            }
            HttpStatusCode.BadRequest to {
                description = "Invalid credential request or issuance denied by the issuer"
                body<CredentialError>()
            }
            HttpStatusCode.Unauthorized to protectedResourceUnauthorized
            HttpStatusCode.Forbidden to {
                description = "Credential access is insufficiently scoped"
                body<OAuthError>()
            }
            HttpStatusCode.UnsupportedMediaType to {
                description = "Unsupported credential request media type"
                body<CredentialError>()
            }
            HttpStatusCode.InternalServerError to {
                description = "Credential processing failed"
                body<OAuthError>()
            }
            HttpStatusCode.ServiceUnavailable to replayUnavailable
        }
    }

    fun notification(): RouteConfig.() -> Unit = {
        summary = "Notification endpoint"
        description = "OpenID4VCI 1.0 notification endpoint. The wallet reports credential_accepted, credential_failure, or credential_deleted."
        request {
            headerParameter<String>("Authorization") {
                required = true
                description = "Bearer or DPoP access token from the token endpoint"
            }
            headerParameter<String>("DPoP") {
                required = false
                description = "Required when presenting a DPoP-bound access token"
            }
            body<JsonObject> {
                description = "Notification request"
                mediaTypes(ContentType.Application.Json)
            }
        }
        response {
            HttpStatusCode.UnsupportedMediaType to {
                description = "Content-Type must be application/json; media-type parameters are accepted. Missing or unsupported content types return 415."
            }
            HttpStatusCode.NoContent to {
                description = "Notification accepted"
            }
            HttpStatusCode.BadRequest to {
                description = "Invalid notification request or notification id"
                body<NotificationError>()
            }
            HttpStatusCode.Unauthorized to protectedResourceUnauthorized
            HttpStatusCode.ServiceUnavailable to replayUnavailable
        }
    }

    fun nonce(): RouteConfig.() -> Unit = {
        summary = "Nonce endpoint"
        description = "Return a signed OpenID4VCI c_nonce. This endpoint is not protected by an access token."
        response {
            HttpStatusCode.OK to {
                description = "Nonce response"
                body<JsonObject>()
            }
            HttpStatusCode.InternalServerError to {
                description = "Nonce generation failed"
                body<OAuthError>()
            }
        }
    }
}
