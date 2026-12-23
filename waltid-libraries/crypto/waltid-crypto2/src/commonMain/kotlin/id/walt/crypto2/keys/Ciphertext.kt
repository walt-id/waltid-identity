@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.crypto2.keys

import id.walt.crypto2.algorithms.AsymmetricEncryptionAlgorithm
import id.walt.crypto2.algorithms.KeyWrappingAlgorithm
import id.walt.crypto2.serialization.BinaryData
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64

/** Output of a public-key encryption operation. Preserve the scheme and any provider context with the encrypted bytes. */
@Serializable
@JsonClassDiscriminator("kind")
sealed interface AsymmetricCiphertext {
    /** Encryption scheme and parameters used by the sender. */
    val algorithm: AsymmetricEncryptionAlgorithm

    /**
     * Ciphertext directly encoded by the encryption scheme.
     *
     * @constructor Keep the algorithm parameters with the ciphertext.
     */
    @Serializable
    @SerialName("raw")
    data class Raw(
        /** Public-key encryption scheme used. */
        override val algorithm: AsymmetricEncryptionAlgorithm,
        /** Raw encrypted bytes. */
        val data: BinaryData,
    ) : AsymmetricCiphertext

    /**
     * Ciphertext that requires its original provider and key context.
     *
     * @constructor Keep the provider identifiers, context and opaque bytes together for decryption.
     */
    @Serializable
    @SerialName("opaque")
    data class Opaque(
        /** Encryption scheme recorded by the provider. */
        override val algorithm: AsymmetricEncryptionAlgorithm,
        /** Identifies the provider needed to interpret the opaque data. */
        val provider: ProviderId,
        /** Recipient key identifier in this provider. */
        val keyId: KeyId,
        /** Provider-specific ciphertext bytes. */
        val blob: BinaryData,
        /** Provider key version, or null when no version was supplied. */
        val keyVersion: String? = null,
        /** Provider-defined context entries needed to interpret the ciphertext. Empty by default. */
        val context: Map<String, String> = emptyMap(),
        /** Additional provider bytes. Preserve these exactly. Empty by default. */
        val providerData: BinaryData = BinaryData(byteArrayOf()),
    ) : AsymmetricCiphertext
}

/**
 * Key representation paired with its expected specification. Treat private and symmetric keys as secrets.
 *
 * @constructor For JWK input, checks the private-material flag and applicable family, curve or size. The
 * provider still needs to parse and accept the key.
 */
@Serializable
data class EncodedKeyMaterial(
    /** Expected key family and parameters. */
    val spec: KeySpec,
    /** Encoded material supplied for the operation. */
    val key: EncodedKey,
) {
    init {
        if (key is EncodedKey.Jwk) validateJwkSpec(spec, key)
    }
}

/** Protected key material and the parameters needed to unwrap it. */
@Serializable
@JsonClassDiscriminator("kind")
sealed interface WrappedKey {
    /** Wrapping scheme and parameters required to recover the key. */
    val algorithm: KeyWrappingAlgorithm
    /** Protected key bytes. Keep them with the wrapping parameters. */
    val blob: BinaryData
    /** Specification of the key inside the wrapper. */
    val wrappedKeySpec: KeySpec

    /**
     * Wrapped bytes in the format of the selected wrapping scheme.
     *
     * @constructor Retain the scheme, protected bytes and original key specification together.
     */
    @Serializable
    @SerialName("raw")
    data class Raw(
        /** Wrapping scheme and parameters required to recover the key. */
        override val algorithm: KeyWrappingAlgorithm,
        /** Protected key bytes. Keep them with the wrapping parameters. */
        override val blob: BinaryData,
        /** Specification of the key inside the wrapper. */
        override val wrappedKeySpec: KeySpec,
        /** Identifier of the protecting key, if recorded. Otherwise the caller must select it. */
        val wrappingKeyId: KeyId? = null,
    ) : WrappedKey

    /**
     * Wrapped key whose recovery depends on the provider that created it.
     *
     * @constructor Preserve the provider reference and protected bytes as one record.
     */
    @Serializable
    @SerialName("opaque")
    data class Opaque(
        /** Wrapping scheme and parameters required to recover the key. */
        override val algorithm: KeyWrappingAlgorithm,
        /** Protected key bytes. Keep them with the wrapping parameters. */
        override val blob: BinaryData,
        /** Specification of the key inside the wrapper. */
        override val wrappedKeySpec: KeySpec,
        /** Identifies the provider needed to interpret the opaque data. */
        val provider: ProviderId,
        /** Identifier of the protecting key at the provider. */
        val wrappingKeyId: KeyId,
        /** Provider key version, or null when no version was supplied. */
        val keyVersion: String? = null,
        /** Additional provider bytes. Preserve these exactly. Empty by default. */
        val providerData: BinaryData = BinaryData(byteArrayOf()),
    ) : WrappedKey
}

private fun validateJwkSpec(spec: KeySpec, key: EncodedKey.Jwk) {
    val jwk = Json.parseToJsonElement(key.data.toByteArray().decodeToString()).jsonObject
    val keyType = jwk["kty"]?.jsonPrimitive?.content ?: error("JWK kty is missing")
    val containsPrivateMaterial = if (keyType == "oct") "k" in jwk else "d" in jwk
    require(key.privateMaterial == containsPrivateMaterial) {
        "JWK private-material flag does not match its contents"
    }
    when (spec) {
        is KeySpec.Ec -> {
            require(keyType == "EC") { "EC key material requires EC JWK" }
            require(jwk["crv"]?.jsonPrimitive?.content == spec.curve.name) { "EC JWK curve does not match spec" }
        }
        is KeySpec.Edwards -> {
            require(keyType == "OKP") { "Edwards key material requires OKP JWK" }
            require(jwk["crv"]?.jsonPrimitive?.content == spec.curve.name) { "OKP JWK curve does not match spec" }
        }
        is KeySpec.Montgomery -> {
            require(keyType == "OKP") { "Montgomery key material requires OKP JWK" }
            require(jwk["crv"]?.jsonPrimitive?.content == spec.curve.name) { "OKP JWK curve does not match spec" }
        }
        is KeySpec.Rsa -> {
            require(keyType == "RSA") { "RSA key material requires RSA JWK" }
            val modulus = decodeBase64Url(jwk["n"]?.jsonPrimitive?.content ?: error("RSA modulus is missing"))
            require(bitLength(modulus) == spec.bits) { "RSA JWK size does not match spec" }
        }
        is KeySpec.Symmetric -> {
            require(keyType == "oct") { "Symmetric key material requires oct JWK" }
            val secret = decodeBase64Url(jwk["k"]?.jsonPrimitive?.content ?: error("Symmetric key is missing"))
            require(secret.size * Byte.SIZE_BITS == spec.bits) { "Symmetric JWK size does not match spec" }
        }
        is KeySpec.Custom -> Unit
    }
}

private fun decodeBase64Url(value: String): ByteArray {
    require('=' !in value) { "JWK values must use unpadded base64url" }
    return Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(value)
}

private fun bitLength(value: ByteArray): Int {
    require(value.isNotEmpty())
    return (value.size - 1) * Byte.SIZE_BITS +
        (Int.SIZE_BITS - (value.first().toInt() and 0xff).countLeadingZeroBits())
}
