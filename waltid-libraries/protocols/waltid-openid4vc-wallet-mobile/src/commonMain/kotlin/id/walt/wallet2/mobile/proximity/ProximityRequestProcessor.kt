package id.walt.wallet2.mobile.proximity

import kotlinx.serialization.ExperimentalSerializationApi
import id.walt.certificate.x509.extension.AuthorityKeyIdentifierExtension.Companion.extensionAuthorityKeyIdentifier
import id.walt.cose.CoseKey
import id.walt.cose.coseCompliantCbor
import id.walt.cose.selectCoseSignatureAlgorithm
import id.walt.cose.toCoseSigner
import id.walt.credentials.formats.MdocsCredential
import id.walt.crypto2.keys.KeyUsage
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceRequest
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceResponse
import id.walt.mdoc.objects.edition2.deviceretrieval.ElementReference
import id.walt.mdoc.objects.edition2.deviceretrieval.EncryptedDocuments
import id.walt.mdoc.objects.edition2.document.Document
import id.walt.mdoc.objects.edition2.document.IssuerSigned
import id.walt.mdoc.objects.elements.DeviceNameSpaces
import id.walt.mdoc.objects.elements.DeviceSignedItem
import id.walt.mdoc.objects.elements.DeviceSignedItemList
import id.walt.mdoc.parser.MdocParser
import id.walt.mdoc.proximity.DeviceRequestReaderAuthentication
import id.walt.mdoc.proximity.DeviceRequestReaderAuthenticationDisplay
import id.walt.mdoc.proximity.MdocApplicationAuthorization
import id.walt.mdoc.proximity.MdocApplicationAuthorizationDetail
import id.walt.mdoc.proximity.MdocAuthenticationMethod
import id.walt.mdoc.proximity.MdocConsentPrompt
import id.walt.mdoc.proximity.MdocCredentialCandidate
import id.walt.mdoc.proximity.MdocDocumentPresentation
import id.walt.mdoc.proximity.MdocHolderRequestContext
import id.walt.mdoc.proximity.MdocHolderRequestProcessor
import id.walt.mdoc.proximity.MdocRequestMatchResult
import id.walt.mdoc.proximity.MdocRequestMatcher
import id.walt.mdoc.proximity.MdocRequestPreparation
import id.walt.mdoc.proximity.MdocRequestPreview
import id.walt.mdoc.proximity.MdocRequestSelection
import id.walt.mdoc.proximity.MdocResponseBuilder
import id.walt.mdoc.proximity.MdocResponseResolution
import id.walt.mdoc.proximity.MdocSessionContinuation
import id.walt.mdoc.proximity.PreviewDocument
import id.walt.mdoc.proximity.PreviewElement
import id.walt.mdoc.proximity.ProximityError as EngineProximityError
import id.walt.mdoc.proximity.ProximityException
import id.walt.mdoc.proximity.ReaderAuthenticationDisplayEntry
import id.walt.mdoc.proximity.ReaderAuthenticationDisplayValidity
import id.walt.mdoc.proximity.ReaderAuthenticationResult
import id.walt.mdoc.proximity.ReaderAuthenticationVerifier
import id.walt.mdoc.proximity.SelectedDocument
import id.walt.mdoc.proximity.supportsMdocDeviceMac
import id.walt.mdoc.proximity.toDisplaySafe
import id.walt.mdoc.readertrust.ReaderAuthenticationEvidence
import id.walt.mdoc.readertrust.ReaderAuthenticationScope
import id.walt.mdoc.readertrust.ReaderTrustDecision
import id.walt.mdoc.readertrust.ReaderTrustEvaluator
import id.walt.mdoc.readertrust.ReaderTrustState
import id.walt.mdoc.verification.verifyMdocCertificateProfile
import id.walt.mdoc.verification.verifyIssuerAuthentication
import id.walt.mdoc.verification.verifyIssuerSignedItemDigests
import id.walt.wallet2.data.HolderKeyBindingErrorCode
import id.walt.wallet2.data.HolderKeyBindingException
import id.walt.wallet2.data.ResolvedHolderKey
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.resolveHolderKey
import id.walt.wallet2.mobile.presentation.toReviewValueOrNull
import id.walt.wallet2.status.CredentialStatusReviewChangedException
import id.walt.wallet2.status.reviewGuard
import id.waltid.openid4vp.wallet.presentation.PresentationReviewGuard
import kotlin.io.encoding.Base64
import id.walt.wallet2.history.*
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.cbor.CborBoolean
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.json.JsonObject
import org.kotlincrypto.hash.sha2.SHA256

@OptIn(ExperimentalSerializationApi::class)
internal class ProximityRequestProcessor(
    private val wallet: Wallet,
    configuration: ProximityConfiguration,
    readerAuthenticationAlgorithms: Set<Int>,
) : MdocHolderRequestProcessor {
    private val historyMutex = Mutex()
    private var observed: Pair<Int, WalletHistoryEvent>? = null

    private suspend fun updateHistory(exchange: Int, transform: (WalletHistoryEvent) -> WalletHistoryEvent) {
        val writer = wallet.history ?: return
        historyMutex.withLock {
            val previous = observed?.takeIf { it.first == exchange }?.second ?: return@withLock
            val event = transform(previous)
            writer.record(event)
            observed = exchange to event
        }
    }

    override suspend fun declined(context: MdocHolderRequestContext) = updateHistory(context.exchange) {
        it.copy(facts = it.facts.copy(outcome = HistoryOutcome.Declined, reason = HistoryReason.UserDeclined))
    }

    override suspend fun responseSent(context: MdocHolderRequestContext) = updateHistory(context.exchange) {
        it.copy(facts = it.facts.copy(outcome = HistoryOutcome.DeliveryUnconfirmed, reason = HistoryReason.DeliveryUnknown,
            operation = "Nearby response sent", disclosed = it.facts.constructed))
    }

    override suspend fun prepare(context: MdocHolderRequestContext): MdocRequestPreparation = try {
        wallet.history?.let { writer ->
            val requested = context.request.value.docRequests.flatMap { request ->
                val items = request.itemsRequest.value
                items.namespaces.flatMap { (namespace, elements) ->
                    elements.entries.map { HistoryClaim(items.docType, listOf(namespace, it.key)) }
                }
            }
            val event = WalletHistoryEvent(type = "Presentation", facts = HistoryFacts(HistoryOutcome.Pending,
                HistoryReason.Interrupted, requested = requested.distinct(), operation = "Nearby presentation"))
            historyMutex.withLock { writer.record(event); observed = context.exchange to event }
        }
        MdocRequestPreparation.Review(preview(context))
    } catch (failure: ProximityException) {
        updateHistory(context.exchange) {
            it.copy(facts = it.facts.copy(outcome = HistoryOutcome.Failed, reason =
                if (failure.error.code in setOf("invalid_reader_authentication", "reader_revoked", "trusted_reader_required"))
                    HistoryReason.AuthenticationRejected else HistoryReason.ProtocolFailure))
        }
        when (failure.error.code) {
            "request_unsatisfied" -> {
                val summary = ProximityUnsatisfiedRequest(context.request.value.docRequests.mapIndexed { index, document ->
                    val items = document.itemsRequest.value
                    ProximityUnsatisfiedDocument(
                        requestIndex = index,
                        docType = items.docType,
                        requestedElements = items.namespaces.flatMap { (namespace, elements) ->
                            elements.entries.map { ProximityRequestedElement(namespace, it.key, it.value) }
                        },
                    )
                })
                stateMutex.withLock {
                    check(!closed) { "The proximity processor is closed" }
                    unsatisfiedRequest = context.exchange to summary
                }
                MdocRequestPreparation.NoData
            }
            "invalid_reader_authentication", "reader_revoked", "reader_trust_unavailable", "trusted_reader_required" ->
                MdocRequestPreparation.Rejected(failure.error)
            else -> throw failure
        }
    }

    override suspend fun preview(context: MdocHolderRequestContext): MdocRequestPreview {
        stateMutex.withLock {
            check(!closed) { "The proximity processor is closed" }
            unsatisfiedRequest = null
        }
        val snapshot = buildSnapshot(context).withReviewValues()
        stateMutex.withLock {
            check(!closed) { "The proximity processor is closed" }
            check(currentSnapshot == null) { "A previous proximity review has not been consumed" }
            currentSnapshot = snapshot
        }
        if (snapshot.review.readerAuthenticationSummary == ProximityReaderAuthenticationSummary.Trusted) {
            val names = snapshot.review.readerAuthentication.mapNotNull { it.displayName }
                .filter { it.length in 1..256 && it.none(Char::isISOControl) }.distinct()
            updateHistory(context.exchange) { it.copy(facts = it.facts.copy(trustedReaderNames = names)) }
        }
        return snapshot.lowerPreview
    }

    /** Consumed only after the engine has completed its empty response and closed the bearer. */
    suspend fun takeUnsatisfiedRequest(exchange: Int): ProximityUnsatisfiedRequest? = stateMutex.withLock {
        val retained = unsatisfiedRequest?.takeIf { it.first == exchange } ?: return@withLock null
        unsatisfiedRequest = null
        retained.second
    }

    suspend fun review(prompt: MdocConsentPrompt): ProximityReview = stateMutex.withLock {
        val snapshot = requireNotNull(currentSnapshot) { "The proximity review snapshot is unavailable" }
        require(snapshot.exchange == prompt.exchange)
        require(snapshot.bindingDigest == prompt.preview.submissionBindingDigest)
        snapshot.review.snapshot()
    }

    suspend fun sharingPlan(prompt: MdocConsentPrompt): ProximitySharingPlan? = stateMutex.withLock {
        val snapshot = requireNotNull(currentSnapshot)
        require(snapshot.exchange == prompt.exchange && snapshot.bindingDigest == prompt.preview.submissionBindingDigest)
        snapshot.approvalScope?.let { ProximitySharingPlan(wallet, snapshot.review, it) }
    }

    suspend fun cancel() = stateMutex.withLock {
        closed = true
        unsatisfiedRequest = null
        approved = null
        currentSnapshot = null
    }

    /** Returns a stable error when invalid; otherwise retains the exact immutable submission. */
    suspend fun accept(
        prompt: MdocConsentPrompt,
        reviewId: ProximityReviewId,
        submission: ProximitySubmission,
        reviewedStatus: Map<String, String>? = null,
    ): ProximityError? {
        val owned = try { submission.snapshot() } catch (_: IllegalArgumentException) {
            return staleError("The proximity submission is invalid")
        }
        val statusGuard = reviewedStatus?.let { wallet.credentialStatuses().reviewGuard(owned.documents.mapTo(mutableSetOf()) { it.credentialId }, it) }
        try { statusGuard.checkReviewedStatus() } catch (failure: ProximityException) {
            return failure.error.toWalletError().copy(recovery = ProximityRecovery.None)
        }
        return stateMutex.withLock {
            val snapshot = currentSnapshot
                ?: return@withLock staleError("The proximity review is no longer current")
            if (closed || snapshot.review.reviewId != reviewId || snapshot.exchange != prompt.exchange ||
                snapshot.bindingDigest != prompt.preview.submissionBindingDigest) {
                return@withLock staleError("The proximity action does not belong to the current review")
            }
            validateProximitySubmission(snapshot.review, owned)?.let { return@withLock it }
            if (approved != null) return@withLock staleError("The proximity review was already submitted")
            val selected = owned.documents.flatMap { choice ->
                val type = snapshot.review.documents.single { it.requestIndex == choice.requestIndex }.docType
                choice.disclosedElements.map { HistoryClaim(type, listOf(it.namespace, it.elementIdentifier)) }
            }
            updateHistory(prompt.exchange) {
                it.copy(facts = it.facts.copy(selected = selected.distinct()),
                    links = HistoryLinks().withCredentials(owned.documents.map { choice ->
                        snapshot.inventory.getValue(choice.credentialId).stored
                    }, wallet.history?.displayLocales))
            }
            approved = Approved(
                prompt.exchange, reviewId, owned, snapshot.applicationProfiles,
                choiceDigest(reviewId, owned, snapshot.applicationProfiles), statusGuard,
            )
            null
        }
    }
    suspend fun holderAuthorization(
        reviewId: ProximityReviewId,
    ): ProximityHolderAuthorization = stateMutex.withLock {
        val snapshot = requireNotNull(currentSnapshot) { "The proximity review snapshot is unavailable" }
        val retained = requireNotNull(approved) { "The submission has not been accepted" }
        require(!closed && retained.reviewId == reviewId && snapshot.review.reviewId == reviewId)
        ProximityHolderAuthorization(
            reviewId = reviewId,
            exchange = retained.exchange,
            requests = retained.submission.documents.map { selected ->
                val method = snapshot.review.documents
                    .single { it.requestIndex == selected.requestIndex }
                    .credentialOptions.single { it.credentialId == selected.credentialId }
                    .deviceAuthentication
                ProximityHolderAuthorizationRequest(
                    requestIndex = selected.requestIndex,
                    credentialId = selected.credentialId,
                    deviceAuthentication = method,
                )
            },
        )
    }
    override suspend fun resolve(
        context: MdocHolderRequestContext,
        preview: MdocRequestPreview,
    ): MdocResponseResolution {
        val retained = stateMutex.withLock {
            val value = requireNotNull(approved) { "No holder-approved proximity submission is available" }
            require(!closed && value.exchange == context.exchange)
            require(value.choiceDigest == choiceDigest(value.reviewId, value.submission, value.applicationProfiles))
            approved = null
            currentSnapshot = null
            value
        }
        val fresh = revalidate(context, preview)
        validateProximitySubmission(fresh.review, retained.submission)?.let { error ->
            throw ProximityException(EngineProximityError.Security(error.code, error.message))
        }
        stateMutex.withLock { check(!closed) { "The proximity processor is closed" } }
        retained.statusGuard.checkReviewedStatus()
        val response = buildResponse(context, fresh, retained.submission, retained.applicationProfiles)
        // A protected signature or key agreement can suspend while the holder authenticates.
        revalidate(context, preview)
        retained.statusGuard.checkReviewedStatus()
        stateMutex.withLock { check(!closed) { "The proximity processor is closed" } }
        val constructed = response.documents.orEmpty().flatMap { document ->
            val issuer = document.issuerSigned.namespaces.orEmpty().flatMap { (namespace, items) ->
                items.entries.map { HistoryClaim(document.docType, listOf(namespace, it.value.elementIdentifier)) }
            }
            val device = document.deviceSigned?.namespaces?.value?.entries.orEmpty().flatMap { (namespace, items) ->
                items.entries.map { HistoryClaim(document.docType, listOf(namespace, it.key)) }
            }
            issuer + device
        }.distinct()
        updateHistory(context.exchange) { it.copy(facts = it.facts.copy(
            outcome = HistoryOutcome.DeliveryUnconfirmed, reason = HistoryReason.DeliveryUnknown, constructed = constructed)) }
        return MdocResponseResolution.Send(
            exactResponse = ByteString(
                coseCompliantCbor.encodeToByteArray(DeviceResponse.serializer(), response)
            ),
            continuation = if (retained.submission.continueAfterResponse) {
                MdocSessionContinuation.CONTINUE
            } else {
                MdocSessionContinuation.TERMINATE
            },
            submissionBindingDigest = fresh.bindingDigest,
        )
    }

    private suspend fun revalidate(context: MdocHolderRequestContext, preview: MdocRequestPreview): Snapshot {
        val fresh = buildSnapshot(context)
        if (fresh.bindingDigest != preview.submissionBindingDigest) {
            throw ProximityException(EngineProximityError.Security(
                "changed_submission", "Credential, trust, status, or application-profile state changed after consent",
            ))
        }
        return fresh
    }

    private suspend fun PresentationReviewGuard?.checkReviewedStatus() {
        try {
            this?.check()
        } catch (changed: CredentialStatusReviewChangedException) {
            throw ProximityException(EngineProximityError.Policy(
                "credential_status_review_changed", "Credential status changed. Review the updated information before sharing.",
            ), changed)
        }
    }

    private data class Snapshot(
        val exchange: Int,
        val review: ProximityReview,
        val selection: MdocRequestSelection,
        val inventory: Map<String, InventoryDocument>,
        val applicationProfiles: List<ApplicationProfileSnapshot>,
        val bindingDigest: ByteString,
        val lowerPreview: MdocRequestPreview,
        val approvalScope: ProximityApprovalScope?,
    )
    private data class Approved(
        val exchange: Int,
        val reviewId: ProximityReviewId,
        val submission: ProximitySubmission,
        val applicationProfiles: List<ApplicationProfileSnapshot>,
        val choiceDigest: ByteString,
        val statusGuard: PresentationReviewGuard?,
    )
    private data class ReaderTrustKey(
        val scope: ProximityReaderAuthenticationScope,
        val authenticationIndex: Int,
    )
    private data class ResolvedAuthentication(
        val holderKey: ResolvedHolderKey,
        val method: ProximityDeviceAuthenticationMethod,
    )
    private val configuration = configuration.snapshot()
    private var closed = false

    private val readerVerifier = ReaderAuthenticationVerifier(
        trustEvaluator = ReaderTrustEvaluator(::evaluateReaderTrust),
        allowedAlgorithms = readerAuthenticationAlgorithms,
    )

    private val matcher = MdocRequestMatcher()

    private val responseBuilder = MdocResponseBuilder()

    private val stateMutex = Mutex()

    private val evaluatedReaderTrust = mutableMapOf<ReaderTrustKey, ProximityReaderTrustDecision>()

    private val readerFingerprints = mutableMapOf<ReaderTrustKey, String>()

    private var currentSnapshot: Snapshot? = null

    private var approved: Approved? = null

    private var unsatisfiedRequest: Pair<Int, ProximityUnsatisfiedRequest>? = null

    private suspend fun buildSnapshot(context: MdocHolderRequestContext): Snapshot {
        val request = context.request.value
        val requestedDocTypes = request.docRequests.map { it.itemsRequest.value.docType }.toSet()
        val credentials = try {
            wallet.streamAllCredentials().map { it.snapshotForProximity() }.toList()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: HolderKeyBindingException) {
            throw ProximityException(
                EngineProximityError.Policy(
                    "holder_key_unavailable",
                    "The credential-bound holder key is unavailable",
                ),
                failure,
            )
        }
        val relevant = credentials.mapNotNull { stored ->
            (stored.credential as? MdocsCredential)
                ?.takeIf { it.docType in requestedDocTypes }
                ?.let { stored to it }
        }
        val failures = mutableListOf<Throwable>()
        val inventory = relevant.mapNotNull { (stored, credential) ->
            try {
                validateInventoryDocument(stored, credential, context)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                failures += failure
                null
            }
        }
        val candidates = inventory.map { it.toCandidate() }
        val selection = when (val result = matcher.match(request, candidates)) {
            is MdocRequestMatchResult.Matched -> result.selection
            is MdocRequestMatchResult.Unsatisfied -> {
                failures.firstOrNull()?.let { failure ->
                    if (failure is ProximityException) throw failure
                    throw ProximityException(
                        EngineProximityError.Policy(
                            "credential_unavailable",
                            "A required credential cannot be used for this proximity presentation",
                        ),
                        failure,
                    )
                }
                throw ProximityException(EngineProximityError.Policy("request_unsatisfied", result.reason))
            }
        }
        evaluatedReaderTrust.clear()
        readerFingerprints.clear()
        val readerAuthentication = readerVerifier.verify(request, context.transcript.value)
        val selectedRequestIndices = selection.documents.map(SelectedDocument::requestIndex).toSet()
        enforceReaderPolicy(readerAuthentication, selectedRequestIndices)
        var eligible = selection.eligibleDocuments.filter { it.requestIndex in selectedRequestIndices }
        val readerDisplay = readerAuthentication.toPublicEntries()
        val selectedReaderDisplay = readerDisplay.filter { authentication ->
            when (val scope = authentication.scope) {
                ProximityReaderAuthenticationScope.WholeRequest -> true
                is ProximityReaderAuthenticationScope.Document -> scope.index in selectedRequestIndices
            }
        }
        val eligibleCredentialIds = eligible.map(SelectedDocument::credentialId).toSet()
        val profileSnapshots = evaluateApplicationProfiles(
            context,
            inventory.filter { it.stored.id in eligibleCredentialIds },
            readerDisplay,
        )
        profileSnapshots.forEach { profile ->
            selectedRequestIndices.forEach { requestIndex ->
                eligible = eligible.filterNot { it.requestIndex == requestIndex } +
                    eligible.filter {
                        it.requestIndex == requestIndex &&
                            it.credentialId in profile.public.compatibleCredentialIds
                    }
            }
        }
        selectedRequestIndices.forEach { index ->
            if (eligible.none { it.requestIndex == index }) {
                throw ProximityException(
                    EngineProximityError.Policy(
                        "application_profile_unsatisfied",
                        "The application profile excludes every credential for a requested document",
                    )
                )
            }
        }
        val filteredSelection = MdocRequestSelection(
            documents = selectedRequestIndices.sorted().map { requestIndex ->
                selection.documents.firstOrNull { selected ->
                    selected.requestIndex == requestIndex && selected in eligible
                } ?: eligible.filter { it.requestIndex == requestIndex }
                    .minBy(SelectedDocument::credentialId)
            },
            useCases = selection.useCases,
            eligibleDocuments = eligible,
        )
        val inventoryById = inventory.associateBy { it.stored.id }
        val documentReviews = selectedRequestIndices.sorted().map { requestIndex ->
            val docType = request.docRequests[requestIndex].itemsRequest.value.docType
            ProximityDocumentReview(
                requestIndex = requestIndex,
                docType = docType,
                credentialOptions = eligible.filter { it.requestIndex == requestIndex }
                    .sortedBy(SelectedDocument::credentialId)
                    .map { selected -> selected.toPublicOption(inventoryById.getValue(selected.credentialId)) },
                requiredElements = if (docType == "org.iso.18013.5.1.mDL" && request.docRequests[requestIndex].itemsRequest.value.namespaces[MDL_PORTRAIT.namespace]
                        ?.entries?.any { it.key == MDL_PORTRAIT.elementIdentifier } == true) {
                    setOf(ProximityElementReference(MDL_PORTRAIT.namespace, MDL_PORTRAIT.elementIdentifier))
                } else emptySet(),
            )
        }
        val useCases = selection.useCases.map { selected ->
            ProximityUseCase(
                index = selected.index,
                mandatory = selected.mandatory,
                documentRequestIndices = selected.documentSet,
                purposeHints = selected.purposeHints.map { (type, code) ->
                    ProximityPurposeHint(type, code)
                },
            )
        }
        val review = ProximityReview(
            reviewId = ProximityReviewId(Uuid.random().toString()),
            exchange = context.exchange,
            documents = documentReviews,
            readerAuthentication = selectedReaderDisplay,
            useCases = useCases,
            applicationAuthorizations = profileSnapshots.map(ApplicationProfileSnapshot::public),
        )
        val bindingDigest = snapshotDigest(context, inventory, eligible, review, profileSnapshots)
        val lowerPreview = MdocRequestPreview(
            documents = documentReviews.map { document ->
                PreviewDocument(
                    docType = document.docType,
                    credentialIds = document.credentialOptions.map { it.credentialId },
                    elements = document.credentialOptions.flatMap { it.requestedElements }
                        .distinctBy { it.namespace to it.elementIdentifier }
                        .map { PreviewElement(it.namespace, it.elementIdentifier, it.intentToRetain) },
                )
            },
            purposeHints = useCases.flatMap { it.purposeHints }.associate { it.type to it.code },
            readerAuthentication = readerAuthentication.toDisplaySafe().let { display ->
                DeviceRequestReaderAuthenticationDisplay(
                    wholeRequest = display.wholeRequest,
                    documents = display.documents.filter { entry ->
                        (entry.scope as ReaderAuthenticationScope.Document).index in selectedRequestIndices
                    },
                )
            },
            submissionBindingDigest = bindingDigest,
            applicationAuthorizations = profileSnapshots.map(ApplicationProfileSnapshot::lower),
        )
        return Snapshot(
            exchange = context.exchange,
            review = review,
            selection = filteredSelection,
            inventory = inventoryById,
            applicationProfiles = profileSnapshots,
            bindingDigest = bindingDigest,
            lowerPreview = lowerPreview,
            approvalScope = approvalScope(context, review, inventory),
        )
    }

    // Only the holder needs a display projection. Revalidation already binds the exact signed bytes.
    private fun Snapshot.withReviewValues(): Snapshot {
        val claims = selection.eligibleDocuments.groupBy(SelectedDocument::credentialId).mapValues { (id, options) ->
            val offered = options.flatMap { it.elements }.map { it.reference }.toSet()
            val namespaces = inventory.getValue(id).document.issuerSigned.namespaces.orEmpty()
            JsonObject(offered.groupBy(ElementReference::namespace).mapValues { (namespace, references) ->
                val items = namespaces.getValue(namespace).entries.associateBy { it.value.elementIdentifier }
                JsonObject(references.associate { field ->
                    val value = items.getValue(field.elementIdentifier).value.elementValue
                    field.elementIdentifier to requireNotNull(value.toReviewValueOrNull()) {
                        "An mdoc claim has conflicting JSON member names"
                    }
                })
            }).toString()
        }
        return copy(review = review.copy(issuerClaimsJson = claims))
    }

    private suspend fun validateInventoryDocument(
        stored: StoredCredential,
        credential: MdocsCredential,
        context: MdocHolderRequestContext,
    ): InventoryDocument {
        val document = credential.document
        require(document.docType == credential.docType) { "Stored mdoc document type is inconsistent" }
        val mso = credential.documentMso
        require(mso.docType == credential.docType) { "Stored mdoc MSO document type is inconsistent" }
        mso.validityInfo.precheck()
        mso.validityInfo.validate()
        val issuerAuthentication = verifyIssuerAuthentication(document)
        verifyMdocCertificateProfile(document)
        verifyIssuerSignedItemDigests(document, mso)
        val status = configuration.credentialStatusEvaluator.evaluate(
            ProximityCredentialStatusInput(
                credentialId = stored.id,
                docType = credential.docType,
                issuer = credential.issuer,
                validFrom = mso.validityInfo.validFrom,
                validUntil = mso.validityInfo.validUntil,
            )
        )
        require(status == ProximityCredentialStatus.Valid) {
            when (status) {
                ProximityCredentialStatus.Revoked -> "Stored mdoc credential is revoked"
                ProximityCredentialStatus.Indeterminate -> "Stored mdoc credential status is indeterminate"
                ProximityCredentialStatus.Valid -> error("unreachable")
            }
        }
        val authentication = try {
            resolveAuthentication(stored, context.readerEphemeralKey.value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            throw ProximityException(
                EngineProximityError.Policy(
                    "holder_key_unavailable",
                    "The credential-bound holder key is unavailable",
                ),
                failure,
            )
        }
        if (authentication == null) throw ProximityException(
            EngineProximityError.Policy(
                "holder_key_unavailable",
                "The credential-bound holder key cannot use an allowed authentication method",
            )
        )
        return InventoryDocument(
            stored = stored,
            credential = credential,
            document = MdocParser.parseToEdition2Document(requireNotNull(credential.signed)),
            holderKey = authentication.holderKey,
            deviceAuthentication = authentication.method,
            issuerAuthorityKeyIdentifiers = issuerAuthentication.certificateChain.mapNotNull {
                it.data.extensionAuthorityKeyIdentifier?.keyIdentifier
            }.distinct(),
        )
    }

    private suspend fun resolveAuthentication(
        stored: StoredCredential,
        readerEphemeralKey: CoseKey,
    ): ResolvedAuthentication? {
        return configuration.deviceAuthenticationPolicy.preferenceOrder.firstNotNullOfOrNull { method ->
            val requiredUsage = when (method) {
                ProximityDeviceAuthenticationMethod.Signature -> KeyUsage.SIGN
                ProximityDeviceAuthenticationMethod.Mac -> KeyUsage.KEY_AGREEMENT
            }
            val holderKey = try {
                wallet.resolveHolderKey(stored, setOf(requiredUsage))
            } catch (failure: HolderKeyBindingException) {
                if (failure.code == HolderKeyBindingErrorCode.KEY_USAGE_UNSUPPORTED) null else throw failure
            } ?: return@firstNotNullOfOrNull null
            val liveKey = holderKey.keyMaterial.requireCrypto2Key()
            val supported = when (method) {
                ProximityDeviceAuthenticationMethod.Signature -> runCatching {
                    liveKey.toCoseSigner(
                        liveKey.selectCoseSignatureAlgorithm(acceptedAlgorithms = null),
                    )
                }.isSuccess
                ProximityDeviceAuthenticationMethod.Mac ->
                    liveKey.supportsMdocDeviceMac(readerEphemeralKey)
            }
            if (supported) ResolvedAuthentication(holderKey, method) else null
        }
    }

    private fun InventoryDocument.toCandidate(): MdocCredentialCandidate = MdocCredentialCandidate(
        id = stored.id,
        docType = credential.docType,
        issuerAuthorityKeyIdentifiers = issuerAuthorityKeyIdentifiers,
        availableElements = document.issuerSigned.namespaces.orEmpty().flatMap { (namespace, values) ->
            values.entries.map { ElementReference(namespace, it.value.elementIdentifier) }
        },
        booleanElements = document.issuerSigned.namespaces.orEmpty().flatMap { (namespace, values) ->
            values.entries.mapNotNull { item ->
                (item.value.elementValue as? CborBoolean)?.value?.let { value ->
                    ElementReference(namespace, item.value.elementIdentifier) to value
                }
            }
        }.toMap(),
    )

    private suspend fun evaluateApplicationProfiles(
        context: MdocHolderRequestContext,
        inventory: List<InventoryDocument>,
        readerAuthentication: List<ProximityReaderAuthentication>,
    ): List<ApplicationProfileSnapshot> {
        if (configuration.applicationProfiles.profiles.isEmpty()) return emptyList()
        val input = ProximityApplicationProfileInput(
            deviceRequestBase64Url = context.request.encodedCopy().toBase64Url(),
            credentials = inventory.map {
                ProximityApplicationCredential(
                    credentialId = it.stored.id,
                    docType = it.credential.docType,
                    label = it.stored.label,
                )
            },
            requestedDocuments = context.request.value.docRequests.mapIndexed { index, request ->
                val items = request.itemsRequest.value
                ProximityApplicationDocumentRequest(
                    requestIndex = index,
                    docType = items.docType,
                    requestedElements = items.namespaces.flatMap { (namespace, elements) ->
                        elements.entries.map { element ->
                            ProximityRequestedElement(
                                namespace = namespace,
                                elementIdentifier = element.key,
                                intentToRetain = element.value,
                            )
                        }
                    },
                )
            },
            readerAuthentication = readerAuthentication,
        )
        val recognized = configuration.applicationProfiles.profiles.mapNotNull { profile ->
            val result = try {
                profile.evaluate(input.snapshot())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                throw ProximityException(
                    EngineProximityError.Policy(
                        "application_profile_failed",
                        "The application profile could not evaluate this request",
                    ),
                    failure,
                )
            }
            when (result) {
                ProximityApplicationProfileResult.NotRecognized -> null
                is ProximityApplicationProfileResult.Rejected -> throw ProximityException(
                    EngineProximityError.Policy("application_profile_rejected", result.reason)
                )
                is ProximityApplicationProfileResult.Recognized -> {
                    if (result.authorization.profileId != profile.id) throw ProximityException(
                        EngineProximityError.Policy(
                            "application_profile_invalid",
                            "The application profile returned an inconsistent identifier",
                        )
                    )
                    result.authorization.snapshot()
                }
            }
        }
        if (recognized.size > 1) throw ProximityException(
            EngineProximityError.Policy(
                "application_profile_ambiguous",
                "More than one application profile recognized the same request",
            )
        )
        val inventoryById = inventory.associateBy { it.stored.id }
        return try {
            recognized.map { authorization ->
                require(authorization.compatibleCredentialIds.all(inventoryById::containsKey)) {
                    "Application profile selected a credential outside the eligible inventory"
                }
                val digest = authorization.resultBindingDigestBase64Url.fromBase64Url()
                val decoded = authorization.deviceSignedElements.map { element ->
                    val inventoryDocument = inventoryById.getValue(element.credentialId)
                    requireDeviceElementAuthorized(inventoryDocument, element)
                    val bytes = element.valueCborBase64Url.fromBase64Url()
                    require(bytes.isNotEmpty() && bytes.size <= configuration.maximumMessageBytes)
                    element to coseCompliantCbor.decodeFromByteArray(CborElement.serializer(), bytes)
                }
                ApplicationProfileSnapshot(
                    public = authorization,
                    lower = MdocApplicationAuthorization(
                        profileId = authorization.profileId,
                        displayTitle = authorization.displayTitle,
                        details = authorization.details.map {
                            MdocApplicationAuthorizationDetail(it.id, it.label, it.value)
                        },
                        resultBindingDigest = ByteString(digest),
                    ),
                    decodedDeviceElements = decoded,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            throw ProximityException(
                EngineProximityError.Policy(
                    "application_profile_invalid",
                    "The application profile returned invalid authorization data",
                ),
                failure,
            )
        }
    }

    private fun requireDeviceElementAuthorized(
        inventory: InventoryDocument,
        element: ProximityDeviceSignedElement,
    ) {
        val authorization = inventory.credential.documentMso.deviceKeyInfo.keyAuthorizations
            ?: throw IllegalArgumentException("Application profile requires device-signed data without MSO KeyAuthorizations")
        val namespaceAuthorized = element.namespace in authorization.namespaces.orEmpty()
        val elementAuthorized = element.elementIdentifier in authorization.dataElements
            ?.get(element.namespace).orEmpty()
        require(namespaceAuthorized || elementAuthorized) {
            "Application profile device-signed element is not authorized by the credential MSO"
        }
    }

    private suspend fun evaluateReaderTrust(evidence: ReaderAuthenticationEvidence): ReaderTrustDecision {
        val publicEvidence = evidence.toPublic()
        val key = ReaderTrustKey(publicEvidence.scope, publicEvidence.authenticationIndex)
        val leaf = evidence.certificateChainDer.first()
        readerFingerprints[key] = SHA256().digest(leaf.toByteArray()).joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }
        val decision = configuration.readerTrustEvaluator.evaluate(publicEvidence)
        evaluatedReaderTrust[key] = decision
        return ReaderTrustDecision(
            state = decision.state.toEngine(),
            reason = decision.reason,
            displayName = decision.displayName,
        )
    }

    private fun enforceReaderPolicy(
        authentication: DeviceRequestReaderAuthentication,
        selectedRequestIndices: Set<Int>,
    ) {
        val all = authentication.documents + authentication.wholeRequest
        val display = authentication.toDisplaySafe()
        val displayAll = display.documents + display.wholeRequest
        if (displayAll.any {
                it.validity == ReaderAuthenticationDisplayValidity.MALFORMED ||
                    it.validity == ReaderAuthenticationDisplayValidity.INVALID
            }
        ) {
            throw ProximityException(
                EngineProximityError.Security(
                    "invalid_reader_authentication",
                    "Reader authentication is malformed or cryptographically invalid",
                )
            )
        }
        if (all.any { (it as? ReaderAuthenticationResult.Valid)?.trust?.state == ReaderTrustState.REVOKED }) {
            throw ProximityException(
                EngineProximityError.Policy("reader_revoked", "The authenticated reader is revoked")
            )
        }
        if (configuration.readerPolicy == ProximityReaderPolicy.RequireTrusted) {
            val trustedWholeRequest = authentication.wholeRequest.any { (it as? ReaderAuthenticationResult.Valid)?.trust?.state == ReaderTrustState.TRUSTED }
            val selectedDocuments = selectedRequestIndices.map(authentication.documents::get)
            val everyDocumentTrusted = selectedDocuments.isNotEmpty() &&
                selectedDocuments.all { (it as? ReaderAuthenticationResult.Valid)?.trust?.state == ReaderTrustState.TRUSTED }
            if (!trustedWholeRequest && !everyDocumentTrusted) {
                throw ProximityException(
                    EngineProximityError.Policy(
                        "trusted_reader_required",
                        "The selected profile requires an authenticated and trusted reader",
                    )
                )
            }
        }
    }

    private suspend fun buildResponse(
        context: MdocHolderRequestContext,
        snapshot: Snapshot,
        submission: ProximitySubmission,
        applicationProfiles: List<ApplicationProfileSnapshot>,
    ): DeviceResponse {
        val presentations = mutableListOf<Pair<Int, MdocDocumentPresentation>>()
        submission.documents.forEach { submitted ->
            val choice = snapshot.selection.eligibleDocuments.single {
                it.requestIndex == submitted.requestIndex && it.credentialId == submitted.credentialId
            }
            val inventory = snapshot.inventory.getValue(submitted.credentialId)
            val offered = choice.elements.map { it.reference }.toSet()
            val disclosed = submitted.disclosedElements.map {
                ElementReference(it.namespace, it.elementIdentifier)
            }.toSet()
            require(disclosed.all { it in offered }) { "Submission selected an element outside the current review" }
            val deviceNamespaces = applicationProfiles
                .flatMap(ApplicationProfileSnapshot::decodedDeviceElements)
                .filter { (element, _) -> element.credentialId == submitted.credentialId }
                .groupBy { (element, _) -> element.namespace }
                .mapValues { (_, elements) ->
                    DeviceSignedItemList(
                        elements.map { (element, value) -> DeviceSignedItem(element.elementIdentifier, value) }
                    )
                }
                .let(::DeviceNameSpaces)
            // The shared builder preserves caller-supplied extensions. Only the reviewed items and
            // their inseparable issuer proof belong in a new wallet response.
            val issuer = inventory.document.issuerSigned
            presentations += submitted.requestIndex to MdocDocumentPresentation(
                source = Document(inventory.document.docType, IssuerSigned.fromIssuerSignedLists(
                    issuer.namespaces.orEmpty(), issuer.issuerAuth,
                )),
                holderKey = inventory.holderKey.keyMaterial.requireCrypto2Key(),
                selectedIssuerElements = disclosed,
                deviceNameSpaces = deviceNamespaces,
                authentication = when (inventory.deviceAuthentication) {
                    ProximityDeviceAuthenticationMethod.Signature ->
                        MdocAuthenticationMethod.Signature()
                    ProximityDeviceAuthenticationMethod.Mac ->
                        MdocAuthenticationMethod.Mac(context.readerEphemeralKey.value)
                },
            )
        }
        val ordinary = mutableListOf<MdocDocumentPresentation>()
        val encrypted = mutableListOf<EncryptedDocuments>()
        presentations.forEach { (requestIndex, presentation) ->
            val encryption = context.request.value.docRequests[requestIndex].itemsRequest.value
                .requestInfo?.docResponseEncryption
            if (encryption == null) ordinary += presentation
            else encrypted += responseBuilder.buildEncryptedDocuments(
                docRequestId = requestIndex.toUInt(),
                presentations = listOf(presentation),
                transcript = context.transcript.value,
                encryptionParameters = encryption,
            )
        }
        return responseBuilder.buildResponse(
            presentations = ordinary,
            transcript = context.transcript.value,
            encryptedDocuments = encrypted,
        )
    }

    private fun SelectedDocument.toPublicOption(
        inventory: InventoryDocument,
    ): ProximityCredentialOption = ProximityCredentialOption(
        credentialId = credentialId,
        label = inventory.stored.label,
        issuer = inventory.credential.issuer,
        validUntil = inventory.credential.documentMso.validityInfo.validUntil,
        deviceAuthentication = inventory.deviceAuthentication,
        requestedElements = elements.sortedWith(
            compareBy({ it.reference.namespace }, { it.reference.elementIdentifier })
        ).map { element ->
            ProximityRequestedElement(
                namespace = element.reference.namespace,
                elementIdentifier = element.reference.elementIdentifier,
                intentToRetain = element.intentToRetain,
                satisfiesRequestedElements = element.satisfiesAlternativesFor.map {
                    ProximityElementReference(it.namespace, it.elementIdentifier)
                },
            )
        },
    )

    private fun DeviceRequestReaderAuthentication.toPublicEntries():
        List<ProximityReaderAuthentication> {
        val display = toDisplaySafe()
        val indices = readerFingerprints.values.distinct().withIndex().associate { it.value to it.index }
        return (display.documents + display.wholeRequest).map { it.toPublic(indices) }
    }

    private fun ReaderAuthenticationDisplayEntry.toPublic(indices: Map<String, Int>): ProximityReaderAuthentication {
        val key = ReaderTrustKey(scope.toPublic(), authenticationIndex)
        val decision = evaluatedReaderTrust[key]
        return ProximityReaderAuthentication(
            scope = scope.toPublic(),
            authenticationIndex = authenticationIndex,
            readerIndex = readerFingerprints[key]?.let(indices::getValue),
            outcome = when (validity) {
                ReaderAuthenticationDisplayValidity.ABSENT -> ProximityReaderAuthenticationOutcome.Absent
                ReaderAuthenticationDisplayValidity.MALFORMED ->
                    ProximityReaderAuthenticationOutcome.Malformed(reason ?: "Malformed reader authentication")
                ReaderAuthenticationDisplayValidity.INVALID ->
                    ProximityReaderAuthenticationOutcome.Invalid(reason ?: "Invalid reader authentication")
                ReaderAuthenticationDisplayValidity.VALID -> ProximityReaderAuthenticationOutcome.Valid(
                    // The shared verifier records a thrown evaluator exception as untrusted. Without
                    // the app's required policy facts, the mobile session cannot offer this review.
                    decision ?: throw ProximityException(
                        EngineProximityError.Policy("reader_trust_unavailable", "Reader trust evaluation is unavailable")
                    ),
                )
            },
        )
    }

    private fun approvalScope(
        context: MdocHolderRequestContext,
        review: ProximityReview,
        inventory: List<InventoryDocument>,
    ): ProximityApprovalScope? {
        if (review.trustedReaderName == null) return null
        val authenticated = review.readerAuthentication.filter { it.validity == ProximityReaderAuthenticationValidity.Valid }
        val fingerprints = authenticated.map {
            readerFingerprints[ReaderTrustKey(it.scope, it.authenticationIndex)] ?: return null
        }.distinct()
        // Multi-reader requests need their own recipient-selection UX; never merge identities into one approval.
        val fingerprint = fingerprints.singleOrNull() ?: return null
        val request = context.request.value
        val unsigned = request.copy(
            version = if (request.deviceRequestInfo != null) DeviceRequest.VERSION_WITH_SIGNING else DeviceRequest.VERSION,
            docRequests = request.docRequests.map { it.copy(readerAuth = null) },
            readerAuthAll = null,
        )
        // Preserve every requested field and extension. Only session-bound authentication signatures are removed.
        val scopeBytes = lengthPrefixed(request.version.encodeToByteArray()) +
            coseCompliantCbor.encodeToByteArray(DeviceRequest.serializer(), unsigned)
        return ProximityApprovalScope(
            profile = configuration.profile,
            readerCertificateSha256 = fingerprint,
            requestDigest = ByteString(SHA256().digest(scopeBytes)),
            credentials = inventory.associate { item ->
                item.stored.id to ByteString(SHA256().digest(
                    lengthPrefixed(requireNotNull(item.credential.signed).encodeToByteArray()) +
                        lengthPrefixed(item.stored.label.orEmpty().encodeToByteArray()) +
                        lengthPrefixed(item.holderKey.binding.keyReference.encodeToByteArray()) +
                        lengthPrefixed(item.deviceAuthentication.name.encodeToByteArray()),
                ))
            },
            applicationAuthorizations = review.applicationAuthorizations.map { it.snapshot() },
        )
    }

}

private val MDL_PORTRAIT = ElementReference("org.iso.18013.5.1", "portrait")

internal fun ReaderAuthenticationEvidence.toPublic(): ProximityReaderEvidence = ProximityReaderEvidence(
    scope = scope.toPublic(),
    authenticationIndex = authenticationIndex,
    certificateChainDerBase64Url = certificateChainDer.map { it.toByteArray().toBase64Url() },
)

private fun ReaderAuthenticationScope.toPublic(): ProximityReaderAuthenticationScope = when (this) {
    is ReaderAuthenticationScope.Document -> ProximityReaderAuthenticationScope.Document(index)
    ReaderAuthenticationScope.WholeRequest -> ProximityReaderAuthenticationScope.WholeRequest
}

internal fun ProximityReaderTrustState.toEngine(): ReaderTrustState = when (this) {
    ProximityReaderTrustState.NotEvaluated ->
        throw IllegalArgumentException("A reader trust evaluator must return an evaluated decision")
    ProximityReaderTrustState.ValidButUntrusted -> ReaderTrustState.VALID_BUT_UNTRUSTED
    ProximityReaderTrustState.Revoked -> ReaderTrustState.REVOKED
    ProximityReaderTrustState.Trusted -> ReaderTrustState.TRUSTED
}

private fun ByteArray.toBase64Url(): String =
    Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(this)

private fun staleError(message: String): ProximityError = ProximityError(
    category = ProximityErrorCategory.StaleSubmission,
    code = "stale_submission",
    message = message,
    recovery = ProximityRecovery.None,
)

/** Reparse the authoritative signed string into a private mdoc graph; never re-encode signed DTOs. */
private fun StoredCredential.snapshotForProximity(): StoredCredential {
    val mdoc = credential as? MdocsCredential ?: return this
    return StoredCredential(
        id = id,
        credential = MdocsCredential(
            credentialData = JsonObject(emptyMap()),
            signed = mdoc.signed,
            docType = mdoc.docType,
            issuer = mdoc.issuer,
            subject = mdoc.subject,
        ),
        label = label,
        addedAt = addedAt,
        holderKeyBinding = holderKeyBinding,
    )
}
