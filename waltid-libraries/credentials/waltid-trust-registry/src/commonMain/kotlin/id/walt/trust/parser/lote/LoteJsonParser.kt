package id.walt.trust.parser.lote

import id.walt.trust.model.*
import id.walt.trust.utils.HashUtils.computeCertificateSha256
import id.walt.trust.utils.HashUtils.computeJwkSha256Thumbprint
import id.walt.trust.utils.HashUtils.normalizeCertificateDerBase64
import id.walt.trust.utils.HashUtils.sha256Hex
import io.github.optimumcode.json.schema.JsonSchema
import io.github.optimumcode.json.schema.ValidationError
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.time.Instant

/**
 * Parses the normative scheme-explicit JSON binding from ETSI TS 119 602
 * V1.1.1, Annex A.1.
 *
 * Input is validated against the ETSI-published JSON Schema before any data is normalized.
 */
object LoteJsonParser {

    internal const val PID_PROVIDER_ENTRY = "PID_PROVIDER_ENTRY"
    private const val PID_LIST = "http://uri.etsi.org/19602/LoTEType/EUPIDProvidersList"
    private const val PID_APPROACH = "http://uri.etsi.org/19602/PIDProvidersList/StatusDetn/EU"
    private const val PID_PROVIDER_URI = "http://uri.etsi.org/19602/ListOfTrustedEntities/PIDProvider/"
    private const val PID_SERVICE_URI = "http://uri.etsi.org/19602/SvcType/PID/"
    internal const val WALLET_PROVIDER_ENTRY = TrustEvidence.WALLET_PROVIDER_ENTRY
    private const val WALLET_LIST = "http://uri.etsi.org/19602/LoTEType/EUWalletProvidersList"
    private const val WALLET_APPROACH = "http://uri.etsi.org/19602/WalletProvidersList/StatusDetn/EU"
    private val json = Json
    private val schema by lazy { JsonSchema.fromJsonElement(EtsiLoteJsonSchema.schema) }

    fun isNormative(json: String): Boolean = runCatching {
        Json.parseToJsonElement(json).jsonObject.containsKey("LoTE")
    }.getOrDefault(false)

    fun parse(
        json: String,
        sourceId: String,
        sourceUrl: String? = null,
        assurance: SourceAssurance = SourceAssurance(
            signatureStatus = SignatureStatus.NOT_PRESENT,
            signerTrust = SignerTrust.NOT_APPLICABLE,
            authenticityState = AuthenticityState.UNVERIFIED,
            details = "Unsigned ETSI TS 119 602 JSON"
        ),
        validationMetadata: Map<String, String> = emptyMap()
    ): ParsedLoteSource {
        val document = Json.parseToJsonElement(json)
        val errors = mutableListOf<ValidationError>()
        require(schema.validate(document, errors::add)) {
            errors.joinToString(
                prefix = "ETSI TS 119 602 JSON Schema validation failed: ",
                separator = "; ",
                limit = 10
            ) { it.toString() }
        }

        val lote = document.jsonObject.requiredObject("LoTE")
        val scheme = lote.requiredObject("ListAndSchemeInformation")
        val loteType = scheme.string("LoTEType")
        val territory = scheme.string("SchemeTerritory")
        val displayName = scheme.multiLangValue("SchemeName")
            ?: scheme.multiLangValue("SchemeOperatorName")
            ?: sourceId

        val source = TrustSource(
            sourceId = sourceId,
            sourceFamily = SourceFamily.LOTE,
            format = TrustListFormat.ETSI_TS_119_602_JSON,
            displayName = displayName,
            sourceUrl = sourceUrl,
            territory = territory,
            issueDate = scheme.string("ListIssueDateTime")?.parseInstant(),
            nextUpdate = scheme.string("NextUpdate")?.parseInstant(),
            sequenceNumber = scheme.primitive("LoTESequenceNumber")?.content,
            assurance = assurance,
            freshnessState = FreshnessState.UNKNOWN,
            metadata = buildMap {
                put("syntax", "ETSI_TS_119_602_V1_1_1_JSON")
                put("schemaCommit", EtsiLoteJsonSchema.SOURCE_COMMIT)
                scheme.primitive("LoTEVersionIdentifier")?.content?.let { put("loteVersionIdentifier", it) }
                loteType?.let { put("loteType", it) }
                putAll(validationMetadata)
            }
        )

        val entities = mutableListOf<TrustedEntity>()
        val services = mutableListOf<TrustedService>()
        val identities = mutableListOf<ServiceIdentity>()
        val rawEntities = lote.array("TrustedEntitiesList") ?: JsonArray(emptyList())

        val isPidList = loteType == PID_LIST
        val annexDPidList = isPidList && scheme.string("StatusDeterminationApproach") == PID_APPROACH
        // Annex E names wallet providers the same way, and its information URI identifies only a country.
        val historyPeriod = scheme.primitive("HistoricalInformationPeriod")?.content
        val annexEWalletList = loteType == WALLET_LIST && scheme.string("StatusDeterminationApproach") == WALLET_APPROACH &&
            (historyPeriod == null || historyPeriod.toLongOrNull() == 0L)
        val listKind = when {
            isPidList -> "pid"
            annexEWalletList -> "wallet"
            else -> null
        }
        // Older lists can use this LoTE type for custom services with their own provider URIs.
        val uniqueLegacyUris = if (isPidList && !annexDPidList) rawEntities.mapNotNull { entity ->
            preferredEntityUri(entity.jsonObject.requiredObject("TrustedEntityInformation").multiLangUris("TEInformationURI"))
        }.groupingBy { it }.eachCount().filterValues { it == 1 }.keys else emptySet()
        val providerIds = mutableSetOf<String>()
        val registrarIds = mutableSetOf<String>()
        val approvalByListing = approvalByListing(loteType, scheme.string("StatusDeterminationApproach"), historyPeriod)

        rawEntities.forEachIndexed { entityIndex, entityElement ->
            val entityObject = entityElement.jsonObject
            val info = entityObject.requiredObject("TrustedEntityInformation")
            val informationUris = info.multiLangUris("TEInformationURI")
            val entityUri = preferredEntityUri(informationUris)
            val rawServices = entityObject.array("TrustedEntityServices") ?: JsonArray(emptyList())
            // Bind issuance and revocation evidence to the same version of the provider entry.
            val providerEntry = if (listKind != null) {
                val digest = sha256Hex(entityObject.sortedObjectKeys().toString().encodeToByteArray())
                "$sourceId::$listKind-entry-$digest"
            } else null
            val legacyProviderUri = entityUri?.takeIf { uri ->
                uri in uniqueLegacyUris && informationUris.none { it.startsWith(PID_PROVIDER_URI) } &&
                    rawServices.none { service ->
                        val type = service.jsonObject.requiredObject("ServiceInformation").string("ServiceTypeIdentifier")
                        type?.startsWith(PID_SERVICE_URI) == true
                    }
            }
            val entityId = if (mapLoteEntityType(loteType) == TrustedEntityType.REGISTRATION_CERTIFICATE_PROVIDER) {
                registrarEntityId(sourceId, info.array("TETradeName").orEmpty().mapNotNull { it.jsonObject.string("value") },
                    entityObject.sortedObjectKeys().toString()).also {
                    require(registrarIds.add(it)) { "Duplicate registrar identifier in the source" }
                }
            } else if (providerEntry != null && legacyProviderUri == null) {
                // Annex D Table D.2 and Annex E Table E.2 put the official registration identifier in TETradeName when available.
                // A country information URI can be shared even when only one provider is currently listed.
                val registration = providerRegistrationId(info.array("TETradeName").orEmpty()
                    .mapNotNull { it.jsonObject.string("value") })
                val id = registration?.let { "$sourceId::$listKind-registered-${sha256Hex(it.encodeToByteArray())}" } ?: providerEntry
                require(providerIds.add(id)) { "Duplicate $listKind provider identifier in the source" }
                id
            } else {
                entityUri ?: "$sourceId::entity-$entityIndex"
            }
            val legalName = info.multiLangValue("TEName") ?: entityId
            val country = info.objectOrNull("TEAddress")
                ?.array("TEPostalAddress")
                ?.firstOrNull()
                ?.jsonObject
                ?.string("Country")

            entities += TrustedEntity(
                entityId = entityId,
                sourceId = sourceId,
                entityType = mapLoteEntityType(loteType),
                legalName = legalName,
                tradeName = info.multiLangValue("TETradeName"),
                country = country,
                metadata = buildMap {
                    put("entityIndex", entityIndex.toString())
                    if (informationUris.isNotEmpty()) put("informationUris", informationUris.joinToString(" "))
                }
            )

            rawServices.forEachIndexed { serviceIndex, serviceElement ->
                val serviceInfo = serviceElement.jsonObject.requiredObject("ServiceInformation")
                val serviceId = "$entityId::service-$serviceIndex"
                val serviceType = serviceInfo.string("ServiceTypeIdentifier") ?: "urn:etsi:ts:119602:service:unspecified"
                val rawStatus = serviceInfo.string("ServiceStatus")
                val walletRole = annexEWalletList &&
                    (serviceType == TrustEvidence.WALLET_ISSUANCE || serviceType == TrustEvidence.WALLET_REVOCATION)

                services += TrustedService(
                    serviceId = serviceId,
                    sourceId = sourceId,
                    entityId = entityId,
                    serviceType = serviceType,
                    status = loteServiceStatus(rawStatus, approvalByListing || walletRole),
                    statusStart = serviceInfo.string("StatusStartingTime")?.parseInstant(),
                    metadata = buildMap {
                        serviceInfo.multiLangValue("ServiceName")?.let { put("serviceName", it) }
                        rawStatus?.let { put("rawStatusUri", it) }
                    }
                )

                val digitalIdentity = serviceInfo.requiredObject("ServiceDigitalIdentity")
                val entryMetadata = buildMap {
                    if (providerEntry != null && isPidList) put(PID_PROVIDER_ENTRY, providerEntry)
                    if (providerEntry != null && walletRole) {
                        put(WALLET_PROVIDER_ENTRY, providerEntry)
                        serviceInfo.walletSolution()?.let { put(TrustEvidence.WALLET_SOLUTION, it) }
                    }
                }
                identities += parseIdentities(digitalIdentity, sourceId, entityId, serviceId, entryMetadata)
            }
        }

        return ParsedLoteSource(source, entities, services, identities)
    }

    private fun parseIdentities(
        digitalIdentity: JsonObject,
        sourceId: String,
        entityId: String,
        serviceId: String,
        entryMetadata: Map<String, String>,
    ): List<ServiceIdentity> = buildList {
        var index = 0
        digitalIdentity.array("X509Certificates")?.forEach { value ->
            val encoded = value.jsonObject.requiredString("val")
            add(ServiceIdentity(
                identityId = "$serviceId::id-${index++}",
                sourceId = sourceId,
                entityId = entityId,
                serviceId = serviceId,
                certificateDerBase64 = normalizeCertificateDerBase64(encoded),
                certificateSha256Hex = computeCertificateSha256(encoded),
                metadata = buildMap {
                    value.jsonObject.string("encoding")?.let { put("encoding", it) }
                    putAll(entryMetadata)
                }
            ))
        }
        digitalIdentity.array("X509SubjectNames")?.forEach { value ->
            add(ServiceIdentity(
                identityId = "$serviceId::id-${index++}", sourceId = sourceId,
                entityId = entityId, serviceId = serviceId,
                subjectDn = value.jsonPrimitive.content
            ))
        }
        digitalIdentity.array("X509SKIs")?.forEach { value ->
            val ski = value.jsonPrimitive.content
            val skiHex = runCatching {
                Base64.decode(ski).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
            }.getOrElse { ski }
            add(ServiceIdentity(
                identityId = "$serviceId::id-${index++}", sourceId = sourceId,
                entityId = entityId, serviceId = serviceId,
                subjectKeyIdentifierHex = skiHex
            ))
        }
        digitalIdentity.array("PublicKeyValues")?.forEach { value ->
            add(ServiceIdentity(
                identityId = "$serviceId::id-${index++}", sourceId = sourceId,
                entityId = entityId, serviceId = serviceId,
                publicKeyJwkThumbprint = computeJwkSha256Thumbprint(value),
                metadata = mapOf("publicKeyJwk" to json.encodeToString(JsonElement.serializer(), value))
            ))
        }
        digitalIdentity.array("OtherIds")?.forEach { value ->
            add(ServiceIdentity(
                identityId = "$serviceId::id-${index++}", sourceId = sourceId,
                entityId = entityId, serviceId = serviceId,
                metadata = mapOf("otherId" to value.jsonPrimitive.content)
            ))
        }
    }

    private fun preferredEntityUri(uris: List<String>): String? =
        uris.firstOrNull { "/ListOfTrustedEntities/" in it } ?: uris.firstOrNull()

    private fun JsonElement.sortedObjectKeys(): JsonElement = when (this) {
        is JsonObject -> JsonObject(entries.sortedBy { it.key }.associate { (key, value) -> key to value.sortedObjectKeys() })
        is JsonArray -> JsonArray(map { it.sortedObjectKeys() })
        else -> this
    }

    private fun String.parseInstant(): Instant? = runCatching { Instant.parse(this) }.getOrNull()
    private fun JsonObject.primitive(name: String): JsonPrimitive? = get(name) as? JsonPrimitive
    private fun JsonObject.string(name: String): String? = primitive(name)?.contentOrNull
    private fun JsonObject.requiredString(name: String): String = requireNotNull(string(name)) { "Missing $name" }
    private fun JsonObject.objectOrNull(name: String): JsonObject? = get(name) as? JsonObject
    private fun JsonObject.requiredObject(name: String): JsonObject = requireNotNull(objectOrNull(name)) { "Missing $name" }
    private fun JsonObject.array(name: String): JsonArray? = get(name) as? JsonArray
    // Table E.3 binds the service to a named solution. Compare all translations, independent of array order.
    private fun JsonObject.walletSolution(): String? {
        val names = array("ServiceName") ?: return null
        if (names.isEmpty()) return null
        val byLanguage = mutableMapOf<String, String>()
        for (name in names) {
            val language = name.jsonObject.string("lang")?.lowercase() ?: return null
            val value = name.jsonObject.string("value")?.takeIf { it.isNotBlank() } ?: return null
            if (byLanguage.put(language, value) != null) return null
        }
        val canonical = JsonObject(byLanguage.mapValues { JsonPrimitive(it.value) }).sortedObjectKeys()
        return sha256Hex(canonical.toString().encodeToByteArray())
    }

    private fun JsonObject.multiLangValue(name: String): String? {
        val values = array(name)?.mapNotNull { it as? JsonObject } ?: return null
        return values.firstOrNull { it.string("lang") == "en" }?.string("value")
            ?: values.firstNotNullOfOrNull { it.string("value") }
    }
    private fun JsonObject.multiLangUris(name: String): List<String> =
        array(name)?.mapNotNull { (it as? JsonObject)?.string("uriValue") } ?: emptyList()
}

data class ParsedLoteSource(
    val source: TrustSource,
    val entities: List<TrustedEntity>,
    val services: List<TrustedService>,
    val identities: List<ServiceIdentity>
)
