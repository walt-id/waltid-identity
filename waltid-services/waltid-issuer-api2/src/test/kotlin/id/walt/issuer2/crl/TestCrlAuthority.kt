package id.walt.issuer2.crl

import id.walt.issuer2.config.CrlDistributionConfig
import id.walt.issuer2.config.CrlDistributionPoint
import id.walt.issuer2.testsupport.MetadataCertificateFixture
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.CRLNumber
import org.bouncycastle.asn1.x509.CRLReason
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.X509v2CRLBuilder
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant
import kotlin.time.toJavaInstant

internal class TestCrlAuthority(directory: Path, val start: Instant = Instant.parse("2026-09-01T12:00:00Z")) {
    val end = start + 1.days
    @Volatile var now = start
    val clock = object : Clock { override fun now() = now }
    val source: Path = directory.resolve("test.crl")
    private val issuer = X500Name("CN=Distribution Test CA")
    private val key = MetadataCertificateFixture.generateKey()
    val redisRecordKey = "test.crl:" + MessageDigest.getInstance("SHA-256")
        .digest(issuer.encoded + key.public.encoded).toHexString()
    private val extensions = JcaX509ExtensionUtils()
    private fun signer() = JcaContentSignerBuilder("SHA256withECDSA").build(key.private)

    private lateinit var certificatePem: String

    init {
        issueCertificate(BigInteger.ONE)
    }

    fun issueCertificate(serial: BigInteger) {
        val ca = JcaX509v3CertificateBuilder(issuer, serial, Date.from((start - 1.days).toJavaInstant()),
            Date.from((end + 1.days).toJavaInstant()), issuer, key.public)
            .addExtension(Extension.basicConstraints, true, BasicConstraints(0))
            .addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
            .addExtension(Extension.subjectKeyIdentifier, false, extensions.createSubjectKeyIdentifier(key.public))
            .build(signer())
        certificatePem = MetadataCertificateFixture.pem("CERTIFICATE", ca.encoded)
    }

    fun config(withFile: Boolean, interval: Long = 30) = CrlDistributionConfig(
        listOf(CrlDistributionPoint("test.crl", trustedCaCertificatePem = certificatePem, sourceFile = source.toString().takeIf { withFile })),
        interval,
    )

    fun crl(number: BigInteger, revoked: Boolean = false, thisUpdate: Instant = start, reason: Int = CRLReason.unspecified): ByteArray =
        X509v2CRLBuilder(issuer, Date.from(thisUpdate.toJavaInstant())).apply {
            setNextUpdate(Date.from(end.toJavaInstant()))
            addExtension(Extension.authorityKeyIdentifier, false, extensions.createAuthorityKeyIdentifier(key.public))
            addExtension(Extension.cRLNumber, false, CRLNumber(number))
            if (revoked) addCRLEntry(BigInteger.TEN, Date.from(start.toJavaInstant()), reason)
        }.build(signer()).encoded
}
