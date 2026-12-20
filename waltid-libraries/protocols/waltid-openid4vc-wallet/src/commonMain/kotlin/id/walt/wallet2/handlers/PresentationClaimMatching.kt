package id.walt.wallet2.handlers

import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.signatures.sdjwt.SelectivelyDisclosableVerifiableCredential
import id.walt.dcql.DcqlDisclosure
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.RawDcqlCredential
import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.CredentialQuery
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

internal fun DcqlMatcher.DcqlMatchResult.selectDisclosures(
    selectedPaths: Set<String>,
): DcqlMatcher.DcqlMatchResult {
    val plan = originalQuery.claimSelectionPlan()
    val claims = availablePresentationClaims(plan) ?: run {
        require(selectedPaths.isEmpty()) {
            "Selected disclosure option does not match the presentation preview"
        }
        return this
    }
    val fixed = plan.fixedPaths(claims)
    val selective = claims.filterValues { it.selectivelyDisclosable }.keys
    val unknownPaths = selectedPaths - selective
    require(unknownPaths.isEmpty()) {
        "Selected disclosure option does not match a selectively disclosable presentation claim"
    }
    val selectable = selective - fixed
    val chosen = selectedPaths - fixed
    val retainedPaths = plan.completeOptions(claims.keys).firstOrNull { option ->
        option.intersect(selectable) == chosen
    }
    require(retainedPaths != null) {
        "Select one complete presentation claim alternative"
    }
    val retainedClaims = claims.filter { (path, claim) -> !claim.selectivelyDisclosable || path in retainedPaths }
    return copy(
        selectedDisclosures = retainedClaims.mapValues { (_, claim) -> claim.value },
        disclosuresByPath = retainedClaims.mapValues { (_, claim) -> claim.disclosures },
    )
}

internal fun DcqlMatcher.DcqlMatchResult.toPresentationDisclosures(): List<PresentationDisclosure> {
    val plan = originalQuery.claimSelectionPlan()
    val claims = availablePresentationClaims(plan).orEmpty()
    val available = plan.completeOptions(claims.keys).flatten().toSet()
    val fixed = plan.fixedPaths(claims)
    val requested = claims.filterKeys { it in available }.map { (path, claim) ->
        val required = path in fixed
        val value = claim.value
        when {
            claim.selectivelyDisclosable -> {
                PresentationDisclosure(
                    path = path,
                    name = (value as? DcqlDisclosure)?.name ?: claimName(path) ?: path.substringAfterLast('.', path),
                    value = disclosedValue(path, claim),
                    selectivelyDisclosable = true,
                    required = required,
                    selectable = !required,
                )
            }
            // Clear text, but its own children may be disclosures that are not presented
            value is JsonElement -> PresentationDisclosure(
                path = path,
                name = claimName(path) ?: path.substringAfterLast('.', path),
                value = disclosedValue(path, claim),
                selectivelyDisclosable = false,
                required = required,
                selectable = false,
            )
            else -> PresentationDisclosure(
                path = path,
                name = path.substringAfterLast('.', path),
                value = (value as? DcqlDisclosure)?.value ?: JsonPrimitive(value.toString()),
                selectivelyDisclosable = false,
                required = required,
                selectable = false,
            )
        }
    }
    // Consent must include clear-text claims carried by the signed credential even when the
    // verifier did not ask for them. This is preview-only: selection and payload generation
    // remain owned by the matcher/presenter. An mdoc sends selected elements, not its full data.
    val included = alwaysIncludedPresentationClaims()
    return requested + included.filterNot { claim ->
        requested.any { it.path == claim.path || claim.path.startsWith("${it.path}.") }
    }
}

private fun DcqlMatcher.DcqlMatchResult.alwaysIncludedPresentationClaims(): List<PresentationDisclosure> {
    if (credential.format == "mso_mdoc") return emptyList()
    val original = (credential as? RawDcqlCredential)?.originalCredential as? DigitalCredential
    val selective = original as? SelectivelyDisclosableVerifiableCredential
    // Only the original signed payload proves which SD-JWT values are unconditionally visible.
    val payload = if (!credential.disclosures.isNullOrEmpty()) selective?.originalCredentialData
        ?: return emptyList() else selective?.originalCredentialData ?: credential.data
    val root = if (originalQuery.claims.orEmpty().any { it.path.firstOrNull() == JsonPrimitive("$") }) listOf("$") else emptyList()
    val claims = mutableListOf<PresentationDisclosure>()
    fun visible(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.filterKeys { it !in setOf("_sd", "_sd_alg", "...") }.mapValues { visible(it.value) })
        is JsonArray -> JsonArray(value.filterNot { it is JsonObject && "..." in it }.map(::visible))
        else -> value
    }
    fun collect(value: JsonElement, path: List<String>, name: String) {
        when (value) {
            is JsonObject -> value.forEach { (key, child) ->
                if (key !in setOf("_sd", "_sd_alg", "...")) collect(child, path + key, key)
            }
            else -> claims += PresentationDisclosure((root + path).joinToString(".") { JsonPrimitive(it).toString() }, name, visible(value),
                selectivelyDisclosable = false, required = false, selectable = false, requested = false)
        }
    }
    collect(payload, emptyList(), "")
    return claims
}

/**
 * The last claim name in the requested path, e.g. `nationalities` for `["nationalities", 1]`.
 * Array elements have no name of their own, so rows for them are labelled after their array.
 */
private fun DcqlMatcher.DcqlMatchResult.claimName(path: String): String? =
    originalQuery.claims.orEmpty().firstOrNull { it.pathKey() == path }?.path
        ?.lastOrNull { segment -> segment is JsonPrimitive && segment.isString }
        ?.jsonPrimitive?.content

/** A requested claim with the disclosures presenting it; none when it is visible without disclosures. */
private class PresentationClaim(
    val value: Any,
    val disclosures: List<DcqlDisclosure>,
    val selectivelyDisclosable: Boolean,
)

private fun DcqlMatcher.DcqlMatchResult.availablePresentationClaims(
    plan: ClaimSelectionPlan,
): Map<String, PresentationClaim>? {
    val selected = selectedDisclosures ?: return null
    fun claim(path: String, value: Any): PresentationClaim {
        val disclosures = disclosuresByPath[path] ?: listOfNotNull(value as? DcqlDisclosure)
        return PresentationClaim(value, disclosures, credential.format == "mso_mdoc" || disclosures.isNotEmpty())
    }
    if (plan.optionalPaths.isEmpty()) return selected.mapValues { (path, value) -> claim(path, value) }

    val expanded = linkedMapOf<String, PresentationClaim>()
    val selectedByPath = selected.toMutableMap()
    originalQuery.claims.orEmpty().forEach { claim ->
        val path = claim.pathKey()
        if (path in expanded) return@forEach
        val selectedValue = selectedByPath.remove(path)
        when {
            selectedValue != null -> expanded[path] = claim(path, selectedValue)
            path in plan.optionalPaths -> matchOptionalClaim(claim)?.let { expanded[path] = it }
        }
    }
    selectedByPath.forEach { (path, value) -> expanded[path] = claim(path, value) }
    return expanded
}

/** Also match cleartext alternatives. They can satisfy a set without another disclosure. */
private fun DcqlMatcher.DcqlMatchResult.matchOptionalClaim(claim: ClaimsQuery): PresentationClaim? {
    DcqlMatcher.matchClaim(credential, claim).getOrNull()
        ?.let { match ->
            return PresentationClaim(match.value ?: JsonArray(emptyList()), match.disclosures,
                credential.format == "mso_mdoc" || match.disclosures.isNotEmpty())
        }

    // Disclosures without a location can only be found by claim name
    val claimName = claim.path
        .lastOrNull { pathPart -> pathPart is JsonPrimitive && pathPart.isString }
        ?.jsonPrimitive?.content
        ?: return null
    val allowedValues = claim.values.orEmpty()
    return credential.disclosures?.firstOrNull { disclosure ->
        disclosure.location == null && disclosure.name == claimName &&
            (allowedValues.isEmpty() || disclosure.value in allowedValues)
    }?.let { PresentationClaim(it, listOf(it), true) }
}

/**
 * What the verifier sees at [path] once [claim]'s disclosures are presented: claims and array elements
 * with a disclosure of their own that is not presented are left out, so consent matches the presentation.
 */
private fun DcqlMatcher.DcqlMatchResult.disclosedValue(path: String, claim: PresentationClaim): JsonElement {
    val fallback = (claim.value as? DcqlDisclosure)?.value ?: claim.value as? JsonElement ?: JsonPrimitive(claim.value.toString())
    val claimPath = originalQuery.claims.orEmpty().firstOrNull { it.pathKey() == path }?.path ?: return fallback
    val presentedLocations = claim.disclosures.map { it.location ?: return fallback }.toSet()
    val withheldLocations = credential.disclosures.orEmpty().mapNotNull { it.location }.filterNot { it in presentedLocations }.toSet()

    fun isWithheld(location: List<JsonElement>) =
        withheldLocations.any { it.size <= location.size && it == location.subList(0, it.size) }

    // Only the selected claim's own subtree is walked; a leaf is returned as is
    fun withoutWithheld(element: JsonElement, location: List<JsonElement>): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.mapNotNull { (key, value) ->
            val child = location + JsonPrimitive(key)
            if (child in withheldLocations) null else key to withoutWithheld(value, child)
        }.toMap())
        is JsonArray -> JsonArray(element.mapIndexedNotNull { index, value ->
            val child = location + JsonPrimitive(index)
            if (child in withheldLocations) null else withoutWithheld(value, child)
        })
        else -> element
    }

    val root = (credential.data["vc"] as? JsonObject) ?: credential.data
    val selectedValues = DcqlMatcher.processClaimsPath(root, claimPath).getOrElse { return fallback }
        .mapNotNull { (location, value) ->
            when {
                withheldLocations.isEmpty() -> value
                isWithheld(location) -> null
                else -> withoutWithheld(value, location)
            }
        }
    return selectedValues.singleOrNull()?.takeIf { claimPath.lastOrNull() !is JsonNull } ?: JsonArray(selectedValues)
}

/**
 * Complete choices of optional disclosure tokens for this card, in verifier preference order.
 *
 * Pass the matching [query] from the same preview. No choices means the request specifies no
 * alternatives. An empty choice inside the list means the required disclosures alone suffice.
 * Use exactly one choice for an explicit selection. The wallet checks the current card again at review.
 * See [OpenID4VP claim selection](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-6.4.1).
 */
fun PresentationCredentialOption.disclosureChoices(query: CredentialQuery): List<List<String>> {
    require(query.id == queryId) { "Use the credential query for this option" }
    if (query.claimSets.isNullOrEmpty()) return emptyList()
    val available = disclosures.filter { it.requested }.mapTo(mutableSetOf()) { it.path }
    val selectable = disclosures.filter { it.selectable }.mapTo(mutableSetOf()) { it.path }
    val supported = requireNotNull(query.withoutConflictingClaimFilters()) { "No usable claim alternative for this option" }
    return supported.claimSelectionPlan().completeOptions(available)
        .map { it.intersect(selectable) }.distinct().map { it.toList() }
}

private class ClaimSelectionPlan(private val options: List<Set<String>>) {
    private val requiredPaths = options.reduce { a, b -> a intersect b }
    val optionalPaths = options.flatten().toSet() - requiredPaths

    fun completeOptions(available: Set<String>) = options.filter { available.containsAll(it) }

    // An SD-JWT sibling carried by a required parent cannot be withheld. An mdoc element
    // has no SD-JWT disclosures and can be withheld independently of other elements.
    fun fixedPaths(claims: Map<String, PresentationClaim>): Set<String> {
        val required = claims.filterKeys { it in requiredPaths }.values.flatMapTo(mutableSetOf()) { it.disclosures }
        return requiredPaths + claims.filterValues { it.disclosures.isNotEmpty() && required.containsAll(it.disclosures) }.keys
    }
}

/**
 * OpenID4VP §6.1 asks wallets to ignore duplicate queries for one claim. Identical filters
 * already share one path token. Ignore a conflicting later filter and any whole alternative
 * that needs it. Dropping just that claim from an alternative would weaken the request.
 */
internal fun CredentialQuery.withoutConflictingClaimFilters(): CredentialQuery? {
    val claims = claims ?: return this
    val first = claims.distinctBy { it.path }
    if (first.size == claims.size) return this
    val filters = first.associate { it.path to it.values.orEmpty().toSet() }
    val retained = claims.filter { it.values.orEmpty().toSet() == filters.getValue(it.path) }
    if (retained.size == claims.size) return this
    val ids = retained.mapTo(mutableSetOf()) { it.id }
    val sets = claimSets?.filter { ids.containsAll(it) }
    if (sets != null && sets.isEmpty()) return null
    return copy(claims = retained, claimSets = sets)
}

private fun CredentialQuery.claimSelectionPlan(): ClaimSelectionPlan {
    val claims = claims.orEmpty()
    val sets = claimSets
    if (sets.isNullOrEmpty()) return ClaimSelectionPlan(listOf(claims.mapTo(linkedSetOf()) { it.pathKey() }))
    val paths = claims.associate { it.id to it.pathKey() }
    return ClaimSelectionPlan(sets.map { ids -> ids.mapTo(linkedSetOf()) { paths.getValue(it) } })
}

private fun ClaimsQuery.pathKey(): String = path.joinToString(".")
