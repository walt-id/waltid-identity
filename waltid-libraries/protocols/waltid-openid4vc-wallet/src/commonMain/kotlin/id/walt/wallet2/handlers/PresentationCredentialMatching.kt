package id.walt.wallet2.handlers

import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.credentials.signatures.sdjwt.locatedDisclosures
import id.walt.crypto2.keys.KeyUsage
import id.walt.dcql.DcqlDisclosure
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.DcqlMatchingContext
import id.walt.dcql.RawDcqlCredential
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.JwtVcJsonMeta
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.errors.ClientRequestException
import id.walt.errors.ClientStateConflictException
import id.walt.sdjwt.metadata.type.ResolvedTypeMetadata
import id.walt.wallet2.data.HolderKeyBindingException
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletCredentialIdIndex
import id.walt.wallet2.data.resolveHolderKey
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

// A null selection means discovery. Once selected, re-read only those records for each review or submission.
internal suspend fun Wallet.presentationCredentials(ids: Set<String>?): List<StoredCredential> =
    if (ids == null) streamAllCredentials().toList()
    else credentialStores.flatMap { store ->
        // Keep the same stable card order in preview and in a review of several selected IDs.
        val orderedIds = when {
            ids.size <= 1 -> ids
            store is WalletCredentialIdIndex -> store.orderedCredentialIds().filter { it in ids }
            else -> return@flatMap store.listCredentials().filter { it.id in ids }.toList()
        }
        orderedIds.mapNotNull { id -> store.getCredential(id)?.also { require(it.id == id) } }
    }

/** Rematch all candidates before applying the holder's query and credential pairs. */
internal suspend fun selectFromStores(
    wallet: Wallet,
    query: DcqlQuery,
    useWalletCredentialIds: Boolean = false,
    eligibleCredentialIds: Set<String>? = null,
    metadataHttpClient: HttpClient? = null,
): Map<String, List<DcqlMatcher.DcqlMatchResult>> = selectFromSnapshot(
    wallet = wallet,
    query = query,
    storedCredentials = wallet.presentationCredentials(eligibleCredentialIds),
    useWalletCredentialIds = useWalletCredentialIds,
    metadataHttpClient = metadataHttpClient,
).matches

/**
 * Selects credentials for automatic presentation after excluding stored mdocs that cannot
 * resolve their certified holder key. Eligibility is evaluated before a query that disallows
 * multiple credentials chooses its single result, so an unusable earlier match cannot hide a
 * later presentable credential.
 */
internal suspend fun selectPresentableFromStores(
    wallet: Wallet,
    query: DcqlQuery,
): Map<String, List<DcqlMatcher.DcqlMatchResult>> {
    val storedById = wallet.streamAllCredentials().toList().associateBy { it.id }
    val eligibility = selectHolderKeyEligibleFromSnapshot(
        wallet = wallet,
        query = query,
        storedById = storedById,
    )
    val availableQueryIds = eligibility.matched.filterValues { it.isNotEmpty() }.keys
    val requirements = query.requiredCredentialRequirements()
    if (!requirements.satisfiedBy(availableQueryIds)) {
        eligibility.bindingFailureForUnsatisfiedRequirements(
            requirements,
            availableQueryIds,
        )?.let { throw it }
    }
    return eligibility.firstUnlessMultiple
}

/**
 * Matches one immutable credential-store snapshot so eligibility checks and consent options are
 * derived from the same stored records instead of independently re-reading mutable stores.
 */
internal suspend fun selectFromSnapshot(
    wallet: Wallet,
    query: DcqlQuery,
    storedCredentials: List<StoredCredential>,
    useWalletCredentialIds: Boolean,
    metadataHttpClient: HttpClient? = null,
): CredentialSelection {
    if (wallet.credentialStores.isEmpty()) {
        throw ClientRequestException("Wallet has no credential stores — use presentCredentialIsolated to present inline credentials")
    }

    val resolvedCandidates = storedCredentials.mapIndexedNotNull { idx, stored ->
        stored.toDcqlCandidate(
            id = if (useWalletCredentialIds) stored.id else idx.toString(),
            query = query,
            metadataHttpClient = metadataHttpClient,
        )
    }

    // DCQL multiple limits the response count, not the cards offered to the holder.
    // Restore the original queries so selection still enforces each requested limit.
    val originalQueries = query.credentials.mapNotNull { it.withoutConflictingClaimFilters() }.associateBy { it.id }
    val candidates = query.copy(credentials = originalQueries.values.map { it.copy(multiple = true) })
    val matched = DcqlMatcher.findMatches(candidates, resolvedCandidates.map { it.credential }, resolvedCandidates.matchingContext())
        .getOrThrow().mapValues { (id, matches) ->
            matches.map { it.copy(originalQuery = originalQueries.getValue(id)) }
        }
    // Missing type metadata can hide an ancestor match. JSON-LD expansion also leaves
    // uncertain types unresolved when a context is unavailable.
    val completeDiscovery = resolvedCandidates.size == storedCredentials.size && query.credentials.all { item ->
        if (originalQueries[item.id] != item) return@all false
        if (item.id in matched) return@all true
        when (val meta = item.meta) {
            is JwtVcJsonMeta -> resolvedCandidates.none { it.credential.format in item.format.id }
            is SdJwtVcMeta -> resolvedCandidates.none { candidate ->
                candidate.metadata == null && candidate.credential.format in item.format.id &&
                    candidate.credential.data["vct"]?.jsonPrimitive?.content !in meta.vctValues
            }
            else -> true
        }
    }
    return CredentialSelection(
        matches = matched,
        typeMetadataSnapshots = resolvedCandidates.mapNotNull { candidate ->
            candidate.metadata?.snapshot()?.let { candidate.credential.id to it }
        }.toMap(),
        completeDiscovery = completeDiscovery,
    )
}

internal suspend fun selectHolderKeyEligibleFromSnapshot(
    wallet: Wallet,
    query: DcqlQuery,
    storedById: Map<String, StoredCredential>,
): HolderKeyEligibleMatches {
    val selection = selectFromSnapshot(wallet, query, storedById.values.toList(), useWalletCredentialIds = true)
    return wallet.holderKeyEligibleMatches(selection, storedById)
}

internal data class HolderKeyEligibleMatches(
    val matched: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
    val bindingFailuresByQueryId: Map<String, List<HolderKeyBindingException>>,
    val completeDiscovery: Boolean,
) {
    /** Preserve automatic selection and the store's match-only API after checking key eligibility. */
    val firstUnlessMultiple: Map<String, List<DcqlMatcher.DcqlMatchResult>>
        get() = matched.mapValues { (_, matches) ->
            if (matches.firstOrNull()?.originalQuery?.multiple == true) matches else matches.take(1)
        }

    fun bindingFailureForUnavailablePresentation(
        transactionDataCredentialIdGroups: List<List<String>>,
        requirements: List<PresentationCredentialRequirement>,
        availableCredentialQueryIds: Set<String>,
    ): HolderKeyBindingException? {
        val hasUnavailableTransactionData = transactionDataCredentialIdGroups.any { credentialIds ->
            credentialIds.none(availableCredentialQueryIds::contains)
        }
        return if (hasUnavailableTransactionData) {
            bindingFailureForUnavailableTransactionData(
                credentialIdGroups = transactionDataCredentialIdGroups,
                availableCredentialQueryIds = availableCredentialQueryIds,
            )
        } else {
            bindingFailureForUnsatisfiedRequirements(requirements, availableCredentialQueryIds)
        }
    }

    fun bindingFailureForUnsatisfiedRequirements(
        requirements: List<PresentationCredentialRequirement>,
        availableCredentialQueryIds: Set<String>,
    ): HolderKeyBindingException? = requirements.asSequence()
        .filterNot { listOf(it).satisfiedBy(availableCredentialQueryIds) }
        .flatMap { requirement ->
            requirement.options.asSequence().filter { option ->
                option.isNotEmpty() &&
                    option.any { it !in availableCredentialQueryIds } &&
                    option.all { queryId ->
                        queryId in availableCredentialQueryIds ||
                            bindingFailuresByQueryId[queryId].orEmpty().isNotEmpty()
                    }
            }
        }
        .flatMap { option ->
            option.asSequence().flatMap { bindingFailuresByQueryId[it].orEmpty().asSequence() }
        }
        .firstOrNull()

    fun bindingFailureForUnavailableTransactionData(
        credentialIdGroups: List<List<String>>,
        availableCredentialQueryIds: Set<String>,
    ): HolderKeyBindingException? = credentialIdGroups
        .firstOrNull { credentialIds -> credentialIds.none(availableCredentialQueryIds::contains) }
        ?.asSequence()
        ?.flatMap { bindingFailuresByQueryId[it].orEmpty().asSequence() }
        ?.firstOrNull()

    fun firstBindingFailure(): HolderKeyBindingException? =
        bindingFailuresByQueryId.values.asSequence().flatten().firstOrNull()
}

internal data class CredentialSelection(
    val matches: Map<String, List<DcqlMatcher.DcqlMatchResult>>,
    val typeMetadataSnapshots: Map<String, JsonObject>,
    /** False when a skipped card, rewritten query or unresolved type could hide a match. */
    val completeDiscovery: Boolean,
)

internal data class CredentialCandidate(val credential: RawDcqlCredential, val metadata: ResolvedTypeMetadata?)

internal fun List<CredentialCandidate>.matchingContext() = DcqlMatchingContext(
    buildMap {
        for (candidate in this@matchingContext) {
            val types = candidate.metadata?.types ?: continue
            if (types.isNotEmpty()) put(candidate.credential, types)
        }
    },
)

/** An unusable stored credential cannot fail matching for the other candidates. */
internal suspend fun StoredCredential.toDcqlCandidate(
    id: String, query: DcqlQuery? = null, metadataHttpClient: HttpClient? = null,
): CredentialCandidate? {
    val credential = this.credential
    val sdvc = credential as? SelectivelyDisclosableVerifiableCredential
    val disclosures = try {
        sdvc?.locatedDisclosures()
    } catch (_: IllegalArgumentException) {
        log.warn { "Skipping a credential with invalid disclosures" }
        return null
    }
    val resolved = try {
        resolveTypeMetadata(httpClient = metadataHttpClient, fetchIfMissing = query?.credentials?.any { item ->
            val meta = item.meta as? SdJwtVcMeta
            meta != null && credential.credentialData["vct"]?.jsonPrimitive?.content !in meta.vctValues
        } == true)
    } catch (cause: CancellationException) {
        throw cause
    } catch (_: IllegalArgumentException) {
        log.warn { "Skipping a credential with invalid type metadata" }
        return null
    }
    return CredentialCandidate(RawDcqlCredential(
        id = id,
        format = credential.format,
        data = credential.credentialData,
        originalCredential = credential,
        disclosures = disclosures?.map { DcqlDisclosure(it.name, it.value, it.location) }
    ), resolved)
}

private val log = KotlinLogging.logger {}

/**
 * Removes structurally matching mdocs whose certified DeviceKey cannot be resolved to one current
 * Crypto2 signing key while retaining per-query failures until DCQL requirements are evaluated.
 */
private suspend fun Wallet.holderKeyEligibleMatches(
    selection: CredentialSelection,
    storedById: Map<String, StoredCredential>,
): HolderKeyEligibleMatches {
    val bindingFailuresByQueryId = mutableMapOf<String, MutableList<HolderKeyBindingException>>()
    val eligible = selection.matches.mapValues { (queryId, results) ->
        results.filter { result ->
            val raw = result.credential as RawDcqlCredential
            val stored = storedById[raw.id]
                ?: throw ClientStateConflictException("Credential '${raw.id}' disappeared while checking holder-key eligibility")
            if (stored.credential !is MdocsCredential) {
                true
            } else {
                try {
                    resolveHolderKey(stored, setOf(KeyUsage.SIGN))
                    true
                } catch (failure: HolderKeyBindingException) {
                    bindingFailuresByQueryId.getOrPut(queryId, ::mutableListOf) += failure
                    false
                }
            }
        }
    }
    return HolderKeyEligibleMatches(eligible, bindingFailuresByQueryId, selection.completeDiscovery && bindingFailuresByQueryId.isEmpty())
}
