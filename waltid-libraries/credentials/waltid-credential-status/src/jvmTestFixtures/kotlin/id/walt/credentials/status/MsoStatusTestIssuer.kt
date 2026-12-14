@file:OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package id.walt.credentials.status

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.cose.CoseContentType
import id.walt.cose.CoseHeaders
import id.walt.cose.CoseSign1
import id.walt.cose.coseCompliantCbor
import id.walt.cose.createAndSign
import id.walt.cose.toCoseKey
import id.walt.cose.toCoseSigner
import id.walt.credentials.formats.MdocsCredential
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.objects.document.IssuerSigned
import id.walt.mdoc.objects.document.Document
import kotlinx.serialization.builtins.ByteArraySerializer
import id.walt.mdoc.objects.mso.Status
import id.walt.policies2.vc.policies.status.model.IETFStatusContent
import id.walt.statuslist.codec.TokenStatusListCodec
import id.walt.statuslist.model.IndexedStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.CborLabel
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.cbor.CborInteger
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.cbor.CborString
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

/** Real MSO and separate list-signer signatures shared across wallet and verifier status tests. */
class MsoStatusTestIssuer private constructor(
    val ca: X509Certificate,
    private val issuerKey: Key,
    private val issuer: X509Certificate,
    val statusKey: Key,
    val statusSigner: X509Certificate,
) {
    val at = Clock.System.now()

    companion object {
        private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        private val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
        private suspend fun key(id: String) = runtime.generateSoftwareKey(
            GenerateSoftwareKeyRequest(id = KeyId(id), spec = KeySpec.Ec(EcCurve.P256), usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY)),
        )

        suspend fun create(): MsoStatusTestIssuer {
            val caKey = key("iaca")
            val ca = X509CertificateUtil.createSelfSignedCertificate(caKey, algorithm) {
                subjectDn = "CN=Test IACA"; extensionBasicConstraints { cA = true }
            }
            val issuerKey = key("document-signer")
            val statusKey = key("status-signer")
            suspend fun issued(subjectKey: Key, name: String) = X509CertificateUtil.createCertificate(caKey, ca, algorithm) {
                subjectDn = "CN=$name"; subjectPublicKey(subjectKey)
            }
            return MsoStatusTestIssuer(ca, issuerKey, issued(issuerKey, "Test document signer"),
                statusKey, issued(statusKey, "Test status signer"))
        }
    }

    suspend fun credential(
        status: Status,
        includeCa: Boolean = true,
        extraStatusMembers: Map<String, CborElement> = emptyMap(),
        statusListCertificate: ByteArray? = null,
    ): MdocsCredential {
        val holderKey = (issuerKey.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk).toCoseKey()
        val docType = "org.iso.18013.5.1.mDL"
        var issuerSigned = MdocIssuer.issueUniversal(
            issuerKey = issuerKey, signatureAlgorithm = Cose.Algorithm.ES256,
            issuerCertificate = (if (includeCa) listOf(issuer, ca) else listOf(issuer)).map { CoseCertificate(it.encodedDer.toByteArray()) },
            holderKey = holderKey, docType = docType,
            data = MdocIssuer.MdocUniversalIssuanceData(mapOf("org.iso.18013.5.1" to buildJsonObject { put("family_name", "Example") })),
            validFrom = at, validUntil = at + 1.hours, signedAt = at, status = status,
        )
        if (extraStatusMembers.isNotEmpty() || statusListCertificate != null) {
            // These optional DIS fields are absent from the published MSO model. Include them in the signed bytes.
            val mso = issuerSigned.decodeMobileSecurityObjectCbor()
            var statusFields = (mso.getValue(CborString("status")) as CborMap).toMap() +
                extraStatusMembers.mapKeys { CborString(it.key) }
            if (statusListCertificate != null) {
                val listFields = statusFields.getValue(CborString("status_list")) as CborMap
                statusFields = statusFields + (CborString("status_list") to CborMap(listFields +
                    (CborString("certificate") to CborByteString(statusListCertificate))))
            }
            val signedMso = CborMap(mso + (CborString("status") to CborMap(statusFields)))
            val msoBytes = coseCompliantCbor.encodeToByteArray(CborElement.serializer(), signedMso)
            val issuerAuth = CoseSign1.createAndSign(
                protectedHeaders = coseCompliantCbor.decodeFromByteArray<CoseHeaders>(issuerSigned.issuerAuth.protected),
                unprotectedHeaders = issuerSigned.issuerAuth.unprotected,
                payload = byteArrayOf(0xd8.toByte(), 24) + coseCompliantCbor.encodeToByteArray(ByteArraySerializer(), msoBytes),
                signer = issuerKey.toCoseSigner(Cose.Algorithm.ES256),
            )
            issuerSigned = IssuerSigned.fromIssuerSignedLists(requireNotNull(issuerSigned.namespaces), issuerAuth)
        }
        return MdocsCredential(credentialData = buildJsonObject {}, docType = docType,
            signed = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(
                coseCompliantCbor.encodeToByteArray(Document(docType = docType, issuerSigned = issuerSigned))))
    }

    suspend fun sign(
        payload: ByteArray,
        type: String,
        protectedChain: Boolean = true,
        certificate: X509Certificate = statusSigner,
    ): ByteArray = CoseSign1.createAndSign(
        protectedHeaders = CoseHeaders(algorithm = Cose.Algorithm.ES256, type = CoseContentType.AsString(type),
            x5chain = listOf(CoseCertificate(certificate.encodedDer.toByteArray())).takeIf { protectedChain }),
        unprotectedHeaders = CoseHeaders(x5chain = listOf(CoseCertificate(certificate.encodedDer.toByteArray())).takeUnless { protectedChain }),
        payload = payload, signer = statusKey.toCoseSigner(Cose.Algorithm.ES256),
    ).toTagged()

    suspend fun statusList(
        uri: String,
        value: UInt = 0u,
        bits: Int = 1,
        expiry: Long? = (at + 1.hours).epochSeconds,
        protectedChain: Boolean = true,
        certificate: X509Certificate = statusSigner,
    ): ByteArray = sign(
        coseCompliantCbor.encodeToByteArray(StatusToken(uri, expiry, at.epochSeconds,
            IETFStatusContent(bits, TokenStatusListCodec.encode(listOf(IndexedStatus(0, value)), bits, 16)))),
        "application/statuslist+cwt", protectedChain, certificate,
    )

    @Serializable
    private data class StatusToken(
        @CborLabel(2) val sub: String,
        @CborLabel(4) val exp: Long? = null,
        @CborLabel(6) val iat: Long,
        @CborLabel(65533) val statusList: IETFStatusContent,
    )

    suspend fun identifierList(
        uri: String,
        identifiers: List<ByteArray>,
        expiry: Long? = (at + 1.hours).epochSeconds,
        protectedChain: Boolean = true,
        certificate: X509Certificate = statusSigner,
        type: String = "application/identifierlist+cwt",
        editClaims: (CborMap) -> CborMap = { it },
    ): ByteArray {
        val claims = mutableMapOf<CborElement, CborElement>(
            CborInteger(2) to CborString(uri), CborInteger(6) to CborInteger(at.epochSeconds),
            CborInteger(65530) to CborMap(mapOf(CborString("identifiers") to
                CborMap(identifiers.associate { CborByteString(it) to CborMap(emptyMap()) }))),
        )
        expiry?.let { claims[CborInteger(4)] = CborInteger(it) }
        return sign(coseCompliantCbor.encodeToByteArray(CborElement.serializer(), editClaims(CborMap(claims))),
            type, protectedChain, certificate)
    }

    suspend fun unrelatedCertificate(): X509Certificate {
        val foreignCaKey = key("foreign-ca")
        val foreignCa = X509CertificateUtil.createSelfSignedCertificate(foreignCaKey, algorithm) {
            subjectDn = "CN=Foreign CA"; extensionBasicConstraints { cA = true }
        }
        return X509CertificateUtil.createCertificate(foreignCaKey, foreignCa, algorithm) {
            subjectDn = "CN=Foreign status signer"; subjectPublicKey(statusKey)
        }
    }
}
