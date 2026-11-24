@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.verifier2.verification2

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.decodeFromHexString
import id.walt.mdoc.objects.document.Document
import id.walt.credentials.CredentialParser
import id.walt.cose.coseCompliantCbor
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import id.walt.cose.protectedAlgorithm
import id.walt.cose.Cose
import id.walt.cose.acceptsCoseAlgorithm
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.presentations.formats.*
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.KeySpec
import id.walt.dcql.DcqlCredential
import id.walt.dcql.DcqlDisclosure
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.RawDcqlCredential
import id.walt.dcql.DcqlMatchingContext
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.TrustedAuthoritiesQuery
import id.walt.policies2.vc.policies.CredentialTypeMetadataResolver
import id.walt.policies2.vc.policies.PolicyServiceKey
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.policies2.vp.policies.VPPolicy2
import id.walt.policies2.vp.policies.VPPolicyRunner
import id.walt.policies2.vp.policies.HolderBindingJwtVcJsonVPPolicy
import id.walt.policies2.vp.policies.VerificationSessionContext
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.transactiondata.decodeList
import id.walt.verifier.openid.transactiondata.filterTransactionDataForCredentialId
import id.walt.verifier2.data.DcApiAnnexCFlowSetup
import id.walt.verifier2.data.DcqlFulfillmentFailure
import id.walt.verifier2.data.SessionEvent
import id.walt.verifier2.data.SessionFailure
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.handlers.vpresponse.ParsedVpToken
import id.walt.verifier2.handlers.vpresponse.Verifier2SessionCredentialPolicyValidation
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.PresentationRejectionException
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.PresentationVerificationUnavailableException
import id.walt.verifier2.verification.DcqlFulfillmentChecker
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

object PresentationVerificationEngine {

    private val log = KotlinLogging.logger {}

    suspend fun parsePresentation(presentationString: String, format: CredentialFormat): VerifiablePresentation = when (format) {
        CredentialFormat.JWT_VC_JSON -> JwtVcJsonPresentation.parse(presentationString).getOrThrow()

        CredentialFormat.DC_SD_JWT -> DcSdJwtPresentation.parse(presentationString).getOrThrow()
        CredentialFormat.MSO_MDOC -> MsoMdocPresentation.parse(presentationString).getOrThrow()

        CredentialFormat.LDP_VC, CredentialFormat.AC_VP -> throw UnsupportedOperationException("Format $format not supported for validation yet.")
    }

    /**
     * Uses new VP Policy Interface
     */
    suspend fun verifySinglePresentation(
        presentation: VerifiablePresentation,
        presentationString: String,
        session: Verification2Session,
        expectedTransactionData: List<String>?,
        verificationTime: Instant,
    ): Map<String, VPPolicy2.PolicyRunResult> {
        val vpPolicies = requireNotNull(session.policies.vp_policies) { "TODO: vpPolicies cannot be null right now" }
        verifyAdvertisedAlgorithms(presentation, session)

        val authorizationRequest = session.authorizationRequest
        val responseMode = session.authorizationRequest.responseMode
        val isDcApi = responseMode in OpenID4VPResponseMode.DC_API_RESPONSES
        val expectedOrigin = session.authorizationRequest.expectedOrigins?.first()
        val expectedAudience = if (isDcApi) "origin:$expectedOrigin" else authorizationRequest.clientId
        val isEncrypted = authorizationRequest.responseMode in OpenID4VPResponseMode.ENCRYPTED_RESPONSES
        val jwkThumbprint = session.jwkThumbprint

        val verificationContext = VerificationSessionContext(
            vpToken = presentationString,
            expectedNonce = session.authorizationRequest.nonce!!,
            expectedAudience = expectedAudience,
            expectedOrigins = session.authorizationRequest.expectedOrigins,
            expectedTransactionData = expectedTransactionData,
            responseUri = authorizationRequest.responseUri,
            responseMode = responseMode!!,
            isSigned = session.signedAuthorizationRequestJwt != null,
            isEncrypted = isEncrypted,
            jwkThumbprint = jwkThumbprint,
            isAnnexC = session.setup is DcApiAnnexCFlowSetup,
            verificationTime = verificationTime,
            customData = session.data as? JsonObject,
            transactionData = authorizationRequest.transactionData
        )

        return VPPolicyRunner.verifyPresentation(
            presentation = presentation,
            policies = vpPolicies,
            verificationContext = verificationContext
        )
    }

    internal suspend fun verifyAdvertisedAlgorithms(
        presentation: VerifiablePresentation,
        session: Verification2Session,
    ) {
        when (presentation) {
            is JwtVcJsonPresentation -> {
                val allowed = advertisedAlgorithms(session, CredentialFormat.JWT_VC_JSON, "alg_values", strings = true)
                requireJwsAlgorithm(presentation.jwt, allowed, "jwt_vc_json presentation")
                presentation.credentials.orEmpty().forEach { credential ->
                    requireJwsAlgorithm(
                        requireNotNull(credential.signed) { "jwt_vc_json credential is unsigned" }.substringBefore('~'),
                        allowed,
                        "jwt_vc_json credential",
                    )
                }
            }
            is DcSdJwtPresentation -> {
                requireJwsAlgorithm(
                    presentation.sdJwt,
                    advertisedAlgorithms(session, CredentialFormat.DC_SD_JWT, "sd-jwt_alg_values", strings = true),
                    "dc+sd-jwt credential",
                )
                requireJwsAlgorithm(
                    presentation.keyBindingJwt,
                    advertisedAlgorithms(session, CredentialFormat.DC_SD_JWT, "kb-jwt_alg_values", strings = true),
                    "dc+sd-jwt key binding",
                )
            }
            is MsoMdocPresentation -> {
                val document = presentation.mdoc.document
                requireCoseAlgorithm(
                    document.issuerSigned.issuerAuth.protectedAlgorithm(),
                    advertisedAlgorithms(session, CredentialFormat.MSO_MDOC, "issuerauth_alg_values", strings = false),
                    document.issuerSigned.getParsedIssuerAuthCrypto2().signerKey.spec == KeySpec.Ec(EcCurve.P256),
                    "mso_mdoc issuer authentication",
                )
                val deviceSignature = requireNotNull(document.deviceSigned?.deviceAuth?.deviceSignature) {
                    "mso_mdoc device signature is missing"
                }
                requireCoseAlgorithm(
                    deviceSignature.protectedAlgorithm(),
                    advertisedAlgorithms(session, CredentialFormat.MSO_MDOC, "deviceauth_alg_values", strings = false),
                    presentation.mdoc.documentMso.deviceKeyInfo.deviceKey.crv == Cose.EllipticCurves.P_256,
                    "mso_mdoc device authentication",
                )
            }
            is LdpVcPresentation -> throw UnsupportedOperationException("LDP presentations are not supported")
        }
    }

    private fun advertisedAlgorithms(
        session: Verification2Session,
        format: CredentialFormat,
        field: String,
        strings: Boolean,
    ): Set<String>? {
        val formats = requireNotNull(session.authorizationRequest.clientMetadata?.vpFormatsSupported) {
            "Verifier metadata is missing vp_formats_supported"
        }
        val formatMetadata = formats.entries.firstOrNull { it.key in format.id }?.value
            ?: throw IllegalArgumentException("Verifier metadata is missing ${format.id.first()} support")
        val value = formatMetadata[field] ?: return null
        val values = value as? JsonArray
            ?: throw IllegalArgumentException("Verifier metadata $field must be an array")
        require(values.isNotEmpty()) { "Verifier metadata $field must not be empty" }
        return values.mapTo(mutableSetOf()) { value ->
            val primitive = value as? JsonPrimitive
                ?: throw IllegalArgumentException("Verifier metadata $field values must be primitives")
            require(primitive.isString == strings) {
                "Verifier metadata $field contains a value with the wrong JSON type"
            }
            primitive.content
        }
    }

    private fun requireJwsAlgorithm(jwt: String, allowed: Set<String>?, label: String) {
        if (allowed == null) return
        val algorithm = CompactJws.decodeUnverified(jwt).algorithm.identifier
        require(algorithm in allowed) { "$label algorithm is not allowed: $algorithm" }
    }

    private fun requireCoseAlgorithm(
        algorithm: Int,
        allowed: Set<String>?,
        p256Key: Boolean,
        label: String,
    ) {
        if (allowed == null) return
        val accepted = allowed.mapTo(mutableSetOf(), String::toInt).acceptsCoseAlgorithm(algorithm, p256Key)
        require(accepted) { "$label algorithm is not allowed: $algorithm" }
    }


    suspend fun verifyAllPresentations(
        parsedPresentations: Map<Pair<String, CredentialQuery>, VerifiablePresentation>,
        session: Verification2Session,
        verificationTime: Instant,
    ): Map<String, Map<String, VPPolicy2.PolicyRunResult>> {
        val verifiedPresentations = parsedPresentations.map { (entry, presentation) ->
            val (presentationString, query) = entry
            val expectedTransactionData = filterTransactionDataForCredentialId(
                transactionData = session.authorizationRequest.transactionData,
                credentialId = query.id,
            )
            val policyResults = verifySinglePresentation(
                presentation = presentation,
                presentationString = presentationString,
                session = session,
                expectedTransactionData = expectedTransactionData,
                verificationTime = verificationTime,
            )

            // DCQL holder binding is mandatory even when custom policies replace the defaults.
            val binding = HolderBindingJwtVcJsonVPPolicy()
            // Missing vp is rejected by the structural guard before credentials are published below.
            val enforcedResults = if (presentation is JwtVcJsonPresentation && presentation.vp != null &&
                query.requireCryptographicHolderBinding && binding.id !in policyResults) {
                policyResults + (binding.id to binding.runPolicy(presentation, null))
            } else policyResults
            query.id to enforcedResults
        }

        return combinePolicyResultsByQuery(verifiedPresentations)
    }

    /**
     * VP policy results per query id. A query with `multiple: true` can have several presentations.
     * Their results are combined per policy so none is lost, see [combinePresentationResults].
     */
    internal fun combinePolicyResultsByQuery(
        results: List<Pair<String, Map<String, VPPolicy2.PolicyRunResult>>>,
    ): Map<String, Map<String, VPPolicy2.PolicyRunResult>> =
        results.groupBy({ it.first }, { it.second }).mapValues { (_, perPresentation) ->
            val policies = perPresentation.flatMapTo(LinkedHashSet()) { it.keys }
            policies.associateWith { policy ->
                combinePresentationResults(perPresentation.mapIndexedNotNull { index, byPolicy ->
                    byPolicy[policy]?.let { index to it }
                })
            }
        }

    /**
     * One policy's results for the presentations of a query, as `(presentation index, result)` in the order the
     * presentations were received - the order of `presented_presentations`.
     *
     * A single presentation keeps its result unchanged. Several are combined into one result that succeeds only
     * if all of them did, carries the errors of every failed presentation, and the results of the first failed
     * one (or of the last, if none failed). [MULTIPLE_PRESENTATIONS_RESULT] then says how many presentations were
     * checked and which of them failed.
     */
    internal fun combinePresentationResults(
        results: List<Pair<Int, VPPolicy2.PolicyRunResult>>,
    ): VPPolicy2.PolicyRunResult {
        results.singleOrNull()?.let { return it.second }

        val failed = results.filter { (_, result) -> result.errors.isNotEmpty() }
        val representative = (failed.firstOrNull() ?: results.last()).second
        return representative.copy(
            success = results.all { (_, result) -> result.success },
            results = representative.results + (MULTIPLE_PRESENTATIONS_RESULT to buildJsonObject {
                put("count", results.size)
                putJsonArray("failed_indexes") { failed.forEach { (index, _) -> add(index) } }
            }),
            errors = failed.flatMap { (_, result) -> result.errors },
            executionTime = results.fold(Duration.ZERO) { total, (_, result) -> total + result.executionTime },
        )
    }

    /** Result key under which [combinePresentationResults] reports the presentations a policy result covers. */
    internal const val MULTIPLE_PRESENTATIONS_RESULT = "multiple_presentations"

    /** Every presentation per query id, in the order they were received. */
    internal fun presentationsByQuery(
        parsedPresentations: Map<Pair<String, CredentialQuery>, VerifiablePresentation>,
    ): Map<String, List<VerifiablePresentation>> =
        parsedPresentations.entries.groupBy({ it.key.second.id }, { it.value })

    /**
     * Parses every presentation with the format of the Credential Query it was returned for.
     *
     * @throws IllegalArgumentException if the vp_token does not have the shape [vpTokenStructureViolation] checks.
     * @throws UnparseablePresentationException if a presentation cannot be parsed in its query's format.
     */
    suspend fun parseAllPresentations(
        vpTokenContents: ParsedVpToken,
        session: Verification2Session
    ): Map<Pair<String, CredentialQuery>, VerifiablePresentation> {
        val dcqlQuery = session.authorizationRequest.dcqlQuery
        vpTokenStructureViolation(vpTokenContents, dcqlQuery)?.let { throw IllegalArgumentException(it) }

        val presentationsToUse = vpTokenContents.flatMap { (queryId, presentations) ->
            val credentialQuery = dcqlQuery!!.credentials.single { it.id == queryId }
            presentations.map { it to credentialQuery }
        }

        return presentationsToUse.associateWith { (presentationString, credentialQuery) ->
            try {
                if (session.setup is DcApiAnnexCFlowSetup && credentialQuery.format == CredentialFormat.MSO_MDOC) {
                    // Annex C has already validated and decrypted the DeviceResponse envelope.
                    val document = coseCompliantCbor.decodeFromHexString<Document>(presentationString)
                    MsoMdocPresentation(CredentialParser.handleMdocDocument(presentationString, document).second)
                } else parsePresentation(presentationString, credentialQuery.format)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                // A dependency failure is not the wallet's fault: leave it to the caller's 503 handling.
                if (cause.isInfrastructureFailure()) throw cause
                throw UnparseablePresentationException(credentialQuery.id, credentialQuery.format, cause)
            }
        }
    }

    /**
     * A presentation could not be parsed in the format of the Credential Query it was returned for: the
     * wallet's input, so a 400. The message names only the query and format; the parser's own message stays
     * in [cause], because it can come from any library the parser uses.
     */
    class UnparseablePresentationException(queryId: String, format: CredentialFormat, cause: Throwable) :
        IllegalArgumentException(
            if (cause is UnsupportedOperationException) {
                "Presentation for '$queryId': format ${format.id.first()} is not supported"
            } else {
                "Presentation for '$queryId' could not be parsed as ${format.id.first()}"
            },
            cause,
        )

    /**
     * Why the vp_token does not have the shape OpenID4VP 1.0 §8.1 defines, or null if it does: every key is the
     * `id` of a Credential Query in the request, and its array holds one or more Presentations, only one unless
     * the query sets `multiple`. Rejecting it is §8.6 step 1; ignoring an entry or dropping extra items would
     * leave the response accepted on parts the Verifier never checked.
     */
    internal fun vpTokenStructureViolation(vpTokenContents: ParsedVpToken, dcqlQuery: DcqlQuery?): String? {
        val credentialQueries = dcqlQuery?.credentials.orEmpty().associateBy { it.id }
        for ((queryId, presentations) in vpTokenContents) {
            val credentialQuery = credentialQueries[queryId]
                ?: return "vp_token contains '$queryId', which is not a Credential Query id of the request"
            if (presentations.isEmpty()) return "vp_token has an empty array for '$queryId'"
            if (!credentialQuery.multiple && presentations.size > 1) {
                return "vp_token has ${presentations.size} presentations for '$queryId', whose query does not allow multiple"
            }
        }
        return null
    }

    /**
     * Matches every presented credential against the Credential Query whose `id` it was returned under, and
     * returns the ids of the queries all of whose credentials match (OpenID4VP 1.0 §8.6 step 2, §14.9). The
     * vp_token key is chosen by the Wallet, so it proves nothing about the credential on its own.
     *
     * A query has to have at least one credential, and only one unless it sets `multiple` (§6.1): one
     * jwt_vc_json presentation can carry several. `trusted_authorities` is left to the caller's own check.
     * With [matchClaims] false only format and `meta` are matched, for ISO/IEC 18013-7 Annex C, whose query is
     * built from the requested elements and where a holder may withhold some of them.
     * [enforceMdocDisclosure] applies OpenID4VP disclosure rules; external readers own their DeviceRequest.
     */
    internal fun matchCredentialsToQueries(
        dcqlQuery: DcqlQuery,
        credentialsByQuery: Map<String, List<DigitalCredential>>,
        matchClaims: Boolean,
        resolvedTypes: Map<DigitalCredential, Set<String>> = emptyMap(),
        transactionData: List<String> = emptyList(),
        enforceMdocDisclosure: Boolean = true,
    ): Result<Set<String>> {
        val mismatches = credentialsByQuery.mapNotNull { (queryId, credentials) ->
            val credentialQuery = dcqlQuery.credentials.single { it.id == queryId }
            val mismatch = credentialMismatch(credentialQuery, credentials, matchClaims, resolvedTypes)
                ?: if (matchClaims && enforceMdocDisclosure) credentials.filterIsInstance<MdocsCredential>().firstNotNullOfOrNull {
                    unrequestedMdocClaim(dcqlQuery, credentialsByQuery, it, transactionData)
                } else null
            mismatch?.let { queryId to it }
        }.toMap()
        val matched = credentialsByQuery.keys - mismatches.keys
        if (mismatches.isEmpty()) return Result.success(matched)
        // A query whose credentials do not match is reported as missing, together with whatever the matched
        // queries leave unfulfilled, so the structured failure names it and not only the reason text.
        val unfulfilled = (DcqlFulfillmentChecker.checkOverallDcqlFulfillment(dcqlQuery, matched).exceptionOrNull()
            as? DcqlFulfillmentChecker.DcqlFulfillmentException)?.details
        return Result.failure(
            DcqlFulfillmentChecker.DcqlFulfillmentException(
                message = "Presented credentials do not satisfy their Credential Query: " +
                    mismatches.entries.joinToString("; ") { (queryId, reason) -> "'$queryId': $reason" },
                details = DcqlFulfillmentFailure(
                    missingQueryIds = mismatches.keys + unfulfilled?.missingQueryIds.orEmpty(),
                    unsatisfiedSets = unfulfilled?.unsatisfiedSets.orEmpty(),
                    successfullyValidatedQueryIds = matched,
                ),
            )
        )
    }

    /**
     * ISO mdoc elements are selectively disclosable. OpenID4VP 1.0 section 6.4 permits additional
     * claims when the same credential is selected by another query in this request. Compare the
     * issuer authentication, not just docType: another credential cannot authorize this one's claims.
     */
    private fun unrequestedMdocClaim(
        dcqlQuery: DcqlQuery,
        credentialsByQuery: Map<String, List<DigitalCredential>>,
        credential: MdocsCredential,
        transactionData: List<String>,
    ): String? {
        val issuerAuth = credential.document.issuerSigned.issuerAuth
        val presentationsByQuery = credentialsByQuery.mapValues { (_, credentials) ->
            credentials.filterIsInstance<MdocsCredential>().filter { it.document.issuerSigned.issuerAuth == issuerAuth }
        }.filterValues { it.isNotEmpty() }
        val selectedQueryIds = presentationsByQuery.keys
        // Requested transaction binding is protocol data, not an extra credential claim.
        // Permit only the two hash fields in transaction types requested for this credential.
        val transactionPaths = decodeList(transactionData)
            .filter { it.transactionData.credentialIds.any(selectedQueryIds::contains) }
            .flatMap { decoded ->
                listOf("transaction_data_hash", "transaction_data_hash_alg").map { name ->
                    listOf(JsonPrimitive(decoded.transactionData.type), JsonPrimitive(name))
                }
            }
        val queryOptions = dcqlQuery.credentials.filter { it.id in selectedQueryIds }.map { query ->
            val claims = query.claims.orEmpty()
            val queryPresentations = presentationsByQuery.getValue(query.id)
            if (query.claimSets == null) listOf(claims.map { it.path }.toSet()) else {
                query.claimSets.orEmpty().mapNotNull { option ->
                    val selected = claims.filter { it.id in option }
                    val alternative = query.copy(claims = selected, claimSets = null)
                    if (credentialMismatch(alternative, queryPresentations, matchClaims = true, resolvedTypes = emptyMap()) == null) {
                        selected.map { it.path }.toSet()
                    } else null
                }
            }
        }
        // A choice applies to the signed credential across all its presentations, not independently
        // to each response. Otherwise different presentations can justify incompatible choices.
        val requiredPaths = presentationsByQuery.values.flatten().flatMap { presentation ->
            val issuerPaths = presentation.document.issuerSigned.namespaces.orEmpty().flatMap { (namespace, items) ->
                items.entries.map { listOf(JsonPrimitive(namespace), JsonPrimitive(it.value.elementIdentifier)) }
            }
            val devicePaths = presentation.document.deviceSigned?.namespaces?.value?.entries.orEmpty().flatMap { (namespace, items) ->
                items.entries.map { listOf(JsonPrimitive(namespace), JsonPrimitive(it.key)) }
            }
            issuerPaths + devicePaths.filterNot { it in transactionPaths }
        }.toSet()
        // Select one satisfied option per query. Another selected query can justify the remaining claims.
        fun covered(index: Int, remaining: Set<List<JsonElement>>): Boolean {
            if (remaining.isEmpty()) return true
            if (index == queryOptions.size) return false
            val possible = queryOptions.drop(index).flatten().flatten().toSet()
            if (!possible.containsAll(remaining)) return false
            return queryOptions[index].any { covered(index + 1, remaining - it) }
        }
        return "mdoc contains an unrequested selectively disclosable claim".takeUnless { covered(0, requiredPaths) }
    }

    private fun credentialMismatch(
        credentialQuery: CredentialQuery,
        credentials: List<DigitalCredential>,
        matchClaims: Boolean,
        resolvedTypes: Map<DigitalCredential, Set<String>>,
    ): String? {
        if (credentials.isEmpty()) return "no credential was presented"
        if (!credentialQuery.multiple && credentials.size > 1) {
            return "${credentials.size} credentials were presented, but the query does not allow multiple"
        }
        val query = credentialQuery.copy(trustedAuthorities = null).let {
            if (matchClaims) it else it.copy(claims = null, claimSets = null)
        }
        credentials.forEachIndexed { index, credential ->
            if (credential is MdocsCredential) {
                // The Document's docType is not issuer-signed, the MSO's is (ISO/IEC 18013-5 §9.3.1).
                val signedDocType = credential.documentMso.docType
                if (credential.document.docType != signedDocType) {
                    return "credential $index has docType '${credential.document.docType}', but its MSO is for '$signedDocType'"
                }
            }
            val dcqlCredential = RawDcqlCredential(
                id = credentialQuery.id,
                format = credential.format,
                data = credential.credentialData,
                disclosures = (credential as? SelectivelyDisclosableVerifiableCredential)?.disclosures
                    ?.map { DcqlDisclosure(it.name, it.value, it.location) },
                originalCredential = credential,
            )
            val matchingContext = DcqlMatchingContext(mapOf(dcqlCredential to resolvedTypes[credential].orEmpty()))
            DcqlMatcher.matchCredential(query, dcqlCredential, matchingContext).onFailure { return "credential $index: ${it.message}" }
        }
        return null
    }


    /**
     * Verifies a vp_token against the session, in the order of OpenID4VP 1.0 §8.6:
     * 1. VP: the vp_token's shape ([vpTokenStructureViolation]), then the VP policies of every presentation
     * 2. DCQL: every credential against its own Credential Query ([matchCredentialsToQueries]), then the
     *    request as a whole, including credential_sets
     * 3. Credentials: the VC policies
     */
    suspend fun executeAllVerification(
        vpTokenContents: ParsedVpToken, session: Verification2Session,
        updateSessionCallback: suspend (session: Verification2Session, event: SessionEvent, block: Verification2Session.() -> Unit) -> Unit,
        failSessionCallback: suspend (session: Verification2Session, event: SessionEvent, updateSession: suspend (Verification2Session, SessionEvent, block: Verification2Session.() -> Unit) -> Unit) -> Unit,
        policyContext: PolicyExecutionContext = PolicyExecutionContext.Empty,
        verificationTime: Instant = Clock.System.now(),
        /**
         * Optional callback for checking `trusted_authorities` constraints declared in a DCQL
         * `CredentialQuery`. Receives the credential (wrapped as [DcqlCredential]) and the list of
         * authority constraints; returns true if the credential satisfies at least one entry.
         *
         * When null (default), `trusted_authorities` constraints are not enforced.
         * Pass [id.walt.credentials.trustedauthorities.DcqlTrustedAuthoritiesChecker.checker]
         * from JVM callers to enable AKI-based authority verification.
         */
        trustedAuthoritiesChecker: ((DcqlCredential, List<TrustedAuthoritiesQuery>) -> Boolean)? = null,
    ) {
        // syntax sugar:
        suspend fun Verification2Session.updateSession(event: SessionEvent, block: Verification2Session.() -> Unit) {
            // Timed per event: the happy path writes the session five times, and one such write measured
            // 5.9ms, so persistence may dominate this function (~40ms) over the actual verification work.
            // Logged per call so the events can be ranked and, where they are only intermediate state,
            // considered for coalescing into fewer writes.
            val started = TimeSource.Monotonic.markNow()
            updateSessionCallback.invoke(this, event, block)
            log.debug { "Session write '${event.name}' took ${started.elapsedNow()}" }
        }

        suspend fun Verification2Session.failSession(event: SessionEvent) =
            failSessionCallback.invoke(this, event, updateSessionCallback)

        // ── Top-level exception guard ─────────────────────────────────────────────
        //
        // Without this guard, any unexpected exception thrown inside this function
        // (e.g. a policy implementation that throws instead of returning Result.failure,
        // a network error during status list fetching, a deserialisation error in a
        // presentation parser) would propagate back to the HTTP handler uncaught.
        //
        // The HTTP handler only catches [PresentationRejectionException]; everything
        // else leaves the session permanently stuck in PROCESSING_FLOW — it can never
        // transition to SUCCESSFUL or FAILED, so callers polling the session (SSE,
        // heartbeat, frontend) will hang indefinitely.
        //
        // This try/catch ensures that *any* exception that is not already a
        // [PresentationRejectionException] (which carries its own session state update)
        // is:
        //   1. Logged with context
        //   2. Stored on the session as a [SessionFailure.PresentationValidation] with a
        //      generic reason and an errorId that points to the log line; the exception's own
        //      message is never stored, because the session is shown to clients
        //   3. Marked FAILED via failSessionCallback
        //   4. Rethrown as a [PresentationRejectionException] so the HTTP handler can
        //      return 400 to the wallet instead of 500 (the wallet misbehaving or sending
        //      an unprocessable credential should not be a 500)
        try {

            // Refuse a presentation the store cannot hold, before the session grows around it.
            //
            // A session retains the presentation about four times over: as received, as decoded, as validated
            // credentials, and in policy results. A persistent store has a hard document limit - 16 MB in MongoDB
            // and DocumentDB - so beyond roughly a quarter of that the session becomes unwritable. That used to
            // surface as HTTP 500 carrying BsonMaximumSizeExceededException, and not because the guard below was
            // missing: the guard stores the reason on the session, and for an oversized session that write fails
            // too, so the failure could not even be recorded. Checked here, the wallet gets a 400 naming the
            // sizes, the session records why, and none of the verification work is done first.
            presentationTooLargeToStore(vpTokenContents)?.let { reason ->
                log.warn { "Rejecting vp_token for session ${session.id}: $reason" }
                session.updateSession(SessionEvent.presentation_validation_available) {
                    failure = SessionFailure.PresentationValidation(reason = reason, failedPolicies = emptyMap())
                }
                session.failSession(SessionEvent.presentation_validation_failed)
                throw PresentationRejectionException(reason)
            }

            vpTokenStructureViolation(vpTokenContents, session.authorizationRequest.dcqlQuery)?.let { reason ->
                log.warn { "Rejecting vp_token for session ${session.id}: $reason" }
                session.updateSession(SessionEvent.presentation_validation_available) {
                    failure = SessionFailure.PresentationValidation(reason = reason, failedPolicies = emptyMap())
                }
                session.failSession(SessionEvent.presentation_validation_failed)
                throw PresentationRejectionException(reason)
            }

            // Phase timings for the verifier's real work. The enclosing call is ~13ms of a 40ms
            // presentation while an isolated mdoc verification is 1.4ms, so most of it is elsewhere in
            // these phases and this is what says where.
            val phaseStart = TimeSource.Monotonic.markNow()
            val parsedPresentations = try {
                parseAllPresentations(vpTokenContents, session)
            } catch (e: UnparseablePresentationException) {
                val reason = e.message!!
                log.warn(e) { "Rejecting vp_token for session ${session.id}: $reason" }
                session.updateSession(SessionEvent.presentation_validation_available) {
                    failure = SessionFailure.PresentationValidation(reason = reason, failedPolicies = emptyMap())
                }
                session.failSession(SessionEvent.presentation_validation_failed)
                throw PresentationRejectionException(reason, cause = e)
            }
            val afterParse = phaseStart.elapsedNow()

            // Do not persist or publish selectively disclosable mdoc claims until disclosure limits pass.
            val mdocsByQuery: Map<String, List<DigitalCredential>> = parsedPresentations.entries
                .filter { it.value is MsoMdocPresentation }
                .groupBy({ it.key.second.id }, { (it.value as MsoMdocPresentation).mdoc })
            val query = session.authorizationRequest.dcqlQuery.takeUnless { session.setup is DcApiAnnexCFlowSetup }
            val disclosureError = query?.let { dcql ->
                mdocsByQuery.values.flatten().filterIsInstance<MdocsCredential>().firstNotNullOfOrNull {
                    unrequestedMdocClaim(dcql, mdocsByQuery, it, session.authorizationRequest.transactionData.orEmpty())
                }
            }
            if (disclosureError != null) {
                val mismatch = matchCredentialsToQueries(
                    requireNotNull(query), mdocsByQuery, matchClaims = true,
                    transactionData = session.authorizationRequest.transactionData.orEmpty(),
                ).exceptionOrNull() as DcqlFulfillmentChecker.DcqlFulfillmentException
                session.updateSession(SessionEvent.dcql_fulfillment_check_failed) {
                    status = Verification2Session.VerificationSessionStatus.FAILED
                    failure = SessionFailure.DcqlFulfillment(disclosureError, mismatch.details)
                }
                throw PresentationRejectionException(disclosureError)
            }

            session.updateSession(SessionEvent.parsed_presentation_available) {
                presentedRawData = Verification2Session.PresentedRawData(vpTokenContents, session.authorizationRequest.state)
                // Byte arrays compacted before storage; see CompactStoredBytes.
                presentedPresentations = presentationsByQuery(parsedPresentations).mapValues { (_, presentations) ->
                    presentations.map { it.withCompactByteArrays() }
                }
            }

            val presentationValidationResult = verifyAllPresentations(parsedPresentations, session, verificationTime)
            val afterPresentationPolicies = phaseStart.elapsedNow()
            log.debug {
                "Verification phases: parsePresentations=$afterParse, " +
                    "presentationPolicies=${afterPresentationPolicies - afterParse}"
            }

            session.updateSession(SessionEvent.presentation_validation_available) {
                presentationValidationResults = presentationValidationResult
            }

            val anyError = presentationValidationResult.any { it.value.any { it.value.errors.isNotEmpty() } }

            if (anyError) {
                // Handle validation failure
                log.warn { "One or more presentations in vp_token failed validation for session ${session.id}" }
                log.info { "Validation results for session ${session.id}:" }
                presentationValidationResult.forEach { (query, policyResults) ->
                    log.info { "$query -> " }
                    policyResults.forEach { (s, result) ->
                        log.info { "  --- $s: $result" }
                    }
                }

                val firstError =
                    presentationValidationResult.firstNotNullOfOrNull { it.value.firstNotNullOfOrNull { it.value.errors.firstOrNull() } }
                log.warn { "First error: $firstError" }

                val failedPoliciesMap = presentationValidationResult
                    .mapValues { (_, byPolicy) -> byPolicy.filterValues { it.errors.isNotEmpty() } }
                    .filterValues { it.isNotEmpty() }

                session.updateSession(SessionEvent.presentation_validation_available) {
                    failure = SessionFailure.PresentationValidation(
                        reason = firstError?.message?.let { "Presentation validation failed: $it" }
                            ?: "One or more presentations in vp_token failed validation",
                        failedPolicies = failedPoliciesMap,
                    )
                }

                session.failSession(SessionEvent.presentation_validation_failed)

                val failedPoliciesNames = presentationValidationResult.flatMap { (queryId, policyResults) ->
                    policyResults.filter { it.value.errors.isNotEmpty() }
                        .map { (policyId, _) -> "$queryId/$policyId" }
                }
                throw PresentationRejectionException(
                    "Presentation validation failed. Failed VP policies: ${failedPoliciesNames.joinToString()}"
                )
            }


            // Grouped, not mapped: a query with multiple: true has a credential (or several) per
            // presentation, and the VC policies must run on all of them. toMap() would keep only the last.
            val allSuccessfullyValidatedAndProcessedData = parsedPresentations.entries.groupBy({ it.key.second.id }) {
                when (val presentation = it.value) {
                    is JwtVcJsonPresentation -> {
                        if (presentation.vp == null) {
                            val reason = "Presentation for query '${it.key.second.id}' is missing the required 'vp' claim."
                            session.updateSession(SessionEvent.presentation_validation_available) {
                                failure = SessionFailure.PresentationValidation(reason, emptyMap())
                            }
                            session.failSession(SessionEvent.presentation_validation_failed)
                            throw PresentationRejectionException(reason)
                        }
                        presentation.credentials ?: emptyList()
                    }

                    is DcSdJwtPresentation -> listOf(presentation.credential)
                    is MsoMdocPresentation -> listOf(presentation.mdoc)
                    is LdpVcPresentation -> throw NotImplementedError()
                }
            }.mapValues { (_, credentials) -> credentials.flatten() }

            session.updateSession(SessionEvent.validated_credentials_available) {
                presentedCredentials = allSuccessfullyValidatedAndProcessedData
                    .mapValues { (_, credentials) -> credentials.map { it.withCompactByteArrays() } }
            }

            // --- trusted_authorities check ---
            // Per OID4VP §6.1.1: if a CredentialQuery specifies trusted_authorities, every credential
            // presented for that query MUST satisfy at least one authority entry.
            if (trustedAuthoritiesChecker != null) {
                val dcqlQuery = session.authorizationRequest.dcqlQuery
                if (dcqlQuery != null) {
                    for ((queryId, credentials) in allSuccessfullyValidatedAndProcessedData) {
                        val credentialQuery = dcqlQuery.credentials.find { it.id == queryId }
                        val authorities = credentialQuery?.trustedAuthorities
                        if (!authorities.isNullOrEmpty()) {
                            for (credential in credentials) {
                                val dcqlCredential = RawDcqlCredential(
                                    id = queryId,
                                    format = credentialQuery.format.name,
                                    data = credential.credentialData,
                                    originalCredential = credential
                                )
                                if (!trustedAuthoritiesChecker(dcqlCredential, authorities)) {
                                    val msg = "Credential for query '$queryId' does not satisfy trusted_authorities constraint"
                                    log.warn { msg }
                                    session.updateSession(SessionEvent.presentation_validation_available) {
                                        failure = SessionFailure.PresentationValidation(
                                            reason = msg,
                                            failedPolicies = emptyMap()
                                        )
                                    }
                                    session.failSession(SessionEvent.presentation_validation_failed)
                                    throw PresentationRejectionException(msg)
                                }
                            }
                        }
                    }
                }
            }

            // --- DCQL validation ---

            // Each credential must satisfy the query it was returned for (OpenID4VP 1.0 §8.6 step 2), and only
            // the queries so satisfied count towards the request and its credential_sets (§8.6 step 3, §6.4.2).
            val typeMetadataResolver = policyContext.getService<CredentialTypeMetadataResolver>(PolicyServiceKey.TYPE_METADATA_RESOLVER)
                ?: CredentialTypeMetadataResolver()
            val metadataPolicyContext = policyContext.copy(services = policyContext.services +
                (PolicyServiceKey.TYPE_METADATA_RESOLVER to typeMetadataResolver))
            val dcqlFulfilled = session.authorizationRequest.dcqlQuery?.let { dcqlQuery ->
                val resolvedTypes = mutableMapOf<DigitalCredential, Set<String>>()
                for ((queryId, credentials) in allSuccessfullyValidatedAndProcessedData) {
                    val meta = dcqlQuery.credentials.single { it.id == queryId }.meta as? SdJwtVcMeta ?: continue
                    for (credential in credentials) {
                        val vct = (credential.credentialData["vct"] as? JsonPrimitive)?.content
                        if (credential.format == "dc+sd-jwt" && vct !in meta.vctValues) {
                            typeMetadataResolver.resolve(credential).getOrNull()?.let { resolvedTypes[credential] = it.types }
                        }
                    }
                }
                matchCredentialsToQueries(
                    dcqlQuery = dcqlQuery,
                    credentialsByQuery = allSuccessfullyValidatedAndProcessedData,
                    matchClaims = session.setup !is DcApiAnnexCFlowSetup,
                    transactionData = session.authorizationRequest.transactionData.orEmpty(),
                    resolvedTypes = resolvedTypes,
                ).mapCatching { matchedQueryIds ->
                    DcqlFulfillmentChecker.checkOverallDcqlFulfillment(dcqlQuery, matchedQueryIds).getOrThrow()
                }
            }
            val dcqlFailure = dcqlFulfilled?.exceptionOrNull() as? DcqlFulfillmentChecker.DcqlFulfillmentException
            if (dcqlFailure != null) {
                log.error { "The set of validated presentations does not fulfill all DCQL requirements for session ${session.id}, reported error is: ${dcqlFailure.message}" }

                session.updateSession(SessionEvent.validated_credentials_available) {
                    failure = SessionFailure.DcqlFulfillment(
                        reason = dcqlFailure.message,
                        failure = dcqlFailure.details,
                    )
                }

                session.failSession(SessionEvent.dcql_fulfillment_check_failed)

                throw PresentationRejectionException(
                    "The set of validated presentations does not fulfill all DCQL requirements. DCQL errors are: ${dcqlFulfilled.exceptionOrNull()?.message}",
                    dcqlFulfilled.exceptionOrNull()!!
                )
            }

            session.updateSession(SessionEvent.presentation_fulfils_dcql_query) {

            }

            // --- Credential verification ---

            val credentialPolicyStart = TimeSource.Monotonic.markNow()
            val credentialPolicyResults = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
                session.policies,
                allSuccessfullyValidatedAndProcessedData,
                metadataPolicyContext
            )
            log.debug { "Verification phases: credentialPolicies=${credentialPolicyStart.elapsedNow()}" }

            // Bounded before it reaches the session: a credential policy's payload is kept verbatim,
            // which for a portrait mDL was a third full copy of the credential. See
            // StoredPolicyResultBounds. The unbounded results below still decide pass/fail.
            val verificationSessionPolicyResults = Verifier2PolicyResults(
                vpPolicies = presentationValidationResult,
                vcPolicies = credentialPolicyResults.vcPolicies.map { it.boundedForStorage() },
                specificVcPolicies = credentialPolicyResults.specificVcPolicies
                    .mapValues { (_, results) -> results.map { it.boundedForStorage() } },
            )

            val vcPolicyViolations =
                credentialPolicyResults.vcPolicies.filter { !it.success } +
                        credentialPolicyResults.specificVcPolicies.values.flatten().filter { !it.success }

            if (verificationSessionPolicyResults.overallSuccess && session.redirects?.successRedirectUri != null) {
                session.responseCode = Verifier2VPDirectPostHandler.generateResponseCode()
                session.responseCodeExpiresAt = Clock.System.now() + 5.minutes
            }
            session.updateSession(SessionEvent.credential_policy_results_available) {
                this.policyResults = verificationSessionPolicyResults
                this.status = when {
                    verificationSessionPolicyResults.overallSuccess -> Verification2Session.VerificationSessionStatus.SUCCESSFUL
                    else -> Verification2Session.VerificationSessionStatus.FAILED
                }
                this.responseCode = session.responseCode
                this.responseCodeExpiresAt = session.responseCodeExpiresAt
                if (!verificationSessionPolicyResults.overallSuccess) {
                    // Invariant: overallSuccess=false implies at least one credential policy failure
                    // in the same lists used to compute the overall result.
                    failure = SessionFailure.VcPolicyViolations(
                        reason = "${vcPolicyViolations.size} credential policy violation(s)",
                        violations = vcPolicyViolations,
                    )
                }
            }

            if (!verificationSessionPolicyResults.overallSuccess) {
                val failedVcPolicies = credentialPolicyResults.vcPolicies
                    .filter { !it.success }
                    .map { it.policy.id }
                val failedSpecificVcPolicies = credentialPolicyResults.specificVcPolicies
                    .flatMap { (queryId, results) -> results.filter { !it.success }.map { "$queryId/${it.policy.id}" } }
                val allFailed = (failedVcPolicies + failedSpecificVcPolicies).distinct()
                throw PresentationRejectionException(
                    "Credential policy verification failed. Failed VC policies: ${allFailed.joinToString()}"
                )
            }

        } catch (e: CancellationException) {
            throw e
        } catch (e: PresentationRejectionException) {
            // Already handled: session state was updated before this was thrown.
            // Re-throw so the HTTP handler can return 400 to the wallet.
            throw e
        } catch (e: Exception) {
            // Unexpected exception — policy threw instead of returning Result.failure,
            // network error during status check, parse error, etc.
            // Mark the session FAILED so it doesn't stay stuck in PROCESSING_FLOW forever.
            //
            // The exception's class and message stay in this log line only: they can carry store
            // hosts, ports, connection strings or driver internals, and everything stored on the
            // session or thrown from here reaches the wallet, /info and webhooks. The errorId lets
            // support find this log line from what a client was shown.
            val errorId = Uuid.random().toString()
            log.error(e) {
                "Unexpected exception during verification of session ${session.id} (errorId=$errorId) — " +
                        "marking session FAILED to prevent it from being stuck in PROCESSING_FLOW. " +
                        "Exception: ${e::class.simpleName}: ${e.message}"
            }
            // Recording the failure writes to the session store, which is often what just failed. A
            // second failure here must not escape: it would skip the classification below and reach
            // the client as an unclassified 500 instead of a 503.
            val recordingFailure = try {
                session.updateSession(SessionEvent.presentation_validation_available) {
                    failure = SessionFailure.PresentationValidation(
                        reason = "Internal verification error (errorId=$errorId)",
                        failedPolicies = emptyMap(),
                    )
                }
                session.failSession(SessionEvent.presentation_validation_failed)
                null
            } catch (writeFailure: CancellationException) {
                throw writeFailure
            } catch (writeFailure: Exception) {
                log.error(writeFailure) {
                    "Could not record the failure of session ${session.id} (errorId=$errorId): " +
                            "${writeFailure::class.simpleName}: ${writeFailure.message}"
                }
                writeFailure
            }

            // An infrastructure failure is not the wallet's fault and the wallet cannot fix it by
            // changing its request, so it must not be reported as invalid_request. A load test at
            // concurrency 128 produced 1,676 such responses from MongoDB connection-pool timeouts:
            // every one told the wallet its presentation was malformed, which is both wrong and
            // terminal - 400 gives a wallet no reason to retry a request that would have succeeded
            // a second later.
            //
            // Classification is by cause chain rather than by type because this is commonMain and
            // the store drivers are not visible here. Typed store exceptions would be better and
            // are worth doing when the session store interface is next touched.
            if (e.isInfrastructureFailure() || recordingFailure?.isInfrastructureFailure() == true) {
                throw PresentationVerificationUnavailableException(
                    "Verification temporarily unavailable (errorId=$errorId)",
                    cause = e
                )
            }
            throw PresentationRejectionException(
                "Verification failed due to an internal error (errorId=$errorId)",
                cause = e
            )
        }

    }
}

/**
 * Hard document limit of the stores Verifier2 is deployed against: MongoDB, and DocumentDB which inherits it.
 */
internal const val STORE_DOCUMENT_LIMIT_BYTES = 16_793_600

/**
 * Exception class-name fragments that identify a dependency failure rather than a bad presentation.
 *
 * Matching on names is a compromise: this is commonMain, so neither the MongoDB driver's exceptions
 * nor JVM IO types are referenceable, and the alternative - every store wrapping its own failures in
 * a typed exception - is a wider change than a status-code fix should carry. Fragments are matched
 * against the whole cause chain, because the driver's timeout arrives wrapped by the store layer.
 */
private val INFRASTRUCTURE_FAILURE_MARKERS = listOf(
    "Timeout", "TimedOut", "Socket", "Connect", "Unreachable", "PoolClear",
    "NotPrimary", "NodeIsRecovering", "ShutdownInProgress", "Interrupted",
)

/**
 * True when this exception, or anything that caused it, looks like a dependency being unavailable.
 *
 * Deliberately conservative: an unrecognised exception stays a rejection, because misreporting a bad
 * presentation as a server outage would hide a real client bug behind a retry loop. The observed
 * case this exists for is `MongoTimeoutException: Timed out after 5087 ms while waiting for a
 * connection to server`, which a load test turned into 1,676 responses telling wallets their
 * presentations were malformed.
 */
internal fun Throwable.isInfrastructureFailure(): Boolean {
    var current: Throwable? = this
    val seen = mutableSetOf<Throwable>()
    while (current != null && seen.add(current)) {
        val name = current::class.simpleName ?: ""
        // Certificate decoders use CertIOException for malformed bytes, not a dependency outage.
        if (name == "IOException" || INFRASTRUCTURE_FAILURE_MARKERS.any { name.contains(it, ignoreCase = true) }) return true
        current = current.cause
    }
    return false
}

/**
 * Times a presentation is retained in a session, measured rather than assumed.
 *
 * An mDL with a 250 KB portrait produced a 1.24 MB session: the raw device response as received, the decoded
 * presentation, and the policy results - each kept deliberately, because a decoder changes between versions and
 * what a deployment understood at the time is the record worth keeping. Four leaves a little room above the
 * measured 3.7.
 */
internal const val PRESENTATION_RETENTION_FACTOR = 4

/** Largest presentation whose session still fits, with a tenth of the limit left for everything else. */
internal val maxStorablePresentationBytes =
    (STORE_DOCUMENT_LIMIT_BYTES * 9 / 10) / PRESENTATION_RETENTION_FACTOR

/**
 * Why a `vp_token` is too large for a session to be stored, or null if it fits.
 *
 * Deliberately a rejection of the presentation rather than a storage error: the wallet sent something this
 * deployment cannot process, which is a 400, and the message has to carry the numbers because the alternative is
 * an operator reading a driver exception about a document size with no idea which credential caused it. The
 * reason is built from sizes and limits only, so it is safe to return to the wallet.
 */
internal fun presentationTooLargeToStore(vpTokenContents: ParsedVpToken): String? {
    val presentedBytes = vpTokenContents.values.sumOf { presentations -> presentations.sumOf { it.length.toLong() } }
    return if (presentedBytes <= maxStorablePresentationBytes) null else (
            "Presentation of $presentedBytes bytes is too large to store: a session retains it about " +
                    "${PRESENTATION_RETENTION_FACTOR}x and the store's document limit is " +
                    "$STORE_DOCUMENT_LIMIT_BYTES bytes, so at most $maxStorablePresentationBytes bytes can be " +
                    "presented. A large binary claim such as a portrait is the usual cause; request fewer claims, " +
                    "or a smaller image."
            )
}
