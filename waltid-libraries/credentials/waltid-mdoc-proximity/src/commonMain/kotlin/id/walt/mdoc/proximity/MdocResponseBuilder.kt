@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.proximity

import dev.whyoleg.cryptography.CryptographyProvider
import id.walt.cose.Cose
import id.walt.cose.CoseHeaders
import id.walt.cose.CoseHmacKey
import id.walt.cose.CoseKey
import id.walt.cose.CoseMac0
import id.walt.cose.CoseSign1
import id.walt.cose.coseCompliantCbor
import id.walt.cose.createAndSignDetached
import id.walt.cose.selectCoseSignatureAlgorithm
import id.walt.cose.toEncodedJwk
import id.walt.cose.toCoseKey
import id.walt.crypto2.hpke.Hpke
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.toPublicJwk
import id.walt.mdoc.crypto.MdocCryptoHelper
import id.walt.mdoc.crypto.MdocKdf
import id.walt.mdoc.encoding.ByteStringWrapper
import id.walt.mdoc.objects.edition2.DeviceSigned
import id.walt.mdoc.objects.SessionTranscript
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceResponse
import id.walt.mdoc.objects.edition2.deviceretrieval.ElementReference
import id.walt.mdoc.objects.edition2.deviceretrieval.EncryptedDocuments
import id.walt.mdoc.objects.edition2.deviceretrieval.EncryptedDocumentsPlaintext
import id.walt.mdoc.objects.edition2.deviceretrieval.EncryptionParameters
import id.walt.mdoc.objects.edition2.deviceretrieval.ZkDocument
import id.walt.mdoc.objects.edition2.document.DeviceAuth
import id.walt.mdoc.objects.edition2.document.Document
import id.walt.mdoc.objects.edition2.document.IssuerSigned
import id.walt.mdoc.objects.elements.DeviceNameSpaces
import id.walt.mdoc.objects.edition2.elements.IssuerSignedList
import id.walt.mdoc.objects.mso.KeyAuthorization
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import org.kotlincrypto.hash.sha2.SHA256

/** Device proof to create over this document and its session transcript. */
sealed interface MdocAuthenticationMethod {
    /**
     * Sign with the holder key.
     *
     * @constructor Supply a nonempty algorithm allowlist or omit it.
     */
    data class Signature(
        /** Allowed COSE algorithm identifiers, or null without an additional restriction. */
        val acceptedAlgorithms: Set<Int>? = null,
    ) : MdocAuthenticationMethod {
        init {
            require(acceptedAlgorithms == null || acceptedAlgorithms.isNotEmpty()) {
                "Accepted signature algorithms must be omitted or non-empty"
            }
        }
    }
    /**
     * Derive a MAC shared with this reader. Deployments requiring signatures must use [MdocAuthenticationMethod.Signature].
     *
     * @constructor Bind the MAC to the established reader key.
     */
    data class Mac(
        /** Peer's public ephemeral key for this session. */
        val eReaderKey: CoseKey,
    ) : MdocAuthenticationMethod
}

/** Whether this live holder key can create an ISO device MAC with the established reader key. */
suspend fun Key.supportsMdocDeviceMac(eReaderKey: CoseKey): Boolean = try {
    MdocSessionKeyValidator.requireCompatiblePeerKey(
        localKey = this,
        peerKey = eReaderKey.toEncodedJwk(),
        provider = CryptographyProvider.Default,
    )
    true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}

/**
 * Authorized inputs for constructing one outgoing document. Review every outgoing field, including extensions.
 *
 * @constructor Supply the source, approved fields, live matching holder key and permitted proof method.
 */
data class MdocDocumentPresentation(
    /** Source document. The builder preserves outer Document and IssuerSigned extensions. Remove unapproved extensions first. */
    val source: Document,
    /** Live key matching the public device key in the signed security object. */
    val holderKey: Key,
    /** Only these issuer items are selected. The issuer authentication accompanies them. */
    val selectedIssuerElements: Set<ElementReference>,
    /** Every supplied device field is disclosed and must be authorized by the signed security object. */
    val deviceNameSpaces: DeviceNameSpaces = DeviceNameSpaces(emptyMap()),
    /** Optional namespace and element error codes. Use zero or application-specific negative values. */
    val elementErrors: Map<String, Map<String, Long>> = emptyMap(),
    /** Proof method for binding the document to this session. */
    val authentication: MdocAuthenticationMethod,
) {
    init {
        require(elementErrors.keys.all { it.isNotBlank() })
        require(elementErrors.values.all { errors ->
            errors.isNotEmpty() && errors.keys.all { it.isNotBlank() } && errors.values.all { it <= 0 }
        })
    }
}

/**
 * Failure to supply one requested document.
 *
 * @constructor Supply a nonblank document type and nonpositive error code.
 */
data class MdocDocumentError(
    /** Requested document type. */
    val docType: String,
    /** Zero or an application-specific negative code. */
    val code: Long,
) {
    init {
        require(docType.isNotBlank())
        require(code <= 0) { "Document error codes must be zero or application-specific negative values" }
    }
}

/**
 * Builds selectively disclosed documents while keeping key access in the caller-provided handle.
 *
 * @constructor Create a builder. The caller remains responsible for reader policy and consent.
 */
class MdocResponseBuilder {
    /** Checks key binding and device-field authorization, selects signed items and creates a fresh device proof. Outer extensions pass through. */
    suspend fun buildDocument(
        presentation: MdocDocumentPresentation,
        transcript: SessionTranscript,
    ): Document {
        val source = presentation.source
        val mso = source.issuerSigned.decodeMobileSecurityObject()
        require(source.docType == mso.docType) { "Document and MSO docType do not match" }
        requireHolderKeyMatchesMso(presentation.holderKey, mso.deviceKeyInfo.deviceKey)
        val selectedIssuer = selectIssuerSigned(source.issuerSigned, presentation.selectedIssuerElements)
        requireDeviceNamespacesAuthorized(presentation.deviceNameSpaces, mso.deviceKeyInfo.keyAuthorizations)
        val encodedNamespaces = coseCompliantCbor.encodeToByteArray(
            DeviceNameSpaces.serializer(),
            presentation.deviceNameSpaces,
        )
        val wrappedNamespaces = ByteStringWrapper(presentation.deviceNameSpaces, encodedNamespaces)
        val deviceAuthentication = MdocCryptoHelper.buildDeviceAuthenticationBytes(
            transcript,
            source.docType,
            wrappedNamespaces,
        )
        val auth = when (val method = presentation.authentication) {
            is MdocAuthenticationMethod.Signature -> {
                val algorithm = presentation.holderKey.selectCoseSignatureAlgorithm(method.acceptedAlgorithms)
                DeviceAuth.Signature(
                    signature = CoseSign1.createAndSignDetached(
                        protectedHeaders = CoseHeaders(algorithm = algorithm),
                        detachedPayload = deviceAuthentication,
                        key = presentation.holderKey,
                    )
                )
            }
            is MdocAuthenticationMethod.Mac -> DeviceAuth.Mac(
                mac = createMac(presentation.holderKey, method.eReaderKey, transcript, deviceAuthentication)
            )
        }
        return Document(
            docType = source.docType,
            issuerSigned = selectedIssuer,
            deviceSigned = DeviceSigned(wrappedNamespaces, auth),
            errors = presentation.elementErrors.takeIf { it.isNotEmpty() },
            extensions = source.extensions,
        )
    }

    /** Builds ordinary documents and appends supplied proof, encrypted and error entries. Include only approved content. */
    suspend fun buildResponse(
        presentations: List<MdocDocumentPresentation> = emptyList(),
        transcript: SessionTranscript,
        zkDocuments: List<ZkDocument> = emptyList(),
        encryptedDocuments: List<EncryptedDocuments> = emptyList(),
        documentErrors: List<MdocDocumentError> = emptyList(),
        status: UInt = 0u,
    ): DeviceResponse {
        return DeviceResponse(
            version = "1.0",
            documents = presentations.map { buildDocument(it, transcript) }.takeIf { it.isNotEmpty() },
            zkDocuments = zkDocuments.toList().takeIf { it.isNotEmpty() },
            encryptedDocuments = encryptedDocuments.toList().takeIf { it.isNotEmpty() },
            documentErrors = documentErrors.map { mapOf(it.docType to it.code) }.takeIf { it.isNotEmpty() },
            status = status,
        )
    }

    /** Builds and HPKE-seals one DocRequest response, preserving supplied encoded encryption parameters. */
    suspend fun buildEncryptedDocuments(
        docRequestId: UInt,
        presentations: List<MdocDocumentPresentation> = emptyList(),
        zkDocuments: List<ZkDocument> = emptyList(),
        transcript: SessionTranscript,
        encryptionParameters: ByteStringWrapper<EncryptionParameters>,
    ): EncryptedDocuments {
        require(presentations.isNotEmpty() || zkDocuments.isNotEmpty()) {
            "An encrypted document response must contain a document"
        }
        val exactParameters = encryptionParameters.serialized.takeIf { it.isNotEmpty() }
            ?: coseCompliantCbor.encodeToByteArray(
                EncryptionParameters.serializer(),
                encryptionParameters.value,
            )
        val encryptionTranscript = transcript.withDocumentEncryptionParameters(exactParameters)
        val plaintext = EncryptedDocumentsPlaintext(
            documents = presentations.map { buildDocument(it, encryptionTranscript) }.takeIf { it.isNotEmpty() },
            zkDocuments = zkDocuments.toList().takeIf { it.isNotEmpty() },
        )
        val sealed = Hpke.sealBase(
            recipientPublicKey = encryptionParameters.value.recipientPublicKey.toEncodedJwk(),
            plaintext = coseCompliantCbor.encodeToByteArray(
                EncryptedDocumentsPlaintext.serializer(),
                plaintext,
            ),
            info = coseCompliantCbor.encodeToByteArray(
                SessionTranscript.serializer(),
                encryptionTranscript,
            ),
        )
        require(sealed.suite == Hpke.P256_HKDF_SHA256_AES_128_GCM) {
            "Document response encryption requires the ISO HPKE suite"
        }
        return EncryptedDocuments(
            enc = sealed.encapsulatedKey.toByteArray(),
            cipherText = sealed.ciphertext.toByteArray(),
            docRequestID = docRequestId,
        )
    }

    private fun selectIssuerSigned(
        issuerSigned: IssuerSigned,
        selected: Set<ElementReference>,
    ): IssuerSigned {
        val available = issuerSigned.namespaces.orEmpty()
        val selectedByNamespace = selected.groupBy(ElementReference::namespace)
        val namespaces = selectedByNamespace.mapValues { (namespace, references) ->
            val source = available[namespace]
                ?: throw IllegalArgumentException("Selected issuer namespace is unavailable: $namespace")
            val identifiers = references.map(ElementReference::elementIdentifier).toSet()
            val entries = identifiers.map { identifier ->
                source.entries.singleOrNull { it.value.elementIdentifier == identifier }
                    ?: throw IllegalArgumentException("Selected issuer element is unavailable: $namespace.$identifier")
            }
            IssuerSignedList(entries)
        }
        return IssuerSigned.fromIssuerSignedLists(
            namespaces = namespaces,
            issuerAuth = issuerSigned.issuerAuth,
            extensions = issuerSigned.extensions,
        )
    }

    private suspend fun requireHolderKeyMatchesMso(holderKey: Key, msoKey: CoseKey) {
        val holderPublic = requireNotNull(holderKey.capabilities.publicKeyExporter) {
            "Selected holder key cannot export public material"
        }.exportPublicKey().toPublicJwk(holderKey.spec)
        val holderCose = holderPublic.toCoseKey()
        require(
            holderCose.kty == msoKey.kty && holderCose.crv == msoKey.crv &&
                holderCose.x.contentEquals(msoKey.x) && holderCose.y.contentEquals(msoKey.y)
        ) {
            "Selected holder key does not match the mdoc MSO device key"
        }
    }

    private fun requireDeviceNamespacesAuthorized(
        namespaces: DeviceNameSpaces,
        authorizations: KeyAuthorization?,
    ) {
        if (namespaces.entries.isEmpty()) return
        val policy = requireNotNull(authorizations) { "Device-signed elements require MSO keyAuthorizations" }
        namespaces.entries.forEach { (namespace, elements) ->
            val namespaceAuthorized = namespace in policy.namespaces.orEmpty()
            val authorizedElements = policy.dataElements?.get(namespace).orEmpty().toSet()
            require(namespace !in policy.namespaces.orEmpty() || namespace !in policy.dataElements.orEmpty()) {
                "MSO keyAuthorizations cannot grant the same namespace twice"
            }
            require(namespaceAuthorized || elements.entries.all { it.key in authorizedElements }) {
                "Device key is not authorized for all elements in $namespace"
            }
        }
    }

    private suspend fun createMac(
        holderKey: Key,
        eReaderKey: CoseKey,
        transcript: SessionTranscript,
        deviceAuthentication: ByteArray,
    ): CoseMac0 {
        val keyAgreementAlgorithm = MdocSessionKeyValidator.agreementAlgorithm(holderKey)
        val agreement = requireNotNull(holderKey.capabilities.keyAgreement)
        val readerPublic = MdocSessionKeyValidator.requireCompatiblePeerKey(
            holderKey,
            eReaderKey.toEncodedJwk(),
            CryptographyProvider.Default,
        )
        val sharedSecret = agreement.generateSharedSecret(readerPublic, keyAgreementAlgorithm).toByteArray()
        val transcriptBytes = MdocCryptoHelper.buildSessionTranscriptBytes(transcript)
        val salt = SHA256().digest(transcriptBytes)
        val eMacKey = try {
            MdocKdf.deriveSha256(sharedSecret, salt, "EMacKey".encodeToByteArray(), 32)
        } finally {
            sharedSecret.fill(0)
            salt.fill(0)
        }
        return try {
            CoseMac0.createAndMacDetached(
                protectedHeaders = CoseHeaders(algorithm = Cose.Algorithm.HMAC_256),
                detachedPayload = deviceAuthentication,
                creator = CoseHmacKey(eMacKey).toCoseMacCreator(Cose.Algorithm.HMAC_256),
            )
        } finally {
            eMacKey.fill(0)
        }
    }
}
