package id.walt.policies2.vc.policies.status.validator

import id.walt.credentials.status.EvaluatedCredentialStatus
import id.walt.credentials.status.CheckFailure
import id.walt.credentials.status.certificateDeadline
import id.walt.credentials.status.CredentialStatusException
import id.walt.credentials.status.code
import id.walt.credentials.status.authenticateStatusList
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.status.requireMsoProfile
import id.walt.policies2.vc.policies.status.model.IETFStatusContent
import id.walt.credentials.formats.SdJwtCredential
import id.walt.credentials.status.StatusListRepresentation
import id.walt.credentials.status.StatusProtocol
import id.walt.policies2.vc.policies.status.CredentialFetcher
import id.walt.policies2.vc.policies.status.StatusListContent
import id.walt.policies2.vc.policies.status.StatusListHttpException
import id.walt.policies2.vc.policies.status.model.IETFEntry
import id.walt.policies2.vc.policies.status.model.StatusContent
import id.walt.policies2.vc.policies.status.model.StatusEntry
import id.walt.policies2.vc.policies.status.model.StatusPolicyAttribute
import id.walt.policies2.vc.policies.status.model.StatusRetrievalError
import id.walt.policies2.vc.policies.status.model.StatusVerificationError
import id.walt.policies2.vc.policies.status.reader.StatusValueReader
import id.walt.policies2.vc.policies.status.runStatusCheck
import id.walt.policies2.vc.policies.status.signature.PidRevocationServiceAuthorizer
import id.walt.policies2.vc.policies.status.signature.StatusListSignatureVerifier
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import id.walt.webdatafetching.config.url.UrlNotAllowedException
import id.walt.webdatafetching.ssrf.BlockedAddressException
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.coroutines.CancellationException
import kotlin.time.Clock
import kotlin.time.Instant

abstract class StatusValidatorBase<K : StatusContent, M : StatusEntry, T : StatusPolicyAttribute>(
    private val fetcher: CredentialFetcher,
    private vararg val reader: StatusValueReader<K>,
    private val signatureVerifier: StatusListSignatureVerifier? = null,
) : StatusValidator<M, T> {
    protected val logger = KotlinLogging.logger {}

    override suspend fun validate(entry: M, attribute: T): Result<Unit> =
        validate(entry, attribute, null, null)

    suspend fun validate(
        entry: M,
        attribute: T,
        referencedCredential: DigitalCredential?,
        signerAuthorizer: StatusListSignerAuthorizer?,
    ): Result<Unit> = validateAndReportRevocation(entry, attribute, referencedCredential, signerAuthorizer, null)

    /** Report only a disallowed, authenticated IETF revocation, after all list checks have passed. */
    suspend fun validateAndReportRevocation(
        entry: M,
        attribute: T,
        referencedCredential: DigitalCredential?,
        signerAuthorizer: StatusListSignerAuthorizer?,
        onRevoked: (() -> Unit)?,
    ): Result<Unit> = evaluateWithClock(entry, attribute, referencedCredential, signerAuthorizer,
        null, null, Clock.System::now).fold(
        onFailure = { Result.failure(if (it is CredentialStatusException) it.cause ?: it else it) },
        onSuccess = { evaluated -> runStatusCheck {
            attribute.requireAllowed(evaluated.value, onRevoked.takeIf { entry is IETFEntry && signatureVerifier != null })
        } },
    )

    /** Evaluate at retrieval time when the caller has not supplied an explicit verification time. */
    suspend fun evaluate(
        entry: M,
        attribute: T,
        referencedCredential: DigitalCredential?,
        signerAuthorizer: StatusListSignerAuthorizer?,
        suppliedContent: StatusListContent? = null,
        profile: StatusProtocol? = null,
    ): Result<EvaluatedCredentialStatus> = evaluateWithClock(entry, attribute, referencedCredential,
        signerAuthorizer, suppliedContent, profile, Clock.System::now)

    /** Authenticated interpretation, independent of the verifier's allowed-value policy. */
    suspend fun evaluate(
        entry: M,
        attribute: T,
        referencedCredential: DigitalCredential?,
        signerAuthorizer: StatusListSignerAuthorizer?,
        suppliedContent: StatusListContent? = null,
        nowEpochSeconds: Long = Clock.System.now().epochSeconds,
        profile: StatusProtocol? = null,
        evaluatedAt: Instant = Instant.fromEpochSeconds(nowEpochSeconds),
    ): Result<EvaluatedCredentialStatus> = evaluateWithClock(entry, attribute, referencedCredential,
        signerAuthorizer, suppliedContent, profile) { evaluatedAt }

    private suspend fun evaluateWithClock(
        entry: M,
        attribute: T,
        referencedCredential: DigitalCredential?,
        signerAuthorizer: StatusListSignerAuthorizer?,
        suppliedContent: StatusListContent?,
        profile: StatusProtocol?,
        now: () -> Instant,
    ): Result<EvaluatedCredentialStatus> = runStatusCheck {
        val effectiveProfile = profile ?: StatusProtocol.ISO_MSO_STATUS_LIST.takeIf {
            referencedCredential is MdocsCredential && entry is IETFEntry
        }
        val requiresJwt = entry is IETFEntry && (referencedCredential is SdJwtCredential ||
            signerAuthorizer is PidRevocationServiceAuthorizer && referencedCredential !is MdocsCredential)
        val statusListContent = suppliedContent ?: when {
            requiresJwt -> fetcher.fetch(entry.uri, StatusListRepresentation.TOKEN_JWT)
            effectiveProfile != null -> fetcher.fetch(entry.uri, effectiveProfile)
            else -> fetcher.fetch(entry.uri)
        }.getOrElse { throw it.asStatusRetrievalError() }

        // A freshly served list may become valid during retrieval. Check at full precision after fetching it.
        val evaluatedAt = now()
        if (effectiveProfile == StatusProtocol.ISO_MSO_STATUS_LIST) requireMsoProfile(statusListContent)

        if (requiresJwt && statusListContent !is StatusListContent.Text) {
            throw CredentialStatusException(CheckFailure.Reason.UNSUPPORTED_PROOF,
                StatusVerificationError("The credential profile requires a JWT status list"))
        }
        val verified = signatureVerifier?.let { verifier ->
            requireNotNull(referencedCredential) { "Referenced credential is required for status-list signer authorization" }
            authenticateStatusList(verifier, statusListContent, referencedCredential, entry, signerAuthorizer, evaluatedAt, effectiveProfile)
        }

        val statusList = readStatusList(statusListContent, entry)
            .getOrElse {
                if (it is CredentialStatusException) throw it
                throw StatusRetrievalError(it.message ?: "Status credential parsing error")
            }
        if (effectiveProfile == StatusProtocol.ISO_MSO_STATUS_LIST &&
            (statusList !is IETFStatusContent || statusList.size != 1)
        ) throw CredentialStatusException(CheckFailure.Reason.INVALID_LIST)
        val bitValue = getBitValue(statusList, entry)
        customValidations(statusList, attribute)
        if (bitValue.isEmpty()) throw StatusVerificationError("Null or empty bit value")
        if (bitValue.any { it != '0' && it != '1' }) throw StatusVerificationError("Invalid bit value: $bitValue")
        EvaluatedCredentialStatus(bitValue.joinToString("").toUInt(2),
            verified?.let { certificateDeadline(it.signer.certificateChain, evaluatedAt) })
    }

    protected open fun readStatusList(content: StatusListContent, entry: M): Result<K> =
        reader.firstOrNull { it.canHandle(content) }?.read(content)
            ?: Result.failure(IllegalArgumentException("No available reader to handle the status list content."))

    protected abstract suspend fun getBitValue(statusList: K, entry: M): List<Char>

    protected abstract fun customValidations(statusList: K, attribute: T)

}

internal fun StatusPolicyAttribute.requireAllowed(value: UInt, onRevoked: (() -> Unit)? = null) {
    val allowedValues = getAllowedValues()
    if (value !in allowedValues) {
        if (value == 1u) onRevoked?.invoke()
        throw StatusVerificationError("Status validation failed: expected one of $allowedValues, but got $value")
    }
}

internal fun Throwable.asStatusRetrievalError(): StatusRetrievalError {
    for (cause in generateSequence(this) { it.cause }) {
        when (cause) {
            is CancellationException -> throw cause
            is CredentialStatusException -> return StatusRetrievalError(cause.reason.code)
            is HttpRequestTimeoutException, is ConnectTimeoutException, is SocketTimeoutException ->
                return StatusRetrievalError("Status-list request timed out")
            is BlockedAddressException, is UrlNotAllowedException -> return StatusRetrievalError("Status-list destination is blocked")
            is StatusListHttpException -> return StatusRetrievalError("Status-list endpoint returned unexpected status: ${cause.status}")
        }
    }
    return StatusRetrievalError("Status credential download error")
}
