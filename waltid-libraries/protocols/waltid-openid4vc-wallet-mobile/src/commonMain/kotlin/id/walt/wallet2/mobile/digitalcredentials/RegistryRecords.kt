package id.walt.wallet2.mobile.digitalcredentials

import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.crypto.utils.ShaUtils
import id.walt.wallet2.data.StoredCredential
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.handlers.PresentationCredentialClaims
import id.walt.wallet2.data.WalletCredentialIdIndex
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.handlers.resolvedSdJwtVcTypes
import id.walt.wallet2.mobile.accessCredentialStore
import id.walt.wallet2.mobile.asCredentialStoreFailure
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Platform factories choose the data needed by their registry. Custom adapters receive full records. */
internal sealed interface RegistryProjection {
    data object Full : RegistryProjection
    data object MdocIdentity : RegistryProjection
    class Android(
        val includeClaimValues: Boolean,
        val fetchRemoteArtwork: Boolean,
        val fieldLabel: (String) -> String = { it },
    ) : RegistryProjection
}

internal suspend fun Wallet.registryRecords(
    preferredLocales: List<String>,
    projection: RegistryProjection = RegistryProjection.Full,
): List<RegistryEntry> =
    accessCredentialStore { streamAllCredentials() }.catch { throw it.asCredentialStoreFailure() }.mapNotNull { stored ->
        if (receiptTrust?.permitsRegistration(stored) == false) return@mapNotNull null
        val credential = stored.credential
        if (projection == RegistryProjection.MdocIdentity && credential !is MdocsCredential) {
            return@mapNotNull null
        }
        if (projection == RegistryProjection.MdocIdentity) {
            // IdentityDocumentServices indexes only identity and type. Do not read metadata,
            // serialize claims, or decode images that the native adapter would discard.
            return@mapNotNull listOf(RegistryEntry(
                registryEntryId = stableRegistryId(id, stored.id),
                credentialId = stored.id,
                format = DigitalCredentialFormat.MDOC,
                type = (credential as MdocsCredential).docType,
                fields = emptyList(),
                display = RegistryEntryDisplay(""),
            ))
        }
        val types = stored.registryTypes()
        if (types.isEmpty()) return@mapNotNull null
        val pathsOnly = projection is RegistryProjection.Android && !projection.includeClaimValues
        // Only a value-bearing registration can establish which version the picker displayed.
        val registryEntryId = if (pathsOnly) stableRegistryId(id, stored.id) else versionedRegistryId(id, stored)
        val record = when (credential) {
            is MdocsCredential -> {
                RegistryEntry(
                    registryEntryId = registryEntryId,
                    credentialId = stored.id,
                    format = DigitalCredentialFormat.MDOC,
                    type = credential.docType,
                    display = stored.registryDisplay(DigitalCredentialFormat.MDOC, credential.docType, projection, preferredLocales),
                    fields = credential.mdocRegistryFields(projection),
                )
            }
            else -> {
                val data = credential.credentialData
                val type = types.first()
                val selectivelyDisclosablePaths = (credential as? SelectivelyDisclosableVerifiableCredential)
                    ?.disclosures
                    .orEmpty()
                    .mapNotNull { disclosure -> disclosure.location?.toRegistryFieldPath() }
                    .toSet()
                RegistryEntry(
                    registryEntryId = registryEntryId,
                    credentialId = stored.id,
                    format = DigitalCredentialFormat.SD_JWT_VC,
                    type = type,
                    display = stored.registryDisplay(DigitalCredentialFormat.SD_JWT_VC, type, projection, preferredLocales),
                    fields = data
                        .filterKeys { it !in SD_JWT_INFRASTRUCTURE_CLAIMS }
                        .flatMap { (name, value) ->
                            value.flattenRegistryFields(
                                path = listOf(name),
                                selectivelyDisclosablePaths = selectivelyDisclosablePaths,
                                pathsOnly = pathsOnly,
                            )
                        },
                )
            }
        }
        types.map { record.copy(type = it) }
    }.toList().flatten()

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
internal fun MdocsCredential.mdocRegistryFields(projection: RegistryProjection): List<RegistryField> {
    val android = projection as? RegistryProjection.Android
    val pathsOnly = android?.includeClaimValues == false
    // JSON represents byte strings and arrays alike. Only actual arrays can have a picker count.
    val namespaces = if (android?.includeClaimValues == true && signed != null) {
        runCatching { document.issuerSigned.namespaces }.getOrNull().orEmpty()
    } else emptyMap()
    return credentialData.filterKeys { it != "docType" }.flatMap { (namespace, value) ->
        val binary = namespaces[namespace]?.entries.orEmpty().mapNotNull { item ->
            item.value.elementIdentifier.takeIf { item.value.elementValue is CborByteString }
        }.toSet()
        value.jsonObject.map { (element, elementValue) ->
            RegistryField(
                path = listOf(namespace, element),
                valueJson = if (pathsOnly || element in binary) "null" else elementValue.toString(),
                selectivelyDisclosable = true,
            )
        }
    }
}

private fun StoredCredential.registryDisplay(
    format: DigitalCredentialFormat,
    type: String,
    projection: RegistryProjection,
    locales: List<String>,
): RegistryEntryDisplay {
    if (projection is RegistryProjection.Android) {
        // A label or portrait can reveal claims even if matcher values are suppressed.
        val noClaims = JsonObject(emptyMap())
        val title = RegistryDisplay.resolve(format, type, noClaims, storedLabel = null).title
        val art = if (projection.fetchRemoteArtwork) RegistryIcons.extractCardArt(metadata, noClaims, locales) else CardArt()
        return RegistryEntryDisplay(title, subtitle = type, cardArt = art)
    }
    val display = RegistryDisplay.resolve(format, type, credential.credentialData, toMetadata().label, metadata, locales)
    val art = RegistryIcons.extractCardArt(metadata, credential.credentialData, locales)
    return RegistryEntryDisplay(display.title, display.subtitle, cardArt = art)
}

private fun stableRegistryId(walletId: String, credentialId: String): String =
    "dc-${ShaUtils.calculateSha256Base64Url("$walletId\u0000$credentialId").take(32)}"

// AndroidX allows 64 characters. Keep the stable lookup key and bind the remaining 28 to the
// signed material, holder and picker inputs. A store can replace all of these under the same ID.
private const val VERSION_LENGTH = 28
private val versionedId = Regex("""(dc-[A-Za-z0-9_-]{32})\.[A-Za-z0-9_-]{$VERSION_LENGTH}""")

internal fun versionedRegistryId(walletId: String, record: StoredCredential): String {
    val credential = record.credential
    val sdJwt = credential as? SelectivelyDisclosableVerifiableCredential
    val version = buildJsonArray {
        add(walletId)
        add(record.id)
        add(credential.format)
        add((credential as? MdocsCredential)?.docType)
        add(credential.signed)
        add(sdJwt?.signedWithDisclosures)
        add(Json.encodeToJsonElement(sdJwt?.disclosures))
        add(credential.credentialData)
        add(Json.encodeToJsonElement(record.holderKeyBinding))
        add(record.label)
        add(record.metadata ?: JsonNull)
    }
    val digest = ShaUtils.calculateSha256Base64Url(version.toString()).take(VERSION_LENGTH)
    return "${stableRegistryId(walletId, record.id)}.$digest"
}

internal fun registryLookupId(entryId: String): String =
    versionedId.matchEntire(entryId)?.groupValues?.get(1) ?: entryId

/** Compare the exact record used for review. Path-only IDs restrict selection without proving its version. */
internal fun matchesRegistrySelection(walletId: String, entryId: String, record: StoredCredential): Boolean =
    versionedId.matches(entryId) && entryId == versionedRegistryId(walletId, record)

/** The Android picker labels each mdoc element by its final path segment and shortens long values. */
internal fun pickerCoversDisclosure(
    walletId: String,
    entryId: String,
    request: AuthorizationRequest,
    record: StoredCredential,
    actual: PresentationCredentialClaims,
    projection: RegistryProjection,
): Boolean {
    val query = request.dcqlQuery ?: return false
    val card = query.credentials.singleOrNull() ?: return false
    if (query.credentialSets != null || card.multiple || card.claimSets != null) return false
    val requested = card.claims ?: return false
    if (requested.isEmpty() || requested.any { it.intentToRetain == true || it.path.size != 2 }) return false
    if (record.credential !is MdocsCredential || !matchesRegistrySelection(walletId, entryId, record)) return false
    if (actual.wholeCredential || actual.locations.any { it.isBinary || it.sourcePath.size > 2 }) return false
    val remaining = requested.mapTo(mutableSetOf()) { it.path }
    if (remaining.size != requested.size) return false
    val labels = mutableSetOf<String>()
    for ((namespace, elements) in actual.claims) {
        val registered = record.credential.credentialData[namespace] as? JsonObject ?: return false
        for ((name, value) in elements as? JsonObject ?: return false) {
            val label = (projection as? RegistryProjection.Android)?.fieldLabel?.invoke(name) ?: name
            if (name.isBlank() || !labels.add(label)) return false
            if (!remaining.remove(listOf(JsonPrimitive(namespace), JsonPrimitive(name)))) return false
            val scalar = value.toString().registryScalar() ?: return false
            if (registered[name] != scalar || scalar.content.isBlank() || scalar.content.length > MAX_FIELD_DISPLAY_LENGTH) return false
        }
    }
    return remaining.isEmpty()
}

internal suspend fun WalletCredentialStore.orderedIds(): List<String> =
    if (this is WalletCredentialIdIndex) orderedCredentialIds()
    else listCredentials().map { it.id }.toList()

/** Only OpenID4VP can recover a changed version by requiring a fresh review in the app. */
internal suspend fun Wallet.selectedRegistryCredentials(
    entryIds: List<String>,
    allowChangedVersion: Boolean = false,
): List<StoredCredential>? {
    if (entryIds.isEmpty()) return null
    val remaining = mutableMapOf<String, String>()
    for (entry in entryIds) {
        val previous = remaining.put(registryLookupId(entry), entry)
        if (previous != null && previous != entry) throw StaleRegistryEntryException(entry)
    }
    val credentialStore = credentialStores.single()
    val selected = mutableListOf<StoredCredential>()
    for (credentialId in accessCredentialStore { credentialStore.orderedIds() }) {
        val stable = stableRegistryId(id, credentialId)
        val entry = remaining.remove(stable) ?: continue
        val stored = accessCredentialStore { credentialStore.getCredential(credentialId) }
        if (stored?.id != credentialId || receiptTrust?.permitsRegistration(stored) == false ||
            stored.registryTypes().isEmpty() ||
            (!allowChangedVersion && entry != stable && !matchesRegistrySelection(id, entry, stored))
        ) {
            throw StaleRegistryEntryException(entry)
        }
        selected += stored
        if (remaining.isEmpty()) return selected
    }
    throw StaleRegistryEntryException(remaining.values.first())
}

private suspend fun StoredCredential.registryTypes(): List<String> {
    val mdoc = credential as? MdocsCredential
    if (mdoc != null) return listOf(mdoc.docType)
    if (credential.format !in setOf("vc+sd-jwt", "dc+sd-jwt", "sd-jwt-vc")) return emptyList()
    val type = credential.credentialData["vct"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
    return try {
        resolvedSdJwtVcTypes().ifEmpty { listOf(type) }
    } catch (cause: IllegalArgumentException) {
        emptyList()
    }
}

/**
 * Maps an SD-JWT VC claim path onto the object-key path used by registry fields.
 *
 * [flattenRegistryFields] emits an array as one leaf at the path of its containing key, so a
 * disclosure addressing an array index or wildcard is truncated at the first non-key component
 * to name that same leaf. Dropping such a component instead would shorten the path and silently
 * mark a disclosable claim as non-disclosable.
 */
private fun List<JsonElement>.toRegistryFieldPath(): List<String> =
    takeWhile { it is JsonPrimitive && it.isString }.map { it.jsonPrimitive.content }

private fun JsonElement.flattenRegistryFields(
    path: List<String>,
    selectivelyDisclosablePaths: Set<List<String>>,
    pathsOnly: Boolean,
): List<RegistryField> = when (this) {
    is JsonObject -> entries.flatMap { (name, value) ->
        value.flattenRegistryFields(path + name, selectivelyDisclosablePaths, pathsOnly)
    }
    else -> listOf(
        RegistryField(
            path = path,
            valueJson = if (pathsOnly) "null" else toString(),
            selectivelyDisclosable = path in selectivelyDisclosablePaths,
        )
    )
}

/**
 * SD-JWT VC claims that carry no matchable user data and must never reach a platform registry.
 *
 * `sub` is deliberately absent: it is a subject identifier a verifier may query. `_sd` is
 * already removed while resolving disclosures, but the sibling `_sd_alg` hash-algorithm
 * declaration is not, so it has to be excluded here.
 */
private val SD_JWT_INFRASTRUCTURE_CLAIMS = setOf(
    "vct", "vct#integrity", "iss", "iat", "nbf", "exp", "cnf", "status", "_sd", "_sd_alg",
)
