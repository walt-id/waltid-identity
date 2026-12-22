@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.policies2.vc.policies.status.signature

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateTrustStore
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.KeyUsageExtension.Companion.extensionKeyUsage
import id.walt.certificate.x509.extension.KeyUsageExtension.KeyUsage
import id.walt.certificate.x509.extension.ExtendedKeyUsageExtension.Companion.extensionExtendedKeyUsage
import id.walt.cose.CoseCertHash
import id.walt.cose.CoseHeaders
import id.walt.cose.coseCompliantCbor
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.status.msoStatusTrustPoint
import id.walt.credentials.status.StatusProtocol
import id.walt.credentials.keyresolver.JwtKeyResolutionSource
import id.walt.credentials.keyresolver.ResolvedJwtVerificationKey
import id.walt.credentials.signatures.CoseCredentialSignature
import id.walt.credentials.signatures.JwtBasedSignature
import id.walt.crypto.utils.Base64Utils.decodeFromBase64
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.crypto.utils.ShaUtils
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyEncodingFormat
import kotlinx.coroutines.CancellationException
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.time.Clock

suspend fun authorizeStatusListSigner(
    request: StatusListSignerAuthorizationRequest,
    authorizer: StatusListSignerAuthorizer?,
) {
    if (authorizer is PidRevocationServiceAuthorizer) {
        require(authorizer.authorize(request)) { "Status-list signer is not authorized by the PID provider's revocation service" }
        return
    }
    val referencedIssuer = referencedCredentialIssuer(request.referencedCredential)
    val directTrust = isDirectTrustAuthorized(request, referencedIssuer)
    val customAuthorized = authorizer?.authorize(request) == true
    require(directTrust || customAuthorized) {
        statusListSignerUnauthorizedMessage(
            request = request,
            referencedIssuer = referencedIssuer,
            customAuthorizerConfigured = authorizer != null,
        )
    }
}

/**
 * Resolves the MSO's issuing CA out of band (for example from a configured VICAL).
 * Both chains must validate under the same CA; trusting two unrelated roots is insufficient.
 * Explicit MSO trust points are enforced by [authorizeMsoStatusListSigner] before this fallback.
 */
fun msoStatusListSignerAuthorizer(trustStore: X509CertificateTrustStore): StatusListSignerAuthorizer =
    StatusListSignerAuthorizer { request ->
        val mdoc = request.referencedCredential as? MdocsCredential ?: return@StatusListSignerAuthorizer false
        val status = mdoc.documentMso.status ?: return@StatusListSignerAuthorizer false
        if (request.statusListUri != status.statusList?.uri?.string &&
            request.statusListUri != status.identifierList?.uri?.string
        ) return@StatusListSignerAuthorizer false
        val credentialChain = referencedCredentialCertificateChain(mdoc).map { encoded ->
            requireNotNull(decodeCertificateDer(encoded)?.let(::parseCertificate)) { "Invalid MSO certificate chain" }
        }
        val leaf = credentialChain.firstOrNull() ?: return@StatusListSignerAuthorizer false
        val statusChain = request.signer.certificateChain.map { encoded ->
            requireNotNull(decodeCertificateDer(encoded)?.let(::parseCertificate)) { "Invalid status-list certificate chain" }
        }
        statusChain.isNotEmpty() && trustStore.findCertificateBySubjectDn(leaf.data.issuerDn).any { ca ->
            signedBy(leaf, ca) &&
                X509CertificateUtil.validateCertificateChain(credentialChain, ca).valid &&
                X509CertificateUtil.validateCertificateChain(statusChain, ca).valid
        }
    }

/** ISO/IEC DIS 18013-5:2025 §12.3.6.2: the MSO's explicit trust point, otherwise its issuing CA. */
internal suspend fun authorizeMsoStatusListSigner(
    request: StatusListSignerAuthorizationRequest,
    authorizer: StatusListSignerAuthorizer?,
    profile: StatusProtocol = StatusProtocol.ISO_MSO_STATUS_LIST,
) {
    val mdoc = request.referencedCredential as? MdocsCredential ?: error("MSO profile requires an mdoc")
    if (authorizer is PidRevocationServiceAuthorizer) {
        require(authorizer.authorize(request, mdoc.msoStatusTrustPoint(profile))) { "MSO signer must match the PID provider's revocation service and explicit trust point" }
        return
    }
    val explicitBytes = mdoc.msoStatusTrustPoint(profile)
    val explicit = explicitBytes?.let { requireNotNull(parseCertificate(it)) { "Invalid MSO trust point" } }
    val credentialChain = referencedCredentialCertificateChain(mdoc).map {
        requireNotNull(decodeCertificateDer(it)?.let(::parseCertificate)) { "Invalid MSO issuer certificate chain" }
    }
    val anchor = explicit ?: credentialChain.getOrNull(1)
    if (anchor == null) {
        // A host may supply the IACA out of band. An explicit in-MSO certificate is never bypassed.
        require(explicitBytes == null && authorizer?.authorize(request) == true) {
            "MSO status-list signing authority is unavailable"
        }
        return
    }
    if (explicit == null) require(signedBy(credentialChain.first(), anchor)) { "MSO issuer certificate is not signed by its declared CA" }
    require(request.msoSignerChainsTo(anchor)) { "MSO status-list signer does not validate under its authorized trust point" }
}

private suspend fun StatusListSignerAuthorizationRequest.msoSignerChainsTo(anchor: X509Certificate): Boolean {
    val chain = signer.certificateChain.map { decodeCertificateDer(it)?.let(::parseCertificate) ?: return false }
    return chain.firstOrNull()?.isCurrentSigningLeaf() == true &&
        X509CertificateUtil.validateCertificateChain(chain, anchor).valid
}

internal fun referencedCredentialIssuer(credential: DigitalCredential): String? =
    credential.issuer
        ?: credential.credentialData["iss"]?.jsonPrimitive?.contentOrNull
        ?: credential.credentialData["issuer"]?.let { issuer ->
            when (issuer) {
                is JsonObject -> issuer["id"]?.jsonPrimitive?.contentOrNull
                else -> (issuer as? JsonPrimitive)?.contentOrNull
            }
        }

internal suspend fun isDirectTrustAuthorized(
    request: StatusListSignerAuthorizationRequest,
    referencedIssuer: String?,
): Boolean =
    sameEmbeddedKey(request) ||
        sameWebResolution(request, referencedIssuer) ||
        delegatedStatusIssuer(request)

internal suspend fun referencedCredentialCertificateChain(credential: DigitalCredential): List<String> {
    if (credential is MdocsCredential) return credential.document.issuerSigned.getParsedIssuerAuthCrypto2().x5c
    when (val signature = credential.signature) {
        is JwtBasedSignature -> jwtCertificateChain(signature.jwtHeader)?.let { return it }
        is CoseCredentialSignature -> signature.x5cList?.x5c?.map { it.base64Der }?.takeIf { it.isNotEmpty() }?.let { return it }
        else -> Unit
    }
    return emptyList()
}

internal fun statusListSignerUnauthorizedMessage(
    request: StatusListSignerAuthorizationRequest,
    referencedIssuer: String?,
    customAuthorizerConfigured: Boolean,
): String {
    val signerLabel = request.signer.signerIdentifier ?: "none"
    val issuerLabel = referencedIssuer ?: "none (no iss/issuer claim)"
    val details =
        "Status-list signer source=${request.signer.source}, signer=$signerLabel, " +
            "credential issuer=$issuerLabel, status-list URI=${request.statusListUri}."
    val reason = when {
        request.signer.source == JwtKeyResolutionSource.INLINE_JWK ->
            "an inline JWK does not establish a trusted status-list signer identity"

        request.signer.source == JwtKeyResolutionSource.X5C && request.signer.certificateChain.isEmpty() ->
            "the status-list token is x5c-signed but carries no certificate chain"

        request.signer.source == JwtKeyResolutionSource.X5C ->
            "the status-list x5c leaf does not match the referenced credential x5c leaf, " +
                "and the status certificate is not a currently valid delegated status signer issued by the credential's CA " +
                "with id-kp-oauthStatusSigning"

        referencedIssuer == null ->
            "the referenced credential has no issuer claim, so DID/https direct trust cannot match the status-list signer"

        else ->
            "status-list signer '$signerLabel' does not match credential issuer '$issuerLabel'"
    }
    val hint =
        " Direct trust accepts the same DID or https issuer, the same embedded key referenced by x5c, x5t, " +
            "x5t#S256, or kid, or a status-signing certificate issued by the credential's certificate authority."
    val authorizerHint = if (customAuthorizerConfigured) {
        " A configured status-list signer authorizer also did not authorize this signer."
    } else {
        " A separate Status Provider with a different identity is not accepted unless a status-list signer authorizer is configured."
    }
    return "Status-list signer is not authorized: $reason. $details$hint$authorizerHint"
}

private suspend fun statusListSignerMatchesCredentialCertificate(
    request: StatusListSignerAuthorizationRequest,
): Boolean {
    val statusListLeaf = request.signer.certificateChain.firstOrNull()?.let(::decodeCertificateDer) ?: return false
    val credentialLeaf = referencedCredentialCertificateChain(request.referencedCredential)
        .firstOrNull()
        ?.let(::decodeCertificateDer)
        ?: return false
    return statusListLeaf.contentEquals(credentialLeaf)
}

private fun jwtCertificateChain(header: JsonObject?): List<String>? {
    val x5c = header?.get("x5c")?.jsonArray ?: return null
    val chain = x5c.mapNotNull { it.jsonPrimitive.contentOrNull }
    return chain.takeIf { it.isNotEmpty() }
}

private fun decodeCertificateDer(encoded: String): ByteArray? {
    val body = encoded.lineSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith("-----") }
        .joinToString("")
    if (body.isEmpty()) return null
    return runCatching { body.decodeFromBase64() }.getOrNull()
        ?: runCatching { body.decodeFromBase64Url() }.getOrNull()
}

/**
 * draft-ietf-oauth-status-list-21 §11.3, same entity: the status list uses the credential's
 * embedded key, either as the same x5c/x5chain or through x5t, x5t#S256, or kid.
 * A matching iss claim is not a reference to that key.
 */
private suspend fun sameEmbeddedKey(request: StatusListSignerAuthorizationRequest): Boolean {
    if (statusListSignerMatchesCredentialCertificate(request)) return true
    val leafDer = referencedCredentialLeafDer(request.referencedCredential) ?: return false
    val leaf = parseCertificate(leafDer) ?: return false
    if (!embeddedKeyReferenceMatches(
            reference = request.embeddedKeyReference,
            leafDer = leafDer,
            credentialKeyId = referencedCredentialKeyId(request.referencedCredential),
            signerKeyId = request.signer.keyId,
        )
    ) {
        return false
    }
    return samePublicKey(request.signer, leaf)
}

/**
 * §11.3, same web-based resolution. DID and https issuer resolution already bind the verification
 * key to that identifier. x5u, jwks, and jwks_uri are inputs to that resolution, not a second check.
 */
private fun sameWebResolution(
    request: StatusListSignerAuthorizationRequest,
    referencedIssuer: String?,
): Boolean = when (request.signer.source) {
    JwtKeyResolutionSource.DID,
    JwtKeyResolutionSource.WELL_KNOWN,
    -> request.signer.signerIdentifier != null && request.signer.signerIdentifier == referencedIssuer

    JwtKeyResolutionSource.X5C,
    JwtKeyResolutionSource.INLINE_JWK,
    -> false
}

/**
 * §11.3, different status issuer: both certificates are issued by the credential's CA, and the
 * status certificate is currently valid and carries id-kp-oauthStatusSigning (IANA 1.3.6.1.5.5.7.3.45).
 */
private suspend fun delegatedStatusIssuer(request: StatusListSignerAuthorizationRequest): Boolean {
    val credentialChain = referencedCredentialCertificateChain(request.referencedCredential)
    val credentialLeaf = credentialChain.firstOrNull()?.let(::decodeCertificateDer)?.let(::parseCertificate) ?: return false
    val credentialCa = credentialChain.getOrNull(1)?.let(::decodeCertificateDer)?.let(::parseCertificate) ?: return false
    val statusLeaf = request.delegatedStatusCertificate(credentialLeaf) ?: return false
    return signedBy(credentialLeaf, credentialCa) && signedBy(statusLeaf, credentialCa)
}

/** Authorizes the status signer through the revocation service of the provider that issued the credential. */
class PidRevocationServiceAuthorizer(
    private val verifyRevocationChain: suspend (List<String>, String?) -> Boolean,
) : StatusListSignerAuthorizer {
    override suspend fun authorize(request: StatusListSignerAuthorizationRequest): Boolean = authorize(request, null)

    internal suspend fun authorize(request: StatusListSignerAuthorizationRequest, explicitAnchor: ByteArray?): Boolean {
        if (request.signer.source != JwtKeyResolutionSource.X5C) return false
        val chain = request.signer.certificateChain.map { encoded ->
            decodeCertificateDer(encoded)?.let(::parseCertificate) ?: return false
        }
        val leaf = chain.firstOrNull() ?: return false
        if (!leaf.isCurrentSigningLeaf() ||
            leaf.data.extensionExtendedKeyUsage?.keyPurposeIdList?.contains(OAUTH_STATUS_SIGNING_EKU) == false
        ) return false
        return verifyRevocationChain(chain.map { it.encodedPem }, explicitAnchor?.let(Base64::encode))
    }
}

/** An issuer trust policy established this CA for the credential's leaf-only certificate chain. */
fun delegatedStatusSignerAuthorizer(verifiedIssuingCa: String): StatusListSignerAuthorizer {
    val ca = decodeCertificateDer(verifiedIssuingCa)?.let(::parseCertificate)
    return StatusListSignerAuthorizer { request ->
        if (ca == null || ca.data.extensionBasicConstraints?.cA != true ||
            ca.data.extensionKeyUsage?.keyPurposeIdList?.contains(KeyUsage.keyCertSign) == false ||
            request.signer.source != JwtKeyResolutionSource.X5C
        ) return@StatusListSignerAuthorizer false
        val leaf = referencedCredentialCertificateChain(request.referencedCredential).singleOrNull()
            ?.let(::decodeCertificateDer)?.let(::parseCertificate) ?: return@StatusListSignerAuthorizer false
        if (leaf.encodedDer == ca.encodedDer || !X509CertificateUtil.validateCertificateChain(listOf(leaf), ca).valid) {
            return@StatusListSignerAuthorizer false
        }
        if (request.referencedCredential is MdocsCredential) return@StatusListSignerAuthorizer request.msoSignerChainsTo(ca)
        if (request.referencedCredential.signature !is JwtBasedSignature) return@StatusListSignerAuthorizer false
        val statusLeaf = request.delegatedStatusCertificate(leaf) ?: return@StatusListSignerAuthorizer false
        X509CertificateUtil.validateCertificateChain(listOf(statusLeaf), ca).valid
    }
}

private fun StatusListSignerAuthorizationRequest.delegatedStatusCertificate(credentialLeaf: X509Certificate): X509Certificate? {
    val statusLeaf = signer.certificateChain.firstOrNull()?.let(::decodeCertificateDer)?.let(::parseCertificate) ?: return null
    return statusLeaf.takeIf {
        it.encodedDer != credentialLeaf.encodedDer && it.isCurrentSigningLeaf() &&
            it.data.extensionExtendedKeyUsage?.keyPurposeIdList?.contains(OAUTH_STATUS_SIGNING_EKU) == true
    }
}

private fun X509Certificate.isCurrentSigningLeaf(): Boolean {
    val now = Clock.System.now()
    return data.extensionBasicConstraints?.cA != true &&
        data.extensionKeyUsage?.keyPurposeIdList?.contains(KeyUsage.digitalSignature) != false &&
        now >= data.validity.notBefore && now < data.validity.notAfter
}

internal fun embeddedKeyReference(
    x5tSha1: ByteArray? = null,
    x5tSha256: ByteArray? = null,
    coseHashAlgorithm: Int? = null,
    coseHash: ByteArray? = null,
): StatusListEmbeddedKeyReference? {
    if (x5tSha1 == null && x5tSha256 == null && coseHash == null) return null
    return StatusListEmbeddedKeyReference(
        x5tSha1 = x5tSha1,
        x5tSha256 = x5tSha256,
        coseHashAlgorithm = coseHashAlgorithm,
        coseHash = coseHash,
    )
}

internal fun decodeCertificateThumbprint(encoded: String): ByteArray? =
    runCatching { encoded.decodeFromBase64Url() }.getOrNull()
        ?: runCatching { encoded.decodeFromBase64() }.getOrNull()

internal suspend fun resolveReferencedCredentialKey(
    credential: DigitalCredential?,
    reference: StatusListEmbeddedKeyReference?,
    keyId: String?,
): ResolvedJwtVerificationKey? {
    credential ?: return null
    val leafDer = referencedCredentialLeafDer(credential) ?: return null
    if (!embeddedKeyReferenceMatches(reference, leafDer, referencedCredentialKeyId(credential), keyId)) return null
    val certificate = parseCertificate(leafDer) ?: return null
    val key = certificate.restoreSubjectPublicKey(X509CertificateUtil.services.cryptoRuntime)
    return ResolvedJwtVerificationKey(
        key = key,
        source = JwtKeyResolutionSource.X5C,
        signerIdentifier = null,
        keyId = keyId,
        certificateChain = emptyList(),
    )
}

internal suspend fun referencedCredentialLeafDer(credential: DigitalCredential): ByteArray? =
    referencedCredentialCertificateChain(credential).firstOrNull()?.let(::decodeCertificateDer)

internal fun embeddedKeyReferenceMatches(
    reference: StatusListEmbeddedKeyReference?,
    leafDer: ByteArray,
    credentialKeyId: String?,
    signerKeyId: String?,
): Boolean {
    val sha1 = ShaUtils.sha1(leafDer)
    val sha256 = ShaUtils.sha256(leafDer)
    if (reference?.x5tSha1 != null && reference.x5tSha1.contentEquals(sha1)) return true
    if (reference?.x5tSha256 != null && reference.x5tSha256.contentEquals(sha256)) return true
    if (reference?.coseHash != null && coseHashMatches(reference.coseHashAlgorithm, reference.coseHash, sha1, sha256)) {
        return true
    }
    return credentialKeyId != null && signerKeyId != null && credentialKeyId == signerKeyId
}

internal fun referencedCredentialKeyId(credential: DigitalCredential): String? {
    (credential.signature as? JwtBasedSignature)
        ?.jwtHeader
        ?.get("kid")
        ?.let { it as? JsonPrimitive }
        ?.contentOrNull
        ?.let { return it }
    if (credential is MdocsCredential) {
        return runCatching {
            coseCompliantCbor.decodeFromByteArray<CoseHeaders>(
                credential.document.issuerSigned.issuerAuth.protected,
            ).kid?.decodeToString()
        }.getOrNull()
    }
    return null
}

/**
 * Only SHA-1 (-14) and SHA-256 (-16) COSE `x5t` hashes are compared.
 * SHA-384 (-43) and SHA-512 (-44) fail closed rather than being treated as a match.
 */
private fun coseHashMatches(algorithm: Int?, hash: ByteArray, sha1: ByteArray, sha256: ByteArray): Boolean =
    when (algorithm) {
        COSE_SHA1 -> hash.contentEquals(sha1)
        CoseCertHash.SHA_256 -> hash.contentEquals(sha256)
        else -> false
    }

/**
 * Compares the key that verified the status-list signature with the credential key. `Key.id` is
 * not evidence of key identity: resolvers take it from signer-controlled metadata such as a JWK `kid`.
 */
private suspend fun samePublicKey(signer: ResolvedJwtVerificationKey, leaf: X509Certificate): Boolean {
    val signerSpki = spkiDer { signer.key } ?: return false
    val credentialSpki = spkiDer { leaf.restoreSubjectPublicKey(X509CertificateUtil.services.cryptoRuntime) } ?: return false
    return signerSpki.contentEquals(credentialSpki)
}

/** Both sides go through crypto2 export, so certificate encoding differences cannot cause a false mismatch. */
private suspend fun spkiDer(key: suspend () -> Key): ByteArray? = try {
    key().capabilities.publicKeyExporter
        ?.exportPublicKey(KeyEncodingFormat.SPKI_DER)
        ?.data
        ?.toByteArray()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

private suspend fun signedBy(certificate: X509Certificate, issuer: X509Certificate): Boolean = try {
    val services = X509CertificateUtil.services
    services.signatureValidator.validateCertificateSignature(
        services.cryptoRuntime,
        issuer.data.subjectPublicKeyInfo,
        certificate,
    )
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}

private fun parseCertificate(der: ByteArray): X509Certificate? =
    runCatching { X509CertificateUtil.parseCertificateDerEncoded(ByteString(der)) }.getOrNull()

/**
 * IANA id-kp-oauthStatusSigning, allocated for draft-ietf-oauth-status-list-21.
 * The draft ASN.1 module still writes this arc as TBD.
 */
private const val OAUTH_STATUS_SIGNING_EKU = "1.3.6.1.5.5.7.3.45"

/** COSE algorithm identifier for SHA-1 (RFC 9054). */
private const val COSE_SHA1 = -14
