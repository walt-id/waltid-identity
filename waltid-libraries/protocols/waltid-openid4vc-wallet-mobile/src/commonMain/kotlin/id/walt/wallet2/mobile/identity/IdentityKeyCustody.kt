package id.walt.wallet2.mobile.identity

/** SDK-issued choice whose export policy and local key are rechecked before transfer.
 * @property identityId Identity whose original key will be copied.
 * @property custodianName Display name of the trusted destination. */
public class SigningIdentityCustodyOption internal constructor(
    internal val owner: Any,
    public val identityId: String,
    public val custodianName: String,
    internal val custodianId: String,
)

/** Key-custody outcome. The local signing key is retained and recovery status is unaffected. */
public sealed interface SigningIdentityCustodyResult {
    /** The destination reported the original public key after import.
     * @property reference Stable destination key reference. */
    public data class Imported(public val reference: IdentityCustodyReference) : SigningIdentityCustodyResult
    /** No verified custody reference was recorded. Retry is idempotent; remote keys are not deleted.
     * @property reason Stable failure category. */
    public data class Failed(public val reason: SigningIdentityFailure) : SigningIdentityCustodyResult
}
