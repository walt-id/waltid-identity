@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.objects.document

import kotlinx.serialization.decodeFromByteArray
import id.walt.cose.decodeTaggedCbor
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.cose.CoseHeaders
import id.walt.cose.CoseSign1
import id.walt.cose.coseCompliantCbor
import id.walt.crypto.keys.Key
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.objects.MdocsCborSerializer
import id.walt.mdoc.objects.elements.IssuerSignedItem
import id.walt.mdoc.objects.elements.IssuerSignedList
import id.walt.mdoc.objects.elements.NamespacedIssuerSignedListSerializer
import id.walt.mdoc.objects.mso.MobileSecurityObject
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.*
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonObject
import kotlin.io.encoding.Base64
import id.walt.crypto2.keys.Key as Crypto2Key
import kotlinx.serialization.ExperimentalSerializationApi

/**
 * Disclosed issuer items and their signed MSO under [ISO/IEC 18013-5:2021](https://www.iso.org/standard/69084.html) §8.3.2.1.2.3. Verify issuer trust, the signature
 * and each disclosed item digest before relying on a claim.
 */
@ConsistentCopyVisibility
@Serializable
data class IssuerSigned private constructor(
    /**
     * Items grouped by namespace, or null when omitted. Keep each retained encoding for digest checks and
     * onward disclosure.
     */
    @SerialName("nameSpaces")
    @Serializable(with = NamespacedIssuerSignedListSerializer::class)
    val namespaces: Map<String, @Contextual IssuerSignedList>? = null,

    /** COSE_Sign1 carrying the signed MSO. Its header can supply the signer certificate chain. */
    @SerialName("issuerAuth")
    val issuerAuth: CoseSign1 // MobileSecurityObject
) {

    /**
     * Decodes the tagged MSO payload without authenticating it. A missing or malformed payload throws
     * IllegalArgumentException. Keep its message and cause out of logs because they can include input data.
     */
    fun decodeMobileSecurityObject() = runCatching {
        coseCompliantCbor.decodeFromByteArray<MobileSecurityObject>(mobileSecurityObjectBytes())
    }.getOrElse { failure ->
        if (failure is Error) throw failure
        log.trace { "MSO decode failed: invalid CBOR payload" }
        throw IllegalArgumentException("Invalid mobile security object encoding")
    }

    /** Reads signed MSO fields without dropping extensions unknown to the typed model. */
    fun decodeMobileSecurityObjectCbor(): CborMap =
        coseCompliantCbor.decodeFromByteArray<CborElement>(mobileSecurityObjectBytes()) as CborMap

    private fun mobileSecurityObjectBytes(): ByteArray {
        val encoded = decodeTaggedCbor(requireNotNull(issuerAuth.payload) { "MSO payload is missing" })
        require(encoded.isNotEmpty() && (encoded[0].toInt() and 0xff) shr 5 == 5) { "MSO must be a CBOR map" }
        return encoded
    }

    /**
     * Projects disclosed items for display using the namespace serializers. Missing namespaces produce an
     * empty object and null conversions are omitted. Keep original bytes for verification.
     */
    fun namespacesToJson() = buildJsonObject {
        namespaces?.forEach { (namespace, issuerSignedList) ->
            putJsonObject(namespace) {
                issuerSignedList.entries.forEach { wrappedItem ->
                    val item = wrappedItem.value

                    // The registry erases serializer types; toJsonElement handles mismatches with its fallback.
                    val serialized: JsonElement = MdocsCborSerializer.toJsonElement(
                        namespace, item.elementIdentifier, item.elementValue,
                    )

                    if (serialized != JsonNull)
                        put(item.elementIdentifier, serialized)
                }
            }
        }
    }

    /**
     * Signer material extracted for the legacy key API. Verify the signature and trust chain separately.
     *
     * @constructor Pair the presented chain with the key from its first certificate. Construction does not
     *   check that they correspond.
     */
    @Deprecated("Use ParsedIssuerAuthCrypto2")
    data class ParsedIssuerAuth(
        /**
         * Presented certificate chain in header order, with each DER certificate encoded as standard
         * Base64.
         */
        val x5c: List<String>,
        /** Public verification key from the first presented certificate. Extraction alone grants no trust. */
        val signerKey: Key,
    )

    /**
     * Signer material extracted for the crypto2 key API. Verify the signature and trust chain separately.
     *
     * @constructor Pair the presented chain with the key from its first certificate. Construction does not
     *   check that they correspond.
     */
    data class ParsedIssuerAuthCrypto2(
        /**
         * Presented certificate chain in header order, with each DER certificate encoded as standard
         * Base64.
         */
        val x5c: List<String>,
        /** Public verification key from the first presented certificate. Extraction alone grants no trust. */
        val signerKey: Crypto2Key,
    )

    /**
     * Extracts the presented chain and legacy public key. New callers can use getParsedIssuerAuthCrypto2.
     * Missing or unusable signer material can throw.
     */
    @Deprecated("Use getParsedIssuerAuthCrypto2()")
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun getParsedIssuerAuth(): ParsedIssuerAuth {
        // Per ISO 18013-5 §9.1.2.4: x5chain SHALL be in the unprotected header.
        // Readers SHOULD also support x5chain in the protected header (for backwards compat / future).
        val containedX5c = containedX5c()

        val convertedX5c = containedX5c.map { Base64.encode(it.rawBytes) }

        val signerKeyCertificate = containedX5c.firstOrNull()
            ?: throw IllegalArgumentException("Contained x5c X509 certificate chain in Mdocs credentials is empty (no signer element)")
        val signerKey = JWKKey.importFromDerCertificate(signerKeyCertificate.rawBytes)
            .getOrThrow()

        return ParsedIssuerAuth(x5c = convertedX5c, signerKey = signerKey)
    }

    /**
     * Reads the unprotected certificate chain first, falling back to the protected header when absent.
     * Imports the first certificate’s public key. Missing, malformed or unsupported signer material can
     * throw. Verify trust separately.
     */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun getParsedIssuerAuthCrypto2(): ParsedIssuerAuthCrypto2 {
        val containedX5c = containedX5c()
        val convertedX5c = containedX5c.map { Base64.encode(it.rawBytes) }
        val signerCertificate = containedX5c.firstOrNull()
            ?: throw IllegalArgumentException("Contained x5c X509 certificate chain in Mdocs credentials is empty (no signer element)")

        val cert = X509CertificateUtil.parseCertificateDerEncoded(ByteString(signerCertificate.rawBytes))
        return ParsedIssuerAuthCrypto2(
            x5c = convertedX5c,
            signerKey = cert.restoreSubjectPublicKey(crypto2Runtime)
        )
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun containedX5c() = issuerAuth.unprotected.x5chain
        ?: runCatching {
            // Fall back to protected header if unprotected has no x5chain
            coseCompliantCbor.decodeFromByteArray<CoseHeaders>(issuerAuth.protected).x5chain
        }.getOrNull()
        ?: throw IllegalArgumentException("Missing x5c X509 certificate chain in Mdocs credential")


    /** Builds the issuer portion from fresh items or from preserved encoded lists. */
    companion object {
        /** Shared logger. Keep signed payloads and decoder errors out of diagnostics. */
        val log = KotlinLogging.logger { }
        private val crypto2Runtime = CryptoRuntime(defaultSoftwareKeyProviders())

        /**
         * Encodes each supplied item and attaches the existing issuer proof. Use fromIssuerSignedLists for
         * previously issued bytes whose encoding must survive disclosure.
         */
        fun fromIssuerSignedItems(
            namespacedItems: Map<String, List<IssuerSignedItem>>,
            issuerAuth: CoseSign1, // MobileSecurityObject
        ): IssuerSigned = IssuerSigned(
            namespaces = namespacedItems.map { (namespace, value) ->
                namespace to IssuerSignedList.fromIssuerSignedItems(value, namespace)
            }.toMap(),
            issuerAuth = issuerAuth
        )

        /**
         * Creates an [IssuerSigned] using existing namespace wrappers so received
         * `IssuerSignedItemBytes` survive selective disclosure without re-encoding.
         */
        fun fromIssuerSignedLists(
            namespaces: Map<String, IssuerSignedList>,
            issuerAuth: CoseSign1,
        ): IssuerSigned = IssuerSigned(namespaces = namespaces, issuerAuth = issuerAuth)
    }
}
