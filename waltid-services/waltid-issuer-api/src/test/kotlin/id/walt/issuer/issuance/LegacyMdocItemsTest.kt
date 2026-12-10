package id.walt.issuer.issuance

import id.walt.mdoc.COSECryptoProviderKeyInfo
import id.walt.mdoc.SimpleCOSECryptoProvider
import id.walt.mdoc.dataelement.ByteStringElement
import id.walt.mdoc.dataelement.DataElement
import id.walt.mdoc.dataelement.FullDateElement
import id.walt.mdoc.dataelement.ListElement
import id.walt.mdoc.dataelement.MapElement
import id.walt.mdoc.dataelement.MapKey
import id.walt.mdoc.dataelement.StringElement
import id.walt.mdoc.dataelement.TDateElement
import id.walt.mdoc.doc.MDoc
import id.walt.mdoc.doc.MDocBuilder
import id.walt.mdoc.mso.DeviceKeyInfo
import id.walt.mdoc.mso.ValidityInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.cose.java.AlgorithmID
import org.cose.java.OneKey
import java.security.KeyPairGenerator
import java.security.Security
import java.security.spec.ECGenParameterSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

private const val MDL_NAMESPACE = "org.iso.18013.5.1"

class LegacyMdocItemsTest {
    @Test
    fun `legacy mDL signs tagged dates in the ISO namespace`() {
        val otherNamespace = "com.example"
        val claims = Json.parseToJsonElement(
            """
            {
              "birth_date": "1971-09-01",
              "issue_date": "2026-09-01",
              "expiry_date": "2031-09-01T12:00:00Z",
              "portrait_capture_date": "2026-08-31",
              "portrait": "AQID",
              "driving_privileges": [
                {"vehicle_category_code": "B", "issue_date": "2026-09-01", "expiry_date": "2031-09-01"},
                {"vehicle_category_code": "C"}
              ]
            }
            """.trimIndent()
        ).jsonObject
        val otherClaims = Json.parseToJsonElement("""{"issue_date": "2026-09-01"}""").jsonObject
        val decoded = signAndDecodeMdl(mapOf(MDL_NAMESPACE to claims, otherNamespace to otherClaims))
        val items = decoded.getIssuerSignedItems(MDL_NAMESPACE).associate { it.elementIdentifier.value to it.elementValue }
        assertEquals("1971-09-01", assertIs<FullDateElement>(items["birth_date"]).value.toString())
        assertEquals("2026-09-01", assertIs<FullDateElement>(items["issue_date"]).value.toString())
        assertEquals("2031-09-01T12:00:00Z", assertIs<TDateElement>(items["expiry_date"]).value.toString())
        assertEquals("2026-08-31T00:00:00Z", assertIs<TDateElement>(items["portrait_capture_date"]).value.toString())
        assertEquals(listOf<Byte>(1, 2, 3), assertIs<ByteStringElement>(items["portrait"]).value.toList())

        val privileges = assertIs<ListElement>(items["driving_privileges"]).value
        val dated = assertIs<MapElement>(privileges[0]).value
        assertEquals("2026-09-01", assertIs<FullDateElement>(dated[MapKey("issue_date")]).value.toString())
        assertEquals("2031-09-01", assertIs<FullDateElement>(dated[MapKey("expiry_date")]).value.toString())
        val undated = assertIs<MapElement>(privileges[1]).value
        assertEquals(setOf(MapKey("vehicle_category_code")), undated.keys)
        assertEquals("2026-09-01", assertIs<StringElement>(decoded.getIssuerSignedItems(otherNamespace).single().elementValue).value)
    }

    @Test
    fun `legacy mDL signs date-times at whole-second precision`() {
        val claims = Json.parseToJsonElement(
            """
            {
              "issue_date": "2026-09-01T12:00:00.123Z",
              "expiry_date": "2026-09-01T12:00:00.123Z",
              "portrait_capture_date": "2026-09-01T12:00:00.123Z"
            }
            """.trimIndent()
        ).jsonObject
        val decoded = signAndDecodeMdl(mapOf(MDL_NAMESPACE to claims))
        val items = decoded.getIssuerSignedItems(MDL_NAMESPACE).associate { it.elementIdentifier.value to it.elementValue }
        val expected = Instant.parse("2026-09-01T12:00:00Z")
        for (field in claims.keys) {
            assertEquals(expected, assertIs<TDateElement>(items[field], field).value, field)
        }
    }

    private fun signAndDecodeMdl(namespaces: Map<String, JsonObject>): MDoc {
        Security.addProvider(BouncyCastleProvider())
        val generator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val issuerKey = generator.generateKeyPair()
        val holderKey = generator.generateKeyPair()
        val keyId = "issuer"
        val cryptoProvider = SimpleCOSECryptoProvider(
            listOf(COSECryptoProviderKeyInfo(keyId, AlgorithmID.ECDSA_256, issuerKey.public, issuerKey.private))
        )
        val now = Instant.parse("2026-09-01T12:00:00Z")
        val signed = MDocBuilder("org.iso.18013.5.1.mDL")
            .addLegacyMdocItems(namespaces)
            .sign(
                validityInfo = ValidityInfo(now, now, Instant.parse("2027-09-01T12:00:00Z")),
                deviceKeyInfo = DeviceKeyInfo(DataElement.fromCBOR(OneKey(holderKey.public, null).AsCBOR().EncodeToBytes())),
                cryptoProvider = cryptoProvider,
                keyID = keyId,
            )

        val decoded = MDoc.fromCBOR(signed.toCBOR())
        assertTrue(decoded.verifyIssuerSignedItems())
        return decoded
    }

    @Test
    fun `legacy mDL rejects invalid driving privilege dates`() {
        val claims = Json.parseToJsonElement(
            """{"driving_privileges": [{"vehicle_category_code": "B", "expiry_date": "2027-02-29"}]}"""
        ).jsonObject
        val failure = assertFailsWith<IllegalArgumentException> {
            MDocBuilder("org.iso.18013.5.1.mDL").addLegacyMdocItems(mapOf(MDL_NAMESPACE to claims))
        }
        assertEquals("driving_privileges.expiry_date must be an ISO date string", failure.message)
    }
}
