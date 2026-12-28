package id.walt.trust.parser

import id.walt.trust.model.TrustStatus
import id.walt.trust.model.TrustedEntityType
import id.walt.trust.parser.LoteFixtures.normativeJson
import id.walt.trust.parser.LoteFixtures.normativeXml
import id.walt.trust.parser.lote.LoteJsonParser
import id.walt.trust.parser.lote.LoteXmlParseConfig
import id.walt.trust.parser.lote.LoteXmlParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class EtsiLoteConformanceTest {

    @Test
    fun `registration and access certificate providers have distinct roles`() {
        for ((list, expected) in mapOf(
            "EUWRPRCProvidersList" to TrustedEntityType.REGISTRATION_CERTIFICATE_PROVIDER,
            "EUWRPACProvidersList" to TrustedEntityType.ACCESS_CERTIFICATE_PROVIDER,
        )) {
            val source = normativeJson().replace("EUWalletProvidersList", list)
            assertEquals(expected, LoteJsonParser.parse(source, list).entities.single().entityType)
            val xml = normativeXml().replace("EUWalletProvidersList", list)
            assertEquals(expected, LoteXmlParser.parse(xml, "$list-xml",
                config = LoteXmlParseConfig(validateSignature = false, requireSignature = false)).entities.single().entityType)
        }
    }

    @Test
    fun `Annex G registrars use approval by listing in JSON and XML`() {
        val approach = "http://uri.etsi.org/19602/WRPRCrovidersList/StatusDetn/EU"
        val json = normativeJson().replace("EUWalletProvidersList", "EUWRPRCProvidersList")
            .replace("WalletSolution/Issuance", "WRPRC/Issuance")
            .replace("\"SchemeTerritory\": \"AT\",", "\"SchemeTerritory\": \"AT\", \"StatusDeterminationApproach\": \"$approach\",")
            .replace("\"ServiceStatus\": \"http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted\",", "")
            .replace("\"StatusStartingTime\": \"2026-07-21T00:00:00Z\"", "")
            .replace("\"ServiceTypeIdentifier\": \"http://uri.etsi.org/19602/SvcType/WRPRC/Issuance\",",
                "\"ServiceTypeIdentifier\": \"http://uri.etsi.org/19602/SvcType/WRPRC/Issuance\"")
        val xml = normativeXml().replace("EUWalletProvidersList", "EUWRPRCProvidersList")
            .replace("WalletSolution/Issuance", "WRPRC/Issuance")
            .replace("https://example.org/status", approach)
            .replace("<ServiceStatus>http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted</ServiceStatus>", "")
            .replace("<StatusStartingTime>2026-07-21T00:00:00Z</StatusStartingTime>", "")
        for ((jsonSource, xmlSource, expected) in listOf(
            Triple(json, xml, TrustStatus.GRANTED),
            Triple(json.replace("WRPRCrovidersList/StatusDetn/EU", "other"), xml.replace("WRPRCrovidersList/StatusDetn/EU", "other"), TrustStatus.UNKNOWN),
            Triple(json.replace("EUWRPRCProvidersList", "EUWRPACProvidersList"), xml.replace("EUWRPRCProvidersList", "EUWRPACProvidersList"), TrustStatus.UNKNOWN),
        )) {
            assertEquals(expected, LoteJsonParser.parse(jsonSource, "registrars").services.single().status)
            assertEquals(expected, LoteXmlParser.parse(xmlSource, "registrars-xml",
                config = LoteXmlParseConfig(validateSignature = false, requireSignature = false)).services.single().status)
        }
        for ((period, expected) in listOf(0 to TrustStatus.GRANTED, 1 to TrustStatus.UNKNOWN)) {
            assertEquals(expected, LoteJsonParser.parse(json.replace("\"LoTESequenceNumber\": 1,",
                "\"LoTESequenceNumber\": 1, \"HistoricalInformationPeriod\": $period,"), "history").services.single().status)
            assertEquals(expected, LoteXmlParser.parse(xml.replace("</SchemeTerritory>",
                "</SchemeTerritory><HistoricalInformationPeriod>$period</HistoricalInformationPeriod>"), "history-xml",
                config = LoteXmlParseConfig(validateSignature = false, requireSignature = false)).services.single().status)
        }
    }

    @Test
    fun `accepts normative TS 119 602 JSON and normalizes identities`() {
        val parsed = LoteJsonParser.parse(normativeJson(), "normative-json")

        assertEquals("ETSI_TS_119_602_V1_1_1_JSON", parsed.source.metadata["syntax"])
        assertEquals(TrustedEntityType.WALLET_PROVIDER, parsed.entities.single().entityType)
        assertEquals("Example wallet provider", parsed.entities.single().legalName)
        assertEquals("CN=Wallet Provider,O=Example,C=AT", parsed.identities.single().subjectDn)
    }

    @Test
    fun `rejects JSON properties forbidden by the normative schema`() {
        val invalid = normativeJson().replace(
            "\"LoTEVersionIdentifier\": 1,",
            "\"LoTEVersionIdentifier\": 1, \"notInTheStandard\": true,"
        )

        val failure = assertFailsWith<IllegalArgumentException> {
            LoteJsonParser.parse(invalid, "invalid-json")
        }
        assertTrue(failure.message.orEmpty().contains("validation failed"))
    }

    @Test
    fun `accepts normative TS 119 602 XML after XSD validation`() {
        val parsed = LoteXmlParser.parse(
            normativeXml(), "normative-xml",
            config = LoteXmlParseConfig(validateSignature = false, requireSignature = false)
        )

        assertEquals("ETSI_TS_119_602_V1_1_1_XML", parsed.source.metadata["syntax"])
        assertEquals(TrustedEntityType.WALLET_PROVIDER, parsed.entities.single().entityType)
        assertEquals("CN=Wallet Provider,O=Example,C=AT", parsed.identities.single().subjectDn)
    }

    @Test
    fun `rejects XML that violates the normative XSD`() {
        val invalid = normativeXml().replace("<LoTESequenceNumber>1</LoTESequenceNumber>", "")
        val failure = assertFailsWith<IllegalArgumentException> {
            LoteXmlParser.parse(
                invalid, "invalid-xml",
                config = LoteXmlParseConfig(validateSignature = false, requireSignature = false)
            )
        }
        assertTrue(failure.message.orEmpty().contains("validation failed"))
    }
}

internal object LoteFixtures {
    fun normativeJson(): String = """
        {
          "LoTE": {
            "ListAndSchemeInformation": {
              "LoTEVersionIdentifier": 1,
              "LoTESequenceNumber": 1,
              "LoTEType": "http://uri.etsi.org/19602/LoTEType/EUWalletProvidersList",
              "SchemeOperatorName": [{"lang":"en","value":"Example operator"}],
              "SchemeTerritory": "AT",
              "ListIssueDateTime": "2026-07-21T00:00:00Z",
              "NextUpdate": "2026-08-21T00:00:00Z"
            },
            "TrustedEntitiesList": [{
              "TrustedEntityInformation": {
                "TEName": [{"lang":"en","value":"Example wallet provider"}],
                "TEAddress": {
                  "TEPostalAddress": [{
                    "lang":"en", "StreetAddress":"Example street 1",
                    "Locality":"Vienna", "Country":"AT"
                  }],
                  "TEElectronicAddress": [{"lang":"en","uriValue":"https://example.org"}]
                },
                "TEInformationURI": [{
                  "lang":"en",
                  "uriValue":"https://example.org/ListOfTrustedEntities/WalletProvider/AT"
                }]
              },
              "TrustedEntityServices": [{
                "ServiceInformation": {
                  "ServiceName": [{"lang":"en","value":"Wallet solution"}],
                  "ServiceDigitalIdentity": {
                    "X509SubjectNames": ["CN=Wallet Provider,O=Example,C=AT"]
                  },
                  "ServiceTypeIdentifier": "http://uri.etsi.org/19602/SvcType/WalletSolution/Issuance",
                  "ServiceStatus": "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted",
                  "StatusStartingTime": "2026-07-21T00:00:00Z"
                }
              }]
            }]
          }
        }
    """.trimIndent()

    fun normativeXml(): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <ListOfTrustedEntities xmlns="http://uri.etsi.org/019602/v1#"
          xmlns:ds="http://www.w3.org/2000/09/xmldsig#" LOTETag="urn:example:lote">
          <ListAndSchemeInformation>
            <LoTEVersionIdentifier>1</LoTEVersionIdentifier>
            <LoTESequenceNumber>1</LoTESequenceNumber>
            <LoTEType>http://uri.etsi.org/19602/LoTEType/EUWalletProvidersList</LoTEType>
            <SchemeOperatorName><Name xml:lang="en">Example operator</Name></SchemeOperatorName>
            <SchemeOperatorAddress>
              <PostalAddresses><PostalAddress xml:lang="en">
                <StreetAddress>Example street 1</StreetAddress><Locality>Vienna</Locality>
                <CountryName>AT</CountryName>
              </PostalAddress></PostalAddresses>
              <ElectronicAddress><URI xml:lang="en">https://example.org</URI></ElectronicAddress>
            </SchemeOperatorAddress>
            <SchemeName><Name xml:lang="en">Example wallet providers</Name></SchemeName>
            <SchemeInformationURI><URI xml:lang="en">https://example.org/scheme</URI></SchemeInformationURI>
            <StatusDeterminationApproach>https://example.org/status</StatusDeterminationApproach>
            <SchemeTerritory>AT</SchemeTerritory>
            <ListIssueDateTime>2026-07-21T00:00:00Z</ListIssueDateTime>
            <NextUpdate><dateTime>2026-08-21T00:00:00Z</dateTime></NextUpdate>
          </ListAndSchemeInformation>
          <TrustedEntitiesList>
            <TrustedEntity>
              <TrustedEntityInformation>
                <TEName><Name xml:lang="en">Example wallet provider</Name></TEName>
                <TEAddress>
                  <PostalAddresses><PostalAddress xml:lang="en">
                    <StreetAddress>Example street 1</StreetAddress><Locality>Vienna</Locality>
                    <CountryName>AT</CountryName>
                  </PostalAddress></PostalAddresses>
                  <ElectronicAddress><URI xml:lang="en">https://example.org</URI></ElectronicAddress>
                </TEAddress>
                <TEInformationURI><URI xml:lang="en">https://example.org/ListOfTrustedEntities/WalletProvider/AT</URI></TEInformationURI>
              </TrustedEntityInformation>
              <TrustedEntityServices>
                <TrustedEntityService><ServiceInformation>
                  <ServiceTypeIdentifier>http://uri.etsi.org/19602/SvcType/WalletSolution/Issuance</ServiceTypeIdentifier>
                  <ServiceName><Name xml:lang="en">Wallet solution</Name></ServiceName>
                  <ServiceDigitalIdentity><DigitalId>
                    <X509SubjectName>CN=Wallet Provider,O=Example,C=AT</X509SubjectName>
                  </DigitalId></ServiceDigitalIdentity>
                  <ServiceStatus>http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted</ServiceStatus>
                  <StatusStartingTime>2026-07-21T00:00:00Z</StatusStartingTime>
                </ServiceInformation></TrustedEntityService>
              </TrustedEntityServices>
            </TrustedEntity>
          </TrustedEntitiesList>
        </ListOfTrustedEntities>
    """.trimIndent()
}
