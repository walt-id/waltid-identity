package id.walt.certificate.x509.extension

/** Access to certificate extensions or to extensions requested in a certification request. */
interface ExtensionContainer {
    /**
     * Extensions indexed by dotted object identifier. A missing entry supplies no evidence for that
     * extension.
     */
    val extensions: Map<String, Extension>
}