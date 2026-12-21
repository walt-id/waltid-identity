package id.walt.wallet2.persistence.keys

import kotlinx.serialization.Serializable

/**
 * Text used by operating-system-owned authorization UI.
 *
 * @constructor Supply localized nonblank text. Empty values raise [IllegalArgumentException].
 */
@Serializable
public data class KeyUseAuthorizationPrompt(
    /** Explain the operation the holder is about to authorize. */
    public val reason: String = "Please authorize cryptographic signature",
    /** Cancellation label on platforms that allow the app to change it. */
    public val cancelText: String = "Cancel",
) {
    init {
        require(reason.isNotBlank()) { "Authorization reason cannot be blank" }
        require(cancelText.isNotBlank()) { "Authorization cancel text cannot be blank" }
    }
}
