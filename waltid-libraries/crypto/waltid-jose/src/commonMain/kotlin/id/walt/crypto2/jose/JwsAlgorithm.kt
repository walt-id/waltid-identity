package id.walt.crypto2.jose

import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EdwardsCurve
import id.walt.crypto2.keys.JWK_ALGORITHM_METADATA_KEY
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.StorableKey
import id.walt.crypto2.keys.StoredKey

/** JOSE signature algorithms understood by this mapping. Check the key, provider and protocol before use. */
enum class JwsAlgorithm(
    /** Exact case-sensitive value of the JWS `alg` header. */
    val identifier: String,
) {
    /** ECDSA on P-256 with SHA-256. */
    ES256("ES256"),
    /** ECDSA on P-384 with SHA-384. */
    ES384("ES384"),
    /** ECDSA on P-521 with SHA-512. */
    ES512("ES512"),
    /** ECDSA on secp256k1 with SHA-256. */
    ES256K("ES256K"),
    /** EdDSA with Ed25519. */
    ED25519("Ed25519"),
    /** EdDSA with Ed448. */
    ED448("Ed448"),
    /**
     * Legacy EdDSA identifier. The key determines the curve. See [RFC
     * 9864](https://www.rfc-editor.org/rfc/rfc9864.html).
     */
    EDDSA("EdDSA"),
    /** RSASSA-PKCS1-v1_5 with SHA-256. */
    RS256("RS256"),
    /** RSASSA-PKCS1-v1_5 with SHA-384. */
    RS384("RS384"),
    /** RSASSA-PKCS1-v1_5 with SHA-512. */
    RS512("RS512"),
    /** RSASSA-PSS with SHA-256 and a 32-byte salt. */
    PS256("PS256"),
    /** RSASSA-PSS with SHA-384 and a 48-byte salt. */
    PS384("PS384"),
    /** RSASSA-PSS with SHA-512 and a 64-byte salt. */
    PS512("PS512"),
    ;

    /**
     * Maps the JOSE name to cryptographic parameters. ECDSA uses fixed-width components. Check the key curve
     * separately because different JOSE names can map to the same primitive.
     */
    fun toSignatureAlgorithm(): SignatureAlgorithm = when (this) {
        ES256, ES256K -> SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.IEEE_P1363)
        ES384 -> SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_384, EcdsaSignatureEncoding.IEEE_P1363)
        ES512 -> SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_512, EcdsaSignatureEncoding.IEEE_P1363)
        ED25519, ED448, EDDSA -> SignatureAlgorithm.EdDsa
        RS256 -> SignatureAlgorithm.RsaPkcs1(DigestAlgorithm.SHA_256)
        RS384 -> SignatureAlgorithm.RsaPkcs1(DigestAlgorithm.SHA_384)
        RS512 -> SignatureAlgorithm.RsaPkcs1(DigestAlgorithm.SHA_512)
        PS256 -> SignatureAlgorithm.RsaPss(DigestAlgorithm.SHA_256, saltLengthBytes = 32)
        PS384 -> SignatureAlgorithm.RsaPss(DigestAlgorithm.SHA_384, saltLengthBytes = 48)
        PS512 -> SignatureAlgorithm.RsaPss(DigestAlgorithm.SHA_512, saltLengthBytes = 64)
    }

    /** JOSE identifier lookup and the subset that specifies the complete scheme. */
    companion object {
        /**
         * Algorithms in this enum that specify the scheme without relying on the key to distinguish Edwards curves.
         * Provider support varies.
         */
        val fullySpecified: Set<JwsAlgorithm> = entries.filterTo(mutableSetOf()) { it != EDDSA }

        /**
         * Negotiation order, strongest first. Declaration order must not be used for this: it puts RS* before PS*, so
         * a peer advertising both would silently negotiate PKCS#1 v1.5 instead of PSS. RSASSA-PSS is preferred over
         * RSASSA-PKCS1-v1_5 (RFC 8017 recommends PSS for new applications), and the fully specified Edwards
         * identifiers are preferred over the ambiguous EdDSA one.
         */
        internal val negotiationPreference: List<JwsAlgorithm> = listOf(
            ES256, ES384, ES512, ES256K,
            ED25519, ED448, EDDSA,
            PS256, PS384, PS512,
            RS256, RS384, RS512,
        )

        init {
            require(negotiationPreference.toSet() == entries.toSet()) {
                "JwsAlgorithm.negotiationPreference must cover every algorithm exactly once"
            }
        }

        /** Matches the exact JOSE identifier. Throws `IllegalArgumentException` for unknown names. */
        fun parse(identifier: String): JwsAlgorithm = entries.firstOrNull { it.identifier == identifier }
            ?: throw IllegalArgumentException("Unsupported JWS algorithm: $identifier")
    }
}

fun KeySpec.defaultJwsAlgorithm(): JwsAlgorithm = when (this) {
    KeySpec.Ec(EcCurve.P256) -> JwsAlgorithm.ES256
    KeySpec.Ec(EcCurve.P384) -> JwsAlgorithm.ES384
    KeySpec.Ec(EcCurve.P521) -> JwsAlgorithm.ES512
    KeySpec.Ec(EcCurve.SECP256K1) -> JwsAlgorithm.ES256K
    KeySpec.Edwards(EdwardsCurve.ED25519) -> JwsAlgorithm.ED25519
    KeySpec.Edwards(EdwardsCurve.ED448) -> JwsAlgorithm.ED448
    is KeySpec.Rsa -> when {
        bits >= 4096 -> JwsAlgorithm.RS512
        bits >= 3072 -> JwsAlgorithm.RS384
        else -> JwsAlgorithm.RS256
    }
    else -> throw IllegalArgumentException("Key specification $this does not support JWS signing")
}

fun StoredKey.preferredJwsAlgorithm(): JwsAlgorithm =
    metadata[JWK_ALGORITHM_METADATA_KEY]
        ?.let(JwsAlgorithm::parse)
        ?: spec.defaultJwsAlgorithm()

fun Key.preferredJwsAlgorithm(): JwsAlgorithm =
    (this as? StorableKey)?.storedKey?.preferredJwsAlgorithm() ?: spec.defaultJwsAlgorithm()

fun Key.selectJwsAlgorithm(acceptedAlgorithms: Set<String>?): JwsAlgorithm {
    val preferred = preferredJwsAlgorithm()
    if (acceptedAlgorithms == null || preferred.identifier in acceptedAlgorithms) return preferred
    if ((this as? StorableKey)?.storedKey?.metadata?.containsKey(JWK_ALGORITHM_METADATA_KEY) == true) {
        throw IllegalArgumentException("JWK algorithm ${preferred.identifier} is not accepted")
    }
    return JwsAlgorithm.negotiationPreference.firstOrNull { candidate ->
        candidate.identifier in acceptedAlgorithms &&
            spec.supportsJwsAlgorithm(candidate) &&
            capabilities.supportsSignatureAlgorithm(candidate.toSignatureAlgorithm())
    } ?: throw IllegalArgumentException("No accepted JWS algorithm is supported by the key")
}

fun KeySpec.supportsJwsAlgorithm(algorithm: JwsAlgorithm): Boolean = when (algorithm) {
    JwsAlgorithm.ES256 -> this == KeySpec.Ec(EcCurve.P256)
    JwsAlgorithm.ES384 -> this == KeySpec.Ec(EcCurve.P384)
    JwsAlgorithm.ES512 -> this == KeySpec.Ec(EcCurve.P521)
    JwsAlgorithm.ES256K -> this == KeySpec.Ec(EcCurve.SECP256K1)
    JwsAlgorithm.ED25519 -> this == KeySpec.Edwards(EdwardsCurve.ED25519)
    JwsAlgorithm.ED448 -> this == KeySpec.Edwards(EdwardsCurve.ED448)
    JwsAlgorithm.EDDSA -> this == KeySpec.Edwards(EdwardsCurve.ED25519) ||
        this == KeySpec.Edwards(EdwardsCurve.ED448)
    JwsAlgorithm.RS256,
    JwsAlgorithm.RS384,
    JwsAlgorithm.RS512,
    JwsAlgorithm.PS256,
    JwsAlgorithm.PS384,
    JwsAlgorithm.PS512,
    -> this is KeySpec.Rsa && bits >= 2048
}
