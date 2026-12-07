package id.walt.credentials.signatures

import id.walt.credentials.representations.X5CList
import id.walt.crypto.keys.DirectSerializedKey
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Extracted signer material for a COSE-protected credential. Verify the original signed object separately.
 *
 * @constructor Associate the candidate signer key with any supplied certificates.
 */
@Serializable
@SerialName("signature-cose")
data class CoseCredentialSignature(
    /** Serialized candidate public key. Establish its authority before accepting signatures. */
    val signerKey: DirectSerializedKey,
    /** Certificate chain extracted from the envelope, when available. Validate it under the application’s trust policy. */
    val x5cList: X5CList? = null,
) : CredentialSignature() {
}
