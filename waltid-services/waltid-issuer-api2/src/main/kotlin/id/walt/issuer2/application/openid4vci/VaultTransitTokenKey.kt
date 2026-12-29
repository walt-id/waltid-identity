package id.walt.issuer2.application.openid4vci

import id.walt.crypto.keys.tse.TSEKey
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.ManagedKey
import id.walt.crypto2.keys.StoredKey
import id.walt.crypto2.keys.inferKeySpec
import id.walt.crypto2.keys.toSpkiDer
import id.walt.crypto2.kms.CredentialReference
import id.walt.crypto2.kms.vault.VaultCredential
import id.walt.crypto2.kms.vault.VaultTransitKeyProvider
import id.walt.crypto2.kms.vault.VaultTransitOptions
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.openid4vci.tokens.jwt.Crypto2JwtSigningKey
import id.walt.openid4vci.tokens.jwt.Crypto2JwtVerificationKey
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * issuer-api2's token key (`ciTokenKey`) held in Vault Transit, as a crypto2 key.
 *
 * Upstream builds a crypto2 token key only from `ciTokenStoredKey` or a `jwk` key, with software providers alone. A
 * `tse` token key therefore had no crypto2 key: `/openid4vci/jwks` left it out and signed metadata failed. A `jwk` key
 * or a software record would fix that only by putting the private key in a config file.
 *
 * This builds the crypto2 record from the `tse` key itself, at startup: the same Vault address, mount, key name and
 * pinned `keyVersion`, and the public key of that version, which [TSEKey] has just read from Vault. The record holds
 * no private key and no Vault token. Signing goes to Vault through crypto2's [VaultTransitKeyProvider], with the
 * `tse` key's Vault token; see [credential] for why AppRole and userpass are refused. Only a pinned key qualifies: an
 * unpinned `tse` key follows Vault's latest version, which a startup record cannot.
 */
internal class VaultTransitTokenKey private constructor(
    val provider: VaultTransitKeyProvider,
    private val options: VaultTransitOptions,
    private val keyVersion: Int,
) {

    /** The record for [legacyKey], at its pinned version. [KeyId] is the legacy key ID, which tokens carry as `kid`. */
    suspend fun storedKey(legacyKey: TSEKey, usages: Set<KeyUsage>): StoredKey.Managed {
        val publicJwk = EncodedKey.Jwk(
            BinaryData(Json.encodeToString(JsonObject.serializer(), legacyKey.getPublicKey().exportJWKObject()).encodeToByteArray()),
            privateMaterial = false,
        )
        val spec = publicJwk.inferKeySpec()
        return VaultTransitKeyProvider.storedKeyForExisting(
            id = KeyId(legacyKey.getKeyId()),
            spec = spec,
            usages = usages,
            options = options,
            remoteName = legacyKey.id,
            keyVersion = keyVersion,
            publicKey = publicJwk.toSpkiDer(spec),
        )
    }

    companion object {
        private val CREDENTIAL = CredentialReference("ciTokenKey")

        /**
         * `true` when [serialized] is a `tse` key that pins `keyVersion`, the only kind this class handles. An explicit
         * `"keyVersion": null` is unpinned, as an absent one is.
         */
        fun applies(serialized: JsonObject): Boolean =
            serialized["type"]?.jsonPrimitive?.contentOrNull == "tse" &&
                serialized["keyVersion"]?.jsonPrimitive?.intOrNull != null

        fun from(
            legacyKey: TSEKey,
            serialized: JsonObject,
            client: HttpClient = HttpClient(Java),
        ): VaultTransitTokenKey {
            val keyVersion = requireNotNull(legacyKey.keyVersion) { "A Vault Transit token key must pin keyVersion" }
            val (apiBaseUrl, transitMount) = splitServer(legacyKey.server)
            val credential = credential(serialized)
            val options = VaultTransitOptions(
                apiBaseUrl = apiBaseUrl,
                credentialReference = CREDENTIAL,
                transitMount = transitMount,
                namespace = serialized["namespace"]?.jsonPrimitive?.contentOrNull,
            )
            val provider = VaultTransitKeyProvider(client) { reference ->
                require(reference == CREDENTIAL) { "Unknown Vault credential reference for the token key" }
                credential
            }
            return VaultTransitTokenKey(provider, options, keyVersion)
        }

        /**
         * Splits a `tse` server, `<Vault address>/v1/<Transit mount>`, into crypto2's API base (`<address>/v1`) and
         * mount: crypto2 appends the mount, then `keys/<name>` or `sign/<name>`, to the base.
         */
        internal fun splitServer(server: String): Pair<String, String> {
            val trimmed = server.trimEnd('/')
            val mount = trimmed.substringAfterLast('/')
            val apiBaseUrl = trimmed.substringBeforeLast('/', missingDelimiterValue = "")
            require(apiBaseUrl.endsWith("/v1") && mount.isNotBlank() && mount != "v1") {
                "A Vault Transit token key's server must be <Vault address>/v1/<Transit mount>"
            }
            return apiBaseUrl to mount
        }

        /**
         * The `tse` key's Vault token: `auth.accessKey`, or the deprecated top-level `accessKey`.
         *
         * AppRole and userpass are refused, not mapped to crypto2's [VaultCredential]: crypto2 logs in on every request,
         * where [TSEKey] caches its login, so each token, nonce and signed metadata would cost a login and a new Vault
         * token, and a single-use `secret_id` would already be spent by [TSEKey]'s own login at startup.
         */
        internal fun credential(serialized: JsonObject): VaultCredential.Token {
            val auth = serialized["auth"] as? JsonObject
            fun field(name: String) = auth?.get(name)?.jsonPrimitive?.contentOrNull
            val accessKey = field("accessKey") ?: serialized["accessKey"]?.jsonPrimitive?.contentOrNull
            requireNotNull(accessKey) {
                "A Vault Transit token key that pins keyVersion needs a Vault token (auth.accessKey); AppRole and userpass are not supported"
            }
            return VaultCredential.Token(accessKey)
        }

        /**
         * The key that verifies tokens [signingKey] signed. For a managed key with a public key in its record, a
         * software key built from that public key, so verification never calls the KMS: the token key's Vault policy
         * grants `read` and `sign` only, and a remote verify would also make every token check depend on Vault. Any
         * other key verifies itself, as before.
         */
        suspend fun verificationKey(signingKey: Crypto2JwtSigningKey): Crypto2JwtVerificationKey {
            val stored = (signingKey.key as? ManagedKey)?.storedKey
            val publicKey = stored?.publicKey
                ?: return Crypto2JwtVerificationKey(signingKey.key, setOf(signingKey.algorithm))
            val verifier = CryptoRuntime(defaultSoftwareKeyProviders()).restore(
                StoredKey.Software(
                    version = StoredKey.CURRENT_VERSION,
                    id = stored.id,
                    spec = stored.spec,
                    usages = setOf(KeyUsage.VERIFY),
                    material = publicKey,
                )
            )
            return Crypto2JwtVerificationKey(verifier, setOf(signingKey.algorithm))
        }
    }
}
