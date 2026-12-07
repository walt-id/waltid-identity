package id.walt.wallet2.mobile.digitalcredentials

import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.crypto.utils.ShaUtils
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.handlers.resolvedSdJwtVcTypes
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletCredentialIdIndex
import id.walt.wallet2.data.WalletCredentialStore
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Registration adapters select their projection at platform factory wiring; presentation uses full records. */
internal enum class RegistryProjection { Full, MdocIdentity }

internal suspend fun Wallet.registryRecords(
    preferredLocales: List<String>,
    projection: RegistryProjection = RegistryProjection.Full,
): List<RegistryEntry> =
    streamAllCredentials().mapNotNull { stored ->
        if (receiptTrust?.permitsRegistration(stored) == false) return@mapNotNull null
        val credential = stored.credential
        if (projection == RegistryProjection.MdocIdentity && credential !is MdocsCredential) {
            return@mapNotNull null
        }
        val registryEntryId = registryEntryId(stored.id)
        if (projection == RegistryProjection.MdocIdentity) {
            // IdentityDocumentServices indexes only identity and type. Do not read metadata,
            // serialize claims, or decode images that the native adapter would discard.
            return@mapNotNull listOf(RegistryEntry(
                registryEntryId = registryEntryId,
                credentialId = stored.id,
                format = DigitalCredentialFormat.MDOC,
                type = (credential as MdocsCredential).docType,
                fields = emptyList(),
                display = RegistryEntryDisplay(""),
            ))
        }
        val metadata = stored.toMetadata()
        val types = stored.registryTypes()
        if (types.isEmpty()) return@mapNotNull null
        val record = when (credential) {
            is MdocsCredential -> {
                val display = RegistryDisplay.resolve(
                    format = DigitalCredentialFormat.MDOC,
                    type = credential.docType,
                    credentialData = credential.credentialData,
                    storedLabel = metadata.label,
                    metadata = stored.metadata,
                    preferredLocales = preferredLocales,
                )
                val cardArt = RegistryIcons.extractCardArt(
                    metadata = stored.metadata,
                    credentialData = credential.credentialData,
                )
                RegistryEntry(
                    registryEntryId = registryEntryId,
                    credentialId = stored.id,
                    format = DigitalCredentialFormat.MDOC,
                    type = credential.docType,
                    fields = credential.credentialData
                        .filterKeys { it != "docType" }
                        .flatMap { (namespace, value) ->
                            value.jsonObject.map { (element, elementValue) ->
                                RegistryField(
                                    path = listOf(namespace, element),
                                    valueJson = Json.encodeToString(JsonElement.serializer(), elementValue),
                                    selectivelyDisclosable = true,
                                )
                            }
                        },
                    display = RegistryEntryDisplay(display.title, display.subtitle, cardArt = cardArt),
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
                val display = RegistryDisplay.resolve(
                    format = DigitalCredentialFormat.SD_JWT_VC,
                    type = type,
                    credentialData = data,
                    storedLabel = metadata.label,
                    metadata = stored.metadata,
                    preferredLocales = preferredLocales,
                )
                val cardArt = RegistryIcons.extractCardArt(
                    metadata = stored.metadata,
                    credentialData = data,
                )
                RegistryEntry(
                    registryEntryId = registryEntryId,
                    credentialId = stored.id,
                    format = DigitalCredentialFormat.SD_JWT_VC,
                    type = type,
                    fields = data
                        .filterKeys { it !in SD_JWT_INFRASTRUCTURE_CLAIMS }
                        .flatMap { (name, value) ->
                            value.flattenRegistryFields(
                                path = listOf(name),
                                selectivelyDisclosablePaths = selectivelyDisclosablePaths,
                            )
                        },
                    display = RegistryEntryDisplay(display.title, display.subtitle, cardArt = cardArt),
                )
            }
        }
        types.map { record.copy(type = it) }
    }.toList().flatten()

private fun Wallet.registryEntryId(credentialId: String): String =
    "dc-${ShaUtils.calculateSha256Base64Url("$id\u0000$credentialId").take(32)}"

internal suspend fun WalletCredentialStore.orderedIds(): List<String> =
    if (this is WalletCredentialIdIndex) orderedCredentialIds()
    else listCredentials().map { it.id }.toList()

/** No platform selection permits discovery. A stale selection must never widen the request. */
internal suspend fun Wallet.selectedRegistryCredentials(entryIds: List<String>): List<StoredCredential>? {
    if (entryIds.isEmpty()) return null
    val remaining = entryIds.toMutableSet()
    val credentialStore = credentialStores.single()
    val selected = credentialStore.orderedIds().mapNotNull { id ->
        val entry = registryEntryId(id)
        if (!remaining.remove(entry)) return@mapNotNull null
        val stored = credentialStore.getCredential(id)
        if (stored?.id != id || receiptTrust?.permitsRegistration(stored) == false || stored.registryTypes().isEmpty()) {
            throw StaleRegistryEntryException(entry)
        }
        stored
    }
    remaining.firstOrNull()?.let { throw StaleRegistryEntryException(it) }
    return selected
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
): List<RegistryField> = when (this) {
    is JsonObject -> entries.flatMap { (name, value) ->
        value.flattenRegistryFields(path + name, selectivelyDisclosablePaths)
    }
    else -> listOf(
        RegistryField(
            path = path,
            valueJson = Json.encodeToString(JsonElement.serializer(), this),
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
