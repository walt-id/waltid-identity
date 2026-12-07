@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.wallet2.mobile

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.cose.coseCompliantCbor
import id.walt.cose.toCoseKey
import id.walt.credentials.CredentialParser
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key as ManagedKeyMaterial
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.objects.document.Document
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet as CoreWallet
import id.walt.wallet2.data.withImportedHolderKeyBinding
import id.walt.wallet2.persistence.keys.PolicyAwareWalletKeyStore
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Issues an mDL to [holderKey] and persists its exact provider-qualified holder-key binding. */
internal suspend fun annexCBoundMdl(
    holderKey: ManagedKeyMaterial,
    keyStore: PolicyAwareWalletKeyStore,
    givenName: CborElement? = null,
): StoredCredential {
    val issuerKey = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
        GenerateSoftwareKeyRequest(
            id = KeyId("annex-c-issuer-key"),
            spec = KeySpec.Ec(EcCurve.P256),
            usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
        )
    )
    val signatureAlgorithm = SignatureAlgorithm.Ecdsa(
        DigestAlgorithm.SHA_256,
        EcdsaSignatureEncoding.DER,
    )
    val certificate = X509CertificateUtil.createSelfSignedCertificate(issuerKey, signatureAlgorithm) {
        subjectDn = "CN=Annex C wallet test issuer"
    }
    val holderPublicJwk = holderKey.capabilities.publicKeyExporter!!.exportPublicKey() as EncodedKey.Jwk
    val issuerSigned = MdocIssuer.issueUniversal(
        issuerKey = issuerKey,
        signatureAlgorithm = Cose.Algorithm.ES256,
        issuerCertificate = listOf(CoseCertificate(certificate.encodedDer.toByteArray())),
        holderKey = holderPublicJwk.toCoseKey(),
        docType = "org.iso.18013.5.1.mDL",
        data = MdocIssuer.MdocUniversalIssuanceData(
            namespaces = mapOf(
                "org.iso.18013.5.1" to JsonObject(mapOf(
                    "given_name" to JsonPrimitive("Ada"), "family_name" to JsonPrimitive("Lovelace"),
                ))
            )
        ),
        valueMappingFunction = { type, namespace, name, value ->
            if (name == "given_name" && givenName != null) givenName
            else MdocIssuer.defaultSchemalessMappingFunction(type, namespace, name, value)
        },
    )
    val raw = coseCompliantCbor.encodeToByteArray(
        Document.serializer(),
        Document(docType = "org.iso.18013.5.1.mDL", issuerSigned = issuerSigned),
    ).encodeToBase64Url()
    val credential = StoredCredential(
        id = "mdl-1",
        credential = CredentialParser.detectAndParse(raw).second,
        label = "mDL",
    )
    return CoreWallet(id = "annex-c-binding", keyStores = listOf(keyStore))
        .withImportedHolderKeyBinding(credential)
}

internal const val READER_ENCRYPTION_INFO =
    "gmVkY2FwaaJlbm9uY2VQAQIDBAUGBwgJCgsMDQ4PEHJyZWNpcGllbnRQdWJsaWNLZXmkAQIgASFYIM4ukI9BoHfMYjKmokWc5GMiN7DJBQAPPZBHXHhwmuQEIlgg-JyeRcamM-uCS1N-naE0itVbs7fQ_5xbujSSK9pYdb4"

internal const val SIGNED_READER_REQUEST =
    "omd2ZXJzaW9uYzEuMGtkb2NSZXF1ZXN0c4GibGl0ZW1zUmVxdWVzdNgYWEqiZ2RvY1R5cGV1b3JnLmlzby4xODAxMy41LjEubURMam5hbWVTcGFjZXOhcW9yZy5pc28uMTgwMTMuNS4xoWpnaXZlbl9uYW1l9GpyZWFkZXJBdXRohEOhASahGCFZAbUwggGxMIIBV6ADAgECAhQmSVpGsiOQRmUN0-Tb6o-d4ccPqTAKBggqhkjOPQQDAjAuMRAwDgYDVQQDDAdFeGFtcGxlMQ0wCwYDVQQKDARUZXN0MQswCQYDVQQGEwJVUzAeFw0yNjAzMzEwOTA0MzBaFw0yNzAzMzEwOTA0MzBaMC4xEDAOBgNVBAMMB0V4YW1wbGUxDTALBgNVBAoMBFRlc3QxCzAJBgNVBAYTAlVTMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEzi6Qj0Ggd8xiMqaiRZzkYyI3sMkFAA89kEdceHCa5AT4nJ5FxqYz64JLU36doTSK1Vuzt9D_nFu6NJIr2lh1vqNTMFEwHQYDVR0OBBYEFLCOqC6VxYfgCpMnA-MEaPdUYgCxMB8GA1UdIwQYMBaAFLCOqC6VxYfgCpMnA-MEaPdUYgCxMA8GA1UdEwEB_wQFMAMBAf8wCgYIKoZIzj0EAwIDSAAwRQIhAKhYCV4ZGpH6Rv7lJ5G3-xyiBk-JCIzvAnr21p0Q88nBAiB3KAhlIxBJeXFdtnXRAq03qpKOCCoVVRXj9nb-mcFQGfZYQE524YTazDQiCCYBcZRzZHc0GfcMBDJVNIRZ1Svd3hXLG7pj8eTefRllnxRtj4nGQO-MQIJoRqPaDiMuIh1BLVU"
