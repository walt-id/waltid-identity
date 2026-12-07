package id.walt.credentials.representations

import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/**
 * One certificate encoded for a JOSE `x5c` header.
 *
 * @constructor Wrap the supplied text. Decoding and certificate validation are separate.
 */
@Serializable
@JvmInline
value class X5CCertificateString(
    /** Standard Base64 text of DER bytes, without PEM delimiters. */
    val base64Der: String,
)

/**
 * An [X.509 certificate chain](https://www.rfc-editor.org/rfc/rfc7515.html#section-4.1.6) as supplied by a signer.
 *
 * @constructor Preserve the original order. Check the path against independently configured trust anchors.
 */
@Serializable
@JvmInline
value class X5CList(
    /** Signing certificate first, followed by any issuing certificates supplied by the sender. */
    val x5c: List<X5CCertificateString>,
)
