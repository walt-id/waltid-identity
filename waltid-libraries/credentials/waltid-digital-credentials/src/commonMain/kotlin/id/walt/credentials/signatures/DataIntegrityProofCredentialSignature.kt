package id.walt.credentials.signatures

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * A parsed W3C Data Integrity proof. The shared credential signature verifier does not verify this form.
 *
 * @constructor Preserve the proof object for a verifier that supports its cryptosuite.
 */
@Serializable
@SerialName("signature-dip")
data class DataIntegrityProofCredentialSignature(
    /** Proof object including the cryptosuite-specific fields supplied by the issuer. */
    val signature: JsonObject,
    //override var signerKey: Key,
) : CredentialSignature() {
}
