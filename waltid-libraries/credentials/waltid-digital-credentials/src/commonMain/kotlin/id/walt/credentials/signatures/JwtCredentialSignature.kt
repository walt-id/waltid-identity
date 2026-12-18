package id.walt.credentials.signatures

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Issuer signature extracted from a compact JWT.
 *
 * @constructor Keep the signature segment and decoded header from the same signed token.
 */
@Serializable
@SerialName("signature-jwt")
data class JwtCredentialSignature(
    /** Base64url signature segment. Verification also requires the original encoded header and payload. */
    val signature: String,
    //override var signerKey: Key,
    /** Decoded protected JOSE header, if available. Verify the token before trusting these values. */
    override val jwtHeader: JsonObject?,
    //override var x5cList: X5CList? = null // TODO?
) : CredentialSignature(), JwtBasedSignature
