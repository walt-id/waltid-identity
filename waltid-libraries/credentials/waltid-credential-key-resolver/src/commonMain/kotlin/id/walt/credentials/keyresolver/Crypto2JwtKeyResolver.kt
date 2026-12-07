package id.walt.credentials.keyresolver

import id.walt.credentials.keyresolver.resolvers.WellKnownKeyResolver
import id.walt.credentials.keyresolver.resolvers.X5CKeyResolver
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.did.dids.DidService
import id.walt.did.dids.DidUtils
import id.walt.did.dids.document.models.verification.relationship.VerificationRelationshipType
import id.walt.did.dids.resolver.normalizeDidUrl
import id.walt.did.dids.resolver.Crypto2DidKeyResolver
import id.walt.did.dids.resolver.DidDocumentCrypto2KeyResolver
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/** How the resolver obtained a candidate verification key. Apply the trust checks for that source. */
enum class JwtKeyResolutionSource {
    /** The resolver selected a verification method from the claimed issuer’s DID. */
    DID,
    /** The token supplied a certificate chain. Validate its path and bind the leaf to the expected signer. */
    X5C,
    /** The resolver looked up a JWK using the claimed HTTPS issuer’s metadata. */
    WELL_KNOWN,
    /** The token supplied a JWK directly. Require an independent binding to the expected signer. */
    INLINE_JWK,
}

/**
 * A candidate key and the evidence used to select it. Verify the signature and the issuer’s authority separately.
 *
 * @constructor Keep the source and original token hints with the selected key.
 */
data class ResolvedJwtVerificationKey(
    /** Public key to try for signature verification under the application’s allowed algorithms. */
    val key: Key,
    /** Resolution path used to obtain the verification key. */
    val source: JwtKeyResolutionSource,
    /** Claimed JWT or W3C issuer, if present. Treat it as unverified input. */
    val signerIdentifier: String?,
    /** Original JOSE `kid` hint, when supplied. The resolved key can have a different local ID. */
    val keyId: String?,
    /** Original `x5c` entries in token order, signing certificate first. Empty when unavailable. */
    val certificateChain: List<String> = emptyList(),
)

/** Selects a candidate JWT verification key from unverified token data. Implementations can contact remote services. */
fun interface Crypto2JwtVerificationKeyResolver {
    /**
     * Use the optional JOSE header and the decoded claims to select a key. Return null when unresolved.
     * Check the returned source, signature and issuer before relying on the claims.
     */
    suspend fun resolveFromJwt(jwtHeader: JsonObject?, jwtPayload: JsonObject): ResolvedJwtVerificationKey?
}

/**
 * Selects the first applicable source in order. A DID issuer takes priority, followed by a header
 * `x5c` chain, an enabled inline `jwk` and finally HTTPS issuer metadata. Limit which destinations
 * your application allows before resolving untrusted tokens. Metadata can refer to a second key URL.
 *
 * Resolution does not establish trust in the key. A key with source [JwtKeyResolutionSource.X5C] is
 * chosen by the token itself and must be anchored, for example with
 * [id.walt.credentials.keyresolver.resolvers.X5cTrustAnchors], before it is relied on.
 *
 * @constructor Configure JWT key discovery and any required DID relationship.
 * @param didResolver resolves DID verification methods. By default this uses the configured DID service.
 * @param runtime restores certificate and JWK public keys for verification.
 * @param allowInlineJwk enables token-supplied public keys. Disabled by default.
 * @param didVerificationRelationship restricts DID lookup from JWTs, for example to
 * [assertion methods](https://www.w3.org/TR/did-core/#assertion). Null leaves the relationship unrestricted.
 */
class Crypto2JwtKeyResolver(
    private val didResolver: Crypto2DidKeyResolver = defaultDidResolver(),
    private val runtime: CryptoRuntime = CryptoRuntime(defaultSoftwareKeyProviders()),
    private val allowInlineJwk: Boolean = false,
    private val didVerificationRelationship: VerificationRelationshipType? = null,
) : Crypto2JwtVerificationKeyResolver {
    // Keep the released three-argument JVM constructor and its default-argument bridge.
    /** Creates a resolver without a DID relationship restriction. Inline JWK lookup requires explicit opt-in. */
    constructor(
        didResolver: Crypto2DidKeyResolver = defaultDidResolver(),
        runtime: CryptoRuntime = CryptoRuntime(defaultSoftwareKeyProviders()),
        allowInlineJwk: Boolean = false,
    ) : this(didResolver, runtime, allowInlineJwk, null)

    /**
     * Try the first applicable source. A failed lookup normally returns null without trying another source.
     * Malformed header fields can throw and cancellation propagates. DID and metadata lookups can perform network I/O.
     */
    override suspend fun resolveFromJwt(jwtHeader: JsonObject?, jwtPayload: JsonObject): ResolvedJwtVerificationKey? {
        val kid = jwtHeader?.get("kid")?.jsonPrimitive?.contentOrNull
        return try {
            val signerIdentifier = resolveJwtIssuer(jwtPayload)
            when {
                // 1. DID resolution is authoritative for DID issuer identifiers.
                signerIdentifier != null && DidUtils.isDidUrl(signerIdentifier) -> {
                    val key = resolveFromDid(signerIdentifier, kid, didVerificationRelationship)
                    ResolvedJwtVerificationKey(key, JwtKeyResolutionSource.DID, signerIdentifier, kid)
                }
                // 2. Inline X.509 certificate chain.
                jwtHeader?.get("x5c") is JsonArray ->
                    resolveX5c(jwtHeader["x5c"] as JsonArray, signerIdentifier, kid)
                // 3. Inline JWK is opt-in because it does not establish issuer trust by itself.
                allowInlineJwk && jwtHeader?.get("jwk") is JsonObject -> {
                    val jwk = jwtHeader["jwk"] as JsonObject
                    ResolvedJwtVerificationKey(
                        key = restore(
                            EncodedKey.Jwk(
                                BinaryData(Json.encodeToString(jwk).encodeToByteArray()),
                                privateMaterial = false,
                            )
                        ),
                        source = JwtKeyResolutionSource.INLINE_JWK,
                        signerIdentifier = signerIdentifier,
                        keyId = kid,
                    )
                }
                // 4. HTTPS issuer metadata and JWKS.
                signerIdentifier?.startsWith("https://") == true -> {
                    ResolvedJwtVerificationKey(
                        key = restore(WellKnownKeyResolver.resolveJwkFromWellKnown(signerIdentifier, jwtHeader)),
                        source = JwtKeyResolutionSource.WELL_KNOWN,
                        signerIdentifier = signerIdentifier,
                        keyId = kid,
                    )
                }

                else -> null
            }
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            log.debug { "Could not resolve crypto2 JWT signer key: ${cause.message}" }
            null
        }
    }

    /** Selects one DID key without a relationship restriction. Throws if the key is missing or ambiguous. */
    suspend fun resolveFromDid(did: String, keyId: String? = null): Key =
        resolveFromDid(did, keyId, relationship = null)

    /**
     * Select one key, optionally limiting verification methods to [relationship]. Pass the relationship explicitly
     * for this call. A missing [keyId] requires a single key. Short fragments and historical single-key aliases
     * can match. Use [resolveFromDidStrict] when an exact method is required. Failed or ambiguous lookup throws.
     */
    suspend fun resolveFromDid(
        did: String,
        keyId: String? = null,
        relationship: VerificationRelationshipType? = null,
    ): Key = resolveFromDid(did, keyId, relationship, requireExactKeyId = false)

    /** Requires one exact method after DID URL normalization. Pass [relationship] explicitly to restrict its purpose. Lookup failure throws. */
    suspend fun resolveFromDidStrict(
        did: String,
        keyId: String,
        relationship: VerificationRelationshipType? = null,
    ): Key = resolveFromDid(did, keyId, relationship, requireExactKeyId = true)

    private suspend fun resolveFromDid(
        did: String,
        keyId: String?,
        relationship: VerificationRelationshipType?,
        requireExactKeyId: Boolean,
    ): Key {
        val resolutionKeyId = keyId.takeUnless {
            !requireExactKeyId && (did.startsWith("did:jwk:") || (did.startsWith("did:key:") && keyId == did))
        }
        val keys = didResolver.resolveToKeys(did, resolutionKeyId, relationship)
        return if (requireExactKeyId) selectExactDidKey(keys, did, requireNotNull(keyId))
        else selectDidKey(keys, did, keyId)
    }

    private suspend fun resolveX5c(
        x5c: JsonArray,
        signerIdentifier: String?,
        kid: String?,
    ): ResolvedJwtVerificationKey {
        val certificateChain = x5c.map { it.jsonPrimitive.content }
        return ResolvedJwtVerificationKey(
            key = X5CKeyResolver.restoreKeyFromX5c(x5c, runtime),
            source = JwtKeyResolutionSource.X5C,
            signerIdentifier = signerIdentifier,
            keyId = kid,
            certificateChain = certificateChain,
        )
    }

    private suspend fun restore(jwk: EncodedKey.Jwk): Key {
        require(!jwk.privateMaterial) { "Resolved verification JWK must not contain private material" }
        val keyId = Jwk.metadata(jwk).keyId ?: Jwk.sha256Thumbprint(jwk)
        val stored = jwk.toStoredSoftwareKey(KeyId(keyId), setOf(KeyUsage.VERIFY))
        return runtime.restore(stored)
    }

    private fun selectDidKey(keys: Set<Key>, did: String, kid: String?): Key {
        require(keys.isNotEmpty()) { "No verification keys resolved for DID: $did" }
        if (did.startsWith("did:jwk:")) {
            return selectDidJwkKey(keys, did, kid)
        }
        if (kid == null) {
            require(keys.size == 1) { "JWT with multiple DID verification keys must include kid" }
            return keys.single()
        }
        if (keys.size == 1 && kid == did && did.startsWith("did:key:")) {
            return keys.single()
        }
        val exactMatches = keys.filter { normalizeDidUrl(did, it.id.value) == normalizeDidUrl(did, kid) }
        require(exactMatches.size <= 1) { "Multiple DID verification keys match kid: $kid" }
        exactMatches.singleOrNull()?.let { return it }
        require(!kid.startsWith("did:") && !kid.startsWith('/') && !kid.startsWith('?')) {
            "No DID verification key matches kid: $kid"
        }
        val kidCandidates = idCandidates(kid)
        val matches = keys.filter { key -> idCandidates(key.id.value).any(kidCandidates::contains) }
        require(matches.size <= 1) { "Multiple DID verification keys match kid: $kid" }
        return matches.singleOrNull()
            ?: throw NoSuchElementException("No DID verification key matches kid: $kid")
    }

    private fun selectExactDidKey(keys: Set<Key>, did: String, kid: String): Key {
        require(keys.isNotEmpty()) { "No verification keys resolved for DID: $did" }
        val normalizedKid = normalizeDidUrl(did, kid)
        val matches = keys.filter { key -> normalizeDidUrl(did, key.id.value) == normalizedKid }
        require(matches.size <= 1) { "Multiple DID verification keys match kid: $kid" }
        return matches.singleOrNull()
            ?: throw NoSuchElementException("No DID verification key exactly matches kid: $kid")
    }

    /**
     * did:jwk always publishes a single verification method `{did}#0`.
     * Pre-2115 issuers wrote KMS-path or thumbprint fragments. Accept those as a
     * compatibility fallback: the DID encodes exactly one key, so kid cannot select
     * another key. Ignoring a non-`#0` kid is not spec-compliant DID URL matching;
     * new issuance must still emit `{did}#0`.
     */
    private fun selectDidJwkKey(keys: Set<Key>, did: String, kid: String?): Key {
        require(keys.size == 1) { "did:jwk must resolve to exactly one verification key" }
        val methodKid = "$did#0"
        if (kid != null && kid != methodKid) {
            log.warn {
                "did:jwk verification is ignoring non-spec kid '$kid' for '$did'; " +
                    "the method verification method is '$methodKid'. " +
                    "did:jwk documents contain exactly one key."
            }
        }
        return keys.single()
    }

    private fun idCandidates(id: String): Set<String> =
        setOf(id, id.substringAfter('#', missingDelimiterValue = ""))
            .filter(String::isNotBlank)
            .toSet()



    /** Provides the default DID document resolver through the constructors. */
    companion object {
        private fun defaultDidResolver(): Crypto2DidKeyResolver = DidDocumentCrypto2KeyResolver(
            resolveDocument = { did -> DidService.resolve(did) },
        )

        private val log = KotlinLogging.logger { }
    }
}
