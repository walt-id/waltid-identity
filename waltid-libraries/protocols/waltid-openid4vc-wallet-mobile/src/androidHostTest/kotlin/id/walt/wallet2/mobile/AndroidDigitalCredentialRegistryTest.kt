package id.walt.wallet2.mobile

import android.graphics.Bitmap
import androidx.credentials.DigitalCredential
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.registry.digitalcredentials.mdoc.MdocEntry
import androidx.credentials.registry.digitalcredentials.openid4vp.OpenId4VpRegistry
import androidx.credentials.registry.digitalcredentials.sdjwt.SdJwtEntry
import androidx.credentials.registry.provider.ClearCredentialRegistryRequest
import androidx.credentials.registry.provider.digitalcredentials.VerificationEntryDisplayProperties
import androidx.credentials.registry.provider.digitalcredentials.VerificationFieldDisplayProperties
import id.walt.cose.coseCompliantCbor
import id.walt.credentials.examples.MdocsExamples
import id.walt.mdoc.objects.document.IssuerSigned
import id.walt.mdoc.objects.elements.IssuerSignedItem
import id.walt.mdoc.parser.MdocParser
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.wallet2.mobile.digitalcredentials.mdocRegistryFields
import id.walt.credentials.CredentialDetectorTypes
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.formats.SdJwtCredential
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.mobile.digitalcredentials.AndroidAnnexCCredentialDatabase
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.CardArt
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistrationResult
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialFormat
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialProtocols
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialRequestProtection
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialResponseProtection
import id.walt.wallet2.mobile.digitalcredentials.OPENID4VCI_CREATE_PROTOCOLS
import id.walt.wallet2.mobile.digitalcredentials.RegistryEntry
import id.walt.wallet2.mobile.digitalcredentials.RegistryEntryDisplay
import id.walt.wallet2.mobile.digitalcredentials.RegistryField
import id.walt.wallet2.mobile.digitalcredentials.decodeRegistryIcon
import id.walt.wallet2.mobile.digitalcredentials.loadApplicationIcon
import id.walt.wallet2.mobile.digitalcredentials.matchesRegistrySelection
import id.walt.wallet2.mobile.digitalcredentials.registryRecords
import id.walt.wallet2.mobile.digitalcredentials.solidColorPng
import id.walt.wallet2.mobile.digitalcredentials.toPngBytes
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborArray
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.cbor.CborInteger
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import id.walt.wallet2.data.Wallet as CoreWallet

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidDigitalCredentialRegistryTest {
    private val context = RuntimeEnvironment.getApplication()
    private val registry = AndroidDigitalCredentialRegistry(context, includeClaimValues = true)

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun pickerPayloadsAndArtworkRequestsRespectIndependentChoices() = runTest {
        val portrait = solidColorPng(0xCC0011)
        val artwork = solidColorPng(0x0011CC)
        val uri = "https://issuer.example/card.png"
        val namespace = "org.iso.18013.5.1"
        val card = StoredCredential(
            id = "mdl",
            credential = MdocsCredential(
                credentialData = buildJsonObject {
                    putJsonObject(namespace) {
                        put("document_number", "PRIVATE_NUMBER")
                        put("portrait", Base64.encode(portrait))
                    }
                },
                signed = null,
                docType = "$namespace.mDL",
            ),
            metadata = buildJsonObject {
                putJsonObject("credentialDisplay") { putJsonObject("logo") { put("uri", uri) } }
            },
        )
        val store = InMemoryCredentialStore()
        store.addCredential(card)
        store.addCredential(StoredCredential(
            id = "pid",
            label = "PRIVATE_LABEL",
            credential = SdJwtCredential(
                dmtype = CredentialDetectorTypes.SDJWTVCSubType.sdjwtvc,
                credentialData = buildJsonObject {
                    put("vct", "urn:example:pid")
                    put("sub", "PRIVATE_SUB")
                    putJsonObject("address") { put("locality", "PRIVATE_CITY") }
                },
                signature = null,
                signed = null,
            ),
        ))
        val wallet = CoreWallet(id = "registry-wallet", credentialStores = listOf(store))
        val appIcon = loadApplicationIcon(context).toPngBytes()
        for (values in listOf(false, true)) for (remote in listOf(false, true)) {
            val adapter = if (!values && !remote) AndroidDigitalCredentialRegistry(context)
                else AndroidDigitalCredentialRegistry(context, includeClaimValues = values, fetchRemoteArtwork = remote)
            val records = wallet.registryRecords(emptyList(), adapter.projection)
            val mdl = records.single { it.credentialId == "mdl" }
            assertNull(mdl.display.cardArt.fallbackPng)
            if (!values) assertTrue(records.flatMap { it.fields }.all { it.valueJson == "null" })
            val selected = with(adapter) { mdl.toAndroidEntry() }.id
            assertEquals(values, matchesRegistrySelection(wallet.id, selected, card))
            val requests = mutableListOf<String>()
            val openId = mutableListOf<String>()
            val annex = mutableListOf<AndroidAnnexCCredentialDatabase>()
            val result = adapter.replace(
                registryId = "wallet",
                records = records,
                publish = { request ->
                    val bytes = request.credentials
                    when (request.id) {
                        "wallet" -> {
                            val offset = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).int
                            openId += bytes.copyOfRange(offset, bytes.size).decodeToString()
                        }
                        "wallet-annex-c" -> annex += coseCompliantCbor.decodeFromByteArray<AndroidAnnexCCredentialDatabase>(bytes)
                        else -> error("Unexpected registry")
                    }
                },
                fetchIcon = { requests += it; artwork },
            )
            assertEquals(CredentialRegistrationResult.Applied(2), result)
            assertEquals(if (remote) listOf(uri) else emptyList(), requests)
            assertEquals(if (remote) 2 else 1, openId.size)
            assertEquals(openId.size, annex.size)
            for (payload in openId) {
                listOf("sub", "address", "locality", "portrait", "document_number").forEach { assertTrue(it in payload) }
                listOf("PRIVATE_SUB", "PRIVATE_CITY", "PRIVATE_NUMBER").forEach { assertEquals(values, it in payload) }
                assertFalse("PRIVATE_LABEL" in payload || uri in payload || Base64.encode(portrait) in payload)
            }
            val initial = annex.first().credentials.single()
            assertContentEquals(appIcon, initial.bitmap)
            assertFalse(initial.bitmap.contentEquals(portrait))
            for (database in annex) {
                val entry = database.credentials.single()
                assertEquals("Mobile Driving License", entry.title)
                assertEquals("$namespace.mDL", entry.subtitle)
                val fields = entry.mdoc.namespaces.getValue(namespace)
                val number = if (values) "PRIVATE_NUMBER" else ""
                assertEquals(listOf("Document number", number, number), fields.getValue("document_number"))
                assertEquals(listOf("Portrait", "", ""), fields.getValue("portrait"))
            }
            if (remote) {
                assertFalse(initial.bitmap.contentEquals(annex.last().credentials.single().bitmap))
                var writes = 0
                val refreshed = adapter.replace("wallet", records, publish = {
                    if (++writes == 3) error("Optional artwork replacement failed")
                }, fetchIcon = { artwork })
                assertEquals(3, writes)
                assertEquals(result, refreshed)
                assertTrue(adapter.capabilities.registrationAvailable)
            }
        }
    }

    @Test
    @OptIn(ExperimentalSerializationApi::class)
    fun defaultAdapterRestrictsValuesAndNetworkEvenForCallerSuppliedRecords() = runTest {
        val adapter = AndroidDigitalCredentialRegistry(context)
        val stable = "dc-" + "a".repeat(32)
        val record = RegistryEntry(
            registryEntryId = "$stable." + "b".repeat(28),
            credentialId = "local",
            format = DigitalCredentialFormat.MDOC,
            type = "example",
            display = RegistryEntryDisplay("Example", cardArt = CardArt(listOf("https://example.org/logo.png"))),
            fields = listOf(RegistryField(listOf("example", "name"), "\"Ada\"", false)),
        )
        val published = mutableListOf<String>()
        var fetches = 0
        val result = adapter.replace(
            "wallet", listOf(record),
            publish = {
                published += it.id
                if (it.id == "wallet-annex-c") {
                    val database = coseCompliantCbor.decodeFromByteArray<AndroidAnnexCCredentialDatabase>(it.credentials)
                    assertTrue(database.credentials.isEmpty())
                }
            },
            fetchIcon = { fetches++; null },
            annexCEnabled = false,
        )
        assertEquals(CredentialRegistrationResult.Applied(1), result)
        assertEquals(listOf("wallet", "wallet-annex-c"), published)
        val entry = with(adapter) { record.toAndroidEntry() } as MdocEntry
        assertEquals(stable, entry.id)
        assertNull(entry.fields.single().fieldValue)
        assertEquals(0, fetches)
    }

    @OptIn(ExperimentalDigitalCredentialApi::class)
    @Test
    fun withdrawalTargetsOnlyBothWalletPresentationRegistriesAndSurfacesProviderErrors() = runTest {
        val requests = mutableListOf<ClearCredentialRegistryRequest>()
        val failed = registry.withdraw("wallet") { error("Unavailable") }
        assertEquals(CredentialRegistrationResult.Unavailable("Unavailable"), failed)
        val cleared = registry.withdraw("wallet") { requests += it }
        assertEquals(CredentialRegistrationResult.Applied(0), cleared)
        val request = requests.single()
        assertFalse(request.isDeleteAll)
        val scoped = requireNotNull(request.deletePerTypeConfig)
        assertFalse(scoped.isDeleteAll)
        assertEquals(DigitalCredential.TYPE_DIGITAL_CREDENTIAL, scoped.type)
        assertEquals(listOf("wallet", "wallet-annex-c"), scoped.registryIds)
    }

    @Test
    fun oneCredentialCanBeIndexedUnderLeafAndAncestorWithoutRewritingItsId() {
        val record = RegistryEntry(
            registryEntryId = "one-id", credentialId = "stored-id", format = DigitalCredentialFormat.SD_JWT_VC,
            type = "https://issuer.example/leaf", display = RegistryEntryDisplay("Attestation"),
            fields = listOf(RegistryField(listOf("given_name"), "\"Ada\"", false)),
        )
        val entries = with(registry) { listOf(record.toAndroidEntry(), record.copy(type = "https://types.example/parent").toAndroidEntry()) }
        val bytes = OpenId4VpRegistry(entries, "registry").credentials
        val offset = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).int
        val payload = Json.parseToJsonElement(bytes.copyOfRange(offset, bytes.size).decodeToString()).jsonObject
        val types = payload.getValue("credentials").jsonObject.getValue("dc+sd-jwt").jsonObject
        assertEquals(setOf("https://issuer.example/leaf", "https://types.example/parent"), types.keys)
        types.values.forEach { assertEquals("one-id", it.jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content) }
    }

    @Test
    fun capabilityMatrixReportsSignedOpenId4VpAndOpenId4VciAsSupportableWhenRegistered() {
        val capabilities = registry.capabilities

        assertTrue(capabilities.platformAvailable)
        assertFalse(capabilities.registrationAvailable)
        val unsigned = capabilities.capabilities.single {
            it.protocol == DigitalCredentialProtocols.OPENID4VP_UNSIGNED
        }
        assertFalse(unsigned.supported)
        assertTrue(unsigned.unsupportedReason?.contains("registration") == true)
        val openId4Vci = capabilities.capabilities.single {
            it.protocol == DigitalCredentialProtocols.OPENID4VCI_V1
        }
        assertFalse(openId4Vci.supported)
        assertTrue(openId4Vci.unsupportedReason?.contains("creation registration") == true)
        val signed = capabilities.capabilities.single {
            it.protocol == DigitalCredentialProtocols.OPENID4VP_SIGNED
        }
        // Unsupported here only because registration has not run; signed itself is always implemented.
        assertFalse(signed.supported)
        assertTrue(signed.unsupportedReason?.contains("registration") == true)
        // Both DC API response modes: dc_api and dc_api.jwt.
        assertEquals(
            listOf(
                DigitalCredentialResponseProtection.UNENCRYPTED,
                DigitalCredentialResponseProtection.JWE,
            ),
            signed.responseProtection,
        )
        assertEquals(
            listOf(
                DigitalCredentialResponseProtection.UNENCRYPTED,
                DigitalCredentialResponseProtection.JWE,
            ),
            unsigned.responseProtection,
        )
        assertEquals(
            listOf(
                OpenId4VpRegistry.PROTOCOL_OPENID4VP_1_0_SIGNED,
                OpenId4VpRegistry.PROTOCOL_OPENID4VP_1_0_UNSIGNED,
                OpenId4VpRegistry.PROTOCOL_OPENID4VP_1_0_MULTISIGNED,
            ),
            registry.advertisedOpenId4VpProtocols(),
        )
        val multisigned = capabilities.capabilities.single {
            it.protocol == DigitalCredentialProtocols.OPENID4VP_MULTISIGNED
        }
        assertFalse(multisigned.supported)
        assertEquals(signed.unsupportedReason, multisigned.unsupportedReason)
        assertEquals(signed.responseProtection, multisigned.responseProtection)
        assertEquals(listOf(DigitalCredentialRequestProtection.MULTISIGNED), multisigned.requestProtection)
    }

    @Test
    fun mapsMdocMetadataWithoutRawCredentialsOrKeys() {
        val entry = with(registry) {
            RegistryEntry(
                registryEntryId = "opaque-id",
                credentialId = "wallet-private-id",
                format = DigitalCredentialFormat.MDOC,
                type = "org.iso.18013.5.1.mDL",
                fields = listOf(
                    RegistryField(
                        path = listOf("org.iso.18013.5.1", "given_name"),
                        valueJson = "\"Ada\"",
                        selectivelyDisclosable = true,
                    )
                ),
                display = RegistryEntryDisplay("Driving licence", "D-123-456"),
            ).toAndroidEntry()
        } as MdocEntry

        val display = entry.entryDisplayPropertySet.filterIsInstance<VerificationEntryDisplayProperties>().single()
        assertEquals("Driving licence", display.title)
        assertEquals("D-123-456", display.subtitle)
        assertEquals("org.iso.18013.5.1.mDL", entry.docType)
        assertEquals("given_name", entry.fields.single().identifier)
        assertEquals("Ada", entry.fields.single().fieldValue)
        assertEquals("opaque-id", entry.id)
    }

    @Test
    fun mapsSdJwtClaimPathAndSelectiveDisclosure() {
        val entry = with(registry) {
            RegistryEntry(
                registryEntryId = "opaque-id",
                credentialId = "wallet-private-id",
                format = DigitalCredentialFormat.SD_JWT_VC,
                type = "https://credentials.example/pid",
                fields = listOf(
                    RegistryField(
                        path = listOf("address", "locality"),
                        valueJson = "\"Vienna\"",
                        selectivelyDisclosable = true,
                    )
                ),
                display = RegistryEntryDisplay("PID", "Personal ID"),
            ).toAndroidEntry()
        } as SdJwtEntry

        val display = entry.entryDisplayPropertySet.filterIsInstance<VerificationEntryDisplayProperties>().single()
        assertEquals("PID", display.title)
        assertEquals("Personal ID", display.subtitle)
        assertEquals(listOf("address", "locality"), entry.claims.single().path)
        assertEquals("Vienna", entry.claims.single().value)
        assertTrue(entry.claims.single().isSelectivelyDisclosable)
        assertEquals("opaque-id", entry.id)
    }

    @Test
    @Config(qualifiers = "en")
    fun presentsNestedSdJwtLabelsAndCompoundSummaryWithoutChangingMatching() {
        val home = listOf("home_address", "city")
        val work = listOf("work_address", "city")
        val qualifications = listOf("qualifications")
        val entry = with(registry) {
            RegistryEntry(
                registryEntryId = "nested", credentialId = "stored", format = DigitalCredentialFormat.SD_JWT_VC,
                type = "example.credential",
                fields = listOf(
                    RegistryField(home, "\"Vienna\"", true),
                    RegistryField(work, "\"Berlin\"", false),
                    RegistryField(qualifications, """[{"title":"Private title"},["A","B"]]""", true),
                ),
                display = RegistryEntryDisplay("Example"),
            ).toAndroidEntry()
        } as SdJwtEntry

        assertEquals(listOf(home, work, qualifications), entry.claims.map { it.path })
        assertEquals(listOf("Vienna", "Berlin", null), entry.claims.map { it.value })
        assertEquals(listOf(true, false, true), entry.claims.map { it.isSelectivelyDisclosable })
        val display = entry.claims.map {
            it.fieldDisplayPropertySet.filterIsInstance<VerificationFieldDisplayProperties>().single()
        }
        assertEquals(listOf("Home address › City", "Work address › City", "Qualifications"), display.map { it.displayName })
        assertEquals(listOf("Vienna", "Berlin", "2 stored entries"), display.map { it.displayValue })
    }

    @Test
    @Config(qualifiers = "de")
    fun pickerDisplayUsesCurrentResourceLocaleWithReadableIssuerKeyFallbacks() {
        val display = AndroidCredentialPickerDisplay(RuntimeEnvironment.getApplication())

        assertEquals("Wohnadresse › Stadt", display.label(listOf("home_address", "city")))
        assertEquals("Arbeitsadresse › Preferred name", display.label(listOf("work_address", "preferred_name")))
        assertEquals("1 gespeicherter Eintrag", display.value("[42]", null))
        assertEquals("0 gespeicherte Felder", display.value("{}", null))
    }

    @Test
    @Config(qualifiers = "en")
    fun pickerSummarizesOnlyImmediateEntriesAndFields() {
        val display = AndroidCredentialPickerDisplay(RuntimeEnvironment.getApplication())
        val cases = mapOf(
            "[]" to "0 stored entries",
            "[null]" to "1 stored entry",
            """[["a","b"],{"private":"value"},3]""" to "3 stored entries",
            "{}" to "0 stored fields",
            """{"address":{"city":"Vienna","postal_code":"1010"}}""" to "1 stored field",
            """{"items":[1,2],"enabled":true}""" to "2 stored fields",
            "[" to null,
            "null" to null,
        )
        cases.forEach { (json, summary) -> assertEquals(summary, display.value(json, null), json) }
        assertEquals(
            "Employment › Office › Address › City",
            display.label(listOf("employment", "office", "address", "city")),
        )
        assertEquals("Field", display.label("_- "))
        assertEquals("A".repeat(128), display.value("", JsonPrimitive("A".repeat(128))))
        val unicode = "A".repeat(126) + "😀" + "B"
        assertEquals("A".repeat(126) + "…", display.value("", JsonPrimitive(unicode)))
    }

    @Test
    @Config(qualifiers = "en")
    fun pickerUsesGenericSummariesAboveTheParseLimitAndKeepsTheLeafOfLongPaths() {
        val display = AndroidCredentialPickerDisplay(RuntimeEnvironment.getApplication())
        val label = display.label(listOf("root_name") + List(20) { "long_nested_field_$it" } + "leaf_name")

        assertTrue(label.length <= 128)
        assertTrue(label.startsWith("Root name › "))
        assertTrue(label.endsWith(" › Leaf name"))
        assertTrue('…' in label)
        val oversized = "x".repeat(5_000)
        assertEquals("Stored list", display.value("""["$oversized"]""", null))
        assertEquals("Stored object", display.value("""{"key":"$oversized"}""", null))
    }

    @Test
    @Config(qualifiers = "en")
    @OptIn(ExperimentalSerializationApi::class)
    fun registryRetainsMediaPathsWithoutEmbeddingPayloadsAndPreservesScalarMatching() {
        val mediaValues = mapOf(
            "arbitrary_binary" to List(50_000) { it % 128 }.joinToString(prefix = "[", postfix = "]"),
            "arbitrary_attachment" to "\"data:image/png;base64,${"A".repeat(100_000)}\"",
            "raw_image" to "\"/9j/${"A".repeat(100_000)}\"",
            "structured_value" to """{"member":"value"}""",
            "null_value" to "null",
        )
        val scalarValues = mapOf(
            "empty_text" to "\"\"",
            "null_text" to "\"null\"",
            "age" to "42",
            "eligible" to "false",
            "short" to JsonPrimitive("S".repeat(127)).toString(),
            "limit" to JsonPrimitive("L".repeat(128)).toString(),
            "description" to "\"${"D".repeat(300)}\"",
        )
        val records = DigitalCredentialFormat.entries.map { format ->
            RegistryEntry(
                registryEntryId = "entry-$format",
                credentialId = "credential-$format",
                format = format,
                type = "example.credential",
                fields = (mediaValues + scalarValues).map { (name, value) ->
                    RegistryField(listOf("namespace", name), value, true)
                },
                display = RegistryEntryDisplay("Example"),
            )
        }
        val entries = records.map { record -> with(registry) { record.toAndroidEntry() } }
        entries.forEach { entry ->
            val values = when (entry) {
                is MdocEntry -> entry.fields.associate { it.identifier to it.fieldValue }
                is SdJwtEntry -> entry.claims.associate { it.path.last() to it.value }
                else -> error("Unexpected entry")
            }
            assertEquals(mediaValues.keys + scalarValues.keys, values.keys)
            mediaValues.keys.forEach { assertNull(values.getValue(it)) }
            assertEquals("", values.getValue("empty_text"))
            assertEquals("null", values.getValue("null_text"))
            assertEquals(42L, values.getValue("age"))
            assertEquals(false, values.getValue("eligible"))
            assertEquals("D".repeat(300), values.getValue("description"))
        }
        val bytes = OpenId4VpRegistry(entries, "registry").credentials
        assertTrue(bytes.size < 50_000, "Platform registry must not contain encoded media payloads")
        val offset = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).int
        val payload = Json.parseToJsonElement(bytes.copyOfRange(offset, bytes.size).decodeToString()).jsonObject
        val jsonText = payload.toString()
        mediaValues.keys.forEach { assertTrue(jsonText.contains(it), "Field presence must survive: $it") }
        assertFalse(jsonText.contains("data:image"))
        val mdoc = entries.filterIsInstance<MdocEntry>().single()
        val display = mdoc.fields.first { it.identifier == "description" }.fieldDisplayPropertySet
            .filterIsInstance<VerificationFieldDisplayProperties>().single()
        assertEquals("D".repeat(127) + "…", display.displayValue)
        val summaries = mdoc.fields.associate { field ->
            field.identifier to field.fieldDisplayPropertySet
                .filterIsInstance<VerificationFieldDisplayProperties>().single().displayValue
        }
        assertEquals("1 stored field", summaries.getValue("structured_value"))
        assertEquals("Stored list", summaries.getValue("arbitrary_binary"))
        listOf("arbitrary_attachment", "raw_image", "null_value").forEach { assertNull(summaries.getValue(it)) }
        assertTrue("S".repeat(127) in jsonText && "L".repeat(128) in jsonText && "D".repeat(300) in jsonText)
        val annex = coseCompliantCbor.decodeFromByteArray<AndroidAnnexCCredentialDatabase>(
            registry.encodeAnnexCCredentialDatabase(records)
        ).credentials.single().mdoc.namespaces.getValue("namespace")
        assertEquals(listOf("Short", "S".repeat(127), "S".repeat(127)), annex.getValue("short"))
        assertEquals(listOf("Limit", "L".repeat(128), ""), annex.getValue("limit"))
        assertEquals(listOf("Description", "D".repeat(127) + "…", ""), annex.getValue("description"))
    }

    @OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)
    @Test
    @Config(qualifiers = "en")
    fun mdocRegistryEncodingsOmitByteStringDisplayValuesButCountRealArrays() {
        val namespace = "org.iso.18013.5.1"
        val example = MdocParser.parseToDocument(MdocsExamples.mdocsExampleBase64Url)
        val issuerSigned = IssuerSigned.fromIssuerSignedItems(
            mapOf(namespace to listOf(
                IssuerSignedItem.create(0u, "portrait", CborByteString(byteArrayOf(1, 2))),
                IssuerSignedItem.create(1u, "array_claim", CborArray(listOf(CborInteger(1L), CborInteger(2L)))),
            )),
            example.issuerSigned.issuerAuth,
        )
        // The registry decodes field types. Signature verification is outside this projection test.
        val credential = MdocsCredential(
            credentialData = Json.parseToJsonElement("""{"$namespace":{"portrait":[1,2],"array_claim":[1,2]}}""").jsonObject,
            signed = coseCompliantCbor.encodeToByteArray(example.copy(issuerSigned = issuerSigned)).encodeToBase64Url(),
            docType = example.docType,
        )
        val record = RegistryEntry(
            registryEntryId = "opaque-id", credentialId = "private-id",
            format = DigitalCredentialFormat.MDOC, type = credential.docType,
            fields = credential.mdocRegistryFields(registry.projection),
            display = RegistryEntryDisplay("Example"),
        )

        val openId = with(registry) { record.toAndroidEntry() } as MdocEntry
        val openIdFields = openId.fields.associateBy { it.identifier }
        val portrait = openIdFields.getValue("portrait")
        val portraitDisplay = portrait.fieldDisplayPropertySet.filterIsInstance<VerificationFieldDisplayProperties>().single()
        assertEquals("Portrait", portraitDisplay.displayName)
        assertNull(portraitDisplay.displayValue)
        assertNull(portrait.fieldValue)
        val array = openIdFields.getValue("array_claim")
        assertEquals("2 stored entries", array.fieldDisplayPropertySet.filterIsInstance<VerificationFieldDisplayProperties>().single().displayValue)
        assertNull(array.fieldValue)

        val annex = coseCompliantCbor.decodeFromByteArray<AndroidAnnexCCredentialDatabase>(
            registry.encodeAnnexCCredentialDatabase(listOf(record)),
        )
        val annexFields = annex.credentials.single().mdoc.namespaces.getValue(namespace)
        assertEquals(listOf("Portrait", "", ""), annexFields.getValue("portrait"))
        assertEquals(listOf("Array claim", "2 stored entries", ""), annexFields.getValue("array_claim"))
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    @Config(qualifiers = "en")
    fun annexCCompoundAndMediaFieldsRemainSelectableWithoutFakeMatchValues() {
        val bytes = registry.encodeAnnexCCredentialDatabase(listOf(
            RegistryEntry(
                registryEntryId = "opaque-id", credentialId = "private-id",
                format = DigitalCredentialFormat.MDOC, type = "example.credential",
                fields = listOf(
                    RegistryField(
                        listOf("namespace", "arbitrary_attachment"),
                        "\"data:application/pdf;base64,${"A".repeat(100_000)}\"", true,
                    ),
                    RegistryField(
                        listOf("namespace", "driving_privileges"),
                        """[{"category":"private"}]""", true,
                    ),
                ),
                display = RegistryEntryDisplay("Example"),
            ),
        ))
        val database = coseCompliantCbor.decodeFromByteArray<AndroidAnnexCCredentialDatabase>(bytes)
        val fields = database.credentials.single().mdoc.namespaces.getValue("namespace")
        assertEquals(listOf("Arbitrary attachment", "", ""), fields.getValue("arbitrary_attachment"))
        assertEquals(listOf("Driving privileges", "1 stored entry", ""), fields.getValue("driving_privileges"))
        assertTrue(bytes.size < 50_000)
    }

    @Test
    fun openId4VciCreationOptionsMatchesGoogleIssuanceContract() {
        val icon = byteArrayOf(1, 2, 3, 4)
        val bytes = registry.encodeOpenId4VciCreationOptions(
            entryId = "openid4vci",
            applicationName = "walt.id Wallet",
            subtitle = "Save a credential to this wallet",
            explainer = "Save a credential to this wallet.",
            icon = icon,
        )
        val jsonOffset = ByteBuffer.wrap(bytes, 0, 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .int
        assertEquals(4 + icon.size, jsonOffset)
        assertEquals(icon.toList(), bytes.slice(4 until jsonOffset))
        val json = Json.parseToJsonElement(bytes.copyOfRange(jsonOffset, bytes.size).decodeToString()).jsonObject
        assertEquals("openid4vci", json["entry_id"]?.jsonPrimitive?.content)
        val entry = json["entries"]!!.jsonArray.single().jsonObject
        assertEquals("Save a credential to this wallet", entry["subtitle"]?.jsonPrimitive?.content)
        assertEquals(
            "Save a credential to this wallet.",
            entry["explainer"]?.jsonObject?.get("default")?.jsonPrimitive?.content,
        )
        assertEquals(Json.parseToJsonElement("{\"Pass\":{}}"), json["filter"])
        val expectedCreateProtocols = listOf(
            DigitalCredentialProtocols.OPENID4VCI_V1,
            "openid4vci1.0",
            "openid4vci-1.0",
            "openid4vci1.1",
            "openid4vci-1.1",
        )
        assertEquals(expectedCreateProtocols, OPENID4VCI_CREATE_PROTOCOLS)
        assertEquals(
            expectedCreateProtocols,
            json["preferred_protocols"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals("walt.id Wallet", json["package_info"]!!.jsonObject["name"]?.jsonPrimitive?.content)
        assertEquals(4, json["package_info"]!!.jsonObject["icon"]!!.jsonArray[0].jsonPrimitive.content.toInt())
        assertEquals(
            4 + icon.size,
            json["package_info"]!!.jsonObject["icon"]!!.jsonArray[1].jsonPrimitive.content.toInt(),
        )
        assertFalse(json.containsKey("display"))
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun openIdUsesTheCardVersionWhileAnnexCKeepsItsDocumentIdAndMdocNamespaces() = runTest {
        val store = InMemoryCredentialStore()
        store.addCredential(registryMdoc("Ada"))
        val wallet = CoreWallet(id = "registry-wallet", credentialStores = listOf(store))
        val record = wallet.registryRecords(emptyList()).single()
            .copy(display = RegistryEntryDisplay("Driving licence", "D-123-456"))
        val documentId = "dc-kvvhi0Yw1AFaKZoHYXahfxWjZ_Blm1X3"
        val openId = with(registry) { record.toAndroidEntry() }.id
        assertEquals(record.registryEntryId, openId)
        assertTrue(openId != documentId && openId.length <= 64)

        val bytes = registry.encodeAnnexCCredentialDatabase(listOf(record))
        val database = coseCompliantCbor.decodeFromByteArray<AndroidAnnexCCredentialDatabase>(bytes)
        val credential = database.credentials.single()

        assertEquals("Driving licence", credential.title)
        assertEquals("D-123-456", credential.subtitle)
        assertEquals(listOf("org-iso-mdoc"), database.protocols)
        assertEquals(documentId, credential.mdoc.documentId)
        assertEquals("org.iso.18013.5.1.mDL", credential.mdoc.docType)
        assertEquals(
            listOf("Given name", "Ada", "Ada"),
            credential.mdoc.namespaces.getValue("org.iso.18013.5.1").getValue("given_name"),
        )
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun annexCMatcherDatabaseNeverForwardsRejectedIconBytes() {
        val customIcon = Bitmap.createBitmap(2049, 2049, Bitmap.Config.ARGB_8888).toPngBytes()
        assertNull(customIcon.decodeRegistryIcon())
        val bytes = registry.encodeAnnexCCredentialDatabase(
            listOf(
                RegistryEntry(
                    registryEntryId = "opaque-id",
                    credentialId = "wallet-private-id",
                    format = DigitalCredentialFormat.MDOC,
                    type = "org.iso.18013.5.1.mDL",
                    fields = listOf(
                        RegistryField(
                            path = listOf("org.iso.18013.5.1", "given_name"),
                            valueJson = "\"Ada\"",
                            selectivelyDisclosable = true,
                        )
                    ),
                    display = RegistryEntryDisplay("Driving licence", iconPng = customIcon),
                )
            )
        )
        val database = coseCompliantCbor.decodeFromByteArray<AndroidAnnexCCredentialDatabase>(bytes)

        assertContentEquals(loadApplicationIcon(context).toPngBytes(), database.credentials.single().bitmap)
    }

    @Test
    fun tracksEachAcknowledgedWriteThroughPartialFailureCancellationAndWithdrawal() = runTest {
        fun supported() = registry.capabilities.capabilities.filter { it.supported }.map { it.protocol }.toSet()
        val openId = setOf(
            DigitalCredentialProtocols.OPENID4VP_UNSIGNED,
            DigitalCredentialProtocols.OPENID4VP_SIGNED,
            DigitalCredentialProtocols.OPENID4VP_MULTISIGNED,
        )
        val issuance = DigitalCredentialProtocols.OPENID4VCI_V1
        val annex = DigitalCredentialProtocols.ISO_MDOC_ANNEX_C
        suspend fun replace(write: suspend (String) -> Unit) = registry.replace(
            "wallet", emptyList(), publish = { write(it.id) }, fetchIcon = { error("No artwork") }
        )

        assertEquals("Android 11 (API 30)", registry.capabilities.minimumOsVersion)
        assertEquals(CredentialRegistrationResult.Applied(0), replace {})
        assertEquals(openId + annex, supported())
        assertTrue(registry.capabilities.registrationAvailable)
        assertEquals(CredentialRegistrationResult.Applied(1), registry.registerCreationOptions {})
        assertEquals(openId + annex + issuance, supported())
        assertEquals(listOf(DigitalCredentialRequestProtection.UNSIGNED, DigitalCredentialRequestProtection.READER_AUTHENTICATED),
            registry.capabilities.capabilities.single { it.protocol == annex }.requestProtection)
        assertFalse(registry.forWallet(false).capabilities.capabilities.single { it.protocol == annex }.supported)

        assertFalse(replace { if (it.endsWith("-annex-c")) error("Unavailable") }.available)
        assertFalse(registry.capabilities.registrationAvailable)
        assertEquals(openId + issuance, supported())
        assertFailsWith<CancellationException> { registry.registerCreationOptions { throw CancellationException() } }
        assertEquals(openId, supported())
        assertFailsWith<CancellationException> { replace { throw CancellationException() } }
        assertTrue(supported().isEmpty())
        registry.registerCreationOptions {}
        replace {}
        registry.withdraw("wallet") {}
        assertEquals(setOf(issuance), supported())
    }
}
