@file:OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package id.walt.policies2.vc.policies.status

import id.walt.credentials.status.CredentialStatusLimits
import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.MdocsCredential
import id.walt.policies2.vc.policies.AuthenticatedStatusRejection.Mechanism
import id.walt.policies2.vc.policies.status.validator.MsoIdentifierListValidator
import id.walt.policies2.vc.policies.status.bit.BitValueReaderFactory
import id.walt.policies2.vc.policies.status.content.CwtParser
import id.walt.policies2.vc.policies.status.content.JsonElementParser
import id.walt.policies2.vc.policies.status.content.JwtParser
import id.walt.policies2.vc.policies.status.entry.IETFEntryExtractor
import id.walt.policies2.vc.policies.status.entry.MDocEntryExtractor
import id.walt.policies2.vc.policies.status.entry.W3CEntryExtractor
import id.walt.policies2.vc.policies.status.expansion.TokenStatusListExpansionAlgorithm
import id.walt.policies2.vc.policies.status.expansion.W3cStatusListExpansionAlgorithmFactory
import id.walt.policies2.vc.policies.status.model.*
import id.walt.policies2.vc.policies.status.reader.IETFCwtStatusValueReader
import id.walt.policies2.vc.policies.status.reader.IETFJwtStatusValueReader
import id.walt.policies2.vc.policies.status.reader.W3CStatusValueReader
import id.walt.policies2.vc.policies.status.reader.format.CwtFormatMatcher
import id.walt.policies2.vc.policies.status.reader.format.JwtFormatMatcher
import id.walt.policies2.vc.policies.status.signature.StatusListSignatureVerifier
import id.walt.policies2.vc.policies.status.signature.PidRevocationServiceAuthorizer
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import id.walt.policies2.vc.policies.status.validator.IETFStatusValidator
import id.walt.policies2.vc.policies.status.validator.W3CStatusValidator
import id.walt.webdatafetching.WebDataFetcher
import id.walt.webdatafetching.WebDataFetcherId
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.cbor.CborString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock
import kotlinx.serialization.serializer

object StatusPolicyImplementation {
    // Status list URLs come from the credential being verified, so they are attacker-controlled.
    // WebDataFetcher installs the private-network guard, a response size cap, and timeouts.
    private val httpClient = WebDataFetcher(WebDataFetcherId.STATUS_POLICY2).httpClient

    private val limits = CredentialStatusLimits()
    private val credentialFetcher = CredentialFetcher(httpClient, Clock.System::now, limits)

    private val statusList2021Purposes = setOf("revocation", "suspension")
    private val bitstringPurposes = statusList2021Purposes + setOf("refresh", "message")
    private val w3cEntryExtractor = W3CEntryExtractor()

    private val mdocEntryExtractor = MDocEntryExtractor()

    private val ietfEntryExtractor = IETFEntryExtractor(mdocExtractor = mdocEntryExtractor)

    private val w3cEntryContentParser =
        JsonElementParser(serializer<W3CEntry>())

    private val ietfEntryContentParser =
        JsonElementParser(serializer<IETFEntry>())

    private val jwtParser = JwtParser()

    private val cwtParser = CwtParser()

    private val jwtFormatMatcher = JwtFormatMatcher()

    private val cwtFormatMatcher = CwtFormatMatcher()

    private val w3cStatusReader = W3CStatusValueReader(jwtFormatMatcher, jwtParser)

    private val ietfJwtStatusReader = IETFJwtStatusValueReader(jwtFormatMatcher, jwtParser)

    private val ietfCwtStatusReader = IETFCwtStatusValueReader(cwtFormatMatcher, cwtParser)

    private val bitValueReaderFactory = BitValueReaderFactory()
    private val statusListSignatureVerifier = StatusListSignatureVerifier()

    private val base64UrlHandler = Base64UrlHandler()

    private val statusListExpansionAlgorithmFactory =
        W3cStatusListExpansionAlgorithmFactory(base64UrlHandler)

    private val w3cStatusValidator = W3CStatusValidator(
        credentialFetcher,
        w3cStatusReader,
        bitValueReaderFactory,
        statusListExpansionAlgorithmFactory,
        statusListSignatureVerifier,
    )

    private val tokenStatusListExpansionAlgorithm =
        TokenStatusListExpansionAlgorithm(base64UrlHandler)

    private val ietfStatusValidator = IETFStatusValidator(
        fetcher = credentialFetcher,
        bitValueReaderFactory = bitValueReaderFactory,
        expansionAlgorithm = tokenStatusListExpansionAlgorithm,
        ietfJwtStatusReader,
        ietfCwtStatusReader,
        signatureVerifier = statusListSignatureVerifier,
    )

    suspend fun verifyWithAttributes(
        data: DigitalCredential,
        attributes: StatusPolicyArgument,
        signerAuthorizer: StatusListSignerAuthorizer? = null,
    ): Result<JsonElement> = verifyWithAttributes(data, attributes, signerAuthorizer, signerAuthorizer)

    internal suspend fun verifyWithAttributes(
        data: DigitalCredential,
        attributes: StatusPolicyArgument,
        ietfSignerAuthorizer: StatusListSignerAuthorizer?,
        w3cSignerAuthorizer: StatusListSignerAuthorizer?,
    ): Result<JsonElement> = verifyWithRevocationReport(data, attributes, ietfSignerAuthorizer, w3cSignerAuthorizer) {}

    internal suspend fun verifyWithRevocationReport(
        data: DigitalCredential,
        attributes: StatusPolicyArgument,
        ietfSignerAuthorizer: StatusListSignerAuthorizer?,
        w3cSignerAuthorizer: StatusListSignerAuthorizer?,
        onRejected: (Mechanism) -> Unit,
    ): Result<JsonElement> {
        val signerAuthorizer = when (attributes) {
            is IETFStatusPolicyAttribute, is AutoStatusPolicyAttribute -> ietfSignerAuthorizer
            is W3CStatusPolicyAttribute, is W3CStatusPolicyListArguments -> w3cSignerAuthorizer
        }
        try {
            if (data is MdocsCredential && attributes is IETFStatusPolicyAttribute) {
                mdocEntryExtractor.extractIdentifierList(data)?.let { entry ->
                    val status = requireNotNull(data.documentMso.status)
                    if (status.type != null || status.purpose != null || status.index != null || status.uri != null) {
                        return Result.failure(IllegalArgumentException("Unsupported ETSI mdoc status profile alongside identifier_list"))
                    }
                    val result = MsoIdentifierListValidator(credentialFetcher, statusListSignatureVerifier)
                        .validateAndReportRevocation(entry, attributes, data, signerAuthorizer) { onRejected(Mechanism.IDENTIFIER_LIST) }
                    if (result.isFailure) return Result.failure(requireNotNull(result.exceptionOrNull()))
                    if (data.documentMso.status?.statusList == null) return Result.success(JsonObject(emptyMap()))
                }
            }
            when (attributes) {
                is AutoStatusPolicyAttribute -> return runStatusCheck {
                    val available = verifyAutomatically(data, attributes, signerAuthorizer, w3cSignerAuthorizer, onRejected)
                    require(available || signerAuthorizer !is PidRevocationServiceAuthorizer) {
                        "The PID status policy requires a status-list reference"
                    }
                    available
                }
                    .map { available -> JsonObject(mapOf("policy_available" to JsonPrimitive(available))) }
                is IETFStatusPolicyAttribute -> ietfEntryExtractor.extract(data)?.let {
                    return processIETF(it, attributes, data, signerAuthorizer, onRejected).map { JsonObject(emptyMap()) }
                }
                is W3CStatusPolicyAttribute -> return verifyW3C(data, signerAuthorizer) { entries ->
                    matchW3C(entries, listOf(attributes))
                }
                is W3CStatusPolicyListArguments -> return verifyW3C(data, signerAuthorizer) { entries ->
                    matchW3C(entries, attributes.list)
                }
            }
        } catch (error: IllegalArgumentException) {
            return Result.failure(error)
        }
        return unavailable(signerAuthorizer)
    }

    private fun unavailable(signerAuthorizer: StatusListSignerAuthorizer?): Result<JsonElement> =
        if (signerAuthorizer is PidRevocationServiceAuthorizer) {
            Result.failure(IllegalArgumentException("The PID status policy requires a status-list reference"))
        } else {
            Result.success(JsonObject(mapOf("policy_available" to JsonPrimitive(false))))
        }

    internal suspend fun verifyRevocation(
        credential: DigitalCredential,
        signerAuthorizer: StatusListSignerAuthorizer?,
    ): Result<JsonElement> = verifyW3C(credential, signerAuthorizer) { entries ->
        entries.forPurpose("revocation").map { entry ->
            entry to W3CStatusPolicyAttribute(purpose = "revocation", type = entry.detectedListType())
        }
    }

    private suspend fun verifyW3C(
        credential: DigitalCredential,
        signerAuthorizer: StatusListSignerAuthorizer?,
        select: (List<W3CEntry>) -> List<Pair<W3CEntry, W3CStatusPolicyAttribute>>,
    ): Result<JsonElement> = runStatusCheck {
        val status = w3cEntryExtractor.extract(credential)
            ?: return@runStatusCheck unavailable(signerAuthorizer).getOrThrow()
        val entries = parseW3CEntries(status, limits.maxReferencesPerCredential)
        val checks = select(entries)
        require(checks.isNotEmpty()) { "No W3C status checks configured" }
        for ((entry, attribute) in checks) {
            w3cStatusValidator.validate(entry, attribute, credential, signerAuthorizer).getOrThrow()
        }
        JsonObject(emptyMap())
    }

    private fun parseW3CEntries(status: JsonElement, limit: Int): List<W3CEntry> {
        val entries = if (status is JsonArray) status else listOf(status)
        require(entries.isNotEmpty()) { "credentialStatus must not be empty" }
        require(entries.size <= limit) { "Too many status references in one credential" }
        return entries.map { entry ->
            require(entry is JsonObject) { "Each credentialStatus entry must be an object" }
            w3cEntryContentParser.parse(entry.forStatusCheck())
        }
    }

    private fun JsonObject.forStatusCheck(): JsonObject {
        val references = this["statusReference"] as? JsonArray ?: return this
        if (this["type"] != JsonPrimitive(Values.BITSTRING_STATUS_LIST_ENTRY)) return this
        require(references.isNotEmpty() && references.all { it is JsonPrimitive && it.isString && it.content.isNotBlank() }) {
            "statusReference must contain URL strings"
        }
        // Informational links are never fetched. Keep the released scalar W3CEntry model.
        return JsonObject(this - "statusReference")
    }

    // Only the published Verifier2 policy arguments have aliases. Issuer purposes are exact identifiers.
    private fun W3CStatusPolicyAttribute.configuredPurpose(): String = when (purpose) {
        "Revocation" -> "revocation"
        "Suspension" -> "suspension"
        else -> purpose
    }

    private fun List<W3CEntry>.forPurpose(purpose: String): List<W3CEntry> =
        filter { it.purpose == purpose }.also {
            require(it.isNotEmpty()) { "No credentialStatus entry for purpose $purpose" }
        }

    private fun matchW3C(
        entries: List<W3CEntry>,
        attributes: List<W3CStatusPolicyAttribute>,
    ): List<Pair<W3CEntry, W3CStatusPolicyAttribute>> =
        attributes.groupBy { it.configuredPurpose() }.flatMap { (purpose, rules) ->
            val matches = entries.forPurpose(purpose)
            // Repeated rules for one purpose previously paired with entries in declaration order.
            require(rules.size == 1 || rules.size == matches.size) {
                "Expected one rule or one per credentialStatus entry for purpose $purpose"
            }
            matches.mapIndexed { index, entry ->
                val rule = rules.singleOrNull() ?: rules[index]
                val type = if (entry.type == Values.REVOCATION_LIST_2020_ENTRY) Values.REVOCATION_LIST_2020
                    else entry.detectedListType()
                require(type.equals(rule.type, ignoreCase = true)) { "Type validation failed: expected ${rule.type}" }
                entry to rule
            }
        }

    private fun W3CEntry.detectedListType(): String = when (type) {
        Values.BITSTRING_STATUS_LIST_ENTRY -> Values.BITSTRING_STATUS_LIST
        Values.STATUS_LIST_2021_ENTRY -> Values.STATUS_LIST_2021
        else -> throw IllegalArgumentException("Unsupported credential status type")
    }

    private suspend fun processIETF(
        data: JsonElement,
        attribute: IETFStatusPolicyAttribute,
        credential: DigitalCredential,
        signerAuthorizer: StatusListSignerAuthorizer?,
        onRejected: (Mechanism) -> Unit,
    ): Result<Unit> = runStatusCheck {
        val statusEntry = ietfEntryContentParser.parse(data)
        ietfStatusValidator.validateAndReportRevocation(statusEntry, attribute, credential, signerAuthorizer) {
            onRejected(Mechanism.STATUS_LIST)
        }.getOrThrow()
    }

    private suspend fun verifyAutomatically(
        credential: DigitalCredential,
        args: AutoStatusPolicyAttribute,
        signerAuthorizer: StatusListSignerAuthorizer?,
        w3cSignerAuthorizer: StatusListSignerAuthorizer?,
        onRejected: (Mechanism) -> Unit,
    ): Boolean {
        if (credential is MdocsCredential) {
            val mso = credential.document.issuerSigned.decodeMobileSecurityObjectCbor()
            val declared = mso[CborString("status")] ?: return false
            require(declared is CborMap) { "MSO status must be a CBOR map" }
            val mechanisms = declared.keys.map { key ->
                require(key is CborString) { "MSO status mechanism must be a text label" }
                key.value
            }.toSet()
            require(mechanisms.isNotEmpty() && mechanisms.all { it == "status_list" || it == "identifier_list" }) {
                "Unsupported credential status mechanisms: ${mechanisms - setOf("status_list", "identifier_list")}"
            }
            verifyWithRevocationReport(
                credential, IETFStatusPolicyAttribute(args.value, args.values), signerAuthorizer, w3cSignerAuthorizer, onRejected,
            ).getOrThrow()
            return true
        }
        val ietf = ietfEntryExtractor.extract(credential)
        require(ietf != null || signerAuthorizer !is PidRevocationServiceAuthorizer) {
            "The PID status policy requires a status-list reference"
        }
        val w3c = w3cEntryExtractor.extract(credential)
        val remaining = limits.maxReferencesPerCredential - (if (ietf == null) 0 else 1)
        val entries = w3c?.let { parseW3CEntries(it, remaining) }
        ietf?.let {
            val declarations = it as? JsonObject
            val mechanisms = declarations?.keys.orEmpty()
            require(mechanisms == setOf("status_list")) {
                "Unsupported credential status mechanisms: ${mechanisms - "status_list"}"
            }
            processIETF(it, IETFStatusPolicyAttribute(args.value, args.values), credential, signerAuthorizer, onRejected).getOrThrow()
        }
        for (parsed in entries.orEmpty()) {
            val type = parsed.detectedListType()
            val purposes = if (type == Values.BITSTRING_STATUS_LIST) bitstringPurposes else statusList2021Purposes
            require(parsed.purpose in purposes) {
                "Unsupported credential status purpose: ${parsed.purpose}"
            }
            w3cStatusValidator.validate(parsed,
                W3CStatusPolicyAttribute(args.value, args.values, parsed.purpose, type),
                credential, w3cSignerAuthorizer).getOrThrow()
        }
        return ietf != null || w3c != null
    }
}
