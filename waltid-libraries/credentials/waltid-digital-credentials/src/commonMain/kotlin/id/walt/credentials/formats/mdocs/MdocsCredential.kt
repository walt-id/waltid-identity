package id.walt.credentials.formats

import id.walt.cose.toCoseVerifier
import id.walt.cose.verify
import id.walt.credentials.signatures.CoseCredentialSignature
import id.walt.credentials.signatures.CredentialSignature
import id.walt.crypto.keys.Key
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.keys.Key as Crypto2Key
import id.walt.did.dids.resolver.local.DidJwkResolver
import id.walt.mdoc.crypto.MdocCrypto
import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.objects.mso.MobileSecurityObject
import id.walt.mdoc.parser.MdocParser
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.*
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

internal const val MSO_MDOC_FORMAT = "mso_mdoc"
private const val VC_MDOCS_SERIAL_NAME = "vc-mdocs"

/**
 * An ISO mobile document with a JSON view of its data. Use [document] for the original issuer-signed
 * items and [documentMso] for their expected digests and device binding.
 *
 * @constructor Keep the projection and document type consistent with the supplied signed representation.
 * Construction and deserialization do not authenticate them.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable(with = MdocsCredential.MdocsCredentialSerializer::class)
@SerialName(VC_MDOCS_SERIAL_NAME)
data class MdocsCredential(
    /** JSON projection for reading document data. It can contain personal attributes. */
    override val credentialData: JsonObject,

    /** Original base64url document or device response. Required for decoding and verification. */
    override val signed: String?,

    /** The document type, e.g., "org.iso.18013.5.1.mDL". */
    val docType: String,

    /** Optional extracted signer information. The authoritative COSE object is inside [document]. */
    override val signature: CredentialSignature? = null,

    /** Optional issuer label. Authenticate the document signer separately. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    override var issuer: String? = null,

    /** Optional subject label, independent of the device key. */
    @EncodeDefault
    override var subject: String? = null,
) : DigitalCredential() {
    /** OpenID format identifier `mso_mdoc`. */
    override val format: String = MSO_MDOC_FORMAT

    /**
     * This virtual DID is *virtual*: It does not exist in the mdocs credential.
     * Instead, it is put there by the credential parser (parsing from mdocs issuer auth chain),
     * so that it does not need to be reparsed every time.
     */
    /*override suspend fun getSignerKey(): Key {
        requireNotNull(signature) { "Mdocs credential is not signed" }
        require(signature is CoseCredentialSignature) { "Mdocs is signed with wrong signature" }

        //val issuerVirtualDid = issuer ?: throw IllegalArgumentException("Missing virtual issuer DID")
        //val issuerKey = issuerDidResolver.resolveToKey(issuerVirtualDid).getOrThrow()
        return signature.signerKey
    }*/
    /** Reads the extracted COSE signer key. Throws if that metadata is missing. */
    @Deprecated("Use getSignerCrypto2Key()")
    override suspend fun getSignerKey(): Key {
        require(signature is CoseCredentialSignature) { "Invalid signature for Mdocs credential" }
        return signature.signerKey.key
    }

    /** Imports the device key from the Mobile Security Object using the older key API. */
    @Deprecated("Use getHolderCrypto2Key()")
    override suspend fun getHolderKey(): Key =
        JWKKey.importJWK(documentMso.deviceKeyInfo.deviceKey.toJWK().toString()).getOrThrow()

    /** Imports the device key from [documentMso]. Check issuer authentication and device possession separately. */
    override suspend fun getHolderCrypto2Key(): Crypto2Key =
        MdocCrypto.coseKeyToCrypto2Key(documentMso.deviceKeyInfo.deviceKey)

    /** Extracts the document signer key from issuer authentication. Invalid input throws. Validate the certificate path separately. */
    override suspend fun getSignerCrypto2Key(): Crypto2Key = document.issuerSigned.getParsedIssuerAuthCrypto2().signerKey

    /** Issuer signature helpers for decoded mobile documents. */
    companion object {
        private val log = KotlinLogging.logger { }
        private val issuerDidResolver = DidJwkResolver()

        /** Checks the issuer signature with the supplied key and throws on failure. Item digests require separate validation. */
        @Deprecated("Use the shared crypto2 mdoc issuer-authentication verification API")
        suspend fun verifyMdocSignature(document: Document, issuerKey: Key) {
            log.trace { "Verifying issuerAuth signature with issuer key..." }
            val issuerAuthSignatureValid = document.issuerSigned.issuerAuth.verify(issuerKey.toCoseVerifier())

            require(issuerAuthSignatureValid) { "IssuerAuth signature is invalid!" }
        }

        /**
         * hack to make [MdocsCredential] mockable for testing,
         * otherwise would have to inject the document parser into the constructor
         */
        internal var msoExtractionTestHook: ((MdocsCredential) -> MobileSecurityObject?)? = null

    }

    /** Decodes the retained signed document on first access. Missing or malformed data throws. */
    val document by lazy { parseToDocument() }
    /** Decodes the Mobile Security Object on first access. Check its signature, validity and item digests before relying on it. */
    val documentMso by lazy {
        msoExtractionTestHook?.invoke(this) ?: document.issuerSigned.decodeMobileSecurityObject()
    }

    private fun parseToDocument(): Document {
        requireNotNull(signed) { "No signed in Mdocs credential" }
        return MdocParser.parseToDocument(signed)
    }

    /** Checks issuer authentication with the supplied key and returns the stored JSON view. */
    @Deprecated("Use verifyCrypto2(publicKey, allowedAlgorithms)")
    override suspend fun verify(publicKey: Key): Result<JsonElement> {
        return runCatching { verifyMdocSignature(document, publicKey) }
            .map { credentialData }
    }

    /**
     * Checks the `issuerAuth` signature with the supplied public key and permitted COSE algorithms.
     * Returns [credentialData] on success. This projection can be supplied independently. Validate
     * the issuer chain, MSO validity, each issuer-signed item digest and any required device proof separately.
     */
    override suspend fun verifyCrypto2(
        publicKey: Crypto2Key,
        allowedAlgorithms: Crypto2VerificationAlgorithms,
    ): Result<JsonElement> = crypto2Result {
        require(allowedAlgorithms.cose.isNotEmpty()) { "Mdoc verification requires an explicit COSE allowlist" }
        require(document.issuerSigned.issuerAuth.verify(publicKey, allowedAlgorithms.cose)) {
            "IssuerAuth signature is invalid"
        }
        credentialData
    }

    /** Checks issuer authentication with the embedded signer key. This leaves issuer authority and item digests unchecked. */
    @Deprecated("Use getSignerCrypto2Key() and verifyCrypto2() with an explicit algorithm allowlist")
    suspend fun verify(): Result<JsonElement> {
        val signerKey = getSignerKey()
        return verify(signerKey)
    }

    /** Stores the document and JSON projection with an optional decoded Mobile Security Object for readers. */
    object MdocsCredentialSerializer : KSerializer<MdocsCredential> {

        @Serializable
        @SerialName(VC_MDOCS_SERIAL_NAME)
        private data class MdocsCredentialDataTransferObject(
            // kotlinx.serialization doesn't support unwrapping,
            // so listing each property, instead of nesting the MdocsCredential object
            val credentialData: JsonObject,
            val signed: String?,
            val docType: String,
            val signature: CredentialSignature? = null,
            val issuer: String? = null,
            val subject: String? = null,
            val format: String,
            val mso: MobileSecurityObject?
        )

        /** Descriptor for the `vc-mdocs` representation, including its optional decoded security object. */
        override val descriptor: SerialDescriptor = MdocsCredentialDataTransferObject.serializer().descriptor

        /** Writes the supplied view. If the Mobile Security Object cannot be decoded, its serialized value is null. */
        override fun serialize(encoder: Encoder, value: MdocsCredential) {
            val mso = msoExtractionTestHook?.invoke(value) ?: runCatching {
                value.parseToDocument().issuerSigned.decodeMobileSecurityObject()
            }.getOrNull()

            val dataTransferObject = MdocsCredentialDataTransferObject(
                credentialData = value.credentialData,
                signed = value.signed,
                docType = value.docType,
                signature = value.signature,
                issuer = value.issuer,
                subject = value.subject,
                format = value.format,
                mso = mso
            )

            encoder.encodeSerializableValue(MdocsCredentialDataTransferObject.serializer(), dataTransferObject)
        }

        /** Restores the supplied fields. Later access to [MdocsCredential.documentMso] decodes the signed document again. */
        override fun deserialize(decoder: Decoder): MdocsCredential {
            val dataTransferObject = decoder.decodeSerializableValue(MdocsCredentialDataTransferObject.serializer())

            return MdocsCredential(
                credentialData = dataTransferObject.credentialData,
                signed = dataTransferObject.signed,
                docType = dataTransferObject.docType,
                signature = dataTransferObject.signature,
                issuer = dataTransferObject.issuer,
                subject = dataTransferObject.subject
            )
        }
    }
}
