package id.walt.crypto.keys

import kotlinx.serialization.Serializable

/** Backend metadata for locating a key. Treat identifiers as private operational data. */
@Serializable
sealed class KeyMeta {
    /** Identifier assigned or recognized by the backend. */
    abstract val keyId: String
}

/**
 * Oracle Cloud Infrastructure key metadata.
 *
 * @constructor Retain the values returned by the backend.
 */
@Serializable
data class OciKeyMeta(
    /** Identifier used to reference this Oracle Cloud Infrastructure key. */
    override val keyId: String,
    /** Provider version identifying which material belongs to this key. */
    val keyVersion: String,
) : KeyMeta()

/**
 * Transit secrets engine key metadata.
 *
 * @constructor Retain the values returned by the backend.
 */
@Serializable
data class TseKeyMeta(
    /** Identifier used to reference this Transit secrets engine key. */
    override val keyId: String,
) : KeyMeta()

/**
 * JSON Web Key key metadata.
 *
 * @constructor Retain the values returned by the backend.
 */
@Serializable
data class JwkKeyMeta(
    /** Identifier used to reference this JSON Web Key key. */
    override val keyId: String,
    /** Key size reported by the backend, or null when unavailable. Check the backend’s units before comparing sizes. */
    val keySize: Int? = null,
) : KeyMeta()

/**
 * AWS key metadata.
 *
 * @constructor Retain the values returned by the backend.
 */
@Serializable
data class AwsKeyMeta(
    /** Identifier used to reference this AWS key. */
    override val keyId: String,
    /** Key size reported by the backend, or null when unavailable. Check the backend’s units before comparing sizes. */
    val keySize: Int? = null,
) : KeyMeta()

/**
 * Azure key metadata.
 *
 * @constructor Retain the values returned by the backend.
 */
@Serializable
data class AzureKeyMeta(
    /** Identifier used to reference this Azure key. */
    override val keyId: String
) : KeyMeta()
