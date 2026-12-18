package id.walt.crypto2.keys

import kotlinx.serialization.Serializable

/** Platform-specific immutable key settings. Unsupported settings fail before key activation. */
@Serializable
sealed interface PlatformKeyConfiguration {
    /** Uses the platform adapter’s documented defaults. */
    @Serializable
    data object Default : PlatformKeyConfiguration

    /**
     * Android controls apply to native generation and import unless marked generation-only.
     * See the [Keystore settings](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder).
     *
     * @constructor Choose protection, access and validity constraints supported by the device.
     * If both validity bounds are present, the start must precede the end.
     */
    @Serializable
    data class AndroidKeystore(
        /** Whether to require, prefer or avoid StrongBox for this key. Defaults to preferred. */
        val strongBox: HardwarePreference = HardwarePreference.PREFERRED,
        /** Require the device to be unlocked for key use. This flag alone does not require fresh authentication. */
        val unlockedDeviceRequired: Boolean = false,
        /**
         * Require Android Protected Confirmation for supported operations. This is independent of biometric
         * authentication.
         */
        val userConfirmationRequired: Boolean = false,
        /** Require proof of physical user presence for key use on devices supporting it. */
        val userPresenceRequired: Boolean = false,
        /** Positive limit on private key uses. Null requests no count limit. A depleted key can become unusable. */
        val maxUsageCount: Int? = null,
        /** Validity start in milliseconds since the Unix epoch. Null sets no start bound. */
        val validFromEpochMillis: Long? = null,
        /** Validity end in milliseconds since the Unix epoch. Null sets no end bound. */
        val validUntilEpochMillis: Long? = null,
        /** Generation-only alias of an existing attestation key. */
        val attestKeyAlias: String? = null,
    ) : PlatformKeyConfiguration {
        init {
            require(maxUsageCount == null || maxUsageCount > 0)
            require(validFromEpochMillis == null || validUntilEpochMillis == null ||
                validFromEpochMillis < validUntilEpochMillis)
            require(attestKeyAlias == null || attestKeyAlias.isNotBlank())
        }
    }

    /**
     * iOS signing keys stay local. Configure recovery synchronization separately.
     *
     * @constructor Choose when the item is accessible and which entitled targets can use it.
     */
    @Serializable
    data class IosKeychain(
        /** Keychain access conditions. Defaults to unlocked access on this device only. */
        val accessibility: KeychainAccessibility = KeychainAccessibility.WHEN_UNLOCKED_DEVICE_ONLY,
        /** Nonblank Keychain access group shared by entitled targets, or null for default access. */
        val accessGroup: String? = null,
    ) : PlatformKeyConfiguration {
        init { require(accessGroup == null || accessGroup.isNotBlank()) }
    }
}

/** Native Keychain accessibility; device-only options cannot be used by synchronizable seed items. */
@Serializable
enum class KeychainAccessibility {
    /** Accessible while unlocked. This class permits migration of eligible items. */
    WHEN_UNLOCKED,
    /** Accessible after the first unlock following a restart, including while locked. Eligible items can migrate. */
    AFTER_FIRST_UNLOCK,
    /** Accessible while unlocked on the original device. */
    WHEN_UNLOCKED_DEVICE_ONLY,
    /** Accessible on the original device after its first unlock following a restart, including while locked. */
    AFTER_FIRST_UNLOCK_DEVICE_ONLY,
    /** Requires a passcode and an unlocked device. Removing the passcode makes the item unusable. */
    WHEN_PASSCODE_SET_DEVICE_ONLY,
}

/** Whether the requested native hardware backing is mandatory, preferred or excluded. */
@Serializable
public enum class HardwarePreference {
    /** Fail if the requested hardware is unavailable. */
    REQUIRED,
    /** Request the hardware when available. Check observed key facts before assuming protection. */
    PREFERRED,
    /** Do not request this hardware option. Other hardware protection may still apply. */
    DISCOURAGED,
}
