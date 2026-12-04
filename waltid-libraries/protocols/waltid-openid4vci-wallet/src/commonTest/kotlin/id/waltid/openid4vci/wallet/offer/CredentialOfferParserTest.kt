package id.waltid.openid4vci.wallet.offer

import id.walt.openid4vci.offers.CROSS_DEVICE_CREDENTIAL_OFFER_URL
import io.ktor.http.URLBuilder
import kotlinx.serialization.SerializationException
import kotlin.test.*

class CredentialOfferParserTest {

    private val inlineOfferJson =
        """{"credential_issuer":"https://example.com","credential_configuration_ids":["test_id"]}"""
    private val conflictingOfferUri = "https://other.example.com/offer/456"

    private fun offerUrl(base: String, vararg params: Pair<String, String>): String =
        URLBuilder(base).apply { params.forEach { (name, value) -> parameters.append(name, value) } }.buildString()

    private val crossDeviceBase = CROSS_DEVICE_CREDENTIAL_OFFER_URL
    private val sameDeviceBase = "https://wallet.example.com/callback"

    @Test
    fun testParseInlineCredentialOfferUrl() {
        val jsonOffer = """{"credential_issuer":"https://example.com","credential_configuration_ids":["test_id"]}"""
        val offerUrl = "${CROSS_DEVICE_CREDENTIAL_OFFER_URL}?credential_offer=$jsonOffer"

        val request = CredentialOfferParser.parseCredentialOfferUrl(offerUrl)

        assertNotNull(request.credentialOffer)
        assertEquals("https://example.com", request.credentialOffer?.credentialIssuer)
        assertEquals(listOf("test_id"), request.credentialOffer?.credentialConfigurationIds)
        assertNull(request.credentialOfferUri)
    }

    @Test
    fun testParseCredentialOfferUriUrl() {
        val offerUri = "https://example.com/offer/123"
        val offerUrl = "${CROSS_DEVICE_CREDENTIAL_OFFER_URL}?credential_offer_uri=$offerUri"

        val request = CredentialOfferParser.parseCredentialOfferUrl(offerUrl)

        assertNull(request.credentialOffer)
        assertEquals(offerUri, request.credentialOfferUri)
    }

    @Test
    fun testParseFromQueryParams() {
        val jsonOffer = """{"credential_issuer":"https://example.com","credential_configuration_ids":["test_id"]}"""
        val httpUrl = "https://wallet.example.com/callback?credential_offer=$jsonOffer"

        val request = CredentialOfferParser.parseFromQueryParams(httpUrl)

        assertNotNull(request.credentialOffer)
        assertEquals("https://example.com", request.credentialOffer?.credentialIssuer)
        assertNull(request.credentialOfferUri)
    }

    @Test
    fun testIsCredentialOfferUrl() {
        val validUrl = "${CROSS_DEVICE_CREDENTIAL_OFFER_URL}?credential_offer_uri=https://example.com"
        val invalidUrl = "https://example.com/not-an-offer"

        assertTrue(CredentialOfferParser.isCredentialOfferUrl(validUrl))
        assertFalse(CredentialOfferParser.isCredentialOfferUrl(invalidUrl))
    }

    @Test
    fun testParseInvalidScheme() {
        val invalidUrl = "wrong-scheme://?credential_offer_uri=https://example.com"
        assertFailsWith<IllegalArgumentException> {
            CredentialOfferParser.parseCredentialOfferUrl(invalidUrl)
        }
    }

    @Test
    fun testParseMissingParameters() {
        val invalidUrl = "${CROSS_DEVICE_CREDENTIAL_OFFER_URL}?something_else=value"
        assertFailsWith<IllegalArgumentException> {
            CredentialOfferParser.parseCredentialOfferUrl(invalidUrl)
        }
    }

    @Test
    fun testParseMalformedJson() {
        val url = offerUrl(crossDeviceBase, "credential_offer" to """{"credential_issuer":""")
        val error = assertFailsWith<IllegalArgumentException> { CredentialOfferParser.parseCredentialOfferUrl(url) }
        assertEquals("Failed to parse inline credential offer", error.message)
        assertIs<SerializationException>(error.cause)
    }

    @Test
    fun testParseFromQueryParamsByReference() {
        val request = CredentialOfferParser.parseFromQueryParams(
            offerUrl(sameDeviceBase, "credential_offer_uri" to conflictingOfferUri)
        )

        assertNull(request.credentialOffer)
        assertEquals(conflictingOfferUri, request.credentialOfferUri)
    }

    @Test
    fun testRejectsBothParametersCrossDevice() {
        val url = offerUrl(crossDeviceBase, "credential_offer" to inlineOfferJson, "credential_offer_uri" to conflictingOfferUri)
        val error = assertFailsWith<IllegalArgumentException> { CredentialOfferParser.parseCredentialOfferUrl(url) }
        assertContains(error.message.orEmpty(), "must not both be present")
    }

    @Test
    fun testRejectsBothParametersSameDevice() {
        val url = offerUrl(sameDeviceBase, "credential_offer_uri" to conflictingOfferUri, "credential_offer" to inlineOfferJson)
        val error = assertFailsWith<IllegalArgumentException> { CredentialOfferParser.parseFromQueryParams(url) }
        assertContains(error.message.orEmpty(), "must not both be present")
    }

    @Test
    fun testRejectsRepeatedInlineOffer() {
        for (base in listOf(crossDeviceBase, sameDeviceBase)) {
            val url = offerUrl(base, "credential_offer" to inlineOfferJson, "credential_offer" to inlineOfferJson)
            assertRejectsRepeated(base, url)
        }
    }

    @Test
    fun testRejectsRepeatedOfferUri() {
        for (base in listOf(crossDeviceBase, sameDeviceBase)) {
            val url = offerUrl(base, "credential_offer_uri" to "https://example.com/offer/123", "credential_offer_uri" to conflictingOfferUri)
            assertRejectsRepeated(base, url)
        }
    }

    @Test
    fun testParseFromQueryParamsMalformedJson() {
        val url = offerUrl(sameDeviceBase, "credential_offer" to """{"credential_issuer":""")
        val error = assertFailsWith<IllegalArgumentException> { CredentialOfferParser.parseFromQueryParams(url) }
        assertEquals("Failed to parse inline credential offer", error.message)
        assertIs<SerializationException>(error.cause)
    }

    @Test
    fun testParseFromQueryParamsMalformedReference() {
        val url = offerUrl(sameDeviceBase, "credential_offer_uri" to "https://example.com:invalid/offer")
        val error = assertFailsWith<IllegalArgumentException> { CredentialOfferParser.parseFromQueryParams(url) }
        assertEquals("Invalid credential_offer_uri", error.message)
        assertNotNull(error.cause)
    }

    private fun assertRejectsRepeated(base: String, url: String) {
        val error = assertFailsWith<IllegalArgumentException> {
            if (base == crossDeviceBase) CredentialOfferParser.parseCredentialOfferUrl(url)
            else CredentialOfferParser.parseFromQueryParams(url)
        }
        assertContains(error.message.orEmpty(), "at most once")
    }
}
