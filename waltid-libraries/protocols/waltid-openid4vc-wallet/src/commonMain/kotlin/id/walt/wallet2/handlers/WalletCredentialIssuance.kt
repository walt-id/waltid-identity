package id.walt.wallet2.handlers

import id.walt.wallet2.issuance.receiptMetadata
import io.ktor.client.HttpClient
import id.walt.credentials.CredentialParser
import id.walt.credentials.IssuerCertificateChainException
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.formats.DigitalCredential
import id.walt.did.dids.DidService
import id.walt.openid4vci.CryptographicBindingMethod
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto.keys.DirectSerializedKey
import id.walt.crypto2.jose.selectJwsAlgorithm
import id.walt.crypto2.keys.KeyUsage
import id.walt.openid4vci.metadata.issuer.CredentialIssuerMetadata
import id.walt.openid4vci.requests.authorization.AuthorizationDetail
import id.walt.wallet2.data.*
import id.walt.wallet2.trust.IssuerNotTrustedException
import id.waltid.openid4vp.wallet.WalletPresentationFormatRegistry
import id.waltid.openid4vp.wallet.WalletPresentationFormatRegistry.SupportedFormat
import id.waltid.openid4vci.wallet.credential.CredentialIssuanceTarget
import id.waltid.openid4vci.wallet.credential.CredentialRequestBuilder
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * One requested instance. Storage-producing flows require [keyId] or the wallet's default key.
 * Inline [key] is only supported by isolated proof operations, even when it matches a stored key.
 * Key references are resolved by the wallet, never generated implicitly; copies require distinct public keys.
 *
 * @constructor Select an inline key or a wallet key ID. Omitting both uses the request default.
 */
@Serializable
data class CredentialHolderBinding(
    /** Wallet signing key ID. Omit to use the request or wallet default. */
    val keyId: String? = null,
    /** Optional holder DID. A DID proof requires a verification method matching the selected key. */
    val did: String? = null,
    /** Inline signing material for isolated operations. Stored holders must resolve to wallet keys. */
    val key: DirectSerializedKey? = null,
) {
    init {
        require(key == null || keyId == null) { "Specify an inline holder key or a holder key ID, not both" }
        require(keyId == null || keyId.isNotBlank()) { "Holder key ID must not be blank" }
        require(did == null || did.isNotBlank()) { "Holder DID must not be blank" }
    }
}

/**
 * One configuration/dataset request; holderBindings determines its requested instance count.
 *
 * @constructor Choose a configuration, optional dataset and at least one wallet-owned holder binding.
 */
@Serializable
data class WalletCredentialSelection(
    /** Issuer metadata key identifying the credential configuration. */
    val credentialConfigurationId: String,
    /** Specific granted dataset, or null to request every matching dataset in the token. */
    val credentialIdentifier: String? = null,
    /** One wallet key per requested copy. Multiple copies need distinct public keys and issuer batch support. */
    val holderBindings: List<CredentialHolderBinding> = listOf(CredentialHolderBinding()),
) {
    init {
        require(credentialConfigurationId.isNotBlank())
        require(credentialIdentifier == null || credentialIdentifier.isNotBlank())
        require(holderBindings.isNotEmpty()) { "At least one holder binding is required" }
        require(holderBindings.none { it.key != null }) { "Stored selections require wallet-owned holder keys" }
    }
}

internal data class ResolvedCredentialHolderBinding(
    val material: WalletKeyStoreEntry,
    val did: String?,
)

internal data class ResolvedWalletCredentialSelection(
    val selection: WalletCredentialSelection,
    val bindings: List<ResolvedCredentialHolderBinding>,
    val generatedForOffer: Boolean = false,
)

internal suspend fun Wallet.resolveCredentialSelections(
    selections: List<WalletCredentialSelection>?,
    offeredConfigurationIds: List<String>,
    metadata: CredentialIssuerMetadata,
    defaultKey: WalletKeyStoreEntry,
    defaultDid: String?,
): List<ResolvedWalletCredentialSelection> {
    val selected = selections ?: offeredConfigurationIds.map { WalletCredentialSelection(it) }
    require(selected.isNotEmpty()) { "At least one credential must be selected" }
    require(selected.map { it.credentialConfigurationId to it.credentialIdentifier }.distinct().size == selected.size) {
        "Select each configuration/dataset once; use holderBindings for multiple instances"
    }
    require(selected.groupBy { it.credentialConfigurationId }.values.none { group ->
        group.size > 1 && group.any { it.credentialIdentifier == null }
    }) { "Do not combine a whole configuration selection with its individual dataset identifiers" }
    return selected.map { selection ->
        require(selection.credentialConfigurationId in offeredConfigurationIds) { "Selected credential is not offered" }
        val configuration = requireNotNull(metadata.credentialConfigurationsSupported[selection.credentialConfigurationId])
        val bindings = resolveProofHolderBindings(selection.holderBindings, metadata, configuration, defaultKey, defaultDid)
            .also { it.requireStoredHolderKeys() }
        ResolvedWalletCredentialSelection(selection, bindings)
    }
}

/** Isolated proof holders may be inline; storing selections validate wallet ownership separately. */
internal suspend fun Wallet.resolveProofHolderBindings(
    holders: List<CredentialHolderBinding>,
    metadata: CredentialIssuerMetadata,
    configuration: CredentialConfiguration,
    defaultKey: WalletKeyStoreEntry,
    defaultDid: String?,
): List<ResolvedCredentialHolderBinding> {
    CredentialRequestBuilder.validateBatchSize(metadata, holders.size)
    require(holders.size == 1 || supportedJwtProofAlgorithms(configuration.proofTypesSupported, hasKeyAttestationProvider()) != null) {
        "Multiple instances require an advertised JWT proof type"
    }
    val bindings = holders.map { binding ->
        val material = binding.key?.key?.let { WalletKeyStoreEntry(it.getKeyId(), it, null) }
            ?: binding.keyId?.let { requireNotNull(resolveKeyMaterial(it, setOf(KeyUsage.SIGN))) { "Holder key '$it' is unavailable" } }
            ?: defaultKey
        require(configuration.proofTypesSupported?.get("jwt")?.keyAttestationsRequired == null || material.crypto2Key != null) {
            "Key attestation requires a Crypto2 holder key"
        }
        supportedJwtProofAlgorithms(configuration.proofTypesSupported, hasKeyAttestationProvider())?.let { algorithms ->
            if (material.crypto2Key != null) material.crypto2Key.selectJwsAlgorithm(algorithms)
            else require(requireNotNull(material.legacyKey).keyType.jwsAlg in algorithms) {
                "Issuer does not support the selected holder key's proof algorithm"
            }
        }
        ResolvedCredentialHolderBinding(material, resolveProofDid(
            binding.did ?: defaultDid.takeIf { material.keyId == defaultKey.keyId }, material, configuration))
    }
    bindings.requireDistinctHolderKeys()
    return bindings
}

/** Resolve isolated storage inputs before consuming a credential or deferred response. */
internal suspend fun Wallet.resolveStoredCredentialBindings(
    holders: List<CredentialHolderBinding>,
    keyId: String?,
    proofRequired: Boolean,
): List<ResolvedCredentialHolderBinding> {
    require(holders.isNotEmpty()) { "At least one holder binding is required" }
    require(holders.none { it.key != null }) {
        "Wallet storage requires holder keys selected by wallet key ID; inline holder keys are only supported by isolated proof operations"
    }
    val defaultKey = resolveKeyMaterial(keyId, setOf(KeyUsage.SIGN))
    require(keyId == null || defaultKey != null) { "Holder key '$keyId' is unavailable" }
    return holders.mapNotNull { binding ->
        val material = binding.keyId?.let {
            requireNotNull(resolveKeyMaterial(it, setOf(KeyUsage.SIGN))) { "Holder key '$it' is unavailable" }
        } ?: defaultKey
        if (material == null) {
            require(!proofRequired && holders.size == 1 && binding.did == null) { "Holder keys are unavailable" }
            null
        } else ResolvedCredentialHolderBinding(material, binding.did)
    }.also {
        it.requireStoredHolderKeys()
        it.requireDistinctHolderKeys()
    }
}

/** A storage-producing flow must reject process-local keys before consuming authorization. */
internal fun List<ResolvedCredentialHolderBinding>.requireStoredHolderKeys() {
    require(all { it.material.keyReference != null }) {
        "Wallet storage requires holder keys selected by wallet key ID; inline holder keys are only supported by isolated proof operations"
    }
}

/** Key aliases do not create distinct copies: compare public identities, not key IDs. */
internal suspend fun List<ResolvedCredentialHolderBinding>.requireDistinctHolderKeys() {
    if (size > 1) require(map { it.material.publicKeyThumbprint() }.distinct().size == size) {
        "Each credential copy requires a distinct holder key"
    }
}

internal data class ResolvedCredentialIssuanceTarget(
    val target: CredentialIssuanceTarget,
    val selection: ResolvedWalletCredentialSelection,
)

internal fun WalletCredentialSelection.includes(target: CredentialIssuanceTarget): Boolean =
    credentialConfigurationId == target.credentialConfigurationId &&
        (credentialIdentifier == null || credentialIdentifier == target.credentialIdentifier)

internal fun grantedCredentialSelections(
    metadata: CredentialIssuerMetadata,
    selections: List<ResolvedWalletCredentialSelection>,
    authorizationDetails: List<AuthorizationDetail>?,
    scope: String?,
): List<ResolvedCredentialIssuanceTarget> {
    val targets = CredentialRequestBuilder.resolveTargets(metadata,
        selections.map { it.selection.credentialConfigurationId }.distinct(), authorizationDetails, scope)
    return selections.flatMap { selected ->
        val matches = targets.filter(selected.selection::includes)
        require(selected.selection.credentialIdentifier == null || matches.isNotEmpty()) { "Selected credential identifier was not granted" }
        matches.map { ResolvedCredentialIssuanceTarget(it, selected) }
    }.also { require(it.isNotEmpty()) { "Token grants none of the selected credentials" } }
}

/**
 * Validate the entire response before the first write. With [Wallet.attachIssuanceTrust], every
 * credential's issuer must be trusted first, so one untrusted credential rejects the whole response.
 * Issuers may return fewer instances or reorder them. Match by cryptographic holder binding, not by array position, then persist each independently.
 * Only proof-bound requests impose one credential per supplied key; proofless response arrays
 * do not acquire a count limit or holder binding from the wallet's default key.
 */
internal suspend fun Wallet.prepareIssuedCredentials(
    rawCredentials: List<String>,
    bindings: List<ResolvedCredentialHolderBinding>,
    label: String?,
    metadata: JsonObject?,
    proofRequired: Boolean,
    holderBindingKnown: Boolean = true,
    expectedConfiguration: CredentialConfiguration? = null,
    typeMetadataHttpClient: HttpClient? = null,
    credentialIssuer: String? = null,
    issuanceSessionId: String? = null,
): List<StoredCredential> {
    require(rawCredentials.isNotEmpty()) { "Credential response contained no credentials" }
    require(!proofRequired || rawCredentials.size <= bindings.size) { "Issuer returned more credentials than requested" }
    require(bindings.isNotEmpty() || !proofRequired) { "Holder keys are required for proof-bound issuance" }
    val remaining = bindings.toMutableList()
    val pins = receiptTrust
    val trust = issuanceTrust()
    val parsedCredentials = rawCredentials.map { raw ->
        try {
            CredentialParser.detectAndParse(raw).second
        } catch (e: IssuerCertificateChainException) {
            // A signer the wallet cannot read cannot be verified, so with issuance trust it refuses the issuer.
            if (trust == null && pins == null) throw e
            throw IssuerNotTrustedException("Issuer signature could not be verified", cause = e)
        }
    }
    require(parsedCredentials.map { it.format }.distinct().size == 1) {
        "Credentials in one response must share the same format"
    }
    expectedConfiguration?.let { configuration ->
        parsedCredentials.forEach { it.requireRequestedConfiguration(configuration) }
    }
    // Check the whole response before fetching type metadata or saving any credential.
    // A pinned origin and a registry decision are independent requirements.
    if (pins != null) parsedCredentials.forEach { pins.verify(credentialIssuer, it) }
    if (trust != null) parsedCredentials.forEach { trust.requireTrustedIssuer(it) }
    val trustedMetadata = receiptMetadata(metadata, credentialIssuer.takeIf { pins != null })
    // Local provenance is written together with the credential, including staged and deferred saves.
    val fields = trustedMetadata.orEmpty() - "walt.id:issuance-session"
    val storedMetadata = if (issuanceSessionId != null) JsonObject(fields + ("walt.id:issuance-session" to JsonPrimitive(issuanceSessionId)))
        else if (trustedMetadata?.containsKey("walt.id:issuance-session") == true) JsonObject(fields) else trustedMetadata
    return parsedCredentials.map { parsed ->
        require(holderBindingKnown || parsed !is MdocsCredential) {
            "Exact issuance holder-key material is required when storing an mdoc"
        }
        // A subject DID is not proof of holder binding in a proofless W3C issuance.
        val identities = parsed.holderKeyThumbprints(includeSubjectDid = proofRequired)
        require("cnf" !in parsed.credentialData || identities.isNotEmpty()) {
            "Issued credential contains an unsupported or invalid holder confirmation"
        }
        if (bindings.isEmpty()) {
            require(parsed !is MdocsCredential) { "Exact issuance holder-key material is required when storing an mdoc" }
            require(identities.isEmpty()) { "Issued credential is bound to an unrequested holder key" }
            return@map StoredCredential(Uuid.random().toString(), parsed, label, Clock.System.now(), storedMetadata).withTypeMetadata(typeMetadataHttpClient)
        }
        val match = if (identities.isEmpty()) {
            require(!proofRequired) { "Issued credential contains no verifiable holder binding" }
            remaining.first()
        } else {
            remaining.firstOrNull { it.material.publicKeyThumbprint() in identities }
                ?: error("Issued credential is bound to an unrequested holder key")
        }
        if (proofRequired) remaining.remove(match)
        val stored = StoredCredential(Uuid.random().toString(), parsed, label, Clock.System.now(), storedMetadata).withTypeMetadata(typeMetadataHttpClient)
        if (identities.isEmpty()) stored else withVerifiedIssuanceHolderKeyBinding(stored, match.material)
    }
}

internal class InvalidIssuanceHolder(message: String) : IllegalArgumentException(message)

/** Choose a DID only when its verification method belongs to the selected key. */
private suspend fun Wallet.resolveProofDid(did: String?, material: WalletKeyStoreEntry, configuration: CredentialConfiguration): String? {
    if (supportedJwtProofAlgorithms(configuration.proofTypesSupported, hasKeyAttestationProvider()) == null) return null
    val methods = configuration.cryptographicBindingMethodsSupported.orEmpty()
    val permitsJwk = methods.isEmpty() || methods.any { it is CryptographicBindingMethod.Jwk || it is CryptographicBindingMethod.CoseKey }
    val optIn = holderDidPolicy is HolderDidPolicy.OptIn
    val needsW3cDid = optIn && configuration.format.value in jwtSecuredW3cCredentialFormats
    val format = WalletPresentationFormatRegistry.resolve(configuration.format.value)
    if (optIn && permitsJwk && (format == SupportedFormat.DC_SD_JWT || format == SupportedFormat.MSO_MDOC)) return null
    val method = did?.removePrefix("did:")?.substringBefore(':')
    val permitsDid = method != null && methods.any { it is CryptographicBindingMethod.Did && it.method == method }
    if (did != null && permitsDid) matchingDidMethod(did, material)?.let { return it }
    if (needsW3cDid) throw InvalidIssuanceHolder(
        "W3C JWT credentials require the issuer to support a DID bound to the selected holder key. Select a matching holder DID or a different credential."
    )
    if (!permitsJwk) throw InvalidIssuanceHolder(
        "The issuer requires a supported DID bound to the selected holder key. Select a matching holder DID or a different credential."
    )
    return null
}

internal suspend fun Wallet.matchingDidMethod(did: String, material: WalletKeyStoreEntry): String? {
    val baseDid = did.substringBefore('#')
    val document = didStore?.getDid(baseDid)?.document
    if (document != null) {
        val publicJwk = material.crypto2Key?.let {
            val encoded = it.capabilities.publicKeyExporter!!.exportPublicKey().toPublicJwk(it.spec)
            Json.parseToJsonElement(encoded.data.toByteArray().decodeToString()).jsonObject
        } ?: material.legacyKey!!.getPublicKey().exportJWKObject()
        val fields = when (publicJwk["kty"]?.jsonPrimitive?.content) {
            "EC" -> listOf("kty", "crv", "x", "y")
            "OKP" -> listOf("kty", "crv", "x")
            "RSA" -> listOf("kty", "n", "e")
            else -> emptyList()
        }
        document["verificationMethod"]?.jsonArray?.forEach { entry ->
            val vm = entry.jsonObject
            val id = vm["id"]?.jsonPrimitive?.content ?: return@forEach
            val key = vm["publicKeyJwk"]?.jsonObject ?: return@forEach
            if (('#' !in did || id == did) && fields.isNotEmpty() && fields.all { key[it] != null && key[it] == publicJwk[it] }) return id
        }
    } else if (staticDid?.substringBefore('#') == baseDid && staticKey?.publicKeyThumbprint() == material.publicKeyThumbprint()) {
        return did
    } else {
        val keys = DidService.resolveToKeys(did).getOrNull().orEmpty()
        if (keys.any { it.publicKeyThumbprint() == material.publicKeyThumbprint() }) {
            return DidService.resolveAuthenticationMethodId(did, material.keyId)
        }
    }
    return null
}

/**
 * Parsed JWT-secured W3C credentials are labeled `jwt_vc_json`.
 * `jwt_vc` and `jwt_vc_json-ld` identify that same JWS encoding, so a credential matches any of them.
 * Data Integrity (`ldp_vc`), SD-JWT VC, and mdoc stay distinct.
 */
internal fun issuedCredentialFormatMatches(issuedFormat: String, requestedFormat: String): Boolean {
    if (issuedFormat == requestedFormat) return true
    return issuedFormat in jwtSecuredW3cCredentialFormats && requestedFormat in jwtSecuredW3cCredentialFormats
}

private val jwtSecuredW3cCredentialFormats = setOf("jwt_vc_json", "jwt_vc_json-ld", "jwt_vc")
private val w3cCredentialFormatsWithTypes = jwtSecuredW3cCredentialFormats + "ldp_vc"

/** Check the requested credential kind independently of its holder-key association. */
private fun DigitalCredential.requireRequestedConfiguration(configuration: CredentialConfiguration) {
    require(issuedCredentialFormatMatches(format, configuration.format.value)) {
        "Issued credential format does not match the selected configuration"
    }
    configuration.vct?.takeIf { format == "dc+sd-jwt" }?.let { expected ->
        require(credentialData["vct"]?.jsonPrimitive?.contentOrNull == expected) {
            "Issued credential vct does not match the selected configuration"
        }
    }
    configuration.doctype?.takeIf { format == "mso_mdoc" }?.let { expected ->
        require(this is MdocsCredential && docType == expected) {
            "Issued credential document type does not match the selected configuration"
        }
    }
    configuration.credentialDefinition?.type?.takeIf { format in w3cCredentialFormatsWithTypes }?.let { expected ->
        val types = when (val value = credentialData["type"]) {
            is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> listOfNotNull(value.contentOrNull)
            else -> emptyList()
        }
        require(types.containsAll(expected)) { "Issued credential types do not match the selected configuration" }
    }
}
