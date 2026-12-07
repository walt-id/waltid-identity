package id.walt.wallet2.handlers

import id.walt.credentials.formats.SdJwtCredential
import id.walt.credentials.CredentialParser
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.W3C11
import id.walt.credentials.signatures.sdjwt.SdJwtSelectiveDisclosure
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.dcql.DcqlParser
import id.walt.dcql.RawDcqlCredential
import id.walt.sdjwt.SDJwt
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.resolveKeyMaterial
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import id.waltid.openid4vp.wallet.presentation.SdJwtVcPresenter
import id.waltid.openid4vp.wallet.request.AuthenticatedClientFacts
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import io.ktor.http.Url
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Presents a nested SD-JWT VC through the whole wallet (parsing, DCQL matching, consent, presenter) and checks
 * what the verifier rebuilds from the vp_token (RFC 9901 §7.1) against the expected result of each request.
 *
 * A claims path presents the claims it selects plus the disclosures containing them, never their selectively
 * disclosable descendants (OpenID4VP §6.4, §7.1).
 */
class WalletNestedSdJwtPresentationTest {

    // ---------------------------------------------------------------------------------------------------------
    // Credential: everything is selectively disclosable except given_name, family_name and nationalities[1].kind
    //
    //   nationalities: ["IN", {kind: "residency", country: "DE", since: 2015, documents: ["passport", "visa"]}, "FR"]
    //   address:       {street: "Main St 1", locality: "Vienna", geo: {lat: 48.2, lng: 16.37}}
    //   matrix:        [["a", "b"], ["c"]]
    // ---------------------------------------------------------------------------------------------------------

    private val sdJwt = sdJwt {
        val nationalities = buildJsonArray {
            add(element("IN"))
            add(element(buildJsonObject {
                put("kind", "residency")
                putJsonArray("_sd") {
                    add(property("country", JsonPrimitive("DE")))
                    add(property("since", JsonPrimitive(2015)))
                    add(property("documents", buildJsonArray { add(element("passport")); add(element("visa")) }))
                }
            }))
            add(element("FR"))
        }
        val address = buildJsonObject {
            putJsonArray("_sd") {
                add(property("street", JsonPrimitive("Main St 1")))
                add(property("locality", JsonPrimitive("Vienna")))
                add(property("geo", buildJsonObject {
                    putJsonArray("_sd") {
                        add(property("lat", JsonPrimitive(48.2)))
                        add(property("lng", JsonPrimitive(16.37)))
                    }
                }))
            }
        }
        val matrix = buildJsonArray {
            add(element(buildJsonArray { add(element("a")); add(element("b")) }))
            add(element(buildJsonArray { add(element("c")) }))
        }
        payload {
            putJsonArray("_sd") {
                add(property("nationalities", nationalities))
                add(property("address", address))
                add(property("matrix", matrix))
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Credential with clear-text parents: only the leaves are selectively disclosable
    //
    //   nationalities: ["IN", "FR"]
    //   address:       {street: "Main St 1", geo: {lat: 48.2}}
    //   degrees:       [{type: "BSc"}, {type: "MSc"}]
    //   matrix:        [["a"], ["c"]]
    // ---------------------------------------------------------------------------------------------------------

    private val clearParentsSdJwt = sdJwt {
        payload {
            putJsonArray("nationalities") { add(element("IN")); add(element("FR")) }
            putJsonObject("address") {
                putJsonArray("_sd") { add(property("street", JsonPrimitive("Main St 1"))) }
                putJsonObject("geo") { putJsonArray("_sd") { add(property("lat", JsonPrimitive(48.2))) } }
            }
            putJsonArray("degrees") {
                listOf("BSc", "MSc").forEach { type ->
                    addJsonObject { putJsonArray("_sd") { add(property("type", JsonPrimitive(type))) } }
                }
            }
            putJsonArray("matrix") {
                addJsonArray { add(element("a")) }
                addJsonArray { add(element("c")) }
            }
        }
    }

    /** Collects the disclosures of an SD-JWT while its issuer-signed payload is built. */
    private class SdJwtBuilder {
        val disclosures = mutableListOf<SdJwtSelectiveDisclosure>()

        fun property(name: String, value: JsonElement): String =
            SdJwtSelectiveDisclosure("salt-$name-${disclosures.size}", name, value).also { disclosures += it }.asHashedFromEncoded()

        fun element(value: JsonElement): JsonObject =
            SdJwtSelectiveDisclosure("salt-element-${disclosures.size}", null, value).also { disclosures += it }
                .let { buildJsonObject { put("...", it.asHashedFromEncoded()) } }

        fun element(value: String) = element(JsonPrimitive(value))

        /** The payload claims shared by both credentials, plus [claims]. */
        fun payload(claims: JsonObjectBuilder.() -> Unit) = buildJsonObject {
            put("iss", "https://issuer.example")
            put("vct", VCT)
            put("_sd_alg", "sha-256")
            put("given_name", "John")
            put("family_name", "Doe")
            claims()
        }
    }

    private fun sdJwt(typ: String = "dc+sd-jwt", issuerSignedPayload: SdJwtBuilder.() -> JsonObject): String {
        val builder = SdJwtBuilder()
        val payload = builder.issuerSignedPayload()
        fun encode(json: JsonObject) = json.toString().encodeToByteArray().encodeToBase64Url()
        val header = buildJsonObject { put("alg", "ES256"); put("typ", typ) }
        // The wallet does not verify the issuer signature when presenting
        return "${encode(header)}.${encode(payload)}.c2lnbmF0dXJl~${builder.disclosures.joinToString("~") { it.encoded }}~"
    }

    // ---------------------------------------------------------------------------------------------------------
    // Presenting
    // ---------------------------------------------------------------------------------------------------------

    /** What the verifier rebuilds from the presentation, and the consent rows the wallet showed for it. */
    private class Presented(
        val verifierView: JsonObject,
        val preview: List<PresentationDisclosure>,
        val selectedClaims: JsonObject,
        val choices: List<List<String>>,
    ) {
        fun previewValue(path: String): JsonElement? = preview.single { it.path == path }.value
        fun previewName(path: String): String? = preview.single { it.path == path }.name
    }

    private suspend fun wallet(
        sdJwt: String,
        staleLocations: Boolean = false,
        alsoStored: List<StoredCredential> = emptyList(),
        withoutOriginalData: Boolean = false,
    ): Wallet {
        val (_, credential) = CredentialParser.detectAndParse(sdJwt)
        val storedCredential = when {
            // Simulate a credential persisted before decoy-aware indexing, without reimporting it.
            staleLocations -> assertIs<SdJwtCredential>(credential).let { sd ->
                sd.copy(disclosures = sd.disclosures.orEmpty().map { it.copy(location = listOf(JsonPrimitive("outdated"))) })
            }
            // Simulate a stored W3C credential that lost its original payload, keeping only the issuer JWT.
            withoutOriginalData -> assertIs<W3C11>(credential).copy(originalCredentialData = null)
            else -> credential
        }
        val store = InMemoryCredentialStore().also {
            it.addCredential(StoredCredential(id = CREDENTIAL_ID, credential = storedCredential))
            alsoStored.forEach { stored -> it.addCredential(stored) }
        }
        // The legacy P-256 generator uses the iOS Keychain; these tests need only software signing.
        val holderKey = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(
                id = KeyId("holder"),
                spec = KeySpec.Ec(EcCurve.P256),
                usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
            )
        )
        val keyStore = InMemoryKeyStore().also { it.addCrypto2Key(holderKey) }
        return Wallet(id = "wallet", keyStores = listOf(keyStore), credentialStores = listOf(store))
    }

    /** A request for [claims] (DCQL claims queries as JSON), with optional `claim_sets`. */
    private fun request(vararg claims: String, claimSets: String? = null, format: String = "dc+sd-jwt"): AuthorizationRequest {
        val metadata = if (format == "dc+sd-jwt") """{"vct_values": ["$VCT"]}""" else "{}"
        val query = """{"credentials": [{"id": "$QUERY_ID", "format": "$format", "meta": $metadata,
            "claims": [${claims.joinToString(",")}]${claimSets?.let { ""","claim_sets": $it""" }.orEmpty()}}]}"""
        return AuthorizationRequest(
            clientId = "redirect_uri:https://verifier.example/callback",
            redirectUri = "https://verifier.example/callback",
            nonce = "nonce",
            dcqlQuery = DcqlParser.parse(query).getOrThrow(),
        )
    }

    private fun resolverFor(request: AuthorizationRequest): suspend (Url) -> ResolvedAuthorizationRequest =
        { ResolvedAuthorizationRequest.Plain(request, AuthenticatedClientFacts.redirectUriBound(request)) }

    /**
     * Previews and presents [request] as a consent UI would: with [selectedOptionalPaths] the user's choice of
     * optional claims (`null` keeps the matcher's choice), from [credential].
     */
    private suspend fun present(
        request: AuthorizationRequest,
        selectedOptionalPaths: List<String>? = null,
        credential: String = sdJwt,
        did: String? = null,
        staleLocations: Boolean = false,
        alsoStored: List<StoredCredential> = emptyList(),
        withoutOriginalData: Boolean = false,
    ): Presented {
        val wallet = wallet(credential, staleLocations, alsoStored, withoutOriginalData)
        val preview = WalletPresentationHandler.previewPresentationStateless(
            wallet = wallet,
            request = PreviewPresentationRequest(REQUEST_URL),
            transactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
            resolveAuthorizationRequest = resolverFor(request),
        )
        val ready = assertIs<StatelessPreviewPresentationResult.Ready>(preview)

        val chosen = listOf(PresentationCredentialSelection(QUERY_ID, CREDENTIAL_ID))
        val optional = selectedOptionalPaths?.map { PresentationDisclosureSelection(QUERY_ID, CREDENTIAL_ID, it) }
        val handle = WalletPresentationHandler.rememberPreviewedAuthorizationRequest(wallet,
            WalletPresentationHandler.PreviewedPresentation.Ready(REQUEST_URL, resolverFor(request)(REQUEST_URL), ready.keyId))
        val selectedClaims = try {
            WalletPresentationHandler.reviewPresentation(wallet,
                SubmitPresentationRequest(handle, chosen, optional, did = did)).credentials.single().claims
        } finally {
            WalletPresentationHandler.discardPreview(wallet, handle)
        }

        val vpToken = WalletPresentationHandler.buildVpToken(
            wallet = wallet,
            request = BuildVpTokenRequest(
                requestUrl = REQUEST_URL,
                selectedCredentialOptions = listOf(PresentationCredentialSelection(QUERY_ID, CREDENTIAL_ID)),
                selectedDisclosureOptions = selectedOptionalPaths?.map { PresentationDisclosureSelection(QUERY_ID, CREDENTIAL_ID, it) },
                keyId = ready.keyId,
                did = did,
            ),
            resolveAuthorizationRequest = resolverFor(request),
        ).vpToken
        val presentation = Json.parseToJsonElement(vpToken).jsonObject.getValue(QUERY_ID).jsonArray.single().jsonPrimitive.content

        // Rebuilt by the SD-JWT library, which also rejects disclosures not reachable from the payload
        val verifierView = SDJwt.parse(presentation).fullPayload
        assertEquals(verifierView, selectedClaims, "Selection projection must equal the actual presented claims")
        val option = ready.credentialOptions.single()
        return Presented(verifierView, option.disclosures, selectedClaims,
            option.disclosureChoices(requireNotNull(request.dcqlQuery).credentials.single()))
    }

    private suspend fun isRejected(request: AuthorizationRequest): Boolean =
        WalletPresentationHandler.previewPresentationStateless(
            wallet = wallet(sdJwt),
            request = PreviewPresentationRequest(REQUEST_URL),
            transactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
            resolveAuthorizationRequest = resolverFor(request),
        ) !is StatelessPreviewPresentationResult.Ready

    private fun claim(vararg path: Any?) = buildJsonObject {
        putJsonArray("path") { path.forEach { add(if (it is Int) JsonPrimitive(it) else JsonPrimitive(it as String?)) } }
    }.toString()

    private fun json(value: String) = Json.parseToJsonElement(value)

    // ---------------------------------------------------------------------------------------------------------
    // Cases
    // ---------------------------------------------------------------------------------------------------------

    @Test
    fun retainedReviewIsReusableWalletBoundAndRejectsInvalidSelections() = runTest {
        val request = request(
            """{"id":"name","path":["given_name"]}""",
            """{"id":"country","path":["nationalities",1,"country"]}""",
            claimSets = """[["name"],["name","country"]]""",
        )
        val wallet = wallet(sdJwt)
        val keyId = requireNotNull(wallet.resolveKeyMaterial(null, setOf(KeyUsage.SIGN))).keyId
        val preview = WalletPresentationHandler.PreviewedPresentation.Ready(REQUEST_URL,
            resolverFor(request)(REQUEST_URL), keyId)
        val handle = WalletPresentationHandler.rememberPreviewedAuthorizationRequest(wallet, preview)
        val submit = SubmitPresentationRequest(handle,
            listOf(PresentationCredentialSelection(QUERY_ID, CREDENTIAL_ID)), emptyList())
        val off = WalletPresentationHandler.reviewPresentation(wallet, submit)
        assertFalse("nationalities" in off.credentials.single().claims)
        val included = submit.copy(selectedDisclosureOptions = listOf(
            PresentationDisclosureSelection(QUERY_ID, CREDENTIAL_ID, "\"nationalities\".1.\"country\"")))
        val on = WalletPresentationHandler.reviewPresentation(wallet, included)
        val contribution = on.credentials.single()
        val nationalities = contribution.claims.getValue("nationalities").jsonArray
        val countryPath = listOf(JsonPrimitive("nationalities"), JsonPrimitive(0), JsonPrimitive("country"))
        val nested = contribution.locations.single { it.receivedPath == countryPath }
        for (rows in listOf(
            nationalities.single().jsonObject.entries, nationalities.subList(0, 1), contribution.claims.entries,
            nested.sourcePath, nested.receivedPath, contribution.locations, on.credentials,
        )) {
            runCatching { (rows as MutableCollection<*>).clear() }
        }
        assertEquals(json("""[{"kind":"residency","country":"DE"}]"""), on.credentials.single().claims["nationalities"])
        assertFalse(on.credentials.single().wholeCredential)
        val countryLocation = on.credentials.single().locations.single { it.receivedPath == countryPath }
        assertEquals(listOf(JsonPrimitive("nationalities"), JsonPrimitive(1), JsonPrimitive("country")), countryLocation.sourcePath)
        assertFalse(countryLocation.alwaysCarried)
        assertEquals(listOf("\"nationalities\".1.\"country\""), countryLocation.sharedBy)
        val kindLocation = on.credentials.single().locations.single {
            it.receivedPath == listOf(JsonPrimitive("nationalities"), JsonPrimitive(0), JsonPrimitive("kind"))
        }
        assertFalse(kindLocation.alwaysCarried) // Clear sibling, but released only with its disclosed ancestors.
        assertEquals(countryLocation.sharedBy, kindLocation.sharedBy)
        assertTrue(on.credentials.single().locations.single {
            it.receivedPath == listOf(JsonPrimitive("given_name"))
        }.alwaysCarried)
        // No request consumption or second URL resolution is needed to toggle back.
        assertEquals(off.credentials, WalletPresentationHandler.reviewPresentation(wallet, submit).credentials)
        assertFailsWith<PreviewSessionException> {
            WalletPresentationHandler.reviewPresentation(wallet.copy(id = "another-wallet"), submit)
        }
        assertFailsWith<IllegalArgumentException> {
            WalletPresentationHandler.reviewPresentation(wallet, submit.copy(selectedDisclosureOptions = listOf(
                PresentationDisclosureSelection(QUERY_ID, CREDENTIAL_ID, "unknown"))))
        }
        WalletPresentationHandler.discardPreview(wallet, handle)
        assertFailsWith<PreviewSessionException> { WalletPresentationHandler.reviewPresentation(wallet, submit) }
    }

    @Test
    fun projectionDropsDecoysAndWithheldArraySlotsWithoutChangingControlPaths() = runTest {
        val credential = sdJwt {
            payload {
                putJsonArray("nationalities") {
                    addJsonObject { put("...", "decoy-before") }
                    add(element("IN"))
                    addJsonObject { put("...", "decoy-between") }
                    add(element("FR"))
                    addJsonObject { put("...", "decoy-after") }
                }
            }
        }
        val result = present(request(claim("nationalities", 1)), credential = credential)
        assertEquals(json("""["FR"]"""), result.selectedClaims["nationalities"])
        assertEquals(JsonPrimitive("FR"), result.previewValue("\"nationalities\".1"))
    }

    @Test
    fun projectionPreservesClearValuesInsideAnAtomicDisclosure() = runTest {
        val values = json("""{"":null,"0":false,"a.b":0,"a/b":"","quoted\"key":{},"array":[]}""")
        val credential = sdJwt {
            payload { putJsonArray("_sd") { add(property("details", values)) } }
        }
        assertEquals(values, present(request(claim("details")), credential = credential).selectedClaims["details"])
    }

    @Test
    fun optionalCityProjectionIncludesOnlyItsEffectiveParentClaims() = runTest {
        val employee = sdJwt {
            payload {
                putJsonArray("_sd") {
                    add(property("address", buildJsonObject {
                        put("country", "IN")
                        put("city", "Bengaluru")
                        putJsonArray("_sd") { add(property("postal_code", JsonPrimitive("560038"))) }
                    }))
                }
            }
        }
        val query = request(
            """{"id":"name","path":["given_name"]}""",
            """{"id":"city","path":["address","city"]}""",
            claimSets = """[["name"],["name","city"]]""",
        )
        val off = present(query, selectedOptionalPaths = emptyList(), credential = employee)
        assertFalse("address" in off.selectedClaims)
        val on = present(query, selectedOptionalPaths = listOf("\"address\".\"city\""), credential = employee)
        assertEquals(json("""{"country":"IN","city":"Bengaluru"}"""), on.selectedClaims["address"])
        assertFalse("postal_code" in on.selectedClaims.getValue("address").jsonObject)
        val offAgain = present(query, selectedOptionalPaths = emptyList(), credential = employee)
        assertEquals(off.selectedClaims, offAgain.selectedClaims)
    }

    @Test
    fun w3cWrapperPathDoesNotPresentAnUnrequestedNestedVcDisclosure() = runTest {
        fun credential(outerDecoy: Boolean) = sdJwt(typ = "JWT") {
            buildJsonObject {
                put("iss", "https://issuer.example")
                put("_sd_alg", "sha-256")
                putJsonObject("vc") {
                    if (outerDecoy) putJsonArray("_sd") { add("decoy-digest") }
                    putJsonArray("@context") { add("https://www.w3.org/2018/credentials/v1") }
                    putJsonArray("type") { add("VerifiableCredential") }
                    put("issuer", "https://issuer.example")
                    putJsonObject("credentialSubject") { put("given_name", "Alice") }
                    putJsonObject("vc") {
                        putJsonObject("credentialSubject") {
                            putJsonArray("_sd") { add(property("given_name", JsonPrimitive("Secret"))) }
                        }
                    }
                }
            }
        }
        // The parser locates Secret relative to the outer vc, at vc.credentialSubject.given_name.
        // Requesting the outer subject must not also select that distinct nested extension, also when a stored
        // credential without its original payload recovers it from the issuer JWT and the outer vc holds a decoy.
        for ((outerDecoy, withoutOriginalData) in listOf(false to false, true to false, true to true)) {
            val sdJwt = credential(outerDecoy)
            assertIs<W3C11>(CredentialParser.detectAndParse(sdJwt).second)
            val presented = present(
                request(claim("credentialSubject", "given_name"), format = "jwt_vc_json"),
                credential = sdJwt,
                did = "did:example:holder",
                withoutOriginalData = withoutOriginalData,
            )
            val case = "outerDecoy=$outerDecoy, withoutOriginalData=$withoutOriginalData"
            assertEquals(JsonPrimitive("Alice"), presented.previewValue("\"credentialSubject\".\"given_name\""), case)
            val vc = presented.verifierView.getValue("vc").jsonObject
            assertEquals(json("""{"given_name":"Alice"}"""), vc.getValue("credentialSubject"), case)
            assertFalse("given_name" in vc.getValue("vc").jsonObject.getValue("credentialSubject").jsonObject, case)
        }
    }

    @Test
    fun containerPathPresentsTheContainerWithoutItsDisclosedChildren() = runTest {
        // request: ["nationalities"]
        // sent:    nationalities
        // sees:    nationalities = []
        val nationalitiesOnly = present(request(claim("nationalities")))
        assertEquals(json("[]"), nationalitiesOnly.verifierView["nationalities"])
        assertEquals(json("[]"), nationalitiesOnly.previewValue(""""nationalities""""))

        // request: ["address"]
        // sent:    address
        // sees:    address = {}
        val addressOnly = present(request(claim("address")))
        assertEquals(json("{}"), addressOnly.verifierView["address"])
        assertEquals(json("{}"), addressOnly.previewValue(""""address""""))
    }

    @Test
    fun nullPresentsEveryElementOfTheArray() = runTest {
        // request: ["nationalities", null]
        // sent:    nationalities, element 0, element 1, element 2
        // sees:    nationalities = ["IN", {kind: "residency"}, "FR"]   (element 1 without its disclosed fields)
        val everyNationality = present(request(claim("nationalities", null)))
        assertEquals(json("""["IN", {"kind": "residency"}, "FR"]"""), everyNationality.verifierView["nationalities"])
        assertEquals(json("""["IN", {"kind": "residency"}, "FR"]"""), everyNationality.previewValue(""""nationalities".null"""))
        assertEquals("nationalities", everyNationality.previewName(""""nationalities".null"""))

        // request: ["matrix", null]
        // sent:    matrix, row 0, row 1
        // sees:    matrix = [[], []]
        assertEquals(json("[[], []]"), present(request(claim("matrix", null))).verifierView["matrix"])

        // request: ["matrix", null, null]
        // sent:    matrix, both rows, every cell
        // sees:    matrix = [["a", "b"], ["c"]]
        assertEquals(json("""[["a", "b"], ["c"]]"""), present(request(claim("matrix", null, null))).verifierView["matrix"])
    }

    @Test
    fun pidNationalitiesArePresentedThroughNull() = runTest {
        // EUDI PID shape (eu-digital-identity-wallet/eudi-lib-android-wallet-core#287): the nationalities array
        // and each of its elements are selectively disclosable
        val pid = sdJwt { payload { putJsonArray("_sd") { add(property("nationalities", buildJsonArray { add(element("US")); add(element("NL")) })) } } }

        // request: ["nationalities"]
        // sent:    nationalities
        // sees:    nationalities = []   (the path selects the array, not its elements)
        val array = present(request(claim("nationalities")), credential = pid)
        assertEquals(json("[]"), array.verifierView["nationalities"])
        assertEquals(json("[]"), array.previewValue(""""nationalities""""))

        // request: ["nationalities", null]
        // sent:    nationalities, element 0, element 1
        // sees:    nationalities = ["US", "NL"]
        val elements = present(request(claim("nationalities", null)), credential = pid)
        assertEquals(json("""["US", "NL"]"""), elements.verifierView["nationalities"])
        assertEquals(json("""["US", "NL"]"""), elements.previewValue(""""nationalities".null"""))
        assertEquals("nationalities", elements.previewName(""""nationalities".null"""))
    }

    @Test
    fun indexPresentsThatElementWithTheDisclosuresContainingIt() = runTest {
        // request: ["nationalities", 0]
        // sent:    nationalities, element 0
        // sees:    nationalities = ["IN"]
        val firstNationality = present(request(claim("nationalities", 0)))
        assertEquals(json("""["IN"]"""), firstNationality.verifierView["nationalities"])
        assertEquals(json(""""IN""""), firstNationality.previewValue(""""nationalities".0"""))
        assertEquals("nationalities", firstNationality.previewName(""""nationalities".0"""))

        // request: ["matrix", 0, 1]
        // sent:    matrix, row 0, cell "b"
        // sees:    matrix = [["b"]]
        assertEquals(json("""[["b"]]"""), present(request(claim("matrix", 0, 1))).verifierView["matrix"])
    }

    @Test
    fun nestedPathPresentsTheChainOfDisclosuresLeadingToIt() = runTest {
        // request: ["nationalities", 1, "country"]
        // sent:    nationalities, element 1, country
        // sees:    nationalities = [{kind: "residency", country: "DE"}]
        val country = present(request(claim("nationalities", 1, "country")))
        assertEquals(json("""[{"kind": "residency", "country": "DE"}]"""), country.verifierView["nationalities"])
        assertEquals(json(""""DE""""), country.previewValue(""""nationalities".1."country""""))
        assertEquals("country", country.previewName(""""nationalities".1."country""""))
        assertEquals(json("""[{"kind":"residency","country":"DE"}]"""), country.selectedClaims["nationalities"])

        // request: ["nationalities", 1, "documents", null]
        // sent:    nationalities, element 1, documents, both documents
        // sees:    nationalities = [{kind: "residency", documents: ["passport", "visa"]}]
        assertEquals(
            json("""[{"kind": "residency", "documents": ["passport", "visa"]}]"""),
            present(request(claim("nationalities", 1, "documents", null))).verifierView["nationalities"],
        )

        // request: ["address", "geo", "lat"]
        // sent:    address, geo, lat
        // sees:    address = {geo: {lat: 48.2}}
        val latitude = present(request(claim("address", "geo", "lat")))
        assertEquals(json("""{"geo": {"lat": 48.2}}"""), latitude.verifierView["address"])
        assertEquals(json("48.2"), latitude.previewValue(""""address"."geo"."lat""""))
    }

    @Test
    fun claimsSharingParentsAreAllPresented() = runTest {
        // request: ["address", "street"], ["address", "locality"], ["address", "geo", "lat"], ["address", "geo", "lng"]
        // sent:    address, street, locality, geo, lat, lng   (shared parents once)
        // sees:    address = {street, locality, geo: {lat, lng}}
        val fullAddress = present(
            request(claim("address", "street"), claim("address", "locality"), claim("address", "geo", "lat"), claim("address", "geo", "lng"))
        )
        assertEquals(
            json("""{"street": "Main St 1", "locality": "Vienna", "geo": {"lat": 48.2, "lng": 16.37}}"""),
            fullAddress.verifierView["address"],
        )

        // request: ["nationalities"], ["nationalities", 2]
        // sent:    nationalities, element 2   (the container path adds nothing more)
        // sees:    nationalities = ["FR"]
        assertEquals(
            json("""["FR"]"""),
            present(request(claim("nationalities"), claim("nationalities", 2))).verifierView["nationalities"],
        )
    }

    @Test
    fun clearTextClaimInsideADisclosedElementPresentsOnlyThatElement() = runTest {
        // request: ["nationalities", 1, "kind"]
        // sent:    nationalities, element 1   (kind is clear text inside element 1)
        // sees:    nationalities = [{kind: "residency"}]
        val kind = present(request(claim("nationalities", 1, "kind")))
        assertEquals(json("""[{"kind": "residency"}]"""), kind.verifierView["nationalities"])
        assertEquals(json(""""residency""""), kind.previewValue(""""nationalities".1."kind""""))
    }

    @Test
    fun clearTextClaimNeedsNoDisclosure() = runTest {
        // request: ["given_name"]
        // sent:    no disclosures
        // sees:    given_name = "John", and no nationalities, address or matrix
        val givenName = present(request(claim("given_name")))
        assertEquals(json(""""John""""), givenName.verifierView["given_name"])
        assertEquals("given_name", givenName.previewName(""""given_name""""))
        assertFalse("nationalities" in givenName.verifierView)
        assertFalse("address" in givenName.verifierView)
        assertFalse("matrix" in givenName.verifierView)
    }

    @Test
    fun clearTextContainerIsPreviewedWithoutItsUnpresentedDisclosures() = runTest {
        // credential: clear-text parents, selectively disclosable leaves

        // request: ["nationalities"]
        // sent:    no disclosures
        // sees:    nationalities = []
        val nationalities = present(request(claim("nationalities")), credential = clearParentsSdJwt)
        assertEquals(json("[]"), nationalities.verifierView["nationalities"])
        assertEquals(json("[]"), nationalities.previewValue(""""nationalities""""))
        assertEquals("nationalities", nationalities.previewName(""""nationalities""""))

        // request: ["address"]
        // sent:    no disclosures
        // sees:    address = {geo: {}}
        val address = present(request(claim("address")), credential = clearParentsSdJwt)
        assertEquals(json("""{"geo": {}}"""), address.verifierView["address"])
        assertEquals(json("""{"geo": {}}"""), address.previewValue(""""address""""))
        assertEquals("address", address.previewName(""""address""""))

        // request: ["degrees", 0]
        // sent:    no disclosures
        // sees:    degrees = [{}, {}]
        val firstDegree = present(request(claim("degrees", 0)), credential = clearParentsSdJwt)
        assertEquals(json("[{}, {}]"), firstDegree.verifierView["degrees"])
        assertEquals(json("{}"), firstDegree.previewValue(""""degrees".0"""))
        assertEquals("degrees", firstDegree.previewName(""""degrees".0"""))

        // request: ["matrix", 1]
        // sent:    no disclosures
        // sees:    matrix = [[], []]
        val secondRow = present(request(claim("matrix", 1)), credential = clearParentsSdJwt)
        assertEquals(json("[[], []]"), secondRow.verifierView["matrix"])
        assertEquals(json("[]"), secondRow.previewValue(""""matrix".1"""))
        assertEquals("matrix", secondRow.previewName(""""matrix".1"""))

        // request: ["matrix", 1, 0]
        // sent:    cell "c"
        // sees:    matrix = [[], ["c"]]
        val cell = present(request(claim("matrix", 1, 0)), credential = clearParentsSdJwt)
        assertEquals(json("""[[], ["c"]]"""), cell.verifierView["matrix"])
        assertEquals(json(""""c""""), cell.previewValue(""""matrix".1.0"""))
    }

    @Test
    fun valuesPresentOnlyTheMatchingElements() = runTest {
        // request: ["nationalities", null] with values ["FR"]
        // sent:    nationalities, element 2
        // sees:    nationalities = ["FR"]
        val france = present(request("""{"path": ["nationalities", null], "values": ["FR"]}"""))
        assertEquals(json("""["FR"]"""), france.verifierView["nationalities"])
        assertEquals(json("""["FR"]"""), france.previewValue(""""nationalities".null"""))

        // request: ["nationalities", null] with values ["AT"]
        // result:  rejected, no element matches
        assertTrue(isRejected(request("""{"path": ["nationalities", null], "values": ["AT"]}""")))
    }

    @Test
    fun pathThatDoesNotSelectAClaimIsRejected() = runTest {
        // request: ["nationalities", null, "country"]
        // result:  rejected, "IN" is not an object so "country" cannot be applied to every element
        assertTrue(isRejected(request(claim("nationalities", null, "country"))))

        // request: ["nationalities", 7]
        // result:  rejected, there is no element 7
        assertTrue(isRejected(request(claim("nationalities", 7))))

        // request: ["address", 0] and ["nationalities", "country"]
        // result:  rejected, an index on an object and a key on an array
        assertTrue(isRejected(request(claim("address", 0))))
        assertTrue(isRejected(request(claim("nationalities", "country"))))
    }

    @Test
    fun disjointAlternativesDiscloseOneCompleteChoice() = runTest {
        val request = request(
            claim("nationalities", 2).withId("nationality"),
            claim("address", "locality").withId("city"),
            claimSets = """[["nationality"], ["city"]]""",
        )
        val country = """"nationalities".2"""
        val city = """"address"."locality""""
        val default = present(request)
        assertEquals(listOf(listOf(country), listOf(city)), default.choices)
        val first = default.verifierView
        assertEquals(json("""["FR"]"""), first["nationalities"])
        assertFalse("address" in first)
        val second = present(request, listOf(city)).verifierView
        assertEquals(json("""{"locality":"Vienna"}"""), second["address"])
        assertFalse("nationalities" in second)
        for (paths in listOf(emptyList(), listOf(country, city))) {
            val failure = assertFailsWith<IllegalArgumentException> { present(request, paths) }
            assertTrue(failure.message.orEmpty().contains("claim"), failure.message)
        }
    }

    @Test
    fun conflictingDuplicateFilterDropsItsWholeAlternativeButKeepsIndependentChoices() = runTest {
        val request = request(
            """{"id":"first","path":["nationalities",null],"values":["IN"]}""",
            """{"id":"duplicate","path":["nationalities",null],"values":["FR"]}""",
            claim("address", "locality").withId("city"),
            claim("address", "street").withId("street"),
            claimSets = """[["duplicate","street"],["first"],["city"]]""",
        )
        val country = """"nationalities".null"""
        val city = """"address"."locality""""
        val preferred = present(request)
        assertEquals(listOf(listOf(country), listOf(city)), preferred.choices)
        assertEquals(json("""["IN"]"""), preferred.verifierView["nationalities"])
        assertFalse("address" in preferred.verifierView)
        assertFalse(preferred.preview.any { it.name == "street" })
        assertEquals(json("""{"locality":"Vienna"}"""), present(request, listOf(city)).verifierView["address"])
    }

    @Test
    fun overlappingSingleReturnQueriesCanUseDifferentCards() = runTest {
        val base = request(claim("nationalities", 0))
        val query = requireNotNull(base.dcqlQuery)
        val request = base.copy(dcqlQuery = query.copy(credentials = query.credentials + query.credentials.single().copy(id = "other")))
        val second = CredentialParser.detectAndParse(sdJwt {
            payload { putJsonArray("nationalities") { add(element("AT")) } }
        }).second
        val wallet = wallet(sdJwt, alsoStored = listOf(StoredCredential("second", second)))
        val registry = TransactionDataTypeRegistry(emptySet())
        val key = requireNotNull(wallet.resolveKeyMaterial(null, setOf(KeyUsage.SIGN)))
        val preview = assertIs<PreviewPresentationResult.Ready>(WalletPresentationHandler.previewPresentation(
            wallet, PreviewPresentationRequest(REQUEST_URL), { key },
            {}, registry, resolverFor(request),
        ))
        val options = preview.credentialOptions.groupBy({ it.queryId }, { it.credentialId })
        assertEquals(listOf(CREDENTIAL_ID, "second"), options[QUERY_ID])
        assertEquals(options[QUERY_ID], options["other"])
        val chosen = listOf(PresentationCredentialSelection(QUERY_ID, "second"), PresentationCredentialSelection("other", CREDENTIAL_ID))
        assertFailsWith<IllegalArgumentException> {
            WalletPresentationHandler.reviewPresentation(wallet, SubmitPresentationRequest(preview.handle,
                chosen + PresentationCredentialSelection(QUERY_ID, CREDENTIAL_ID)))
        }
        val review = WalletPresentationHandler.reviewPresentation(wallet, SubmitPresentationRequest(preview.handle, chosen))
        val built = WalletPresentationHandler.buildVpToken(wallet,
            BuildVpTokenRequest(REQUEST_URL, chosen), resolveAuthorizationRequest = resolverFor(request))
        val tokens = Json.parseToJsonElement(built.vpToken).jsonObject
        for ((id, expected) in mapOf(QUERY_ID to "AT", "other" to "IN")) {
            val token = tokens.getValue(id).jsonArray.single().jsonPrimitive.content
            val received = SDJwt.parse(token).fullPayload
            assertEquals(buildJsonArray { add(expected) }, received["nationalities"])
            assertEquals(received, review.credentials.single { it.queryId == id }.claims)
        }
    }

    @Test
    fun optionalClaimIsPresentedOnlyWhenTheUserSelectsIt() = runTest {
        // request: ["given_name"] required, ["nationalities", 2] optional (claim_sets [["name"], ["name", "fr"]])
        val request = request(
            """{"id": "name", "path": ["given_name"]}""",
            """{"id": "fr", "path": ["nationalities", 2]}""",
            claimSets = """[["name"], ["name", "fr"]]""",
        )
        val optionalPath = """"nationalities".2"""

        // user leaves it out
        // sent:    no disclosures
        // sees:    no nationalities
        val withheld = present(request, selectedOptionalPaths = emptyList())
        assertEquals(listOf(emptyList(), listOf(optionalPath)), withheld.choices)
        assertTrue(withheld.preview.single { it.path == optionalPath }.selectable)
        assertFalse("nationalities" in withheld.verifierView)

        // user selects it
        // sent:    nationalities, element 2
        // sees:    nationalities = ["FR"]
        val shared = present(request, selectedOptionalPaths = listOf(optionalPath))
        assertEquals(json("""["FR"]"""), shared.verifierView["nationalities"])
    }

    @Test
    fun optionalClaimCarriedByARequiredClaimsDisclosuresIsNotSelectable() = runTest {
        // request: ["nationalities", 1, "country"] required, ["nationalities", 1, "kind"] and
        //          ["nationalities", 1, "since"] optional (claim_sets [["country"], ["country", "kind", "since"]])
        val request = request(
            """{"id": "country", "path": ["nationalities", 1, "country"]}""",
            """{"id": "kind", "path": ["nationalities", 1, "kind"]}""",
            """{"id": "since", "path": ["nationalities", 1, "since"]}""",
            claimSets = """[["country"], ["country", "kind", "since"]]""",
        )
        val kindPath = """"nationalities".1."kind""""
        val sincePath = """"nationalities".1."since""""

        // user selects nothing optional
        // sent:    nationalities, element 1, country   (kind is clear text inside element 1, since has its own disclosure)
        // sees:    nationalities = [{kind: "residency", country: "DE"}]
        val presented = present(request, selectedOptionalPaths = emptyList())
        assertEquals(json("""[{"kind": "residency", "country": "DE"}]"""), presented.verifierView["nationalities"])

        // kind is sent whatever the user selects, so consent shows it as included, without a choice
        val kind = presented.preview.single { it.path == kindPath }
        assertTrue(kind.required)
        assertFalse(kind.selectable)
        assertEquals(json(""""residency""""), kind.value)

        // since needs a disclosure of its own, so it stays a choice and is withheld when left out
        val since = presented.preview.single { it.path == sincePath }
        assertFalse(since.required)
        assertTrue(since.selectable)
    }

    @Test
    fun claimCarriedByOneQueryIsIncludedWhereAnotherQueryOffersItAsAChoice() = runTest {
        // request: one credential answers both queries
        //   A: ["nationalities", 1, "country"] required, ["nationalities", 1, "kind"] optional
        //   B: ["given_name"] required, ["nationalities", 1, "kind"] optional
        val query = """{"credentials": [
            {"id": "A", "format": "dc+sd-jwt", "meta": {"vct_values": ["$VCT"]},
             "claims": [${claim("nationalities", 1, "country").withId("country")}, ${claim("nationalities", 1, "kind").withId("kind")}],
             "claim_sets": [["country"], ["country", "kind"]]},
            {"id": "B", "format": "dc+sd-jwt", "meta": {"vct_values": ["$VCT"]},
             "claims": [${claim("given_name").withId("name")}, ${claim("nationalities", 1, "kind").withId("kind")}],
             "claim_sets": [["name"], ["name", "kind"]]}
        ]}"""
        val request = AuthorizationRequest(
            clientId = "redirect_uri:https://verifier.example/callback",
            redirectUri = "https://verifier.example/callback",
            nonce = "nonce",
            dcqlQuery = DcqlParser.parse(query).getOrThrow(),
        )
        val kindPath = """"nationalities".1."kind""""
        val wallet = wallet(sdJwt)
        val ready = assertIs<StatelessPreviewPresentationResult.Ready>(
            WalletPresentationHandler.previewPresentationStateless(
                wallet = wallet,
                request = PreviewPresentationRequest(REQUEST_URL),
                transactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
                resolveAuthorizationRequest = resolverFor(request),
            )
        )
        fun kindRow(queryId: String) = ready.credentialOptions.single { it.queryId == queryId }.disclosures.single { it.path == kindPath }

        // A sends kind with country's parent whatever the user selects; B alone could withhold it
        assertTrue(kindRow("A").required)
        assertFalse(kindRow("A").selectable)
        assertFalse(kindRow("B").required)
        assertTrue(kindRow("B").selectable)

        // user selects nothing optional
        // sent:    A: nationalities, element 1, country   B: no disclosures
        // sees:    A: nationalities = [{kind: "residency", country: "DE"}]   B: no nationalities
        val vpToken = Json.parseToJsonElement(
            WalletPresentationHandler.buildVpToken(
                wallet = wallet,
                request = BuildVpTokenRequest(
                    requestUrl = REQUEST_URL,
                    selectedCredentialOptions = listOf("A", "B").map { PresentationCredentialSelection(it, CREDENTIAL_ID) },
                    selectedDisclosureOptions = emptyList(),
                    keyId = ready.keyId,
                ),
                resolveAuthorizationRequest = resolverFor(request),
            ).vpToken
        ).jsonObject
        fun verifierView(queryId: String) = SDJwt.parse(vpToken.getValue(queryId).jsonArray.single().jsonPrimitive.content).fullPayload
        assertEquals(json("""[{"kind": "residency", "country": "DE"}]"""), verifierView("A")["nationalities"])
        assertFalse("nationalities" in verifierView("B"))

        val selected = selectFromStores(wallet, requireNotNull(request.dcqlQuery), useWalletCredentialIds = true)
            .selectCredentialOptions(listOf("A", "B").map { PresentationCredentialSelection(it, CREDENTIAL_ID) }, emptyList())
        selected.forEach { (queryId, matches) ->
            val match = matches.single()
            val credential = (match.credential as RawDcqlCredential).originalCredential as DigitalCredential
            assertEquals(verifierView(queryId), SdJwtVcPresenter.previewClaims(credential, match))
        }
    }

    private fun String.withId(id: String) = Json.parseToJsonElement(this).jsonObject.let { JsonObject(it + ("id" to JsonPrimitive(id))) }.toString()

    private val decoySdJwt = sdJwt {
        val documents = buildJsonArray {
            addJsonObject { put("...", "decoy-document") }
            add(element("passport"))
            add(JsonPrimitive("clear-document"))
            add(element("visa"))
        }
        val nationalities = buildJsonArray {
            addJsonObject { put("...", "decoy-first") }
            add(element("IN"))
            addJsonObject { put("...", "decoy-middle") }
            add(element(buildJsonObject {
                putJsonArray("_sd") { add(property("documents", documents)) }
            }))
            addJsonObject { put("...", "decoy-last") }
        }
        payload { putJsonArray("_sd") { add(property("nationalities", nationalities)) } }
    }

    @Test
    fun decoysDoNotShiftRequestedIndicesInPreviewOrPresentation() = runTest {
        val result = present(request(claim("nationalities", 1, "documents", 2)), credential = decoySdJwt)
        assertEquals(json("\"visa\""), result.previewValue("\"nationalities\".1.\"documents\".2"))
        assertEquals(json("""[{"documents": ["clear-document", "visa"]}]"""), result.verifierView["nationalities"])
    }

    @Test
    fun wildcardAfterDecoysIncludesAllElementsAndTheirAncestors() = runTest {
        val result = present(request(claim("nationalities", 1, "documents", null)), credential = decoySdJwt)
        assertEquals(json("""["passport", "clear-document", "visa"]"""), result.previewValue("\"nationalities\".1.\"documents\".null"))
        assertEquals(json("""[{"documents": ["passport", "clear-document", "visa"]}]"""), result.verifierView["nationalities"])
    }

    @Test
    fun persistedLocationsAreRecomputedWithoutReimportingTheCredential() = runTest {
        val result = present(request(claim("nationalities", 1, "documents", 2)), credential = decoySdJwt, staleLocations = true)
        assertEquals(json("\"visa\""), result.previewValue("\"nationalities\".1.\"documents\".2"))
        assertEquals(json("""[{"documents": ["clear-document", "visa"]}]"""), result.verifierView["nationalities"])
    }

    @Test
    fun storedCredentialWhoseDisclosuresCannotBeLocatedIsSkippedWithoutFailingTheRequest() = runTest {
        // Stored before stricter parsing: its issuer-signed payload repeats a digest (RFC 9901 §7.1 step 4)
        val valid = assertIs<SdJwtCredential>(CredentialParser.detectAndParse(sdJwt).second)
        val payload = assertNotNull(valid.originalCredentialData)
        val digests = payload.getValue("_sd").jsonArray
        val malformed = StoredCredential(
            id = "malformed",
            credential = valid.copy(originalCredentialData = JsonObject(payload + ("_sd" to JsonArray(digests + digests.first())))),
        )
        val request = request(claim("nationalities", 0))

        // request: ["nationalities", 0], with the malformed credential stored next to the valid one
        // sent:    from the valid credential: nationalities, element 0
        // sees:    nationalities = ["IN"]
        val presented = present(request, alsoStored = listOf(malformed))
        assertEquals(json("""["IN"]"""), presented.verifierView["nationalities"])

        val matched = WalletPresentationHandler.matchCredentials(
            MatchCredentialsRequest(assertNotNull(request.dcqlQuery), listOf(StoredCredential(id = CREDENTIAL_ID, credential = valid), malformed))
        )
        assertEquals(mapOf(QUERY_ID to listOf(CREDENTIAL_ID)), matched.matchedCredentialIds)
    }

    private companion object {
        const val VCT = "https://issuer.example/pid"
        const val QUERY_ID = "pid"
        const val CREDENTIAL_ID = "credential"
        val REQUEST_URL = Url("https://verifier.example/request")
    }
}
