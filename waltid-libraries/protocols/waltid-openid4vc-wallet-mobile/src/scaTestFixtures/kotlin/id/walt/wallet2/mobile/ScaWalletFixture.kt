package id.walt.wallet2.mobile

import id.walt.credentials.CredentialParser
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.sdjwt.*
import id.walt.sdjwt.metadata.type.MetadataIntegrity
import id.walt.sdjwt.metadata.type.TypeMetadataResolver
import id.walt.wallet2.consent.PaymentCredentialIssuer
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletKeyStore
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialPreview
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialProtocols
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialRequest
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialResponse
import id.walt.wallet2.mobile.presentation.PresentationCredentialSelection
import id.walt.wallet2.mobile.presentation.PresentationSelection
import id.walt.wallet2.mobile.presentation.PresentationConfiguration
import id.walt.wallet2.mobile.presentation.TransactionDataProfile
import id.walt.wallet2.mobile.presentation.NativeScaPresentationAuthorizer
import id.walt.wallet2.mobile.proximity.snapshot
import id.walt.wallet2.persistence.keys.*
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.serialization.json.*

/** Synthetic issuer and payment data, shared by host and opt-in native tests. */
internal data class ScaWalletFixture(val wallet: Wallet, val request: JsonObject) {
    suspend fun preview(): DigitalCredentialPreview = wallet.previewDigitalCredentialPresentation(
        DigitalCredentialRequest(
            protocol = DigitalCredentialProtocols.OPENID4VP_UNSIGNED,
            dataJson = request.toString(), verifiedOrigin = "https://verifier.example",
        ),
    )
    suspend fun submit(preview: DigitalCredentialPreview): DigitalCredentialResponse {
        val selections = preview.credentialOptions.map {
            PresentationCredentialSelection(it.queryId, it.credential.id)
        }
        val review = wallet.reviewDigitalCredentialPresentation(preview.requestId, PresentationSelection(selections))
        requireNotNull(review.transactions.single().payment)
        return wallet.submitDigitalCredentialPresentation(review)
    }
}

internal suspend fun scaWalletFixture(
    key: Key, provider: PlatformManagedKeyProvider, includeAddress: Boolean = false,
    audit: id.walt.wallet2.history.WalletHistoryWriter? = null,
): ScaWalletFixture {
    val issuer = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
        GenerateSoftwareKeyRequest(KeyId("synthetic-issuer"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)),
    )
    val vct = "https://issuer.example/sca-leaf"
    val parentVct = "https://webuildconsortium.eu/sca/sca-iban/1.0"
    val rootVct = "https://webuildconsortium.eu/sca/1.0"
    val rootMetadata = buildJsonObject {
        put("vct", rootVct)
        put("category", "urn:eu:europa:ec:eudi:sua:sca")
        put("transaction_data_types", buildJsonObject {
            put("urn:eudi:sca:payment:1", buildJsonObject {
                put("schema", "urn:eudi:sca:payment:1")
                put("claims", buildJsonArray {
                    for (path in listOf(listOf("transaction_id"), listOf("amount"), listOf("currency"),
                        listOf("payee", "name"), listOf("payee", "id"))) {
                        add(buildJsonObject {
                            put("path", JsonArray(path.map(::JsonPrimitive)))
                            put("display", buildJsonArray { add(buildJsonObject {
                                put("locale", "en"); put("label", path.last())
                            }) })
                        })
                    }
                })
                put("ui_labels", buildJsonObject {
                    put("affirmative_action_label", buildJsonArray { add(buildJsonObject {
                        put("lang", "en"); put("value", "Pay")
                    }) })
                })
            })
        })
    }
    val parentMetadata = buildJsonObject {
        put("vct", parentVct); put("extends", rootVct)
        put("extends#integrity", MetadataIntegrity.sha256(rootMetadata.toString().encodeToByteArray()))
    }
    val leafMetadata = buildJsonObject {
        put("vct", vct); put("extends", parentVct)
        put("extends#integrity", MetadataIntegrity.sha256(parentMetadata.toString().encodeToByteArray()))
        put("display", buildJsonArray { add(buildJsonObject { put("locale", "en"); put("name", "Inherited SCA attestation") }) })
    }
    val metadataDocuments = mapOf(vct to leafMetadata, parentVct to parentMetadata, rootVct to rootMetadata)
    val metadataSnapshot = TypeMetadataResolver(
        { uri -> metadataDocuments.getValue(uri).toString().encodeToByteArray() }
    ).resolve(vct, MetadataIntegrity.sha256(leafMetadata.toString().encodeToByteArray()), true).snapshot()

    val payload = SDPayload.createSDPayload(buildJsonObject {
        put("iss", "https://issuer.example"); put("vct", vct)
        put("vct#integrity", MetadataIntegrity.sha256(leafMetadata.toString().encodeToByteArray()))
        put("cnf", buildJsonObject {
            put("jwk", Json.parseToJsonElement(requireNotNull(key.capabilities.publicKeyExporter).exportPublicKey().toPublicJwk(key.spec).data.toByteArray().decodeToString()))
        })
        put("masked_iban", "DE**1234")
    }, SDMap(mapOf("masked_iban" to SDField(sd = true))))
    val signer = Crypto2AsyncJWTCryptoProvider(mapOf("issuer" to Crypto2SdJwtKey(issuer, JwsAlgorithm.ES256)))
    suspend fun issue(payload: SDPayload) = CredentialParser.detectAndParse(
        SDJwt.createFromSignedJwt(signer.sign(payload.undisclosedPayload, "issuer", "dc+sd-jwt", emptyMap()), payload).toString(),
    ).second
    val transaction = """{"type":"urn:eudi:sca:payment:1","credential_ids":["payment"],"transaction_data_hashes_alg":["sha-256"],"payload":{"transaction_id":"synthetic","amount":12.5,"currency":"EUR","payee":{"name":"Synthetic shop","id":"synthetic"}}}"""
        .encodeToByteArray().encodeToBase64Url()
    val request = buildJsonObject {
        put("response_type", "vp_token"); put("response_mode", "dc_api"); put("nonce", "synthetic-nonce")
        put("transaction_data", buildJsonArray {
            add(transaction)
            if (includeAddress) add("""{"type":"urn:test:delivery","credential_ids":["address"],"service":"post"}"""
                .encodeToByteArray().encodeToBase64Url())
        })
        put("dcql_query", buildJsonObject { put("credentials", buildJsonArray {
            add(buildJsonObject {
                put("id", "payment"); put("format", "dc+sd-jwt")
                put("meta", buildJsonObject { put("vct_values", buildJsonArray { add(parentVct) }) })
                put("claims", buildJsonArray { add(buildJsonObject { put("path", buildJsonArray { add("masked_iban") }) }) })
            })
            if (includeAddress) add(buildJsonObject {
                put("id", "address"); put("format", "dc+sd-jwt")
                putJsonObject("meta") { putJsonArray("vct_values") { add("urn:test:address") } }
                putJsonArray("claims") {
                    for (part in listOf("city", "country")) addJsonObject { putJsonArray("path") { add("address"); add(part) } }
                }
            })
        }) })
    }
    val backingStore = InMemoryKeyStore().also { it.addCrypto2Key(key) }
    val keys = object : PolicyAwareWalletKeyStore, WalletKeyStore by backingStore {
        override suspend fun keyUseAuthorizationPolicy(keyId: String): KeyUseAuthorizationPolicy? =
            (backingStore.getKeyMaterial(keyId)?.crypto2Key as? ManagedKey)?.let {
                provider.keyUseAuthorizationPolicy(it.storedKey)
            }
    }
    val credentials = InMemoryCredentialStore().also {
        it.addCredential(StoredCredential("synthetic-sca", issue(payload),
            metadata = buildJsonObject { put("sdJwtVcTypeMetadata", metadataSnapshot) }))
        if (includeAddress) {
            // Both selected leaves travel in one disclosure.
            val address = SDPayload.createSDPayload(buildJsonObject {
                put("iss", "https://issuer.example"); put("vct", "urn:test:address")
                put("cnf", payload.undisclosedPayload.getValue("cnf"))
                putJsonObject("address") { put("city", "Vienna"); put("country", "AT") }
            }, SDMap(mapOf("address" to SDField(sd = true))))
            it.addCredential(StoredCredential("synthetic-address", issue(address)))
        }
    }
    val wallet = Wallet(
        walletId = "synthetic-sca-wallet", keyStore = keys, didStore = InMemoryDidStore(), credentialStore = credentials,
        scaAuthorizer = NativeScaPresentationAuthorizer(provider, audit),
        preferredLocales = listOf("en"),
        presentation = PresentationConfiguration(
            transactionDataProfiles = buildList {
                add(TransactionDataProfile.payment())
                if (includeAddress) add(TransactionDataProfile("urn:test:delivery",
                    """{"required":["service"],"properties":{"service":{"const":"post"}},"additionalProperties":false}""",
                    "Delivery"))
            },
            paymentCredentialIssuers = listOf(PaymentCredentialIssuer("https://issuer.example",
                requireNotNull(issuer.capabilities.publicKeyExporter).exportPublicKey().toPublicJwk(issuer.spec)
                    .data.toByteArray().decodeToString())),
        ),
        paymentMetadataHttpClient = HttpClient(MockEngine { request ->
            respond(metadataDocuments.getValue(request.url.toString()).toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }),
    )
    return ScaWalletFixture(wallet, request)
}
