package id.walt.certificate.x509.extension

import kotlinx.io.bytestring.ByteString

/** Both status indicators carry ASN.1 NULL inside the extension value. */
internal class CertificateStatusIndicator(
    override val oid: String,
    override val critical: Boolean,
    val valueDer: ByteString,
) : Extension {
    val isDerNull: Boolean get() = valueDer == DER_NULL

    companion object {
        val DER_NULL = ByteString(0x05, 0x00)
        const val VALIDITY_ASSURED = "0.4.0.194121.2.1"
        const val NO_REVOCATION_AVAILABLE = "2.5.29.56"
        const val FRESHEST_CRL = "2.5.29.46"
    }
}
