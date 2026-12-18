package id.walt.wallet2.mobile.digitalcredentials

import kotlinx.serialization.ExperimentalSerializationApi
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.cose.Cose
import id.walt.cose.CoseHeaders
import id.walt.cose.CoseSign1
import id.walt.cose.coseCompliantCbor
import id.walt.cose.toEncodedJwk
import id.walt.cose.verifyDetached
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.crypto2.hpke.Hpke
import id.walt.crypto2.keys.KeyUsage
import id.walt.mdoc.objects.SessionTranscript
import id.walt.mdoc.objects.dcapi.DCAPIEncryptionInfo
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceRequest
import id.walt.mdoc.objects.deviceretrieval.DeviceResponse
import id.walt.mdoc.objects.edition2.deviceretrieval.ReaderAuthenticationPayloads
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.objects.handover.AnnexCDcapiHandoverInfo
import id.walt.mdoc.objects.sha256
import id.walt.mdoc.readertrust.ReaderAuthenticationEvidence
import id.walt.mdoc.readertrust.ReaderAuthenticationScope
import id.walt.mdoc.readertrust.ReaderTrustDecision
import id.walt.mdoc.readertrust.MdocReaderAuthenticationTrustEvaluator
import id.walt.mdoc.readertrust.ReaderTrustState
import id.walt.wallet2.data.HolderKeyBindingException
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.history.*
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.resolveHolderKey
import id.walt.wallet2.handlers.PreviewSessionStore
import id.walt.wallet2.mobile.presentation.PresentationCredentialOption
import id.walt.wallet2.mobile.presentation.PresentationCredentialSelection
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustDecision
import id.walt.wallet2.mobile.proximity.toEngine
import id.walt.wallet2.mobile.proximity.toPublic
import id.waltid.openid4vp.wallet.DcApiWallet
import id.waltid.openid4vp.wallet.presentation.MdocPresenter
import id.waltid.openid4vp.wallet.presentation.PresentationReviewGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.toList
import kotlinx.io.bytestring.ByteString as IoByteString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The whole ISO 18013-7 Annex C presentation flow.
 *
 * [preview] validates the request, matches available wallet documents, evaluates reader trust and
 * retains the consent state. [submit] verifies that the post-consent request is the one consented to,
 * builds the selected documents, and HPKE-encrypts the `DeviceResponse`.
 */
internal class AnnexCPresentationEngine(
    private val wallet: Wallet,
    private val readerPolicy: AnnexCReaderPolicy?,
    private val selectedRegistryCredentials: suspend (List<String>) -> List<StoredCredential>?,
) {
    fun parseDeviceRequest(base64Url: String): AnnexCParsedRequest =
        decodeAndValidateDeviceRequest(base64Url).toParsedRequest()

    fun annexCRequest(request: DigitalCredentialRequest): AnnexCRequest {
        require(request.protocol == DigitalCredentialProtocols.ISO_MDOC_ANNEX_C) {
            "Not an ISO 18013-7 Annex C request: ${request.protocol}"
        }
        val data = Json.parseToJsonElement(request.dataJson).jsonObject
        val deviceRequest = requireNotNull(data["deviceRequest"]?.jsonPrimitive?.contentOrNull) {
            "Annex C request data has no deviceRequest"
        }
        val encryptionInfo = requireNotNull(data["encryptionInfo"]?.jsonPrimitive?.contentOrNull) {
            "Annex C request data has no encryptionInfo"
        }
        return AnnexCRequest(
            parsedRequest = parseDeviceRequest(deviceRequest),
            verifiedOrigin = request.verifiedOrigin,
            selectedRegistryEntryIds = request.selectedRegistryEntryIds.toList(),
            rawRequest = AnnexCRawRequest(deviceRequest, encryptionInfo),
        )
    }

    suspend fun preview(request: AnnexCRequest): AnnexCPreview {
        requireNotNull(readerPolicy) { "Configure an Annex C reader policy before requesting consent" }
        val attempt = WalletHistoryEvent(type = "Presentation", facts = HistoryFacts(HistoryOutcome.Pending,
            HistoryReason.Interrupted, operation = "ISO 18013-7 Annex C"))
        wallet.history?.record(attempt)
        val validated: ValidatedRequest
        val options: List<Match>
        val reader: ReaderReview
        try {
            validated = validate(request)
            options = matchWalletDocuments(validated)
            reader = authenticateReader(validated)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            wallet.history?.record(attempt.copy(facts = attempt.facts.copy(outcome = HistoryOutcome.Failed,
                reason = if (failure is HolderKeyBindingException) HistoryReason.KeyUnavailable else HistoryReason.RequestNotVerified)))
            throw failure
        }
        val requested = validated.parsedRequest.documents.flatMap { document ->
            document.intentToRetain.flatMap { (namespace, elements) -> elements.keys.map { HistoryClaim(document.docType, listOf(namespace, it)) } }
        }.distinct()
        val event = attempt.copy(facts = attempt.facts.copy(requested = requested, trustedReaderNames = reader.names()))
        wallet.history?.record(event)
        val requestId = retainedRequests.create(
            walletId = wallet.id,
            value = RetainedRequest(
                event = event,
                parsedRequest = validated.parsedRequest,
                verifiedOrigin = validated.origin,
                rawRequest = validated.rawRequest,
                reader = reader,
                restrictToRegistry = validated.selectedRegistryEntryIds.isNotEmpty(),
                offered = options.associate { it.option.selection to it.version },
            ),
        )
        return AnnexCPreview(
            requestId = requestId,
            verifiedOrigin = validated.origin,
            parsedRequest = validated.parsedRequest,
            credentialOptions = options.map { it.option },
            readerAuthentication = reader.display,
        )
    }

    suspend fun discard(requestId: String) = retainedRequests.discard(wallet.id, requestId)

    suspend fun submit(submission: AnnexCSubmission): DigitalCredentialResponse =
        retainedRequests.usePreparedRetainingOnFailure(wallet.id, submission.requestId) { retained ->
            val event = retained.event
            try {
                val confirmed = confirmRequestUnchangedAfterConsent(submission, retained)
                currentCoroutineContext()[PresentationReviewGuard]?.check()
                val (documents, links) = buildSelectedDocuments(submission.selectedCredentialOptions, retained, confirmed.transcript)
                currentCoroutineContext()[PresentationReviewGuard]?.check()
                val response = encryptAnnexCDeviceResponse(submission.requestId, documents, confirmed.encryptionInfo, confirmed.transcript)
                val constructed = documents.flatMap { it.disclosedHistoryPaths() }.distinct()
                wallet.history?.record(event.copy(facts = event.facts.copy(outcome = HistoryOutcome.Prepared,
                    reason = HistoryReason.DeliveryUnknown, trustedReaderNames = confirmed.reader.names(),
                    selected = event.facts.requested, constructed = constructed),
                    links = links))
                response
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                wallet.history?.record(event.copy(facts = event.facts.copy(reason = HistoryReason.ProtocolFailure)))
                throw failure
            }
        }

    /** A request that passed validation, with everything later steps need already decoded. */
    private data class ValidatedRequest(
        val parsedRequest: AnnexCParsedRequest,
        val origin: String,
        val deviceRequest: DeviceRequest?,
        val encryptionInfoBase64Url: String?,
        val rawRequest: RawRequest?,
        val selectedRegistryEntryIds: List<String>,
    )

    /**
     * The raw request consent was given for, in the form each part has to be compared in.
     *
     * [deviceRequestDigest] digests the *decoded* bytes, so a re-spelled Base64URL encoding of the
     * same request is still accepted. [encryptionInfoBase64Url] is kept verbatim, because the session
     * transcript binds that string as written.
     */
    private class RawRequest(
        val deviceRequestDigest: ByteArray,
        val encryptionInfoBase64Url: String,
    )

    private class RetainedRequest(
        val event: WalletHistoryEvent,
        val parsedRequest: AnnexCParsedRequest,
        val verifiedOrigin: String,
        val rawRequest: RawRequest?,
        val reader: ReaderReview,
        val restrictToRegistry: Boolean,
        val offered: Map<PresentationCredentialSelection, String>,
    ) {
        // PreviewSessionStore grants exclusive use during submission. A rejected recheck invalidates
        // a reviewed reader identity, even if a later retry would restore the original decision.
        var requiresFreshConsent = false
    }

    private data class ReaderReview(
        val display: DigitalCredentialReaderAuthentication,
        val decisions: List<ProximityReaderTrustDecision> = emptyList(),
    )

    private data class Match(val option: PresentationCredentialOption, val version: String)

    /** The post-consent request, re-derived from bytes that were proven identical to the preview's. */
    private data class ConfirmedRequest(
        val transcript: SessionTranscript,
        val encryptionInfo: DCAPIEncryptionInfo,
        val reader: ReaderReview,
    )

    private val retainedRequests =
        PreviewSessionStore<RetainedRequest>(sessionName = "Annex C presentation")

    /**
     * Checks everything that can be decided from the request alone, before any wallet data is read.
     *
     * The raw `deviceRequest`/`encryptionInfo` pair is optional because Apple withholds it until
     * consent, but it is all-or-nothing: a caller must not be able to supply a raw request whose
     * encryption metadata is never validated, or vice versa.
     */
    private suspend fun validate(request: AnnexCRequest): ValidatedRequest {
        val origin = DcApiWallet.canonicalizePlatformOrigin(request.verifiedOrigin)
        val parsedRequest = request.parsedRequest
        val deviceRequest = request.rawRequest?.deviceRequestBase64Url?.let(::decodeAndValidateDeviceRequest)
        require(deviceRequest == null || deviceRequest.toParsedRequest().documents == parsedRequest.documents) {
            "Parsed and raw Annex C requests are inconsistent"
        }
        request.rawRequest?.encryptionInfoBase64Url?.let { decodeAndValidateEncryptionInfo(it) }
        return ValidatedRequest(
            parsedRequest = parsedRequest,
            origin = origin,
            deviceRequest = deviceRequest,
            encryptionInfoBase64Url = request.rawRequest?.encryptionInfoBase64Url,
            rawRequest = request.rawRequest?.let { raw ->
                RawRequest(
                    deviceRequestDigest = raw.deviceRequestBase64Url.decodeFromBase64Url().sha256(),
                    encryptionInfoBase64Url = raw.encryptionInfoBase64Url,
                )
            },
            selectedRegistryEntryIds = request.selectedRegistryEntryIds,
        )
    }

    private suspend fun matchWalletDocuments(request: ValidatedRequest): List<Match> {
        val storedCredentials = selectedRegistryCredentials(request.selectedRegistryEntryIds)
            ?: wallet.streamAllCredentials().toList()
        val options = request.parsedRequest.documents.flatMapIndexed { index, documentRequest ->
            val bindingFailures = mutableListOf<HolderKeyBindingException>()
            val documentOptions = storedCredentials.mapNotNull { stored ->
                val option = stored.toAnnexCOption(index, documentRequest)
                    ?: return@mapNotNull null
                try {
                    wallet.resolveHolderKey(stored, setOf(KeyUsage.SIGN))
                    Match(option, versionedRegistryId(wallet.id, stored))
                } catch (failure: HolderKeyBindingException) {
                    bindingFailures += failure
                    null
                }
            }
            if (documentRequest.mandatory && documentOptions.isEmpty()) {
                bindingFailures.firstOrNull()?.let { throw it }
                throw IllegalArgumentException("No current mdoc satisfies required document ${documentRequest.docType}")
            }
            documentOptions
        }
        require(options.isNotEmpty()) { "No current mdoc satisfies any Annex C document request" }
        return options
    }

    private fun ReaderReview.names(): List<String> {
        val trust = (display as? DigitalCredentialReaderAuthentication.Verified)?.trust ?: return emptyList()
        return listOfNotNull(trust.displayName?.takeIf {
            trust.state == ReaderTrustState.TRUSTED && it.length in 1..256 && it.none(Char::isISOControl)
        })
    }

    private suspend fun authenticateReader(request: ValidatedRequest): ReaderReview =
        if (request.deviceRequest == null) ReaderReview(DigitalCredentialReaderAuthentication.PendingRawRequest)
        else verifyReaderAuthentication(
            expectedChains = request.parsedRequest.readerCertificateChains,
            deviceRequest = request.deviceRequest,
            transcript = AnnexCDcapiHandoverInfo.sessionTranscript(
                base64EncryptionInfo = requireNotNull(request.encryptionInfoBase64Url),
                origin = request.origin,
            ),
        )

    /**
     * Proves the post-consent request is the one the user consented to, then re-derives the session
     * transcript and encryption metadata from its bytes.
     *
     * When the raw request was already available at preview, it must be exactly the one consent was
     * given for. The parsed request alone is too weak a binding: it carries no reader authentication,
     * no `deviceRequestInfo` and no version, so a request that dropped or replaced its reader auth
     * after consent would compare equal and remain answerable.
     *
     * On Apple's deferred path the raw request first exists here, so byte equality cannot be required
     * and these consistency checks are the available binding.
     */
    private suspend fun confirmRequestUnchangedAfterConsent(
        submission: AnnexCSubmission,
        retained: RetainedRequest,
    ): ConfirmedRequest {
        val origin = DcApiWallet.canonicalizePlatformOrigin(submission.verifiedOrigin)
        require(origin == retained.verifiedOrigin) { "Annex C origin changed after consent" }
        retained.rawRequest?.let { consented ->
            require(
                submission.deviceRequestBase64Url.decodeFromBase64Url().sha256()
                    .contentEquals(consented.deviceRequestDigest)
            ) {
                "Annex C deviceRequest changed after consent"
            }
            require(submission.encryptionInfoBase64Url == consented.encryptionInfoBase64Url) {
                "Annex C encryptionInfo changed after consent"
            }
        }
        val deviceRequest = decodeAndValidateDeviceRequest(submission.deviceRequestBase64Url)
        require(deviceRequest.toParsedRequest().documents == retained.parsedRequest.documents) {
            "Parsed and raw Annex C requests are inconsistent"
        }
        val encryptionInfo = decodeAndValidateEncryptionInfo(submission.encryptionInfoBase64Url)
        val transcript = AnnexCDcapiHandoverInfo.sessionTranscript(
            base64EncryptionInfo = submission.encryptionInfoBase64Url,
            origin = origin,
        )
        require(!retained.requiresFreshConsent) { "Preview this Annex C request again before sharing" }
        retained.requiresFreshConsent = retained.rawRequest != null
        val reader = verifyReaderAuthentication(deviceRequest, transcript, retained.parsedRequest.readerCertificateChains)
        require(retained.rawRequest == null || retained.reader == reader) {
            "Annex C reader trust changed. Ask the holder to review the request again"
        }
        retained.requiresFreshConsent = false
        return ConfirmedRequest(transcript = transcript, encryptionInfo = encryptionInfo, reader = reader)
    }

    /** Validate every selected document and resolve all bound keys before the first signature. */
    private suspend fun buildSelectedDocuments(
        selections: List<PresentationCredentialSelection>,
        retained: RetainedRequest,
        transcript: SessionTranscript,
    ): Pair<List<Document>, HistoryLinks> {
        val byQuery = selections.associateBy { it.queryId }
        require(selections.isNotEmpty() && byQuery.size == selections.size && selections.all { it in retained.offered }) {
            "Choose at least one offered credential and at most one per Annex C document"
        }
        val selected = retained.parsedRequest.documents.mapIndexedNotNull { index, requested ->
            val selection = byQuery[annexCQueryId(index, requested.docType)]
            if (selection == null) {
                require(!requested.mandatory) { "Missing a required Annex C document" }
                return@mapIndexedNotNull null
            }
            val stored = requireNotNull(wallet.findCredential(selection.credentialId)) { "Selected credential no longer exists" }
            require(versionedRegistryId(wallet.id, stored) == retained.offered[selection]) {
                "Selected credential changed after consent"
            }
            require(!retained.restrictToRegistry || wallet.receiptTrust?.permitsRegistration(stored) != false) {
                "Selected credential is no longer eligible for registration"
            }
            val key = wallet.resolveHolderKey(stored, setOf(KeyUsage.SIGN)).keyMaterial.requireCrypto2Key()
            Triple(stored, requested.intentToRetain.mapValues { it.value.keys.toList() }, key)
        }
        val documents = selected.map { (stored, elements, key) ->
            currentCoroutineContext()[PresentationReviewGuard]?.check()
            currentCoroutineContext().ensureActive()
            // Signing can have an external effect even if it throws or a later document fails.
            retained.requiresFreshConsent = true
            MdocPresenter.buildAnnexCDocument(stored.credential, elements, transcript, key)
        }
        return documents to HistoryLinks().withCredentials(selected.map { it.first }, wallet.history?.displayLocales)
    }

    private fun decodeAndValidateDeviceRequest(base64Url: String): DeviceRequest =
        DeviceRequest.decodeFromBase64Url(base64Url).also { request ->
            require(
                request.version in setOf(
                    DeviceRequest.VERSION,
                    DeviceRequest.VERSION_WITH_SIGNING
                )
            ) {
                "Unsupported Annex C DeviceRequest version"
            }
            require(request.docRequests.isNotEmpty()) { "Annex C DeviceRequest has no document requests" }
        }

    /**
     * Decodes `encryptionInfo` and rejects a recipient key the response could never be sealed to.
     *
     * The key-shape rules are crypto2's, so the wallet cannot drift from what [Hpke.sealBase] will
     * accept; the check runs here rather than at submission because a reader that sent unusable
     * encryption metadata must not reach the consent dialog.
     */
    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun decodeAndValidateEncryptionInfo(base64Url: String): DCAPIEncryptionInfo =
        coseCompliantCbor.decodeFromByteArray(
            DCAPIEncryptionInfo.serializer(),
            base64Url.decodeFromBase64Url(),
        ).also { info ->
            Hpke.validateRecipientPublicKey(info.encryptionParameters.recipientPublicKey.toEncodedJwk())
        }

    /**
     * Verify all statements before exposing any evidence to application code. Anonymous readers
     * can proceed only with explicit permission. Invalid or revoked readers always stop here.
     */
    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun verifyReaderAuthentication(
        deviceRequest: DeviceRequest,
        transcript: SessionTranscript,
        expectedChains: List<List<String>>?,
    ): ReaderReview {
        val policy = requireNotNull(readerPolicy)
        val authenticatedRequests = deviceRequest.docRequests.filter { it.readerAuth != null }
        val readerAuthAll = deviceRequest.readerAuthAll.orEmpty()
        if (authenticatedRequests.isEmpty() && readerAuthAll.isEmpty()) {
            require(expectedChains.isNullOrEmpty()) { "Annex C reader certificate changed after consent" }
            require(policy is AnnexCReaderPolicy.AllowUntrusted) { "A trusted Annex C reader is required" }
            return ReaderReview(DigitalCredentialReaderAuthentication.NotAuthenticated)
        }
        require(readerAuthAll.isNotEmpty() || authenticatedRequests.size == deviceRequest.docRequests.size) {
            "Mixed authenticated and unauthenticated Annex C document requests are rejected"
        }
        var certificateChain: List<ByteArray>? = null
        val evidence = mutableListOf<ReaderAuthenticationEvidence>()

        suspend fun verifyAuthentication(
            signature: CoseSign1,
            detachedPayload: ByteArray,
            scope: ReaderAuthenticationScope,
            authenticationIndex: Int,
        ) {
            val protectedHeaders = if (signature.protected.isEmpty()) CoseHeaders()
            else coseCompliantCbor.decodeFromByteArray(
                CoseHeaders.serializer(),
                signature.protected
            )
            val chain = (protectedHeaders.x5chain ?: signature.unprotected.x5chain)
                ?.map { it.rawBytes }
                ?: throw IllegalArgumentException("Reader authentication has no x5chain")
            val certificates = chain.map { X509CertificateUtil.parseCertificateDerEncoded(IoByteString(it)) }
            if (certificateChain == null) certificateChain = chain
            else require(
                certificateChain.size == chain.size &&
                        certificateChain.zip(chain)
                            .all { (left, right) -> left.contentEquals(right) },
            ) {
                "Annex C reader authentication signatures use different certificate chains"
            }
            require(
                signature.verifyDetached(
                    key = certificates.first().restoreSubjectPublicKey(X509CertificateUtil.services.cryptoRuntime),
                    detachedPayload = detachedPayload,
                    allowedAlgorithms = READER_AUTHENTICATION_COSE_ALGORITHMS,
                )
            ) {
                "Reader authentication signature is invalid"
            }
            evidence += ReaderAuthenticationEvidence(
                scope = scope,
                authenticationIndex = authenticationIndex,
                certificateChainDer = chain.map(::IoByteString),
            )
        }

        if (readerAuthAll.isNotEmpty()) {
            val detachedPayload = ReaderAuthenticationPayloads.forAllDocuments(
                sessionTranscript = transcript,
                itemsRequests = deviceRequest.docRequests.map { it.itemsRequest },
                deviceRequestInfo = deviceRequest.deviceRequestInfo,
            )
            readerAuthAll.forEachIndexed { index, signature ->
                try {
                    verifyAuthentication(signature, detachedPayload, ReaderAuthenticationScope.WholeRequest, index)
                } catch (exception: Exception) {
                    throw IllegalArgumentException(
                        "ReaderAuthAll signature at index $index is invalid",
                        exception,
                    )
                }
            }
        }
        deviceRequest.docRequests.forEachIndexed { index, docRequest ->
            val readerAuth = docRequest.readerAuth ?: return@forEachIndexed
            try {
                verifyAuthentication(
                    readerAuth,
                    ReaderAuthenticationPayloads.forDocument(transcript, docRequest.itemsRequest),
                    ReaderAuthenticationScope.Document(index),
                    0,
                )
            } catch (exception: Exception) {
                throw IllegalArgumentException(
                    "ReaderAuth signature for document request at index $index is invalid",
                    exception,
                )
            }
        }
        val publicEvidence = evidence.map { it.toPublic() }
        require(expectedChains == null || expectedChains.toSet() == publicEvidence.map { it.certificateChainDerBase64Url }.toSet()) {
            "Annex C reader certificate changed after consent"
        }
        val evaluated = policy.evaluator?.let { evaluator ->
            publicEvidence.map {
                try {
                    evaluator.evaluate(it)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    throw IllegalArgumentException("Annex C reader trust evaluation failed", failure)
                }
            }
        }
        val decisions = evaluated?.map { ReaderTrustDecision(it.state.toEngine(), it.reason, it.displayName) }
            ?: evidence.map { MdocReaderAuthenticationTrustEvaluator.evaluate(it) }
        require(decisions.none { it.state == ReaderTrustState.REVOKED }) { "Annex C reader certificate is revoked" }
        require(decisions.mapNotNull { it.displayName }.distinct().size <= 1) { "Conflicting Annex C reader identities" }
        val untrusted = decisions.firstOrNull { it.state != ReaderTrustState.TRUSTED }
            ?: if (deviceRequest.deviceRequestInfo != null && readerAuthAll.isEmpty()) {
                // A per-document signature covers ItemsRequest but leaves the use cases unsigned.
                ReaderTrustDecision(ReaderTrustState.VALID_BUT_UNTRUSTED, "Reader did not sign the document requirements")
            } else null
        require(untrusted == null || policy is AnnexCReaderPolicy.AllowUntrusted) { "A trusted Annex C reader is required" }
        val trust = if (untrusted != null) {
            // The signatures verified, so an evaluator answering NOT_EVALUATED still leaves a valid but untrusted reader.
            ReaderTrustDecision(
                state = ReaderTrustState.VALID_BUT_UNTRUSTED,
                reason = untrusted.reason ?: "Reader trust policy did not accept the reader",
                displayName = untrusted.displayName,
            )
        } else {
            ReaderTrustDecision(
                state = ReaderTrustState.TRUSTED,
                displayName = decisions.firstNotNullOfOrNull { it.displayName }
                    ?: X509CertificateUtil.parseCertificateDerEncoded(IoByteString(requireNotNull(certificateChain).first()))
                        .data.subjectDn,
            )
        }
        return ReaderReview(DigitalCredentialReaderAuthentication.Verified(trust), evaluated.orEmpty())
    }

    private companion object {
        /**
         * COSE algorithms accepted for ISO 18013-5 reader authentication.
         *
         * The active profile restricts this path to its ECDSA and EdDSA reader-authentication
         * algorithms, so an unexpected algorithm in an untrusted request is rejected before
         * verification.
         */
        private val READER_AUTHENTICATION_COSE_ALGORITHMS = setOf(
            Cose.Algorithm.ES256,
            Cose.Algorithm.ES384,
            Cose.Algorithm.ES512,
            Cose.Algorithm.EdDSA,
        )


    }
}
