package id.walt.certificate.x509.extension

/**
 * One X.509 extension under [RFC 5280 §4.2](https://www.rfc-editor.org/rfc/rfc5280.html#section-4.2).
 * Interpret the value according to its identifier.
 */
interface Extension {
    /** Dotted object identifier that defines the extension syntax and meaning. */
    val oid: String
    /** If true, a validator must reject the certificate when it cannot process the extension. */
    val critical: Boolean
}