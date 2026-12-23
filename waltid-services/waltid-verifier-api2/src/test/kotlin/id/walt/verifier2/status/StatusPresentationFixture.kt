@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package id.walt.verifier2.status

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.builder.X509CertificateDataBuilder
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.CrlDistributionPointsExtension.Companion.extensionCrlDistributionPoints
import id.walt.certificate.x509.extension.ExtendedKeyUsageExtension.Companion.extensionExtendedKeyUsage
import id.walt.certificate.x509.extension.SubjectAlternativeNameExtension.Companion.extensionSan
import id.walt.certificate.x509.extension.SubjectKeyIdentifierExtension.Companion.extensionSubjectKeyIdentifier
import id.walt.certificate.x509.profile.EtsiPidProviderX509CertificateProfile.profileEtsiPidProviderCertificate
import id.walt.certificate.x509.profile.IsoDocumentSignerX509CertificateProfile.profileDocumentSignerCertificate
import id.walt.cose.*
import id.walt.credentials.CredentialParser
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.signatures.sdjwt.SdJwtSelectiveDisclosure
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.jose.exportPublicJwkObject
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import id.walt.policies2.vc.policies.ETSITrustListPolicy
import id.walt.policies2.vc.policies.VicalPolicy
import id.walt.vical.CertificateInfo
import id.walt.vical.Vical
import id.walt.vical.VicalData
import kotlin.io.encoding.Base64
import kotlin.time.Instant
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.cbor.*
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.*

internal enum class IssuanceProfile(val vct: String, val docType: String, val issuanceService: String) {
    GERMAN_PID("urn:eudi:pid:de:1", "eu.europa.ec.eudi.pid.1", "http://uri.etsi.org/19602/SvcType/PID/Issuance"),
    TENANT("https://issuer.example/identity", "org.example.identity.1", "https://issuer.example/services/issuance"),
}

internal enum class ListFormat(val mediaType: String) {
    JWT("application/statuslist+jwt"), CWT("application/statuslist+cwt"),
}

internal data class Signer(val key: SoftwareKey, val certificate: X509Certificate) {
    val leaf: String get() = Base64.encode(certificate.encodedDer.toByteArray())

    suspend fun jwt(type: String, claims: String): String = CompactJws.sign(
        claims.encodeToByteArray(), key, JwsAlgorithm.ES256,
        protectedHeader = buildJsonObject {
            put("typ", type)
            putJsonArray("x5c") { add(leaf) }
        },
    )
}

internal class StatusPresentationFixture(val profile: IssuanceProfile) {
    private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
    private val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
    private lateinit var now: Instant
    private val until get() = now + 1.hours
    lateinit var holder: Key
        private set
    lateinit var reader: Signer
        private set
    lateinit var readerCa: Signer
        private set
    lateinit var trust: ETSITrustListPolicy
        private set
    private lateinit var documentAuthority: Signer
    private lateinit var documentSigner: Signer
    private lateinit var issuer: Signer
    private lateinit var statusSigner: Signer

    suspend fun initialize() {
        holder = newKey("holder")
        readerCa = signer("Reader CA")
        reader = signer("Reader", readerCa)
        val root = signer("Issuer root")
        val issuanceCa = if (profile == IssuanceProfile.GERMAN_PID) signer("PID issuance", root) {
            subjectDn = "CN=PID issuance,O=Example,C=DE"
            extensionBasicConstraints { cA = true }
        } else root
        val revocationCa = if (profile == IssuanceProfile.GERMAN_PID) signer("PID revocation", root) { extensionBasicConstraints { cA = true } } else root
        documentAuthority = issuanceCa
        issuer = signer("Issuer", issuanceCa) { extensionSan { addDnsName("issuer.example") } }
        documentSigner = signer("Document signer", issuanceCa) { key ->
            if (profile == IssuanceProfile.GERMAN_PID) {
                profileEtsiPidProviderCertificate(
                    subjectKey = key, subjectDn = "CN=PID signer,O=Example,OrganizationIdentifier=VATDE-123456789,C=DE",
                    certificatePolicyOids = listOf("0.4.0.194112.1.1"), caIssuerUri = "https://issuer.example/ca",
                )
                extensionCrlDistributionPoints { addUriDistributionPoint("http://issuer.example/crl") }
            } else {
                profileDocumentSignerCertificate(
                    crlDistributionPointUri = "https://issuer.example/crl", issuerUri = "https://issuer.example",
                    subjectKey = key, subjectDnCountryCode = "DE", subjectDnCommonName = "Document signer",
                )
            }
        }
        statusSigner = signer("Status", revocationCa) {
            extensionSan { addDnsName("issuer.example") }
            if (profile == IssuanceProfile.TENANT) extensionExtendedKeyUsage { addKeyUsage("1.3.6.1.5.5.7.3.45") }
        }
        now = Clock.System.now()
        val seal = signer("List seal")
        trust = ETSITrustListPolicy(
            trustLists = listOf(seal.jwt("JWT", providerList(issuanceCa, revocationCa))),
            expectedServiceType = profile.issuanceService,
            requireAuthenticated = true,
            trustedSourceSignerCertificates = listOf(seal.leaf),
        )
    }

    private suspend fun newKey(name: String): SoftwareKey = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
        id = KeyId(name), spec = KeySpec.Ec(EcCurve.P256), usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
    ))

    private suspend fun signer(
        name: String, parent: Signer? = null, configure: X509CertificateDataBuilder.(Key) -> Unit = {},
    ): Signer {
        val key = newKey(name)
        val dn = "CN=$name,C=DE"
        val cert = if (parent == null) X509CertificateUtil.createSelfSignedCertificate(key, algorithm) {
            subjectDn = dn
            extensionSubjectKeyIdentifier()
            extensionBasicConstraints { cA = true }
        } else X509CertificateUtil.createCertificate(parent.key, parent.certificate, algorithm) {
            subjectDn = dn
            subjectPublicKey(key)
            configure(key)
        }
        return Signer(key, cert)
    }

    suspend fun vicalForDocumentAuthority(docType: String, includeRenewedCertificate: Boolean = false): VicalPolicy {
        val authority = documentAuthority.certificate
        val certificates = mutableListOf(authority)
        if (includeRenewedCertificate) {
            certificates += X509CertificateUtil.createSelfSignedCertificate(documentAuthority.key, algorithm) {
                subjectDn = authority.data.subjectDn
                extensionSubjectKeyIdentifier()
                extensionBasicConstraints { cA = true }
            }
            check(certificates.distinctBy { it.fingerprintSha256 }.size == 2)
            check(certificates.all { X509CertificateUtil.validateCertificateChain(listOf(documentSigner.certificate), it).valid })
        }
        val entries = certificates.map { certificate ->
            CertificateInfo(
                certificate = certificate.encodedDer.toByteArray(),
                serialNumber = certificate.data.serialNumberRaw.toByteArray(),
                ski = requireNotNull(certificate.data.extensionSubjectKeyIdentifier).keyIdentifier.toByteArray(),
                docType = listOf(docType),
            )
        }
        val signer = signer("VICAL signer")
        val signed = Vical.createAndSign(
            vicalData = VicalData(vicalProvider = "Example provider", date = now, certificateInfos = entries),
            key = signer.key, algorithmId = Cose.Algorithm.ES256,
            signerCertificateChain = listOf(CoseCertificate(signer.certificate.encodedDer.toByteArray())),
        )
        return VicalPolicy(vical = Base64.encode(signed.toTaggedCbor()), enableDocumentTypeValidation = true)
    }

    private fun providerList(issuance: Signer, revocation: Signer): String {
        val pid = profile == IssuanceProfile.GERMAN_PID
        val listType = if (pid) "http://uri.etsi.org/19602/LoTEType/EUPIDProvidersList" else "https://issuer.example/lists/providers"
        val approach = if (pid) "http://uri.etsi.org/19602/PIDProvidersList/StatusDetn/EU" else "https://issuer.example/status"
        val entityUri = if (pid) "http://uri.etsi.org/19602/ListOfTrustedEntities/PIDProvider/DE" else "https://issuer.example/provider"
        fun service(role: String, ca: Signer) = """
            {"ServiceInformation":{"ServiceName":[{"lang":"en","value":"$role"}],
             "ServiceTypeIdentifier":"$role",
             ${if (pid) "" else """"ServiceStatus":"http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted","""}
             "ServiceDigitalIdentity":{"X509Certificates":[{"val":"${ca.leaf}"}]}}}
        """
        val services = listOfNotNull(service(profile.issuanceService, issuance),
            if (pid) service("http://uri.etsi.org/19602/SvcType/PID/Revocation", revocation) else null)
        return """
            {"LoTE":{"ListAndSchemeInformation":{
              "LoTEVersionIdentifier":1,"LoTESequenceNumber":1,"SchemeTerritory":"DE",
              "LoTEType":"$listType",
              "StatusDeterminationApproach":"$approach",
              "SchemeOperatorName":[{"lang":"en","value":"Example operator"}],
              "ListIssueDateTime":"$now","NextUpdate":"${now + 30.days}"},
             "TrustedEntitiesList":[{"TrustedEntityInformation":{
              "TEName":[{"lang":"en","value":"Example provider"}],
              "TEAddress":{"TEPostalAddress":[{"lang":"en","StreetAddress":"1 Example St","Locality":"Berlin","Country":"DE"}],
                           "TEElectronicAddress":[{"lang":"en","uriValue":"mailto:provider@example.org"}]},
              "TEInformationURI":[{"lang":"en","uriValue":"$entityUri"}]},
              "TrustedEntityServices":[${services.joinToString(",")}]}]}}
        """
    }

    suspend fun sdJwt(uri: String): DigitalCredential {
        val disclosure = SdJwtSelectiveDisclosure("synthetic-test-salt", "family_name", JsonPrimitive("Example"))
        val holderJwk = holder.exportPublicJwkObject()
        val claims = buildJsonObject {
            put("iss", "https://issuer.example")
            put("vct", profile.vct)
            put("iat", now.epochSeconds)
            put("nbf", now.epochSeconds)
            put("exp", until.epochSeconds)
            putJsonObject("cnf") { put("jwk", holderJwk) }
            put("_sd_alg", "sha-256")
            putJsonArray("_sd") { add(disclosure.asHashedFromEncoded()) }
            putJsonObject("status") {
                putJsonObject("status_list") {
                    put("uri", uri)
                    put("idx", 1)
                }
            }
        }
        return CredentialParser.parseOnly(issuer.jwt("dc+sd-jwt", claims.toString()) + "~" + disclosure.encoded + "~")
    }

    suspend fun mdoc(uri: String): DigitalCredential {
        val issued = MdocIssuer.issueUniversal(
            issuerKey = documentSigner.key, signatureAlgorithm = Cose.Algorithm.ES256,
            issuerCertificate = listOf(CoseCertificate(documentSigner.certificate.encodedDer.toByteArray())),
            holderKey = (holder.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk).toCoseKey(),
            docType = profile.docType,
            data = MdocIssuer.MdocUniversalIssuanceData(mapOf(profile.docType to buildJsonObject { put("family_name", "Example") })),
            validFrom = now, validUntil = until, signedAt = now,
            status = Status(statusList = Status.StatusListInfo(1u, UniformResourceIdentifier(uri))),
        )
        val document = Document(docType = profile.docType, issuerSigned = issued)
        return CredentialParser.handleMdocs(Base64.UrlSafe.encode(coseCompliantCbor.encodeToByteArray(document)), base64 = true).second
    }

    suspend fun statusToken(format: ListFormat, uri: String, revoked: Boolean, useIssuer: Boolean): ByteArray {
        val signer = if (useIssuer) issuer else statusSigner
        // Independent zlib vectors for a one-byte list. Index zero is invalid in both lists.
        val compressed = if (revoked) "eJxjBgAABAAE" else "eJxjBAAAAgAC"
        return when (format) {
            ListFormat.JWT -> signer.jwt("statuslist+jwt", buildJsonObject {
                put("iss", if (useIssuer) "https://issuer.example" else "https://issuer.example/pid")
                put("sub", uri)
                put("iat", now.epochSeconds)
                put("exp", until.epochSeconds)
                putJsonObject("status_list") {
                    put("bits", 1)
                    put("lst", compressed)
                }
            }.toString()).encodeToByteArray()
            ListFormat.CWT -> {
                val claims = CborMap(mapOf(
                    CborInteger(2) to CborString(uri), CborInteger(6) to CborInteger(now.epochSeconds),
                    CborInteger(4) to CborInteger(until.epochSeconds), CborInteger(65533) to CborMap(mapOf(
                        CborString("bits") to CborInteger(1), CborString("lst") to CborByteString(Base64.UrlSafe.decode(compressed)),
                    )),
                ))
                CoseSign1.createAndSign(
                    protectedHeaders = CoseHeaders(algorithm = Cose.Algorithm.ES256,
                        type = CoseContentType.AsString(format.mediaType),
                        x5chain = listOf(CoseCertificate(signer.certificate.encodedDer.toByteArray()))),
                    payload = coseCompliantCbor.encodeToByteArray(CborElement.serializer(), claims),
                    signer = signer.key.toCoseSigner(Cose.Algorithm.ES256),
                ).toTagged()
            }
        }
    }
}
