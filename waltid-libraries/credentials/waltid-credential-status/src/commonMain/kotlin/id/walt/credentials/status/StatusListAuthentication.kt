package id.walt.credentials.status

import id.walt.cose.CoseSign1
import id.walt.cose.CoseHeaders
import id.walt.cose.Cose
import id.walt.cose.coseCompliantCbor
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.cbor.CborInteger
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray

import id.walt.policies2.vc.policies.status.signature.PidRevocationServiceAuthorizer
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.MdocsCredential
import id.walt.policies2.vc.policies.status.StatusListContent
import id.walt.policies2.vc.policies.status.model.IETFEntry
import id.walt.policies2.vc.policies.status.model.W3CEntry
import id.walt.policies2.vc.policies.status.model.StatusReference
import id.walt.policies2.vc.policies.status.model.StatusVerificationError
import id.walt.policies2.vc.policies.status.signature.IetfStatusListTokenClaims
import id.walt.policies2.vc.policies.status.signature.StatusListSignatureVerifier
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizationRequest
import id.walt.policies2.vc.policies.status.signature.VerifiedStatusList
import id.walt.policies2.vc.policies.status.signature.authorizeMsoStatusListSigner
import id.walt.policies2.vc.policies.status.signature.authorizeStatusListSigner
import id.walt.policies2.vc.policies.status.signature.embeddedKeyReference
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.commons.util.Base64Utils.decodeFromBase64
import kotlinx.io.bytestring.ByteString
import kotlin.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

// The published mdoc2 projection omits this optional DIS field. Read it from the authenticated
// MSO bytes, preserving that model's constructors/copy ABI and never trusting a caller projection.
@Serializable private data class MsoTrustProjection(val status: MsoStatusProjection? = null)
@Serializable private data class MsoStatusProjection(
    @SerialName("status_list") val list: MsoStatusListProjection? = null,
    @SerialName("identifier_list") val identifiers: MsoStatusListProjection? = null,
)
@Serializable private data class MsoStatusListProjection(val certificate: ByteArray? = null)
internal fun MdocsCredential.msoStatusTrustPoint(profile: StatusProtocol = StatusProtocol.ISO_MSO_STATUS_LIST): ByteArray? {
    val status = document.issuerSigned.issuerAuth.decodeIsoPayload<MsoTrustProjection>().status
    return if (profile == StatusProtocol.ISO_MSO_IDENTIFIER_LIST) status?.identifiers?.certificate else status?.list?.certificate
}

/**
 * Authenticated status value with the time bound imposed by signer authorization.
 *
 * @constructor Preserve the authorization deadline when converting the value to a dated observation.
 */
data class EvaluatedCredentialStatus(
    /** Scalar interpreted by the owning reference protocol and purpose. */
    val value: UInt,
    /** Optional exclusive end of signer authorization. Other freshness bounds still apply. */
    val authorizationValidUntil: Instant? = null,
)

internal fun certificateDeadline(chain: List<String>, at: Instant): Instant? {
    return chain.map { encoded ->
        val body = encoded.lineSequence().map(String::trim).filter { !it.startsWith("-----") }.joinToString("")
        val certificate = X509CertificateUtil.parseCertificateDerEncoded(ByteString(body.decodeFromBase64()))
        val validity = certificate.data.validity
        if (at < validity.notBefore || at >= validity.notAfter) fail(CheckFailure.Reason.INVALID_VALIDITY)
        validity.notAfter
    }.minOrNull()
}

/** The policy adapter and wallet evaluator use this same authentication/authorization path. */
internal suspend fun authenticateStatusList(
    verifier: StatusListSignatureVerifier,
    content: StatusListContent,
    credential: DigitalCredential,
    entry: StatusReference,
    authorizer: StatusListSignerAuthorizer?,
    now: Instant,
    profile: StatusProtocol? = null,
): VerifiedStatusList<*> {
    val verified = when (content) {
        is StatusListContent.Text -> {
            if (!content.content.startsWith("ey") || content.content.count { it == '.' } != 2) {
                throw CredentialStatusException(CheckFailure.Reason.UNSUPPORTED_PROOF,
                    StatusVerificationError("Unsupported unsigned status-list text format"))
            }
            verifier.verifyJwtWithSigner(content.content, credential).getOrElse {
                throw CredentialStatusException(CheckFailure.Reason.INVALID_SIGNATURE,
                    StatusVerificationError("Status list JWT signature verification failed: ${it.message}"))
            }
        }
        is StatusListContent.Binary -> verifier.verifyCwtWithSigner(content.content, credential).getOrElse {
            throw CredentialStatusException(CheckFailure.Reason.INVALID_SIGNATURE,
                StatusVerificationError("Status list CWT signature verification failed: ${it.message}"))
        }
    }
    try {
        val authorization = StatusListSignerAuthorizationRequest(
            credential, entry.uri, verified.signer, verified.embeddedKeyReference,
        )
        if (profile == StatusProtocol.ISO_MSO_STATUS_LIST || profile == StatusProtocol.ISO_MSO_IDENTIFIER_LIST)
            authorizeMsoStatusListSigner(authorization, authorizer, profile)
        else authorizeStatusListSigner(authorization, authorizer)
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Throwable) {
        throw CredentialStatusException(CheckFailure.Reason.UNAUTHORIZED_SIGNER, cause)
    }
    if (entry is IETFEntry) {
        try {
            when (content) {
                is StatusListContent.Text -> IetfStatusListTokenClaims.requireJwtType(content.content)
                is StatusListContent.Binary -> IetfStatusListTokenClaims.requireCwtType(content.content)
            }
            when (val payload = verified.payload) {
                is JsonObject -> {
                    if (authorizer is PidRevocationServiceAuthorizer && "exp" !in payload) {
                        throw StatusVerificationError("The PID status policy requires a JWT expiry")
                    }
                    IetfStatusListTokenClaims.validate(payload, entry.uri, now)
                }
                is ByteArray -> IetfStatusListTokenClaims.validate(payload, entry.uri, now)
                else -> throw StatusVerificationError("Unsupported verified status-list payload")
            }
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            throw CredentialStatusException(CheckFailure.Reason.INVALID_VALIDITY, cause)
        }
    }
    if (entry is W3CEntry) {
        val payload = verified.payload as? JsonObject ?: fail(CheckFailure.Reason.INVALID_LIST)
        w3cStatusListValidity(payload, entry, now)
    }
    return verified
}

@OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)
internal fun requireMsoProfile(content: StatusListContent) {
    if (content !is StatusListContent.Binary) fail(CheckFailure.Reason.UNSUPPORTED_PROOF)
    val sign1 = CoseSign1.fromTagged(content.content)
    val headers = coseCompliantCbor.decodeFromByteArray<CoseHeaders>(sign1.protected)
    if (headers.x5chain.isNullOrEmpty()) fail(CheckFailure.Reason.INVALID_SIGNATURE)
    // ISO/IEC DIS 18013-5:2025 section 12.3.6.3 applies to both MSO revocation mechanisms.
    if (headers.algorithm !in setOf(Cose.Algorithm.ES256, Cose.Algorithm.ES384,
            Cose.Algorithm.ES512, Cose.Algorithm.EdDSA)) fail(CheckFailure.Reason.UNSUPPORTED_PROOF)
    val claims = coseCompliantCbor.decodeFromByteArray(CborElement.serializer(), requireNotNull(sign1.payload)) as? CborMap
        ?: fail(CheckFailure.Reason.INVALID_LIST)
    if (claims[CborInteger(4)] == null) fail(CheckFailure.Reason.INVALID_VALIDITY)
}
