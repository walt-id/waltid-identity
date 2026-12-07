package id.walt.credentials.signatures

import id.walt.credentials.signatures.sdjwt.SdJwtSelectiveDisclosure
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Issuer JWT signature with the disclosures that accompanied the token.
 *
 * @constructor Keep the signature segment and decoded header from the same signed token.
 */
@Serializable
@SerialName("signature-sd_jwt")
data class SdJwtCredentialSignature(
    /** Base64url signature segment. Verification also requires the original encoded header and payload. */
    val signature: String,
    /** Decoded protected JOSE header, if available. Verify the token before trusting these values. */
    override val jwtHeader: JsonObject?,
    /** Private values supplied alongside the issuer JWT. Check each disclosure against its signed digest before use. */
    val providedDisclosures: List<SdJwtSelectiveDisclosure>? = null,
    //override var signerKey: Key,
    //override var x5cList: X5CList? = null
) : CredentialSignature(), JwtBasedSignature
