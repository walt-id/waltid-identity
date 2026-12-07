package id.walt.credentials.signatures

import kotlinx.serialization.Serializable

/** Parsed signature material. Check the original signed object and issuer authority before accepting claims. */
@Serializable
sealed class CredentialSignature {
    //abstract var signerKey: Key
}
