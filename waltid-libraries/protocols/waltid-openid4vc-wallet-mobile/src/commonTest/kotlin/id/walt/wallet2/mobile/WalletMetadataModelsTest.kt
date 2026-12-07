package id.walt.wallet2.mobile

import id.walt.wallet2.mobile.credentials.CredentialSummary
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.wallet2.mobile.presentation.PresentationResponseEncryption
import id.walt.wallet2.mobile.presentation.toPresentationResponseEncryption
import id.walt.wallet2.mobile.presentation.toVerifierMetadata
import id.waltid.openid4vp.wallet.response.ResponseEncryption
import kotlin.test.Test
import kotlin.test.assertEquals

class WalletMetadataModelsTest {
    @Test
    fun storedCardsResolveLanguageAndKeepClaimPathsSeparateWithoutLoadingValues() {
        val row = CredentialSummary("one", "jwt_vc_json", label = "Fallback",
            typeMetadataJson = """{"vc":{"type":["VerifiableCredential","EmployeeBadge"]}}""",
            metadataJson = """{
                "issuerDisplay":[{"name":"Default"},{"name":"Amt","locale":"de"}],
                "credentialDisplay":[{"name":"Karte","locale":"de","logo":{"uri":"file:///private","alt_text":"Wappen"}},
                    {"name":"Card","logo":{"uri":"https://issuer.example/logo"}}],
                "credentialClaims":[{"path":["home","name"],"display":[{"name":"Home"}]},
                    {"path":["work",null,"name"],"mandatory":true,"display":[{"name":"Dienst","locale":"de"}]}]
            }""")
        val locales = listOf("de_AT", "en")
        val card = row.display(locales)
        assertEquals("Karte", card.title)
        assertEquals("Amt", card.issuer?.name)
        assertEquals(null, card.credential?.logoUri)
        assertEquals("https://issuer.example/logo", row.display().credential?.logoUri)
        val labels = row.claimLabels(locales)
        assertEquals(listOf("""["home","name"]""", """["work",null,"name"]"""), labels.map { it.pathJson })
        assertEquals(listOf("Home", "Dienst"), labels.map { it.name })
        assertEquals(true, labels.last().mandatory)
        val broken = row.copy(metadataJson = "broken")
        assertEquals("Employee Badge", broken.display().title)
        assertEquals("Fallback", broken.copy(typeMetadataJson = "{}").display().title)
        assertEquals(emptyList(), row.copy(metadataJson = """{"credentialClaims":[{"path":["x"]},{"path":["x"]}]}""").claimLabels())
    }

    @Test
    fun verifierMetadataUsesPreferredLocalizedValuesConsistently() {
        val result = ClientMetadata(
            clientName = "Default verifier",
            clientNameI18n = mapOf("de" to "Deutscher Verifizierer", "en-US" to "US Verifier"),
            logoUri = "https://verifier.example/default.png",
            logoUriI18n = mapOf("de-DE" to "https://verifier.example/de.png"),
            clientUriI18n = mapOf("de" to "https://verifier.example/de"),
            policyUriI18n = mapOf("de" to "https://verifier.example/de/privacy"),
            tosUriI18n = mapOf("de" to "https://verifier.example/de/terms"),
        ).toVerifierMetadata(listOf("de-AT"))

        assertEquals("Deutscher Verifizierer", result.display?.name)
        assertEquals("de", result.display?.locale)
        assertEquals("https://verifier.example/default.png", result.display?.logoUri)
        assertEquals("https://verifier.example/de", result.clientUri)
        assertEquals("https://verifier.example/de/privacy", result.policyUri)
        assertEquals("https://verifier.example/de/terms", result.termsOfServiceUri)
    }

    @Test
    fun responseEncryptionMapsToTypedMobileStates() {
        assertEquals(
            PresentationResponseEncryption.NotRequired,
            null.toPresentationResponseEncryption(),
        )
        assertEquals(
            PresentationResponseEncryption.Required(
                keyManagementAlgorithm = "ECDH-ES",
                contentEncryptionAlgorithm = "A256GCM",
                verifierKeyId = "verifier-key-1",
                verifierKeyThumbprint = "thumbprint-1",
            ),
            ResponseEncryption.Metadata(
                keyManagementAlgorithm = "ECDH-ES",
                contentEncryptionAlgorithm = "A256GCM",
                verifierKeyId = "verifier-key-1",
                verifierKeyThumbprint = "thumbprint-1",
            ).toPresentationResponseEncryption(),
        )
    }
}
