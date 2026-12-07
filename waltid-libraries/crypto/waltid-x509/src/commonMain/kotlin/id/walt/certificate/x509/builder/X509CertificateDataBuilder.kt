package id.walt.certificate.x509.builder

import id.walt.certificate.x509.Pkcs10CertificateSigningRequest
import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateSerialNumberGenerator
import id.walt.certificate.x509.extension.Extension
import id.walt.certificate.x509.extension.MutableExtensionContainer
import id.walt.crypto2.keys.Key
import kotlinx.io.bytestring.ByteString
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import id.walt.crypto.keys.Key as Crypto1Key

/**
 * Mutable certificate fields used during signing. Supply either the text or encoded subject name. Use the
 * subject key helpers to select the public key that the signer will encode.
 */
open class X509CertificateDataBuilder private constructor(
    private val serialNumberGenerator: X509CertificateSerialNumberGenerator,
    /** Requested certificate version. The default is version 3. */
    override val version: Int = 3,
    /**
     * Serial number as big-endian signed integer bytes. The default consumes a value from the configured
     * generator.
     */
    override var serialNumberRaw: ByteString = serialNumberGenerator.next(),
    /**
     * Encoded issuer distinguished name. The self-signed helper clears it so the signer uses the subject
     * name.
     */
    override var issuerDnRaw: ByteString,
    private var _subjectDn: String,
    private var _subjectDnRaw: ByteString,
    /** Requested validity interval. Set it explicitly when the issuer or application profile imposes limits. */
    override var validity: X509Certificate.Validity,
    /** Pending public key selection. Use the subject key helpers when signing through X509CertificateUtil. */
    override var subjectPublicKeyInfo: Pkcs10CertificateSigningRequest.SubjectPublicKeyInfo = WaltIdKeySubjectPublicKeyInfoBuilder()
) : X509Certificate.CertificateData, MutableExtensionContainer {

    /**
     * Starts with a text subject name and an encoded issuer name. Set the key explicitly for issuance to
     * another subject.
     */
    constructor(
        serialNumberGenerator: X509CertificateSerialNumberGenerator,
        version: Int = 3,
        serialNumberRaw: ByteString = serialNumberGenerator.next(),
        issuerDnRaw: ByteString,
        subjectDn: String,
        validity: X509Certificate.Validity = defaultValidity(),
        subjectPublicKeyInfo: Pkcs10CertificateSigningRequest.SubjectPublicKeyInfo = WaltIdKeySubjectPublicKeyInfoBuilder()
    ) : this(
        serialNumberGenerator,
        version,
        serialNumberRaw,
        issuerDnRaw,
        subjectDn,
        ByteString(),
        validity,
        subjectPublicKeyInfo
    )

    /**
     * Starts with encoded names to preserve their representation. Set the key explicitly for issuance to
     * another subject.
     */
    constructor(
        serialNumberGenerator: X509CertificateSerialNumberGenerator,
        version: Int = 3,
        serialNumberRaw: ByteString = serialNumberGenerator.next(),
        issuerDnRaw: ByteString,
        subjectDnRaw: ByteString,
        validity: X509Certificate.Validity = defaultValidity(),
        subjectPublicKeyInfo: Pkcs10CertificateSigningRequest.SubjectPublicKeyInfo = WaltIdKeySubjectPublicKeyInfoBuilder()
    ) : this(
        serialNumberGenerator,
        version,
        serialNumberRaw,
        issuerDnRaw,
        "",
        subjectDnRaw,
        validity,
        subjectPublicKeyInfo
    )

    /**
     * Text subject name. Assigning it clears the encoded form. Empty when the caller supplied encoded
     * bytes.
     */
    override var subjectDn: String
        get() = _subjectDn
        set(value) {
            _subjectDn = value
            _subjectDnRaw = ByteString()
        }

    /** Encoded subject name. Assigning it clears the text form. Empty when the caller supplied text. */
    override var subjectDnRaw: ByteString
        get() = _subjectDnRaw
        set(value) {
            _subjectDn = ""
            _subjectDnRaw = value
        }

    /** Always throws on the builder. Supply the encoded issuer name through issuerDnRaw. */
    override val issuerDn: String
        get() = error("Not allowed, raw value must be provided")

    /**
     * Extensions to include, keyed by dotted object identifier. Check each extension against the intended
     * certificate profile.
     */
    override val extensions: MutableMap<String, Extension> = mutableMapOf()

    /**
     * Uses the signing key as the subject key for a self-signed certificate. Replaces the previous
     * selection.
     */
    fun subjectPublicKeySelfSigned(): Unit {
        subjectPublicKeyInfo = WaltIdKeySubjectPublicKeyInfoBuilder()
    }

    /** Selects the public part of a crypto2 key for the certificate. Replaces the previous selection. */
    fun subjectPublicKey(key: Key): Unit {
        subjectPublicKeyInfo = WaltIdKeySubjectPublicKeyInfoBuilder(key)
    }

    /**
     * Selects a legacy subject key for use with the legacy issuer overload. Replaces the previous
     * selection.
     */
    fun subjectPublicKey(key: Crypto1Key): Unit {
        subjectPublicKeyInfo = WaltIdKeySubjectPublicKeyInfoBuilder(key)
    }

    /**
     * Selects existing subject public key information, for example from an authorized request. Replaces the
     * previous selection.
     */
    fun subjectPublicKey(spki: Pkcs10CertificateSigningRequest.SubjectPublicKeyInfo): Unit {
        subjectPublicKeyInfo = WaltIdKeySubjectPublicKeyInfoBuilder(spki)
    }

    /**
     * Records which key the signer should encode. Only the selection fields are usable here. Read the
     * resolved algorithm, key bytes and encodings from the finished certificate.
     */
    class WaltIdKeySubjectPublicKeyInfoBuilder private constructor(
        /** True when the signer should use its own public key. The explicit key fields are then null. */
        val selfSigned: Boolean,
        /** Selected legacy subject key, or null for any other selection. */
        val crypto1key: Crypto1Key?,
        /** Selected crypto2 subject key, or null for any other selection. */
        val key: Key?,
        /** Explicit public key information, or null when the signer must derive it from a key. */
        val spki: Pkcs10CertificateSigningRequest.SubjectPublicKeyInfo?
    ) : X509Certificate.SubjectPublicKeyInfo {

        /** Records public key information already obtained from the subject. */
        constructor(spki: Pkcs10CertificateSigningRequest.SubjectPublicKeyInfo) : this(false, null, null, spki)
        /** Records a legacy key for public key export during signing. */
        constructor(crypto1key: Crypto1Key) : this(false, crypto1key, null, null)
        /** Records a crypto2 key for public key export during signing. */
        constructor(key: Key) : this(false, null, key, null)
        /** Defers to the signing key for a self-signed certificate. */
        constructor() : this(true, null, null, null)

        /** Always throws here. Read the algorithm name from the finished certificate. */
        override val algorithmName: String
            get() = error("needs to be taken from issuer key")
        /** Always throws here. Read the algorithm identifier from the finished certificate. */
        override val algorithmOid: String
            get() = error("needs to be taken from issuer key")
        /** Always throws here. Read any curve identifier from the finished certificate. */
        override val ellipticCurveOid: String
            get() = error("needs to be taken from issuer key")
        /** Always throws here. Read any RSA modulus size from the finished certificate. */
        override val rsaKeyLengthBits: Int?
            get() = error("needs to be taken from issuer key")
        /** Always throws here. Read the public key bytes from the finished certificate. */
        override val keyValueRaw: ByteString
            get() = error("needs to be taken from issuer key")
        /** Always throws here. Read the encoded public key information from the finished certificate. */
        override val encodedDer: ByteString
            get() = error("needs to be taken from issuer key")
    }

    /** Provides the initial time interval used by the certificate builders. */
    companion object {
        /** Returns an interval starting at the current system time and ending about 30 days later. */
        fun defaultValidity(): X509Certificate.Validity = X509Certificate.Validity(
            notBefore = Clock.System.now(),
            notAfter = Clock.System.now() + 30.days,
        )
    }
}