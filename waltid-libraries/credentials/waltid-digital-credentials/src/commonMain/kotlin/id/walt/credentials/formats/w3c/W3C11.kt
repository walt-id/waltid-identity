package id.walt.credentials.formats

import id.walt.credentials.signatures.*
import id.walt.credentials.signatures.sdjwt.SdJwtSelectiveDisclosure
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Credential in the [W3C Verifiable Credentials Data Model 1.1](https://www.w3.org/TR/2022/REC-vc-data-model-20220303/).
 *
 * @constructor Keep the original signed representation and its parsed view together. Construction
 * does not authenticate supplied fields or expand disclosures.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("vc-w3c_1_1")
data class W3C11(
    /** Disclosure digest sets grouped by claim path, when available. Some digests can be decoys. */
    override val disclosables: Map<String, Set<String>>? = null,
    /** Available private disclosures. Select only those approved for a specific request. */
    override val disclosures: List<SdJwtSelectiveDisclosure>? = null,
    /** Original combined SD-JWT when retained. Sharing it can reveal every supplied disclosure. */
    override val signedWithDisclosures: String? = null,

    /** Parsed claim view, which can include values from supplied disclosures. */
    override val credentialData: JsonObject,
    /** Original payload before disclosure expansion, when retained. */
    override val originalCredentialData: JsonObject? = null,

    /** Claimed issuer identifier, if available. Authenticate the signer before relying on it. */
    @EncodeDefault
    override var issuer: String? = null,
    /** Claimed subject identifier, if available. It can differ from the presenter. */
    @EncodeDefault
    override var subject: String? = null,

    /** Parsed signature information, if present. Its presence alone gives no verification result. */
    override val signature: CredentialSignature?,

    /** Signed token or encoded COSE object, when retained. For SD-JWT this contains the issuer JWT alone. */
    override val signed: String?
) : AbstractW3C() {

    /** Maps JWT and SD-JWT to `jwt_vc_json`, Data Integrity to `ldp_vc`, COSE to `vc+cose` and absent signatures to `unsigned`. */
    override val format: String = when (signature) {
        // A W3C VCDM credential secured with SD-JWT keeps the W3C DCQL/OID4VCI format identifier:
        // issuers advertise it as jwt_vc_json, so verifiers must be able to query it as jwt_vc_json.
        // `dc+sd-jwt` is reserved for IETF SD-JWT VC (which requires a `vct`).
        is JwtCredentialSignature, is SdJwtCredentialSignature -> "jwt_vc_json"
        is DataIntegrityProofCredentialSignature -> "ldp_vc"
        is CoseCredentialSignature -> "vc+cose"  // W3C VCDM secured with COSE_Sign1 (vc-jose-cose)
        null -> "unsigned"
    }
}
