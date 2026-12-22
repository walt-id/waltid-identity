package id.walt.credentials.signatures.sdjwt

import id.walt.credentials.formats.DigitalCredential
import kotlinx.serialization.json.JsonObject

/** Selective disclosure data retained alongside a credential. Protect it as carefully as the original signed token. */
interface SelectivelyDisclosableVerifiableCredential {
    /**
     * Disclosure digest sets grouped by the path to each `_sd` array. Some digests can be decoys.
     */
    val disclosables: Map<String, Set<String>>?

    /** Available disclosures. Verify each digest and obtain consent before sharing its value. */
    val disclosures: List<SdJwtSelectiveDisclosure>?

    /** Combined token as received, when retained. It can reveal more than the holder intends to present. */
    val signedWithDisclosures: String?
    /** Payload before incorporating any supplied disclosures. Use it to locate the signed disclosure digests. */
    val originalCredentialData: JsonObject?

    /**
     * Appends the supplied disclosures to the signed token using their preserved wire text. Missing signed
     * input throws. Choose only approved, matching disclosures and include required parents. This helper
     * performs no selection or digest checks. With a nonempty list it ends at the last disclosure. Use the
     * wallet presentation flow for protocol framing and any required key-binding proof.
     */
    fun disclose(credential: DigitalCredential, attributes: List<SdJwtSelectiveDisclosure>): String {
        checkNotNull(credential.signed) { "Credential has to be signed to be able to disclose" }
        // Use each disclosure's preserved original wire encoding (the issuer hashed exactly these
        // bytes into the `_sd` digests). Re-serializing [salt, name, value] can differ byte-for-byte
        // and would yield digests that no longer match, causing verifiers to reject the disclosure.
        return "${credential.signed}~${attributes.joinToString("~") { it.encoded }}"
    }

    /** Requires a digest map and original payload whenever a disclosure list is present. Digest verification is separate. */
    fun selfCheck() {
        if (disclosures != null) {
            require(disclosables != null) { "Disclosures available, without any disclosables in SD credential?" }
            require(originalCredentialData != null) { "Disclosures available, but no original credential data set?" }
        }
    }
}
