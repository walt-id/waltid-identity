package id.walt.wallet2.mobile

import androidx.credentials.registry.digitalcredentials.mdoc.MdocEntry
import androidx.credentials.registry.digitalcredentials.openid4vp.OpenId4VpRegistry
import androidx.credentials.registry.digitalcredentials.sdjwt.SdJwtEntry
import androidx.credentials.registry.provider.digitalcredentials.VerificationEntryDisplayProperties
import androidx.credentials.registry.provider.digitalcredentials.VerificationFieldDisplayProperties
import id.walt.cose.coseCompliantCbor
import id.walt.wallet2.mobile.digitalcredentials.AndroidAnnexCCredentialDatabase
import id.walt.wallet2.mobile.digitalcredentials.AndroidDigitalCredentialRegistry
import id.walt.wallet2.mobile.digitalcredentials.MobileWalletCredentialRegistryField
import id.walt.wallet2.mobile.digitalcredentials.MobileWalletCredentialRegistryRecord
import id.walt.wallet2.mobile.digitalcredentials.MobileWalletDigitalCredentialFormat
import id.walt.wallet2.mobile.digitalcredentials.MobileWalletDigitalCredentialProtocols
import id.walt.wallet2.mobile.digitalcredentials.MobileWalletDigitalCredentialRequestProtection
import id.walt.wallet2.mobile.digitalcredentials.MobileWalletDigitalCredentialResponseProtection
import id.walt.wallet2.mobile.digitalcredentials.OPENID4VCI_CREATE_PROTOCOLS
import id.walt.wallet2.mobile.digitalcredentials.registrationAvailableAfterRefresh
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborArray
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.cbor.CborInteger
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidDigitalCredentialRegistryTest {
    private val registry = AndroidDigitalCredentialRegistry(RuntimeEnvironment.getApplication())

    @Test
    fun oneCredentialCanBeIndexedUnderLeafAndAncestorWithoutRewritingItsId() {
        val record = MobileWalletCredentialRegistryRecord(
            registryEntryId = "one-id", credentialId = "stored-id", format = MobileWalletDigitalCredentialFormat.SD_JWT_VC,
            type = "https://issuer.example/leaf", displayName = "Attestation",
            fields = listOf(MobileWalletCredentialRegistryField(listOf("given_name"), "\"Ada\"", false)),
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
            it.protocol == MobileWalletDigitalCredentialProtocols.OPENID4VP_UNSIGNED
        }
        assertFalse(unsigned.supported)
        assertTrue(unsigned.unsupportedReason?.contains("registration") == true)
        val openId4Vci = capabilities.capabilities.single {
            it.protocol == MobileWalletDigitalCredentialProtocols.OPENID4VCI_V1
        }
        assertFalse(openId4Vci.supported)
        assertTrue(openId4Vci.unsupportedReason?.contains("creation registration") == true)
        val signed = capabilities.capabilities.single {
            it.protocol == MobileWalletDigitalCredentialProtocols.OPENID4VP_SIGNED
        }
        // Unsupported here only because registration has not run; signed itself is always implemented.
        assertFalse(signed.supported)
        assertTrue(signed.unsupportedReason?.contains("registration") == true)
        // Both DC API response modes: dc_api and dc_api.jwt.
        assertEquals(
            listOf(
                MobileWalletDigitalCredentialResponseProtection.UNENCRYPTED,
                MobileWalletDigitalCredentialResponseProtection.JWE,
            ),
            signed.responseProtection,
        )
        assertEquals(
            listOf(
                MobileWalletDigitalCredentialResponseProtection.UNENCRYPTED,
                MobileWalletDigitalCredentialResponseProtection.JWE,
            ),
            unsigned.responseProtection,
        )
        assertEquals(
            listOf(
                OpenId4VpRegistry.PROTOCOL_OPENID4VP_1_0_SIGNED,
                OpenId4VpRegistry.PROTOCOL_OPENID4VP_1_0_UNSIGNED,
            ),
            registry.advertisedOpenId4VpProtocols(),
        )
        val multisigned = capabilities.capabilities.single {
            it.protocol == MobileWalletDigitalCredentialProtocols.OPENID4VP_MULTISIGNED
        }
        assertFalse(multisigned.supported)
        assertTrue(multisigned.unsupportedReason?.contains("JWS JSON Serialization") == true)
        assertTrue(
            capabilities.capabilities.filter { it.supported }.none { capability ->
                MobileWalletDigitalCredentialRequestProtection.MULTISIGNED in capability.requestProtection
            },
            "a multisigned request protection must never be advertised as supported",
        )
    }

    @Test
    fun mapsMdocMetadataWithoutRawCredentialsOrKeys() {
        val entry = with(registry) {
            MobileWalletCredentialRegistryRecord(
                registryEntryId = "opaque-id",
                credentialId = "wallet-private-id",
                format = MobileWalletDigitalCredentialFormat.MDOC,
                type = "org.iso.18013.5.1.mDL",
                fields = listOf(
                    MobileWalletCredentialRegistryField(
                        path = listOf("org.iso.18013.5.1", "given_name"),
                        valueJson = "\"Ada\"",
                        selectivelyDisclosable = true,
                    )
                ),
                displayName = "Driving licence",
                subtitle = "D-123-456",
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
            MobileWalletCredentialRegistryRecord(
                registryEntryId = "opaque-id",
                credentialId = "wallet-private-id",
                format = MobileWalletDigitalCredentialFormat.SD_JWT_VC,
                type = "https://credentials.example/pid",
                fields = listOf(
                    MobileWalletCredentialRegistryField(
                        path = listOf("address", "locality"),
                        valueJson = "\"Vienna\"",
                        selectivelyDisclosable = true,
                    )
                ),
                displayName = "PID",
                subtitle = "Personal ID",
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
            MobileWalletCredentialRegistryRecord(
                registryEntryId = "nested", credentialId = "stored", format = MobileWalletDigitalCredentialFormat.SD_JWT_VC,
                type = "example.credential",
                fields = listOf(
                    MobileWalletCredentialRegistryField(home, "\"Vienna\"", true),
                    MobileWalletCredentialRegistryField(work, "\"Berlin\"", false),
                    MobileWalletCredentialRegistryField(qualifications, """[{"title":"Private title"},["A","B"]]""", true),
                ),
                displayName = "Example",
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
            "description" to "\"${"D".repeat(300)}\"",
        )
        val records = MobileWalletDigitalCredentialFormat.entries.map { format ->
            MobileWalletCredentialRegistryRecord(
                registryEntryId = "entry-$format",
                credentialId = "credential-$format",
                format = format,
                type = "example.credential",
                fields = (mediaValues + scalarValues).map { (name, value) ->
                    MobileWalletCredentialRegistryField(listOf("namespace", name), value, true)
                },
                displayName = "Example",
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
        val record = MobileWalletCredentialRegistryRecord(
            registryEntryId = "opaque-id", credentialId = "private-id",
            format = MobileWalletDigitalCredentialFormat.MDOC, type = credential.docType,
            fields = credential.mdocRegistryFields(omitByteStrings = true),
            displayName = "Example",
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
            MobileWalletCredentialRegistryRecord(
                registryEntryId = "opaque-id", credentialId = "private-id",
                format = MobileWalletDigitalCredentialFormat.MDOC, type = "example.credential",
                fields = listOf(
                    MobileWalletCredentialRegistryField(
                        listOf("namespace", "arbitrary_attachment"),
                        "\"data:application/pdf;base64,${"A".repeat(100_000)}\"", true,
                    ),
                    MobileWalletCredentialRegistryField(
                        listOf("namespace", "driving_privileges"),
                        """[{"category":"private"}]""", true,
                    ),
                ),
                displayName = "Example",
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
            MobileWalletDigitalCredentialProtocols.OPENID4VCI_V1,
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
    @Config(qualifiers = "en")
    fun annexCMatcherDatabaseUsesOpaqueIdsAndMdocNamespaces() {
        val bytes = registry.encodeAnnexCCredentialDatabase(
            listOf(
                MobileWalletCredentialRegistryRecord(
                    registryEntryId = "opaque-id",
                    credentialId = "wallet-private-id",
                    format = MobileWalletDigitalCredentialFormat.MDOC,
                    type = "org.iso.18013.5.1.mDL",
                    fields = listOf(
                        MobileWalletCredentialRegistryField(
                            path = listOf("org.iso.18013.5.1", "given_name"),
                            valueJson = "\"Ada\"",
                            selectivelyDisclosable = true,
                        )
                    ),
                    displayName = "Driving licence",
                    subtitle = "D-123-456",
                )
            )
        )
        val database = coseCompliantCbor.decodeFromByteArray<AndroidAnnexCCredentialDatabase>(bytes)
        val credential = database.credentials.single()

        assertEquals("Driving licence", credential.title)
        assertEquals("D-123-456", credential.subtitle)
        assertEquals(listOf("org-iso-mdoc"), database.protocols)
        assertEquals("opaque-id", credential.mdoc.documentId)
        assertEquals("org.iso.18013.5.1.mDL", credential.mdoc.docType)
        assertEquals(
            listOf("Given name", "Ada", "Ada"),
            credential.mdoc.namespaces.getValue("org.iso.18013.5.1").getValue("given_name"),
        )
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun annexCMatcherDatabaseUsesPerRecordIconWhenPresent() {
        val customIcon = byteArrayOf(7, 8, 9, 10)
        val bytes = registry.encodeAnnexCCredentialDatabase(
            listOf(
                MobileWalletCredentialRegistryRecord(
                    registryEntryId = "opaque-id",
                    credentialId = "wallet-private-id",
                    format = MobileWalletDigitalCredentialFormat.MDOC,
                    type = "org.iso.18013.5.1.mDL",
                    fields = listOf(
                        MobileWalletCredentialRegistryField(
                            path = listOf("org.iso.18013.5.1", "given_name"),
                            valueJson = "\"Ada\"",
                            selectivelyDisclosable = true,
                        )
                    ),
                    displayName = "Driving licence",
                    iconPng = customIcon,
                )
            )
        )
        val database = coseCompliantCbor.decodeFromByteArray<AndroidAnnexCCredentialDatabase>(bytes)

        assertEquals(customIcon.toList(), database.credentials.single().bitmap.toList())
    }

    @Test
    fun bestEffortRefreshDoesNotClearSuccessfulInitialRegistration() {
        assertTrue(registrationAvailableAfterRefresh(initialSucceeded = true, refreshSucceeded = true))
        assertTrue(registrationAvailableAfterRefresh(initialSucceeded = true, refreshSucceeded = false))
        assertTrue(registrationAvailableAfterRefresh(initialSucceeded = false, refreshSucceeded = true))
        assertFalse(registrationAvailableAfterRefresh(initialSucceeded = false, refreshSucceeded = false))
    }
}
