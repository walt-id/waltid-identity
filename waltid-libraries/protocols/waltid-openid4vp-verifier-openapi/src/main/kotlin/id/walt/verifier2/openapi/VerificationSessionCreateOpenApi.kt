package id.walt.verifier2.openapi

import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.DcApiAnnexCFlowSetup
import id.walt.verifier2.data.DcApiAnnexDFlowSetup
import id.walt.verifier2.data.VerificationSessionSetup
import id.walt.verifier2.handlers.sessioncreation.VerificationSessionCreationResponse
import io.github.smiley4.ktoropenapi.config.RouteConfig
import io.ktor.http.*

object VerificationSessionCreateOpenApi {

    private const val DOCUMENTATION_URL_PLACEHOLDER =
        "<a href='https://docs.walt.id/enterprise-stack/services/verifier2-service/overview'>the docs</a>"

    val createDocs: RouteConfig.() -> Unit = {
        summary = "Create new verification session"
        description = """
            Creates a new verification session with a DCQL query specifying which credentials and claims are required, along with optional verification policies.
            
            Registration certificates with `format: "registration_cert"` in `core_flow.verifier_info` are checked before a session is stored. Generic `jwt` items do not enable this check.
            Every credential type and claim alternative must be permitted within each certificate's `credential_ids` scope.
            Invalid certificates, invalid scopes and unregistered requests return a structured HTTP 400 error.
            Wallets still authenticate the verifier and validate registrar trust and registration status.

            **Use Cases:**
            - Request identity credentials from wallet holders
            - Verify specific claims from verifiable credentials
            - Apply verification policies (signature validation, revocation checks, status list validation)
            - Support multiple credential formats (JWT VC, SD-JWT VC, ISO mDoc)
            
            **Important Notes:**
            - Returns both bootstrap and full authorization request URLs for wallet interaction
            - The webhook VC policy sends the credential body and a UTF-8 percent-encoded X-Verification-Session-Id header to its configured URL. Decode the ID once.
            - A non-2xx JSON policy response is reported in the configured session callback's matching policy result. The denial also appears in failure.violations when failure.type is vc_policy_violations. If the session retention limit omits the provider body, result_truncated is true and the failed result retains a bounded error and credential attribution.
            - Supports multiple verification policies including signature, revocation, status list, and VICAL validation
            - DCQL query allows requesting specific claims from credentials using JSON path notation
            - Sessions expire after 10 minutes if unused and are retained for 10 years by default
            - session_usage selects single_attempt (any outcome final), single_success (failures retry), or reusable
            - session_usage overrides reattemptable; omitting it preserves existing behavior
            - Session status can be tracked via SSE events endpoint
            
            For more information, see: $DOCUMENTATION_URL_PLACEHOLDER
        """.trimIndent()

        request {
            headerParameter<String>("X-Request-Id") {
                description = "Optional request ID for tracing"
            }
            body<VerificationSessionSetup> {
                required = true
                description = "Verification session setup with DCQL query and optional policies"

                // W3C VC Examples

                example("[openid4vp-http][w3c vc] default jwt_vc_json") { value = Verifier2OpenApiExamples.openid4vpHttpW3cVcDefault }
                example("[openid4vp-http][w3c vc] basic w3c policies (signature, expiration, not-before, allowed-issuer, regex)") {
                    value = Verifier2OpenApiExamples.openid4vpHttpW3cVcBasic
                }
                example("[openid4vp-http][w3c vc] credential status for BitstringStatusList") {
                    value = Verifier2OpenApiExamples.openid4vpHttpW3cVcCredentialStatusBitstringStatusList
                }
                example("[openid4vp-http][w3c vc] credential status for BitstringStatusList (multiple allowed values)") {
                    value = Verifier2OpenApiExamples.openid4vpHttpW3cVcCredentialStatusBitstringStatusListMultipleValues
                }
                example("[openid4vp-http][w3c vc] credential status for multiple BitstringStatusList") {
                    value = Verifier2OpenApiExamples.openid4vpHttpW3cVcCredentialStatusMultipleBitstringStatusList
                }
                example("[openid4vp-http][w3c vc] webhook") { value = Verifier2OpenApiExamples.openid4vpHttpW3cVcWebhook }

                example("[openid4vp-http][w3c vc] presentation policies (jwt_vc_json/*)") {
                    value = Verifier2OpenApiExamples.openid4vpHttpW3cVcPresentation
                }

                example("[openid4vp-http][w3c vc] DCQL: W3C credential with path-based claims") {
                    value = Verifier2OpenApiExamples.w3cPlusPath
                }
                example("[openid4vp-http][w3c vc] DCQL: W3C credential with empty meta") { value = Verifier2OpenApiExamples.emptyMeta }
                example("[openid4vp-http][w3c vc] DCQL: Nested presentation request for W3C credentials") {
                    value = Verifier2OpenApiExamples.nestedPresentationRequestW3C
                }
                example("[openid4vp-http][w3c vc] DCQL: Nested presentation request with multiple claims") {
                    value = Verifier2OpenApiExamples.nestedPresentationRequestWithMultipleClaims
                }
                example("[openid4vp-http][w3c vc] DCQL: W3C credential with type values only") {
                    value = Verifier2OpenApiExamples.w3cTypeValues
                }
                example("[openid4vp-http][w3c vc] DCQL: W3C credential without claims") {
                    value = Verifier2OpenApiExamples.W3CWithoutClaims
                }
                example("[openid4vp-http][w3c vc] DCQL: W3C credential with claims and value constraints") {
                    value = Verifier2OpenApiExamples.W3CWithClaimsAndValues
                }

                // IETF SD-JWT VC Examples
                example("[openid4vp-http][ietf sd-jwt vc] default dc+sd-jwt") {
                    value = Verifier2OpenApiExamples.openid4vpHttpSdJwtVcDefault
                }
                example("[openid4vp-http][ietf sd-jwt vc] expiration_duration") {
                    value = Verifier2OpenApiExamples.openid4vpHttpSdJwtVcExpirationDuration
                }
                example("[openid4vp-http][ietf sd-jwt vc] expiration_date") {
                    value = Verifier2OpenApiExamples.openid4vpHttpSdJwtVcExpirationDate
                }
                example("[openid4vp-http][ietf sd-jwt vc] basic w3c policies (signature, expiration, not-before, allowed-issuer, regex)") {
                    value = Verifier2OpenApiExamples.openid4vpHttpSdJwtVcBasic
                }
                example("[openid4vp-http][ietf sd-jwt vc] presentation policies (dc+sd-jwt/*)") {
                    value = Verifier2OpenApiExamples.openid4vpHttpSdJwtVcPresentation
                }
                example("[openid4vp-http][ietf sd-jwt vc] transaction_data payment authorization") {
                    value = Verifier2OpenApiExamples.openid4vpHttpSdJwtVcTransactionData
                }

                // ISO Examples

                example("[openid4vp-http][sd-jwt pid]") { value = CrossDeviceFlowSetup.EXAMPLE_SDJWT_PID }
                example("[openid4vp-http][iso pid]") { value = CrossDeviceFlowSetup.EXAMPLE_EUDI_PID }
                example("[openid4vp-http][sd-jwt or iso pid]") {
                    description = "Requests an issuer-provided age_over_18 claim. The standard demo SD-JWT PID omits this claim."
                    value = CrossDeviceFlowSetup.EXAMPLE_SDJWT_OR_ISO_PID
                }
                example("[openid4vp-http][iso mdl & photo-id]") { value = CrossDeviceFlowSetup.EXAMPLE_MDL_OR_PHOTOID }
                example("[openid4vp-http][iso mdl] credential status for TokenStatusList") {
                    value = Verifier2OpenApiExamples.openid4vpHttpMdocCredentialStatusTokenStatusList
                }
                example("[openid4vp-http][iso mdl] credential status for TokenStatusList (multiple allowed values)") {
                    value = Verifier2OpenApiExamples.openid4vpHttpMdocCredentialStatusTokenStatusListMultipleValues
                }
                example("[openid4vp-http][iso photo-id] vical") { value = Verifier2OpenApiExamples.openid4vpHttpIsoPhotoIdVical }

                example("[openid4vp-dc_api][iso mdl] unsigned & unencrypted") { value = DcApiAnnexDFlowSetup.EX_UNSIGNED_UNENCRYPTED_MDL }
                example("[openid4vp-dc_api][iso mdl] unsigned & encrypted") { value = DcApiAnnexDFlowSetup.EXAMPLE_UNSIGNED_ENCRYPTED_MDL }
                example("[openid4vp-dc_api][iso mdl] signed & unencrypted") { value = DcApiAnnexDFlowSetup.EXAMPLE_SIGNED_MDL }
                example("[openid4vp-dc_api][iso mdl] signed & encrypted") { value = DcApiAnnexDFlowSetup.EXAMPLE_SIGNED_ENCRYPTED_MDL }
                example("[openid4vp-dc_api][iso photo-id] signed & encrypted") { value = DcApiAnnexDFlowSetup.EX_SIGNED_ENCRYPTED_PHOTOID }
                example("[openid4vp-dc_api][iso pid] signed & encrypted") { value = DcApiAnnexDFlowSetup.EXAMPLE_SIGNED_ENCRYPTED_PID }
                example("[openid4vp-dc_api][sd-jwt demo payment] urn:eudi:sca:payment:1") {
                    value = Verifier2OpenApiExamples.openid4vpDcApiSdJwtScaPayment
                }
                example("[openid4vp-dc_api][sd-jwt scheduled payment] urn:eudi:sca:payment:1") {
                    value = Verifier2OpenApiExamples.openid4vpDcApiSdJwtScheduledScaPayment
                }
                example("[openid4vp-dc_api][sd-jwt recurring payment] urn:eudi:sca:payment:1") {
                    value = Verifier2OpenApiExamples.openid4vpDcApiSdJwtRecurringScaPayment
                }
                example("[openid4vp-dc_api][sca + age] urn:eudi:sca:payment:1") {
                    value = Verifier2OpenApiExamples.openid4vpDcApiScaPaymentCardAndAgeVerificationScaPayment
                }

                // Annex-C examples
                example("[iso-18013-7-dc_api][iso mdl]") { value = DcApiAnnexCFlowSetup.EXTENDED_MDL_EXAMPLE }
                example("[iso-18013-7-dc_api][iso pid]") { value = DcApiAnnexCFlowSetup.EXTENDED_PID_EXAMPLE }
                example("[iso-18013-7-dc_api][iso photo-id]") { value = DcApiAnnexCFlowSetup.EXTENDED_PHOTOID_EXAMPLE }
                example("[iso-18013-7-dc_api][iso mdl + photo-id]") { value = DcApiAnnexCFlowSetup.MULTI_CREDENTIAL_EXAMPLE }
                example("[iso-18013-7-dc_api][iso mdl] signed") { value = DcApiAnnexCFlowSetup.SIGNED_MDL_EXAMPLE }
            }
        }
        response {
            HttpStatusCode.Created to {
                description = "Verification session created successfully"
                body<VerificationSessionCreationResponse> {
                    required = true
                    description = "Verification session creation response with session ID and authorization request URLs"
                }
            }
            HttpStatusCode.BadRequest to {
                description = "Invalid request - malformed DCQL query, invalid policy configuration, or failed registration-certificate pre-check"
            }
            HttpStatusCode.Unauthorized to {
                description = "Authentication required"
            }
            HttpStatusCode.Forbidden to {
                description = "Insufficient permissions to create verification sessions"
            }
        }
    }

}
