package id.walt.credentials.formats

import id.walt.credentials.signatures.CredentialSignature
import id.walt.crypto.keys.Key
import id.walt.crypto2.keys.Key as Crypto2Key
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Common parsed view of credentials. Keep signed bytes and disclosed claims private.
 * A populated issuer, subject or signature field alone cannot authenticate the credential.
 */
@Serializable
sealed class DigitalCredential : Crypto2DigitalCredential {
    /** Format label used for routing, such as `dc+sd-jwt` or `mso_mdoc`. Check the receiving protocol’s supported formats. */
    abstract val format: String

    /** Parsed JSON view. It can include disclosed values or a projection of binary data. */
    abstract val credentialData: JsonObject
    /** Available signature details. For mdoc, issuer authentication remains embedded in the document. */
    abstract val signature: CredentialSignature?
    /** Original signed representation when available. Selective disclosures can be stored separately. */
    abstract val signed: String?

    /** Claimed or derived issuer identifier, if known. Updating it leaves the signed bytes unchanged. */
    abstract var issuer: String?

    /** Claimed subject identifier, if available. The presenter may be a different party. */
    abstract var subject: String?

    /**
     * Get public key from signer (issuer) for signed credentials
     */
    @Deprecated("Use getSignerCrypto2Key()")
    abstract suspend fun getSignerKey(): Key?

    /**
     * Get holder's public key from the credential's `cnf` claim (or equivalent), if present.
     * Returns null when the credential has no cryptographic holder binding.
     * Overridden by credential types that support holder binding (SD-JWT VC, W3C+SD-JWT).
     */
    open suspend fun getHolderKey(): Key? = null

    /** Resolves a supported holder binding. Missing bindings can return null and invalid key material can throw. */
    abstract override suspend fun getHolderCrypto2Key(): Crypto2Key?

    // TODO: Signer key should globally move into signature, as such "open" key word to be removed in the future
    //open suspend fun getSignerKey(): Key? = signature?.signerKey

    /** Checks only supported signature forms. Use [verifyCrypto2] to restrict accepted algorithms. */
    @Deprecated("Use verifyCrypto2(publicKey, allowedAlgorithms)")
    abstract suspend fun verify(publicKey: Key): Result<JsonElement>

    //fun sign()
}
