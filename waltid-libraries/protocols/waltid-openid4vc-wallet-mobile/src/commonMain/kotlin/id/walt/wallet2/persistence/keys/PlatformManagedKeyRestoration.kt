package id.walt.wallet2.persistence.keys

import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.ManagedKey

/**
 * Result of restoring one persisted managed key.
 *
 * The result retains the persisted authorization policy even when native key material is missing.
 */
internal sealed interface PlatformManagedKeyRestoration {
    /** Authorization policy persisted with the managed key. */
    val authorizationPolicy: KeyUseAuthorizationPolicy

    /**
     * Native key material was found and restored.
     *
     * @constructor Associate the recovered key with the policy recorded when it was saved.
     */
    data class Restored(
        /** Restored platform-managed key. */
        val key: ManagedKey,
        override val authorizationPolicy: KeyUseAuthorizationPolicy,
    ) : PlatformManagedKeyRestoration

    /**
     * Native material belongs to this identity but was permanently invalidated by the platform.
     *
     * @constructor Retain the recorded policy so the app can explain why a replacement is needed.
     */
    data class Invalidated(
        override val authorizationPolicy: KeyUseAuthorizationPolicy,
    ) : PlatformManagedKeyRestoration

    /**
     * Native key material is absent while its persisted policy remains known.
     *
     * @constructor Preserve the recorded policy while the app locates the original key or offers recovery.
     */
    data class Missing(
        override val authorizationPolicy: KeyUseAuthorizationPolicy,
    ) : PlatformManagedKeyRestoration
}
