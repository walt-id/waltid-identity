package id.walt.certificate.x509.builder

import id.walt.certificate.x509.Pkcs10CertificateSigningRequest
import id.walt.certificate.x509.extension.Extension
import id.walt.certificate.x509.extension.MutableExtensionContainer
import kotlinx.io.bytestring.ByteString

/**
 * Mutable request fields for a signer. Set the requested subject and extensions before signing.
 *
 * @constructor Starts with the supplied distinguished name and no requested extensions.
 */
open class Pkcs10CertificateSigningRequestBuilder(subjectDn: String) {

    /** Edit this object to set the subject name and request extensions for the certificate. */
    val requestedCertificate: RequestedCertificateDataBuilder = RequestedCertificateDataBuilder(subjectDn)

    /**
     * Mutable input to the certification request signer. Read encoded fields from the signed request.
     *
     * @constructor Sets the initial subject name. The signer supplies the public key.
     */
    class RequestedCertificateDataBuilder(
        /** Subject distinguished name to encode in the request. */
        override var subjectDn: String
    ) : Pkcs10CertificateSigningRequest.RequestedCertificateData, MutableExtensionContainer {

        /** Always throws on this builder. Read the encoded name from the signed request. */
        override val subjectDnRaw: ByteString
            get() = error("Not available in builder")

        /** Requested extensions keyed by dotted object identifier. The issuer decides which ones to grant. */
        override val extensions: MutableMap<String, Extension> = mutableMapOf()
        /** Always throws on this builder. The signer derives the public key from the holder key. */
        override val subjectPublicKeyInfo: Pkcs10CertificateSigningRequest.SubjectPublicKeyInfo
            get() = error("Not available in builder - will be set when signed.")
    }

}