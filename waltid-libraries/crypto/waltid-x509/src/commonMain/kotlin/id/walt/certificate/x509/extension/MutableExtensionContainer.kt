package id.walt.certificate.x509.extension

/** Extension input for a certificate or request builder. */
interface MutableExtensionContainer {
    /**
     * Set each extension under its dotted object identifier before signing. Assigning the same key replaces
     * the previous value.
     */
    val extensions: MutableMap<String, Extension>
}