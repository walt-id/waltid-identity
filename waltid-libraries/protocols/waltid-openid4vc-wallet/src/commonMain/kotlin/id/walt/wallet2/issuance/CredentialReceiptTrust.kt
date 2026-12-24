package id.walt.wallet2.issuance

import id.walt.credentials.CredentialParser
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.formats.SdJwtCredential
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.keys.toStoredSoftwareKey
import id.walt.crypto2.providers.cryptography.CryptographySoftwareKeyProvider
import id.walt.crypto2.serialization.BinaryData
import id.walt.mdoc.verification.verifyIssuerAuthentication
import id.walt.mdoc.verification.verifyIssuerSignedItemDigests
import id.walt.mdoc.verification.verifyMdocCertificateProfile
import id.walt.sdjwt.SDJwt
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.trust.IssuerNotTrustedException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.time.Clock

/** Independently provisioned P-256 verification key for one OpenID4VCI issuer and credential format. */
@Serializable
sealed class CredentialReceiptAuthority {
    /** Exact OpenID4VCI issuer identifier recorded at receipt. */
    abstract val credentialIssuer: String
    /** Public P-256 verification JWK encoded as JSON. Exclude private parameters. */
    abstract val publicJwk: String

    /**
     * Verify an SD-JWT VC against an independently trusted issuer key.
     *
     * @constructor Supply the OpenID4VCI issuer, signing key and expected signed issuer.
     */
    @Serializable
    @SerialName("sd-jwt-vc")
    data class SdJwtVc(
        /** Exact protocol issuer identifier for this credential source. */
        override val credentialIssuer: String,
        /** Trusted ES256 public JWK for the issuer-signed JWT. */
        override val publicJwk: String,
        /** Expected signed `iss` value. Defaults to the protocol issuer identifier. */
        val signedIssuer: String = credentialIssuer,
    ) : CredentialReceiptAuthority()

    /**
     * Pin an mdoc document signer directly. This policy does not build a certification path.
     * The wallet checks the ISO signer profile for mDLs and the ETSI PID profile for other documents
     * with the signed `eu.europa.ec.eudi.pid.1` namespace.
     *
     * @constructor Pair the OpenID4VCI issuer with a trusted document signer key.
     */
    @Serializable
    @SerialName("mdoc")
    data class Mdoc(
        /** Exact protocol issuer identifier for this mdoc source. */
        override val credentialIssuer: String,
        /** Trusted ES256 public JWK for document signing. */
        override val publicJwk: String,
    ) : CredentialReceiptAuthority()
}

/**
 * Authenticate received credentials against pinned issuer keys. Configure every permitted
 * issuer and format. A missing match fails verification. Credential status is checked separately.
 *
 * See [Issuer Authentication at Receipt](https://docs.walt.id/community-stack/mobile-wallet/security#issuer-authentication-at-receipt) for key rotation and the separate metadata policy.
 *
 * @constructor Capture the trusted public keys. Include overlapping keys during issuer rotation.
 */
class CredentialReceiptTrust(authorities: List<CredentialReceiptAuthority>) {
    /** Rechecks the original issuer-signed credential before publishing an existing record to the OS. */
    suspend fun permitsRegistration(stored: StoredCredential): Boolean = try {
        verify(stored.receiptOrigin(), stored.credential)
        true
    } catch (_: IssuerNotTrustedException) {
        false
    }

    /** Authenticates the signed credential for this protocol issuer and binds its durable origin. */
    suspend fun authenticateForStorage(credentialIssuer: String, stored: StoredCredential): StoredCredential {
        verify(credentialIssuer, stored.credential)
        return stored.copy(metadata = receiptMetadata(stored.metadata, credentialIssuer))
    }

    /** Checks the signed origin of a held credential for a reissuance descriptor, including after expiry. */
    suspend fun authenticatesOrigin(credentialIssuer: String, stored: StoredCredential): Boolean = try {
        verify(credentialIssuer, stored.credential, allowExpired = true)
        true
    } catch (_: IssuerNotTrustedException) {
        false
    }

    internal suspend fun verify(origin: String?, credential: DigitalCredential) =
        verify(origin, credential, allowExpired = false)

    private suspend fun verify(origin: String?, credential: DigitalCredential, allowExpired: Boolean) {
        try {
            val candidates = pins.filter { it.authority.credentialIssuer == origin }
            require(candidates.isNotEmpty())
            when (credential) {
                is SdJwtCredential -> verifySdJwt(credential, candidates, allowExpired)
                is MdocsCredential -> verifyMdoc(credential, candidates, allowExpired)
                else -> error("Unsupported credential format")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw IssuerNotTrustedException("The credential did not match a configured receipt authority.")
        }
    }

    private data class Pin(val authority: CredentialReceiptAuthority, val key: EncodedKey.Jwk)

    private val runtime = CryptoRuntime(listOf(CryptographySoftwareKeyProvider()))
    private val pins = authorities.map { authority ->
        require(authority.credentialIssuer.isNotBlank()) { "Configure the credential issuer identifier" }
        if (authority is CredentialReceiptAuthority.SdJwtVc) require(authority.signedIssuer.isNotBlank())
        val jwk = Json.parseToJsonElement(authority.publicJwk).jsonObject
        require(
            jwk["kty"] == JsonPrimitive("EC") && jwk["crv"] == JsonPrimitive("P-256") && "d" !in jwk &&
                (jwk["alg"] == null || jwk["alg"] == JsonPrimitive("ES256")) &&
                listOf("x", "y").all { (jwk[it] as? JsonPrimitive)?.let { v -> v.isString && v.content.isNotBlank() } == true }
        ) { "Receipt authorities require an ES256 public verification key" }
        Pin(authority, EncodedKey.Jwk(BinaryData(authority.publicJwk.encodeToByteArray()), privateMaterial = false))
    }

    private suspend fun verifySdJwt(credential: SdJwtCredential, candidates: List<Pin>, allowExpired: Boolean) {
        val wire = requireNotNull(credential.signedWithDisclosures)
        val jwt = wire.substringBefore('~')
        val decoded = CompactJws.decodeUnverified(jwt)
        require(decoded.protectedHeader["alg"] == JsonPrimitive("ES256"))
        require(decoded.protectedHeader["typ"] in setOf(JsonPrimitive("dc+sd-jwt"), JsonPrimitive("vc+sd-jwt")))
        val claims = Json.parseToJsonElement(decoded.payload.decodeToString()).jsonObject
        val issuer = claims["iss"]?.jsonPrimitive?.takeIf { it.isString }?.content
        require(candidates.any { pin ->
            val authority = pin.authority
            authority is CredentialReceiptAuthority.SdJwtVc && authority.signedIssuer == issuer && signatureMatches(jwt, pin.key)
        })
        require(SDJwt.parse(wire).sdPayload.verifyDisclosures())
        require(claims["vct"]?.jsonPrimitive?.let { it.isString && it.content.isNotBlank() } == true)
        val now = Clock.System.now().epochSeconds
        for (name in listOf("nbf", "exp")) {
            val value = claims[name]?.jsonPrimitive ?: continue
            val time = requireNotNull(value.takeUnless { it.isString }?.doubleOrNull)
            require(time.isFinite() && if (name == "exp") allowExpired || now < time else now >= time)
        }
        require(CredentialParser.detectAndParse(wire).second.credentialData == credential.credentialData)
    }

    private suspend fun signatureMatches(jwt: String, pin: EncodedKey.Jwk): Boolean = try {
        val key = runtime.restore(pin.toStoredSoftwareKey(KeyId("receipt"), setOf(KeyUsage.VERIFY)))
        CompactJws.verify(jwt, key, JwsAlgorithm.ES256)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private suspend fun verifyMdoc(credential: MdocsCredential, candidates: List<Pin>, allowExpired: Boolean) {
        val canonical = CredentialParser.detectAndParse(requireNotNull(credential.signed)).second as MdocsCredential
        require(canonical.credentialData == credential.credentialData)
        val now = Clock.System.now()
        val mso = requireNotNull(canonical.documentMso)
        val validity = mso.validityInfo
        require(validity.signed <= now && validity.validFrom <= now && validity.validFrom <= validity.validUntil)
        require(allowExpired || now <= validity.validUntil)
        val result = verifyIssuerAuthentication(canonical.document, verificationTime = if (allowExpired) validity.signed else now)
        verifyMdocCertificateProfile(canonical.document)
        require(result.coseAlgorithm == -7)
        val publicKey = requireNotNull(result.signerKey.capabilities.publicKeyExporter).exportPublicKey()
        val actual = Jwk.sha256Thumbprint(publicKey.toPublicJwk(result.signerKey.spec))
        require(candidates.any { it.authority is CredentialReceiptAuthority.Mdoc && Jwk.sha256Thumbprint(it.key) == actual })
        verifyIssuerSignedItemDigests(canonical.document, mso)
    }
}

private const val RECEIPT_ORIGIN = "walt.id:credential-receipt-issuer"

internal fun StoredCredential.receiptOrigin(): String? = (metadata?.get(RECEIPT_ORIGIN) as? JsonPrimitive)?.contentOrNull

internal fun receiptMetadata(metadata: JsonObject?, origin: String?): JsonObject? {
    if (origin == null && metadata?.containsKey(RECEIPT_ORIGIN) != true) return metadata
    val fields = metadata.orEmpty() - RECEIPT_ORIGIN
    return JsonObject(if (origin == null) fields else fields + (RECEIPT_ORIGIN to JsonPrimitive(origin)))
}
