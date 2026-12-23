package id.walt.issuer2.service

import id.walt.errors.ClientStateConflictException
import id.walt.issuer2.domain.IssuanceSession
import id.walt.issuer2.domain.IssuanceSessionFailure
import id.walt.issuer2.domain.IssuanceSessionStatus
import id.walt.issuer2.domain.CredentialStatusIssuanceState
import id.walt.issuer2.domain.ExternalLoginVisit
import id.walt.issuer2.domain.CredentialStatusIssuanceOperation
import id.walt.issuer2.repository.CredentialStatusOperationException
import id.walt.issuer2.repository.IssuanceSessionRepository
import id.walt.openid4vci.deferred.DeferredIssuanceStore
import id.walt.openid4vci.deferred.DeferredSessionSnapshot
import id.walt.openid4vci.deferred.DeferredIssuanceState
import id.walt.openid4vci.deferred.DeferredStatus
import id.walt.openid4vci.offers.CredentialOffer
import id.walt.openid4vci.requests.authorization.DefaultAuthorizationRequest
import id.walt.openid4vci.requests.notification.IssuedCredentialNotificationChange
import id.walt.issuer2.models.DeferredOfferCompletion
import id.walt.openid4vci.deferred.DeferredDecisionException
import id.walt.openid4vci.deferred.DeferredProtocolException
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock
import io.ktor.server.plugins.NotFoundException
import id.walt.openid4vci.responses.credential.CredentialResponse
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class IssuanceSessionService(
    private val repository: IssuanceSessionRepository,
    private val now: () -> Instant = { Clock.System.now() },
) {
    val deferredStore: DeferredIssuanceStore = object : DeferredIssuanceStore {
        override suspend fun get(id: String): DeferredSessionSnapshot? =
            repository.get(id)?.let { DeferredSessionSnapshot(it.sessionId, it.expiresAt, it.deferredState) }

        override suspend fun compareAndSet(
            expected: DeferredSessionSnapshot,
            replacement: DeferredIssuanceState,
        ): Boolean {
            val current = repository.get(expected.id) ?: return false
            if (current.deferredState != expected.state) return false
            // Approval can change the expected holder key after the HTTP request verified its proofs.
            val existing = current.deferredState?.transactions.orEmpty()
            if (replacement.transactions.size > existing.size) {
                for ((id, transaction) in replacement.transactions) {
                    if (id in existing) continue
                    val accepted = transaction.accepted
                    val request = current.issuanceRequests.single { it.credentialIdentifier == accepted.credentialIdentifier }
                    validateExpectedCredentialProofKeys(accepted.bindings.map { it.publicJwk }, request)?.let {
                        throw DeferredProtocolException(it)
                    }
                }
            }
            val denied = replacement.status == DeferredStatus.DENIED
            return repository.compareAndSet(current, current.copy(
                deferredState = replacement, deferredStatus = replacement.status,
                expiresAt = replacement.deadline ?: current.expiresAt,
                status = if (denied) IssuanceSessionStatus.UNSUCCESSFUL else current.status,
                isClosed = if (denied) true else current.isClosed,
                statusReason = if (denied) "Credential issuance denied" else current.statusReason,
            ))
        }
    }

    suspend fun complete(
        id: String,
        completion: DeferredOfferCompletion,
        prepare: suspend (IssuanceSession) -> IssuanceSession,
    ) {
        while (true) {
            val current = repository.get(id) ?: throw DeferredDecisionException(404, "Offer is unknown or expired")
            val state = current.deferredState
            val deadline = state?.deadline ?: current.expiresAt
            if (deadline <= now()) throw DeferredDecisionException(404, "Offer is unknown or expired")
            if (state == null) throw DeferredDecisionException(409, "Offer does not use deferred issuance")
            if (state.status == DeferredStatus.READY && current.deferredCompletion == completion) return
            if (state.status != DeferredStatus.PENDING) throw DeferredDecisionException(409, "Offer already has a different decision")

            val approved = prepare(current).copy(
                deferredCompletion = completion, deferredStatus = DeferredStatus.READY,
                deferredState = state.copy(status = DeferredStatus.READY, version = state.version + 1),
            )
            if (deadline <= now()) continue
            if (repository.compareAndSet(current, approved)) return
        }
    }

    /** Persist newly issued results while preserving concurrent transaction checkpoints and wallet reports. */
    suspend fun saveDeferredProgress(session: IssuanceSession): IssuanceSession {
        while (true) {
            val current = getSession(session.sessionId)
            val results = current.issuanceResults + session.issuanceResults
            val selected = current.authorizedCredentialIdentifiers ?: session.authorizedCredentialIdentifiers
            val complete = !selected.isNullOrEmpty() && selected.all { it in results }
            val denied = current.deferredStatus == DeferredStatus.DENIED
            val updated = current.copy(
                issuanceResults = results, authorizedCredentialIdentifiers = selected,
                status = if (denied) IssuanceSessionStatus.UNSUCCESSFUL else if (complete) IssuanceSessionStatus.SUCCESSFUL else session.status,
                statusReason = if (denied) current.statusReason else session.statusReason,
                isClosed = denied || session.isClosed,
            )
            if (repository.compareAndSet(current, updated)) return updated
        }
    }

    internal suspend fun getOrCreateProfileSession(
        sessionId: String,
        create: () -> IssuanceSession,
    ): IssuanceSession {
        repository.get(sessionId)?.let { return it }
        repository.insertProfileSession(create())
        return requireNotNull(repository.get(sessionId)) { "Profile issuance session is no longer available" }
    }

    suspend fun createSession(session: IssuanceSession): IssuanceSession = repository.save(session)

    internal suspend fun publishInvitedOffer(
        invitation: IssuanceSession,
        offer: CredentialOffer,
        expiresAt: Instant,
    ): Boolean {
        require(invitation.preAuthorizedInvitationId != null && invitation.credentialOffer == null)
        return repository.compareAndSet(invitation, invitation.copy(
            credentialOffer = offer,
            invitedCodeExpiresAt = minOf(invitation.expiresAt, expiresAt),
        ))
    }

    internal suspend fun trySaveWalletNotification(
        current: IssuanceSession,
        change: IssuedCredentialNotificationChange,
    ): IssuanceSession? {
        val result = requireNotNull(current.issuanceResults[change.credentialIdentifier])
        val updatedResult = result.copy(
            walletNotification = requireNotNull(result.walletNotification).copy(
                event = change.event,
                eventDescription = change.eventDescription,
            ),
        )
        val updated = current.copy(
            issuanceResults = current.issuanceResults + (change.credentialIdentifier to updatedResult),
        )
        return if (repository.compareAndSet(current, updated)) updated else null
    }

    suspend fun saveSession(session: IssuanceSession, mappedIdTokenClaims: Boolean = false): IssuanceSession {
        while (true) {
            currentCoroutineContext().ensureActive()
            val current = getSession(session.sessionId)
            if (current.issuanceClaimId != null) throw ClientStateConflictException("Issuance session is being processed")
            val state = current.deferredState
            val denied = state?.status == DeferredStatus.DENIED
            val patches = current.deferredCompletion?.resolve(current.issuanceRequests).orEmpty()
            val incoming = session.issuanceRequests.associateBy { it.credentialIdentifier }
            val requests = if (current.deferredCompletion == null) session.issuanceRequests else current.issuanceRequests.map { saved ->
                val update = incoming.getValue(saved.credentialIdentifier)
                val approvedData = patches[saved.credentialIdentifier]?.get("credentialData") as? JsonObject
                saved.copy(
                    credentialData = if (mappedIdTokenClaims) update.credentialData.mergeCredentialDataOverride(approvedData) else saved.credentialData,
                    expectedCredentialProofKeyJwks = saved.expectedCredentialProofKeyJwks ?: update.expectedCredentialProofKeyJwks,
                )
            }
            val replacement = session.copy(
                issuanceRequests = requests, deferredCompletion = current.deferredCompletion,
                notifications = if (current.deferredCompletion == null) session.notifications else current.notifications,
                deferredState = state, deferredStatus = state?.status ?: session.deferredStatus,
                expiresAt = if (state == null && !current.requiresCredentialStatusLease) session.expiresAt else current.expiresAt,
                credentialStatusIssuance = current.credentialStatusIssuance,
                issuanceResults = session.issuanceResults + current.issuanceResults,
                authorizedCredentialIdentifiers = current.authorizedCredentialIdentifiers ?: session.authorizedCredentialIdentifiers,
                status = if (denied) IssuanceSessionStatus.UNSUCCESSFUL else session.status,
                isClosed = denied || session.isClosed,
                issuanceClaimId = null,
            )
            if (repository.compareAndSet(current, replacement)) return replacement
        }
    }

    internal suspend fun establishIssuanceSelection(sessionId: String, identifiers: List<String>): IssuanceSession {
        while (true) {
            currentCoroutineContext().ensureActive()
            val current = getSession(sessionId)
            current.authorizedCredentialIdentifiers?.let { selected ->
                require(identifiers.all { it in selected }) { "Token exceeds the established issuance selection" }
                return current
            }
            if (current.issuanceClaimId != null) throw ClientStateConflictException("Issuance session is being processed")
            val selected = current.issuanceRequests.map { it.credentialIdentifier }.filter { it in identifiers }
            require(identifiers.all { it in selected }) { "Token exceeds the established issuance selection" }
            val deadline = current.invitedCodeExpiresAt ?: current.expiresAt
            if (current.invitedCodeExpiresAt != null) check(deadline > now()) { "Invitation code has expired" }
            val replacement = current.copy(authorizedCredentialIdentifiers = selected, expiresAt = deadline)
            if (repository.compareAndSet(current, replacement)) return replacement
        }
    }

    suspend fun getSession(sessionId: String): IssuanceSession =
        repository.get(sessionId) ?: throw NotFoundException("Issuance session not found: $sessionId")

    suspend fun getSessionOrNull(sessionId: String): IssuanceSession? = repository.get(sessionId)

    suspend fun removeSession(sessionId: String) = repository.remove(sessionId)

    internal suspend fun claimSession(sessionId: String): IssuanceSession? {
        val claimId = UUID.randomUUID().toString()
        while (true) {
            currentCoroutineContext().ensureActive()
            val current = repository.get(sessionId) ?: return null
            if (current.issuanceClaimId != null || current.isClosed) return null
            val claimed = current.copy(issuanceClaimId = claimId)
            if (repository.compareAndSet(current, claimed)) return claimed
        }
    }

    /** [session] contains only newly issued results. Concurrent wallet reports remain in the live record. */
    internal suspend fun finishClaimedSession(session: IssuanceSession): IssuanceSession {
        val claimId = requireNotNull(session.issuanceClaimId)
        while (true) {
            val current = getSession(session.sessionId)
            if (current.issuanceClaimId != claimId) throw ClientStateConflictException("Issuance session claim has changed")
            val replacement = session.copy(
                issuanceResults = current.issuanceResults + session.issuanceResults,
                issuanceClaimId = null,
            )
            if (repository.compareAndSet(current, replacement)) return replacement
        }
    }

    /** A persistent claim retains the session and key sidecar if the issuing process dies. */
    suspend fun claimCredentialStatusSession(sessionId: String): IssuanceSession? {
        while (true) {
            val current = repository.get(sessionId) ?: return null
            if (current.isClosed || current.expiresAt <= now()) return null
            val state = current.credentialStatusIssuance ?: CredentialStatusIssuanceState()
            if (state.leaseId != null && state.leaseExpiresAt?.let { it > now() } == true) return null
            val replacement = current.copy(credentialStatusIssuance = state.copy(
                leaseId = UUID.randomUUID().toString(), leaseExpiresAt = now() + 5.minutes,
            ))
            if (repository.compareAndSet(current, replacement)) return replacement
        }
    }

    suspend fun prepareCredentialStatusOperation(
        claim: IssuanceSession,
        credentialIdentifier: String,
        holderKeys: List<String>,
    ): CredentialStatusIssuanceOperation {
        val saved = updateCredentialStatusClaim(claim) { current ->
            val state = requireNotNull(current.credentialStatusIssuance)
            val operation = state.operations[credentialIdentifier]
                ?: CredentialStatusIssuanceOperation(UUID.randomUUID().toString(), holderKeys)
            if (operation.holderKeys != holderKeys) {
                throw CredentialStatusOperationException("Credential request conflicts with its pending status operation")
            }
            current.copy(credentialStatusIssuance = state.copy(
                operations = state.operations + (credentialIdentifier to operation),
            ))
        }
        return saved.credentialStatusIssuance!!.operations.getValue(credentialIdentifier)
    }

    suspend fun checkpointCredentialStatusResponse(
        claim: IssuanceSession,
        credentialIdentifier: String,
        operationId: String,
        response: CredentialResponse,
    ) {
        updateCredentialStatusClaim(claim) { current ->
            val state = requireNotNull(current.credentialStatusIssuance)
            val operation = state.operations.getValue(credentialIdentifier)
            check(operation.id == operationId) { "Credential status operation changed" }
            current.copy(credentialStatusIssuance = state.copy(
                operations = state.operations + (credentialIdentifier to operation.copy(response = response)),
            ))
        }
    }

    suspend fun discardUnreservedCredentialStatusOperation(claim: IssuanceSession, credentialIdentifier: String) {
        updateCredentialStatusClaim(claim) { current ->
            val state = requireNotNull(current.credentialStatusIssuance)
            current.copy(credentialStatusIssuance = state.copy(operations = state.operations - credentialIdentifier))
        }
    }

    suspend fun releaseCredentialStatusSession(
        claim: IssuanceSession,
        update: (IssuanceSession) -> IssuanceSession = { it },
    ): IssuanceSession = updateCredentialStatusClaim(claim, release = true, transform = update)

    suspend fun finishCredentialStatusSession(
        claim: IssuanceSession,
        credentialIdentifier: String,
        recordIssuance: (IssuanceSession) -> IssuanceSession,
    ): IssuanceSession = updateCredentialStatusClaim(claim, release = true) { current ->
        val state = requireNotNull(current.credentialStatusIssuance)
        recordIssuance(current).copy(
            credentialStatusIssuance = state.copy(operations = state.operations - credentialIdentifier),
        )
    }

    private suspend fun updateCredentialStatusClaim(
        claim: IssuanceSession,
        release: Boolean = false,
        transform: (IssuanceSession) -> IssuanceSession,
    ): IssuanceSession {
        val claimId = requireNotNull(claim.credentialStatusIssuance?.leaseId)
        while (true) {
            val current = repository.get(claim.sessionId)
                ?: throw CredentialStatusOperationException("Credential status processing session expired")
            val state = current.credentialStatusIssuance
            if (state?.leaseId != claimId || state.leaseExpiresAt?.let { it <= now() } != false ||
                current.expiresAt <= now() || current.isClosed) {
                throw CredentialStatusOperationException("Credential status processing lease was lost")
            }
            val replacement = transform(current).let { transformed ->
                transformed.copy(credentialStatusIssuance = requireNotNull(transformed.credentialStatusIssuance).copy(
                    leaseId = if (release) null else claimId,
                    leaseExpiresAt = if (release) null else now() + 5.minutes,
                ))
            }
            if (repository.compareAndSet(current, replacement)) return replacement
        }
    }

    suspend fun listSessions(): List<IssuanceSession> = repository.list()

    suspend fun findByExternalAuthorizationState(state: String): IssuanceSession? =
        repository.list().firstOrNull { session ->
            if (session.authorizationRequest?.pushedRequestId == null) session.externalAuthorizationState == state
            else session.externalLoginVisits.values.any { it.state == state }
        }

    internal suspend fun prepareExternalLogin(
        session: IssuanceSession, request: DefaultAuthorizationRequest, visitId: String?, expiresAt: Instant?,
    ): Boolean {
        if (session.issuanceClaimId != null) return false
        if (visitId == null) {
            return repository.compareAndSet(session, session.copy(
                authorizationRequest = request, externalAuthorizationState = null, externalLoginStarted = false,
                externalLoginVisits = emptyMap(),
            ))
        }
        val visit = ExternalLoginVisit(requireNotNull(expiresAt))
        return updateLogin(session) { current ->
            val sameRequest = current.authorizationRequest?.pushedRequestId == request.pushedRequestId
            // Retry an overlapping visit only while that same login is still pending.
            if (current.issuanceClaimId != null || (current != session && (!sameRequest || current.externalLoginVisits.isEmpty()))) {
                return@updateLogin null
            }
            val visits = if (sameRequest) current.externalLoginVisits.filterValues { it.expiresAt > now() } else emptyMap()
            current.copy(
                authorizationRequest = request, externalLoginStarted = sameRequest && current.externalLoginStarted,
                externalAuthorizationState = null,
                externalLoginVisits = visits + (visitId to visit),
            )
        } != null
    }

    internal suspend fun startExternalLogin(session: IssuanceSession, state: String, visitId: String?): Boolean {
        if (visitId == null) return !session.externalLoginStarted && session.externalAuthorizationState == null &&
            repository.compareAndSet(session, session.copy(externalAuthorizationState = state, externalLoginStarted = true))
        return updateLogin(session) { current ->
            val visit = current.externalLoginVisits[visitId] ?: return@updateLogin null
            if (visit.state != null || visit.expiresAt <= now()) return@updateLogin null
            current.copy(externalLoginVisits = current.externalLoginVisits + (visitId to visit.copy(state = state)))
        } != null
    }

    internal suspend fun consumeExternalAuthorizationState(session: IssuanceSession, state: String): IssuanceSession? =
        updateLogin(session) { current ->
            val deadline = current.externalLoginVisits.values.firstOrNull { it.state == state }?.expiresAt
            if (deadline != null && deadline <= now()) null else current.withoutLoginState(state)
        }

    internal suspend fun restoreExternalAuthorizationState(session: IssuanceSession, state: String) {
        val claimed = session.withoutLoginState(state) ?: return
        if (repository.compareAndSet(claimed, session)) return

        val visit = session.externalLoginVisits.entries.firstOrNull { it.value.state == state } ?: return
        val latest = repository.get(session.sessionId) ?: return
        updateLogin(latest) { current ->
            if (current.authorizationRequest?.id != session.authorizationRequest?.id ||
                current.externalLoginVisits.isEmpty() || visit.key in current.externalLoginVisits || visit.value.expiresAt <= now()
            ) return@updateLogin null
            current.copy(externalLoginVisits = current.externalLoginVisits + (visit.key to visit.value))
        }
    }

    internal suspend fun clearExternalLoginVisits(sessionId: String, requestId: String) {
        val session = repository.get(sessionId) ?: return
        updateLogin(session) { current ->
            if (current.authorizationRequest?.id != requestId) return@updateLogin null
            current.copy(externalAuthorizationState = null, externalLoginStarted = true, externalLoginVisits = emptyMap())
        }
    }

    private fun IssuanceSession.withoutLoginState(state: String): IssuanceSession? {
        val visitId = externalLoginVisits.entries.firstOrNull { it.value.state == state }?.key
        if (visitId == null && (authorizationRequest?.pushedRequestId != null || state != externalAuthorizationState)) return null
        return copy(
            externalAuthorizationState = externalAuthorizationState.takeUnless { it == state },
            externalLoginStarted = true,
            externalLoginVisits = if (visitId == null) externalLoginVisits else externalLoginVisits - visitId,
        )
    }

    /** Other tabs may update the same issuance session between lookup and compare-and-set. */
    private suspend fun updateLogin(session: IssuanceSession, update: (IssuanceSession) -> IssuanceSession?): IssuanceSession? {
        var current = session
        while (!current.isClosed && current.expiresAt > now()) {
            val replacement = update(current) ?: return null
            if (repository.compareAndSet(current, replacement)) return current
            currentCoroutineContext().ensureActive()
            current = repository.get(session.sessionId) ?: return null
        }
        return null
    }

    suspend fun closeForPreAuthorizedCodeLockout(
        sessionId: String,
        code: String,
        failure: IssuanceSessionFailure,
    ): IssuanceSession? {
        while (true) {
            val current = repository.get(sessionId) ?: return null
            if (current.isClosed || current.status != IssuanceSessionStatus.ACTIVE ||
                current.credentialOffer?.grants?.preAuthorizedCode?.preAuthorizedCode != code
            ) return null

            val closed = current.copy(
                status = IssuanceSessionStatus.UNSUCCESSFUL,
                statusReason = "Transaction code attempt limit reached",
                isClosed = true,
                failure = failure,
                credentialOffer = null,
                deferredState = null,
                deferredStatus = null,
            )
            if (repository.compareAndSet(current, closed)) return closed
        }
    }

    suspend fun updateStatus(
        sessionId: String,
        status: IssuanceSessionStatus,
        reason: String? = null,
        close: Boolean = false,
        failure: IssuanceSessionFailure? = null,
    ): IssuanceSession {
        val existing = getSession(sessionId)
        val updated = existing.copy(
            status = status,
            statusReason = reason,
            isClosed = existing.isClosed || close,
            failure = failure ?: existing.failure,
        )
        return saveSession(updated)
    }
}
