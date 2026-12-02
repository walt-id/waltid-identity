package id.walt.wallet2.mobile.identity

import kotlinx.serialization.Serializable

/** Execution backend selected by a validated option. NativeStorage does not promise hardware. */
@Serializable
public enum class SigningIdentityKeyStorage { @kotlinx.serialization.SerialName("Hardware") HardwareBacked, NativeStorage, EncryptedDatabase }
