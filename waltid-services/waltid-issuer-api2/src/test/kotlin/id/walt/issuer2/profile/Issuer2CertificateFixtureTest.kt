package id.walt.issuer2.profile

import id.walt.certificate.x509.extension.CrlDistributionPointsExtension.Companion.extensionCrlDistributionPoints
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.profile.EtsiPidProviderX509CertificateProfile
import id.walt.certificate.x509.profile.IsoDocumentSignerX509CertificateProfile
import id.walt.certificate.x509.validation.X509SingleCertificateValidator
import id.walt.commons.config.ConfigManager
import id.walt.issuer2.config.Issuer2ProfilesConfig
import id.walt.issuer2.config.Issuer2ServiceConfig
import id.walt.issuer2.config.registerIssuer2ConfigDecoders
import id.walt.issuer2.testsupport.Issuer2CredentialScenarios
import id.walt.issuer2.testsupport.MetadataCertificateFixture
import id.walt.issuer2.testsupport.clearIssuer2TestEnvironment
import id.walt.openid4vci.metadata.issuer.signing.MetadataSigningMethod
import id.walt.openid4vci.metadata.issuer.signing.SignedMetadataConfig
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.cert.X509CRL
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECPrivateKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class Issuer2CertificateFixtureTest {

    @TempDir
    lateinit var temporaryDirectory: Path

    @AfterEach
    fun clearConfig() = clearIssuer2TestEnvironment()

    @Test
    fun `EUDI credential profiles share the metadata signing key and certificate`() {
        val fixture = MetadataCertificateFixture()
        val fixturePublicKey = fixture.keyPair.public as ECPublicKey
        val fixturePrivateKey = fixture.keyPair.private as ECPrivateKey
        val fixtureKey = buildJsonObject {
            put("type", "jwk")
            putJsonObject("jwk") {
                put("kty", "EC")
                put("crv", "P-256")
                put("x", fixturePublicKey.w.affineX.toBase64Url(32))
                put("y", fixturePublicKey.w.affineY.toBase64Url(32))
                put("d", fixturePrivateKey.s.toBase64Url(32))
            }
        }
        val fixtureSigning = fixture.config()
        val profileIds = listOf("identityCredentialSdJwtEudi", "isoPhotoIdEudi", "eudiPidSdJwt")
        val profileFile = temporaryDirectory.resolve("issuer2-profiles.conf")
        Files.writeString(profileFile, """
            defaultEudiIssuerKey = $fixtureKey
            defaultEudiIssuerX5chain = ${Json.encodeToString(fixtureSigning.certificateChainPem)}
            profiles {
                ${profileIds.joinToString("\n") { id -> """
                    $id {
                        name = "$id"
                        credentialConfigurationId = "$id"
                        issuerKey = ${'$'}{defaultEudiIssuerKey}
                        x5Chain = ${'$'}{defaultEudiIssuerX5chain}
                        credentialData = {}
                    }
                """ }}
            }
        """.trimIndent())
        val serviceFile = temporaryDirectory.resolve("issuer-service.conf")
        Files.writeString(serviceFile, """
            baseUrl = "https://issuer.example"
            signedMetadata = ${Json.encodeToString(SignedMetadataConfig.serializer(), SignedMetadataConfig(fixtureSigning))}
        """.trimIndent())
        clearIssuer2TestEnvironment()
        registerIssuer2ConfigDecoders()
        System.setProperty("config.file.issuer-service", serviceFile.toString())
        System.setProperty("config.file.issuer2-profiles", profileFile.toString())
        ConfigManager.registerConfig("issuer-service", Issuer2ServiceConfig::class)
        ConfigManager.registerConfig("issuer2-profiles", Issuer2ProfilesConfig::class)
        ConfigManager.loadConfigs()
        val profiles = ConfigManager.getConfig<Issuer2ProfilesConfig>()
        val metadata = assertIs<MetadataSigningMethod.X509Chain>(
            ConfigManager.getConfig<Issuer2ServiceConfig>().signedMetadata?.signingMethod,
        )
        val leaf = readCertificate(metadata.certificateChainPem.first())
        val privateKeyDer = Base64.getMimeDecoder().decode(metadata.privateKeyPem
            .replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", ""))
        val metadataKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(privateKeyDer)) as ECPrivateKey
        assertEquals(metadata.certificateChainPem.map(String::trim), profiles.defaultEudiIssuerX5chain.map(String::trim))
        val key = assertNotNull(profiles.defaultEudiIssuerKey).getValue("jwk").jsonObject
        val scalar = BigInteger(1, Base64.getUrlDecoder().decode(key.getValue("d").jsonPrimitive.content))
        val publicKey = leaf.publicKey as ECPublicKey
        val privateKey = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(scalar, publicKey.params))
        assertEquals(metadataKey.s, scalar)
        assertEquals(publicKey.w.affineX.toBase64Url(32), key.getValue("x").jsonPrimitive.content)
        assertEquals(publicKey.w.affineY.toBase64Url(32), key.getValue("y").jsonPrimitive.content)

        // Prove that the configured private key actually signs for the certificate's public key.
        val message = "OSS EUDI signing fixture".toByteArray()
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(message)
            sign()
        }
        assertTrue(Signature.getInstance("SHA256withECDSA").run {
            initVerify(leaf.publicKey)
            update(message)
            verify(signature)
        })
        for (id in profileIds) {
            val profile = profiles.profiles.getValue(id)
            assertEquals(profiles.defaultEudiIssuerKey, profile.issuerKey, "$id signing key")
            assertEquals(profiles.defaultEudiIssuerX5chain, profile.x5Chain, "$id certificate chain")
            assertNull(profile.issuerDid, "$id must not reference the old signing key's DID")
        }
    }

    @Test
    fun `issuer2 certificate fixtures use purpose-specific AT leaves`() = runTest {
        clearIssuer2TestEnvironment()
        registerIssuer2ConfigDecoders()

        val repoRoot = repositoryRoot()
        val serviceModule = repoRoot.resolve("waltid-services/waltid-issuer-api2")
        val profilesConfig = loadProfiles(serviceModule.resolve("config/issuer2-profiles.conf"))
        val mdocChain = profilesConfig.defaultMdocIssuerX5chain
        val signerPem = mdocChain.single()
        val documentSigner = X509CertificateUtil.parseCertificatePem(signerPem)
        val validation = X509SingleCertificateValidator(listOf(IsoDocumentSignerX509CertificateProfile))
            .validate(documentSigner)
        assertTrue(validation.valid, "defaultMdocIssuerX5chain: ${validation.errorLog.map { it.message }}")
        assertEquals(
            false,
            documentSigner.data.extensionBasicConstraints?.critical,
            "defaultMdocIssuerX5chain must explicitly include noncritical Basic Constraints",
        )

        val pid = profilesConfig.profiles.getValue("eudiPidMdoc")
        val pidSigner = X509CertificateUtil.parseCertificatePem(assertNotNull(pid.x5Chain).single())
        val pidValidation = X509SingleCertificateValidator(listOf(EtsiPidProviderX509CertificateProfile)).validate(pidSigner)
        assertTrue(pidValidation.valid, "Bundled PID signer: ${pidValidation.errorLog.map { it.message }}")
        assertEquals(documentSigner.data.subjectPublicKeyInfo.encodedDer, pidSigner.data.subjectPublicKeyInfo.encodedDer)
        assertEquals(profilesConfig.defaultIssuerKey, pid.issuerKey)

        val config = ConfigManager.ConfigData("issuer-service", Issuer2ServiceConfig::class)
        System.setProperty("config.file.${config.id}", serviceModule.resolve("config/issuer-service.conf").toString())
        val service = ConfigManager.loadConfig(config, emptyArray()).getOrThrow() as Issuer2ServiceConfig
        val point = assertNotNull(service.crlDistribution).points.single { it.name == "oss-issuer2-test-iaca.crl" }
        val root = readCertificate(point.trustedCaCertificatePem)
        assertEquals(root, readCertificate(Files.readString(serviceModule.resolve("config/trust/oss-issuer2-test-iaca.pem"))))
        val sdJwtRoot = readCertificate(Files.readString(repoRoot.resolve(
            "waltid-services/waltid-openid4vp-conformance-runners/src/test/resources/certs/issuer2-haip-root-ca.pem",
        )))
        val der = Base64.getDecoder().decode(assertNotNull(point.sourceDerBase64))
        assertContentEquals(Files.readAllBytes(serviceModule.resolve("config/crl/oss-issuer2-test-iaca.crl")), der)
        val crl = der.inputStream().use {
            CertificateFactory.getInstance("X.509").generateCRL(it) as X509CRL
        }
        val composeConfig = repoRoot.resolve("docker-compose/issuer-api2/config/issuer-service.conf")
        System.setProperty("config.file.${config.id}", composeConfig.toString())
        val composeService = ConfigManager.loadConfig(config, arrayOf("--baseUrl=http://localhost:7005")).getOrThrow() as Issuer2ServiceConfig
        val pidPoint = assertNotNull(service.crlDistribution).points.single { it.name == "oss-issuer2-demo-pid-ca.crl" }
        assertEquals(pidPoint, assertNotNull(composeService.crlDistribution).points.single { it.name == pidPoint.name })
        val pidAuthority = readCertificate(pidPoint.trustedCaCertificatePem)
        assertContentEquals(Files.readAllBytes(serviceModule.resolve("config/trust/oss-issuer2-demo-pid-ca.cer")), pidAuthority.encoded)
        val leaf = readCertificate(assertNotNull(pid.x5Chain).single())
        assertEquals(pidAuthority.subjectX500Principal, leaf.issuerX500Principal)
        leaf.verify(pidAuthority.publicKey)
        val pidCrlDer = Base64.getDecoder().decode(assertNotNull(pidPoint.sourceDerBase64))
        assertContentEquals(Files.readAllBytes(serviceModule.resolve("config/crl").resolve(pidPoint.name)), pidCrlDer)
        val pidCrl = CertificateFactory.getInstance("X.509").generateCRL(pidCrlDer.inputStream()) as X509CRL
        pidCrl.verify(pidAuthority.publicKey)
        assertFalse(pidCrl.isRevoked(leaf))
        val locations = assertNotNull(pidSigner.data.extensionCrlDistributionPoints).distributionPoints.single()
        assertTrue(locations.distributionPointFullName.orEmpty().any { it.value == "http://issuer2.demo.walt.id/crl/${pidPoint.name}" })

        val composePoint = assertNotNull(composeService.crlDistribution).points.single { it.name == point.name }
        assertEquals(root, readCertificate(composePoint.trustedCaCertificatePem))
        assertContentEquals(crl.encoded, Base64.getDecoder().decode(assertNotNull(composePoint.sourceDerBase64)))
        crl.verify(root.publicKey)
        assertEquals(root.subjectX500Principal, crl.issuerX500Principal)
        assertEquals(
            Duration.ofDays(90),
            Duration.between(crl.thisUpdate.toInstant(), crl.nextUpdate.toInstant()),
            "The bundled demo CRL must cover the full 90-day renewal interval",
        )
        assertFalse(crl.isRevoked(readCertificate(signerPem)))
        assertFalse(crl.isRevoked(readCertificate(profilesConfig.defaultHaipMdocIssuerX5chain.single())))
        assertTrue(root.subjectX500Principal.name.contains("C=AT"))
        assertEquals(0, root.basicConstraints)
        assertTrue(assertNotNull(root.keyUsage)[5], "IACA must allow certificate signing")
        assertTrue(assertNotNull(root.keyUsage)[6], "IACA must allow CRL signing")

        assertLeaf(
            signerPem,
            "defaultMdocIssuerX5chain",
            root,
            expectedX = DEFAULT_KEY_X,
            expectedY = DEFAULT_KEY_Y,
            mdoc = true,
        )
        assertLeaf(
            profilesConfig.defaultIssuerX5chain.single(),
            "defaultIssuerX5chain",
            sdJwtRoot,
            expectedX = DEFAULT_KEY_X,
            expectedY = DEFAULT_KEY_Y,
            mdoc = false,
        )
        assertLeaf(
            profilesConfig.defaultHaipMdocIssuerX5chain.single(),
            "defaultHaipMdocIssuerX5chain",
            root,
            expectedX = HAIP_KEY_X,
            expectedY = HAIP_KEY_Y,
            mdoc = true,
        )
        assertLeaf(
            profilesConfig.defaultHaipIssuerX5chain.single(),
            "defaultHaipIssuerX5chain",
            sdJwtRoot,
            expectedX = HAIP_KEY_X,
            expectedY = HAIP_KEY_Y,
            mdoc = false,
        )

        val compose = loadProfiles(repoRoot.resolve("docker-compose/issuer-api2/config/issuer2-profiles.conf"))
        assertEquals(profilesConfig.defaultIssuerX5chain, compose.defaultIssuerX5chain, "Compose default SD-JWT chain")
        assertEquals(mdocChain, compose.defaultMdocIssuerX5chain, "Compose default mdoc chain")
        assertEquals(pid.x5Chain, compose.profiles.getValue("eudiPidMdoc").x5Chain, "Compose PID signer")
        val mdlProfile = Issuer2CredentialScenarios.ISO_MDL_PROFILE_ID
        assertEquals(mdocChain, profilesConfig.profiles.getValue(mdlProfile).x5Chain, "Bundled mDL signer")
        assertEquals(mdocChain, compose.profiles.getValue(mdlProfile).x5Chain, "Compose mDL signer")
    }

    private fun loadProfiles(file: Path): Issuer2ProfilesConfig {
        val config = ConfigManager.ConfigData("issuer2-profiles", Issuer2ProfilesConfig::class)
        System.setProperty("config.file.${config.id}", file.toString())
        return ConfigManager.loadConfig(config, emptyArray()).getOrThrow() as Issuer2ProfilesConfig
    }

    private fun assertLeaf(
        pem: String,
        label: String,
        root: X509Certificate,
        expectedX: String,
        expectedY: String,
        mdoc: Boolean,
    ) {
        val leaf = readCertificate(pem)
        leaf.verify(root.publicKey)

        assertTrue(leaf.subjectX500Principal.name.contains("C=AT"), "$label must use AT")
        assertFalse(leaf.subjectX500Principal == leaf.issuerX500Principal, "$label must not be self-signed")
        assertEquals(-1, leaf.basicConstraints, "$label must be an end-entity certificate")
        assertTrue(assertNotNull(leaf.keyUsage)[0], "$label must allow digital signatures")
        assertTrue(leaf.criticalExtensionOIDs.contains(KEY_USAGE_OID), "$label key usage must be critical")
        assertNotNull(leaf.getExtensionValue(SUBJECT_KEY_IDENTIFIER_OID), "$label must contain SKI")
        assertNotNull(leaf.getExtensionValue(AUTHORITY_KEY_IDENTIFIER_OID), "$label must contain AKI")
        assertNotNull(leaf.getExtensionValue(ISSUER_ALT_NAME_OID), "$label must contain issuerAltName")
        assertNotNull(leaf.getExtensionValue(CRL_DISTRIBUTION_POINTS_OID), "$label must contain a CRL distribution point")

        val remaining = Duration.between(Instant.now(), leaf.notAfter.toInstant())
        assertTrue(remaining > Duration.ofDays(30), "$label expires in fewer than 30 days")
        assertTrue(
            Duration.between(leaf.notBefore.toInstant(), leaf.notAfter.toInstant()) <= Duration.ofDays(457),
            "$label exceeds the ISO mdoc maximum leaf validity",
        )

        val extendedKeyUsage = leaf.extendedKeyUsage.orEmpty()
        if (mdoc) {
            val signer = X509CertificateUtil.parseCertificatePem(pem)
            assertEquals(false, signer.data.extensionBasicConstraints?.critical)
            val point = assertNotNull(signer.data.extensionCrlDistributionPoints).distributionPoints.single()
            assertEquals("https://issuer2.demo.walt.id/crl/oss-issuer2-test-iaca.crl",
                assertNotNull(point.distributionPointFullName).single().value)
            assertTrue(MDOC_DOCUMENT_SIGNER_EKU in extendedKeyUsage, "$label must contain the mdoc DS EKU")
            assertTrue(leaf.criticalExtensionOIDs.contains(EXTENDED_KEY_USAGE_OID), "$label EKU must be critical")
        } else {
            assertFalse(MDOC_DOCUMENT_SIGNER_EKU in extendedKeyUsage, "$label must not use the mdoc DS EKU")
            assertFalse(TLS_CLIENT_AUTH_EKU in extendedKeyUsage, "$label must not use the TLS client-auth EKU")
        }

        val publicKey = leaf.publicKey as ECPublicKey
        assertEquals(expectedX, publicKey.w.affineX.toBase64Url(32), "$label public key x")
        assertEquals(expectedY, publicKey.w.affineY.toBase64Url(32), "$label public key y")
    }

    private fun readCertificate(pem: String): X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(pem.toByteArray())) as X509Certificate

    private fun BigInteger.toBase64Url(size: Int): String {
        val unsigned = toByteArray().let { if (it.size > size) it.copyOfRange(it.size - size, it.size) else it }
        val padded = ByteArray(size)
        unsigned.copyInto(padded, destinationOffset = size - unsigned.size)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(padded)
    }

    private fun repositoryRoot(): Path = listOf(Path.of("../.."), Path.of("."), Path.of("waltid-identity"))
        .map { it.toAbsolutePath().normalize() }
        .firstOrNull { Files.isDirectory(it.resolve("waltid-services/waltid-issuer-api2")) }
        ?: error("Could not locate the Identity repository")

    private companion object {
        const val DEFAULT_KEY_X = "G0RINBiF-oQUD3d5DGnegQuXenI29JDaMGoMvioKRBM"
        const val DEFAULT_KEY_Y = "ed3eFGs2pEtrp7vAZ7BLcbrUtpKkYWAT2JPUQK4lN4E"
        const val HAIP_KEY_X = "4GbYM-GfrL8u9J4bPUMd21CiXH2t6PDWVcepxhPtopU"
        const val HAIP_KEY_Y = "a2Z7QWgvLz0nl4KOjstBcowX47VmhUQgaJi_8cMCqas"
        const val KEY_USAGE_OID = "2.5.29.15"
        const val EXTENDED_KEY_USAGE_OID = "2.5.29.37"
        const val SUBJECT_KEY_IDENTIFIER_OID = "2.5.29.14"
        const val AUTHORITY_KEY_IDENTIFIER_OID = "2.5.29.35"
        const val ISSUER_ALT_NAME_OID = "2.5.29.18"
        const val CRL_DISTRIBUTION_POINTS_OID = "2.5.29.31"
        const val MDOC_DOCUMENT_SIGNER_EKU = "1.0.18013.5.1.2"
        const val TLS_CLIENT_AUTH_EKU = "1.3.6.1.5.5.7.3.2"
    }
}
