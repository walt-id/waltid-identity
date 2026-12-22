package id.walt.policies2.vc.policies.status.validator

import id.walt.credentials.status.CredentialStatusException
import id.walt.cose.CoseSign1
import id.walt.cose.coseCompliantCbor
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.status.CheckFailure
import id.walt.credentials.status.EvaluatedCredentialStatus
import id.walt.credentials.status.StatusProtocol
import id.walt.credentials.status.authenticateStatusList
import id.walt.credentials.status.certificateDeadline
import id.walt.credentials.status.fail
import id.walt.credentials.status.requireMsoProfile
import id.walt.policies2.vc.policies.status.CredentialFetcher
import id.walt.policies2.vc.policies.status.StatusListContent
import id.walt.policies2.vc.policies.status.model.IdentifierListEntry
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.runStatusCheck
import id.walt.policies2.vc.policies.status.signature.IetfStatusListTokenClaims
import id.walt.policies2.vc.policies.status.signature.StatusListSignatureVerifier
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.cbor.CborInteger
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.cbor.CborString
import kotlinx.serialization.cbor.longOrNull
import kotlinx.serialization.decodeFromByteArray
import kotlin.time.Clock
import kotlin.time.Instant

/** ISO/IEC DIS 18013-5:2025 section 12.3.6.4: authenticated identifier membership, not a compressed bitstring. */
class MsoIdentifierListValidator(
    private val fetcher: CredentialFetcher,
    private val signatureVerifier: StatusListSignatureVerifier = StatusListSignatureVerifier(),
) {
    suspend fun validate(
        entry: IdentifierListEntry,
        attribute: IETFStatusPolicyAttribute,
        credential: MdocsCredential,
        signerAuthorizer: StatusListSignerAuthorizer? = null,
    ): Result<Unit> = validateAndReportRevocation(entry, attribute, credential, signerAuthorizer, null)

    /** Membership is a revocation only after authenticating the list and validating its contents. */
    suspend fun validateAndReportRevocation(
        entry: IdentifierListEntry,
        attribute: IETFStatusPolicyAttribute,
        credential: MdocsCredential,
        signerAuthorizer: StatusListSignerAuthorizer?,
        onRevoked: (() -> Unit)?,
    ): Result<Unit> = runStatusCheck {
        attribute.requireAllowed(evaluate(entry, credential, signerAuthorizer).getOrThrow().value, onRevoked)
    }

    @OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)
    suspend fun evaluate(
        entry: IdentifierListEntry,
        credential: MdocsCredential,
        signerAuthorizer: StatusListSignerAuthorizer? = null,
        suppliedContent: StatusListContent? = null,
        at: Instant? = null,
    ): Result<EvaluatedCredentialStatus> = runStatusCheck {
        val profile = StatusProtocol.ISO_MSO_IDENTIFIER_LIST
        val content = suppliedContent ?: fetcher.fetch(entry.uri, profile).getOrElse { cause ->
            if (cause is CredentialStatusException) throw cause
            throw cause.asStatusRetrievalError()
        }
        requireMsoProfile(content)
        val bytes = (content as StatusListContent.Binary).content
        // The ISO CWT envelope requires tag 18; the generic COSE parser also accepts untagged input.
        if (bytes.firstOrNull() != 0xd2.toByte()) fail(CheckFailure.Reason.INVALID_LIST)
        val protected = coseCompliantCbor.decodeFromByteArray(CborElement.serializer(), CoseSign1.fromTagged(bytes).protected) as? CborMap
            ?: fail(CheckFailure.Reason.INVALID_LIST)
        if ((protected[CborInteger(16)] as? CborString)?.value?.lowercase() != "application/identifierlist+cwt")
            fail(CheckFailure.Reason.UNSUPPORTED_PROOF)
        val evaluatedAt = at ?: Clock.System.now()
        val verified = authenticateStatusList(signatureVerifier, content, credential, entry, signerAuthorizer, evaluatedAt, profile)
        val payload = verified.payload as? ByteArray ?: fail(CheckFailure.Reason.INVALID_LIST)
        IetfStatusListTokenClaims.validate(payload, entry.uri, evaluatedAt)
        val claims = coseCompliantCbor.decodeFromByteArray(CborElement.serializer(), payload) as? CborMap
            ?: fail(CheckFailure.Reason.INVALID_LIST)
        if (claims[CborInteger(65533)] != null) fail(CheckFailure.Reason.INVALID_LIST)
        val list = claims[CborInteger(65530)] as? CborMap ?: fail(CheckFailure.Reason.INVALID_LIST)
        if (list.keys.any { it !is CborString }) fail(CheckFailure.Reason.INVALID_LIST)
        val identifiers = list[CborString("identifiers")] as? CborMap ?: fail(CheckFailure.Reason.INVALID_LIST)
        list[CborString("aggregation_uri")]?.let { if (it !is CborString) fail(CheckFailure.Reason.INVALID_LIST) }
        for ((identifier, info) in identifiers.entries) {
            if (identifier !is CborByteString || info !is CborMap || info.keys.any { it !is CborString && it !is CborInteger })
                fail(CheckFailure.Reason.INVALID_LIST)
        }
        val identifier = entry.identifier.toByteArray()
        val listed = identifiers.keys.any { (it as CborByteString).toByteArray().contentEquals(identifier) }
        EvaluatedCredentialStatus(if (listed) 1u else 0u, certificateDeadline(verified.signer.certificateChain, evaluatedAt))
    }
}
