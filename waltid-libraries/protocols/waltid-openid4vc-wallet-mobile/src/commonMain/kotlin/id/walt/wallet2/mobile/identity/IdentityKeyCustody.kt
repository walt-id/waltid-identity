package id.walt.wallet2.mobile.identity

import id.walt.crypto2.keys.EncodedKey
import kotlinx.serialization.Serializable

/**
 * An explicitly trusted destination that receives a copy of the private signing key. The wallet
 * keeps signing locally. Register a separate recovery provider if the holder needs restoration.
 */
public interface IdentityKeyCustodian {
    /** Stable destination ID. Bind it permanently to one service, tenant and user. Reopen with a new ID if any changes. */
    public val id: String
    /** Display name shown before the host selects this destination. */
    public val displayName: String
    /**
     * Import under the identity's stable key ID and return the destination's public key for comparison.
     * Repeating an interrupted import must reuse the same key and reject a conflicting key. Never log
     * the private JWK or include it in an exception. Avoid waiting for the calling identity manager,
     * which holds its lock during import.
     */
    public suspend fun importKey(identity: SigningIdentity, privateKey: EncodedKey.Jwk): IdentityCustodyReceipt
}

/**
 * Destination evidence, verified against the original public key before recording custody.
 *
 * @constructor Return the imported public JWK for verification and a nonblank key reference of at most 2,048
 * characters.
 */
public data class IdentityCustodyReceipt(
    /** Destination's stable key resource reference. */
    public val keyReference: String,
    /** Public key returned by the destination, without private members. */
    public val publicJwk: String,
) {
    init { require(keyReference.isNotBlank() && keyReference.length <= 2048) }
}

/**
 * A public reference to an additional private-key custodian; not a recovery record.
 *
 * @constructor Pair a registered custodian's ID with its own key reference for later identification.
 */
@Serializable
public data class IdentityCustodyReference(
    /** Stable registered custodian identifier. */
    public val custodianId: String,
    /** Destination key resource reference. */
    public val keyReference: String,
)

/** SDK-issued choice whose export policy and local key are rechecked before transfer. */
public class SigningIdentityCustodyOption internal constructor(
    internal val owner: Any,
    /** Identity whose original key will be copied. */
    public val identityId: String,
    /** Display name of the trusted destination. */
    public val custodianName: String,
    /** Match this exact registered account before sending a private key. Display names can repeat. */
    public val custodianId: String,
)

/** Key-custody outcome. The local signing key is retained and recovery status is unaffected. */
public sealed interface SigningIdentityCustodyResult {
    /**
     * The destination reported the original public key after import.
     *
     * @constructor Identify the custodian and key whose public material matched the original after import.
     */
    public data class Imported(
        /** Stable destination key reference. */
        public val reference: IdentityCustodyReference,
    ) : SigningIdentityCustodyResult
    /**
     * The import could not be verified. Check the stable key ID at the destination before retrying.
     *
     * @constructor Report why custody could not be recorded. A destination may already hold a key.
     */
    public data class Failed(
        /** Stable failure category. */
        public val reason: SigningIdentityFailure,
    ) : SigningIdentityCustodyResult
}
