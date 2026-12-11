package id.walt.credentials.status

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.time.Instant

/** Headline at the evaluation instant. Check coverage, freshness and failures before claiming a clear result. */
@Serializable
enum class CredentialStatusKind {
    /** Discovery succeeded with no status references. */
    NOT_PROVIDED,
    /** References exist but no observation is available yet. */
    NOT_CHECKED,
    /** The observed revocation references are clear. */
    NOT_REVOKED,
    /** The observed suspension references are clear. */
    NOT_SUSPENDED,
    /** The supported observations are clear across their purposes. */
    CHECKED,
    /** Revocation was observed. Check whether this warning is historical. */
    REVOKED,
    /** A Token Status List reported invalid. This can change. */
    INVALID,
    /** Suspension was observed. Check again for recovery. */
    SUSPENDED,
    /** At least one observation has exceeded its freshness bounds. */
    OUT_OF_DATE,
    /** Discovery or a check failed without a usable headline. */
    UNAVAILABLE,
    /** A reference, signer, list or validity check could not be authenticated. */
    UNVERIFIED,
    /** At least one method or proof cannot be checked. */
    UNSUPPORTED,
    /** Some evidence exists but coverage is incomplete. */
    PARTIAL,
    /** A refresh signal, reserved code or application-specific value needs interpretation. */
    NEEDS_REVIEW,
}
/** Compact warning category for a row. Use the full assessment for details and consent. */
@Serializable
enum class CredentialStatusIssue {
    /** No compact warning. Includes absent and unchecked status. */
    NONE,
    /** Show a revocation warning. */
    REVOKED,
    /** Show the issuer’s invalid signal. */
    INVALID,
    /** Show a suspension warning. */
    SUSPENDED,
    /** Show that evidence is stale. */
    OUT_OF_DATE,
    /** Show incomplete, unavailable or unverified evidence. */
    UNCERTAIN,
    /** Indicate an unsupported method or proof. */
    UNSUPPORTED,
    /** Show that interpretation is needed. */
    NEEDS_REVIEW,
}
/** Time bounds of retained observations, independent of coverage and the latest attempt. */
@Serializable
enum class CredentialStatusFreshness {
    /** No observation is available. */
    UNKNOWN,
    /** All retained observations are within their freshness intervals. */
    FRESH,
    /** At least one observation is outside its freshness interval. */
    STALE,
}
/** Possible manual action. Apply host policy before initiating network work. */
@Serializable
enum class CredentialStatusRefreshAction {
    /** No checkable reference at this instant. */
    NONE,
    /** At least one reference is eligible for checking. */
    CHECK,
    /** Some work is eligible after a failure or conflict. */
    RETRY,
}
/** How much evidence is available. Coverage does not imply freshness or successful delivery. */
@Serializable
enum class CredentialStatusCoverage {
    /** No reference has an observation. */
    NONE,
    /**
     * All references have observations without unsupported, malformed, conflicting or unverified evidence. A
     * transient failure may still be present.
     */
    COMPLETE,
    /** Observations exist but coverage is incomplete. */
    PARTIAL,
}

/** A fixed-time assessment owns the derivation; no caller can supply a competing presentation. */
class StatusAssessment private constructor(
    /** Source evidence for this assessment. */
    val status: CredentialStatus,
    /** Instant used to compute freshness and available actions. */
    val evaluatedAt: Instant,
) {
    /** Display facts derived at [evaluatedAt]. */
    val presentation: CredentialStatusPresentation = CredentialStatusPresentation.derive(status, evaluatedAt)
    /** Constructs assessments through [assess]. */
    companion object { internal fun create(status: CredentialStatus, at: Instant) = StatusAssessment(status, at) }
}
/** Evaluate this evidence locally at [at]. Reassess after time passes or evidence changes. */
fun CredentialStatus.assess(at: Instant): StatusAssessment = StatusAssessment.create(this, at)
/** Derive the display facts and review revision at [at] without network access. */
fun CredentialStatus.presentation(at: Instant): CredentialStatusPresentation = assess(at).presentation

/** Immutable domain projection. Decoded wire data never becomes an authoritative assessment. */
class CredentialStatusPresentation private constructor(
    /** Primary display meaning. A retained adverse warning takes precedence over less severe results. */
    val kind: CredentialStatusKind,
    /** Compact warning. NONE can include an unchecked credential. */
    val issue: CredentialStatusIssue,
    /** Whether the retained observations are current at the evaluation instant. */
    val freshness: CredentialStatusFreshness,
    /** Eligible manual action, subject to host policy and execution limits. */
    val action: CredentialStatusRefreshAction,
    /** Oldest successful check time among retained observations, or null if none. */
    val lastCheckedAt: Instant?,
    /** Latest failed or conflicting attempt, when present. */
    val lastAttemptAt: Instant?,
    /** Most recent check failure. Inspect individual references for simultaneous failures and conflicts. */
    val failure: CheckFailure?,
    purposes: List<String>,
    /** Whether all references have usable observations. Freshness is separate. */
    val coverage: CredentialStatusCoverage,
    references: List<CredentialStatusReferencePresentation>,
    /**
     * Opaque comparison for holder review. Binds each reference, value, warning and freshness. Reordering or
     * changing only check timestamps preserves it. Carry it unchanged and renew consent when your own display
     * policy changes.
     */
    val advisoryRevision: String,
    /** True when the primary adverse warning relies on historical evidence. */
    val lastKnown: Boolean,
    /** Reason the signed container could not be enumerated, if discovery failed. */
    val discoveryProblem: DiscoveryProblem?,
) {
    /** Sorted, distinct purpose keys for localization. Extension purposes can share the key `other`. */
    val purposes: List<String> = StatusListSnapshot(purposes)
    /** Display facts for each discovered reference, retaining its stable identity. */
    val references: List<CredentialStatusReferencePresentation> = StatusListSnapshot(references)

    /** Copy the evaluated facts for transport. Use the underlying evidence when a new evaluation is needed. */
    fun toData(): CredentialStatusPresentationData = CredentialStatusPresentationData(
        kind, issue, freshness, action, advisoryRevision, lastKnown, lastCheckedAt, lastAttemptAt, failure,
        purposes, coverage, references, discoveryProblem,
    )
    /** Compare all display facts, including dates. Compare [advisoryRevision] separately for consent. */
    override fun equals(other: Any?) = other is CredentialStatusPresentation && toData() == other.toData()
    /** Includes dates and all other display facts used for equality. */
    override fun hashCode() = toData().hashCode()

    /** Derives presentations through [assess] and [presentation]. */
    companion object {
        internal fun derive(status: CredentialStatus, at: Instant): CredentialStatusPresentation {
            val entries = status.entries
            val observed = entries.filter { it.lastObservation() != null }
            val failures = entries.mapNotNull { it.failure }
            val unsupported = entries.any { it is CredentialStatusEntry.Unsupported || it.failure == CheckFailure.Reason.UNSUPPORTED_PROOF }
            val unverified = failures.any { it in verificationFailures }
            val broken = status is CredentialStatus.DiscoveryFailed || entries.any { it is CredentialStatusEntry.Malformed || it.hasConflict }
            fun primary(meaning: StatusMeaning) = observed.filter { it.meaning == meaning }.let { matches ->
                matches.firstOrNull { it.lastObservation()?.isFresh(at) == true } ?: matches.firstOrNull()
            }
            val adverse = primary(StatusMeaning.REVOKED) ?: primary(StatusMeaning.INVALID) ?: primary(StatusMeaning.SUSPENDED)
            val fresh = observed.isNotEmpty() && observed.all { it.lastObservation()?.isFresh(at) == true }
            val complete = entries.isNotEmpty() && observed.size == entries.size && !unsupported && !unverified && !broken
            val purposes = observed.mapNotNull { it.displayPurpose }.distinct().sorted()
            val kind = when {
                adverse?.meaning == StatusMeaning.REVOKED -> CredentialStatusKind.REVOKED
                adverse?.meaning == StatusMeaning.INVALID -> CredentialStatusKind.INVALID
                adverse?.meaning == StatusMeaning.SUSPENDED -> CredentialStatusKind.SUSPENDED
                status is CredentialStatus.DiscoveryFailed -> CredentialStatusKind.UNAVAILABLE
                entries.isEmpty() -> CredentialStatusKind.NOT_PROVIDED
                unverified -> CredentialStatusKind.UNVERIFIED
                observed.isNotEmpty() && !fresh -> CredentialStatusKind.OUT_OF_DATE
                observed.isNotEmpty() && !complete -> CredentialStatusKind.PARTIAL
                observed.any { it.meaning != StatusMeaning.CLEAR } -> CredentialStatusKind.NEEDS_REVIEW
                complete && observed.all { it.purposeName == "suspension" } -> CredentialStatusKind.NOT_SUSPENDED
                complete && observed.all { it.purposeName == "revocation" } -> CredentialStatusKind.NOT_REVOKED
                complete -> CredentialStatusKind.CHECKED
                unsupported -> CredentialStatusKind.UNSUPPORTED
                failures.isNotEmpty() || broken -> CredentialStatusKind.UNAVAILABLE
                else -> CredentialStatusKind.NOT_CHECKED
            }
            val issue = when (kind) {
                CredentialStatusKind.REVOKED -> CredentialStatusIssue.REVOKED
                CredentialStatusKind.INVALID -> CredentialStatusIssue.INVALID
                CredentialStatusKind.SUSPENDED -> CredentialStatusIssue.SUSPENDED
                CredentialStatusKind.OUT_OF_DATE -> CredentialStatusIssue.OUT_OF_DATE
                CredentialStatusKind.UNSUPPORTED -> CredentialStatusIssue.UNSUPPORTED
                CredentialStatusKind.UNAVAILABLE, CredentialStatusKind.UNVERIFIED, CredentialStatusKind.PARTIAL -> CredentialStatusIssue.UNCERTAIN
                CredentialStatusKind.NEEDS_REVIEW -> CredentialStatusIssue.NEEDS_REVIEW
                else -> CredentialStatusIssue.NONE
            }
            val freshness = if (observed.isEmpty()) CredentialStatusFreshness.UNKNOWN else if (fresh) CredentialStatusFreshness.FRESH else CredentialStatusFreshness.STALE
            val coverage = if (complete) CredentialStatusCoverage.COMPLETE else if (observed.isNotEmpty()) CredentialStatusCoverage.PARTIAL else CredentialStatusCoverage.NONE
            val action = if (entries.none { it.isCheckable(at) }) CredentialStatusRefreshAction.NONE
                else if (failures.isNotEmpty() || entries.any { it.hasConflict }) CredentialStatusRefreshAction.RETRY else CredentialStatusRefreshAction.CHECK
            val references = entries.map { it.toPresentation(at) }
            val referenceSemantics = entries.zip(references) { entry, reference ->
                val value = when (entry) {
                    is CredentialStatusEntry.Token -> entry.check.lastObservation()?.value?.code?.toString()
                    is CredentialStatusEntry.Bitstring -> entry.check.lastObservation()?.value?.toString()
                    is CredentialStatusEntry.Legacy -> entry.check.lastObservation()?.value?.toString()
                    else -> null // MSO has only clear and revoked, already captured by result.
                }
                JsonArray(listOf(
                    JsonPrimitive(entry.referenceId), JsonPrimitive(entry.protocol?.name), JsonPrimitive(entry.purposeName),
                    JsonPrimitive(reference.result?.name), JsonPrimitive(value), JsonPrimitive(reference.freshness.name),
                    JsonPrimitive(reference.conflict), JsonPrimitive(reference.problem?.name), JsonPrimitive(reference.method),
                    JsonPrimitive(reference.failure?.code),
                ))
            }.sortedBy { it.toString() }
            val lastKnown = adverse?.lastObservation()?.isFresh(at) == false
            val discoveryProblem = (status as? CredentialStatus.DiscoveryFailed)?.problem
            val semantic = JsonArray(listOf(
                JsonPrimitive(kind.name), JsonPrimitive(issue.name), JsonPrimitive(freshness.name), JsonPrimitive(coverage.name), JsonPrimitive(lastKnown),
                JsonArray(purposes.map(::JsonPrimitive)), JsonArray(referenceSemantics),
                JsonPrimitive(discoveryProblem?.name),
            )).toString()
            val revision = SHA256().digest(semantic.encodeToByteArray()).toHexString()
            return CredentialStatusPresentation(kind, issue, freshness, action,
                observed.mapNotNull { it.lastObservation()?.checkedAt }.minOrNull(),
                entries.mapNotNull { it.lastAttemptAt }.maxOrNull(),
                entries.filter { it.failure != null }.maxByOrNull { requireNotNull(it.lastAttemptAt) }?.failure,
                purposes, coverage, references, revision, lastKnown, discoveryProblem)
        }
    }
}

/**
 * Transport projection of a dated assessment. Never restore decoded display data as trusted evidence.
 *
 * @constructor Use [CredentialStatusPresentation.toData] to keep all facts and the opaque revision consistent.
 */
@Serializable
data class CredentialStatusPresentationData(
    /** Primary display meaning. A retained adverse warning takes precedence over less severe results. */
    val kind: CredentialStatusKind,
    /** Compact warning. NONE can include an unchecked credential. */
    val issue: CredentialStatusIssue,
    /** Whether the retained observations are current at the evaluation instant. */
    val freshness: CredentialStatusFreshness,
    /** Eligible manual action, subject to host policy and execution limits. */
    val action: CredentialStatusRefreshAction,
    /**
     * Opaque comparison for holder review. Binds each reference, value, warning and freshness. Reordering or
     * changing only check timestamps preserves it. Carry it unchanged and renew consent when your own display
     * policy changes.
     */
    val advisoryRevision: String,
    /** True when the primary adverse warning relies on historical evidence. */
    val lastKnown: Boolean,
    /** Oldest successful check time among retained observations, or null if none. */
    val lastCheckedAt: Instant? = null,
    /** Latest failed or conflicting attempt, when present. */
    val lastAttemptAt: Instant? = null,
    /** Most recent check failure. Inspect individual references for simultaneous failures and conflicts. */
    val failure: CheckFailure? = null,
    /** Sorted, distinct purpose keys for localization. Extension purposes can share the key `other`. */
    val purposes: List<String> = emptyList(),
    /** Whether all references have usable observations. Freshness is separate. */
    val coverage: CredentialStatusCoverage = CredentialStatusCoverage.NONE,
    /** Display facts for each discovered reference, retaining its stable identity. */
    val references: List<CredentialStatusReferencePresentation> = emptyList(),
    /** Reason the signed container could not be enumerated, if discovery failed. */
    val discoveryProblem: DiscoveryProblem? = null,
)

/**
 * Interpreted facts for one reference. Join [referenceId] to the typed entry when application policy needs its
 * scalar.
 *
 * @constructor Keep dates, errors, meaning and freshness from the same evaluation.
 */
@Serializable
data class CredentialStatusReferencePresentation(
    /** Opaque identity of the status reference within this credential. */
    val referenceId: String,
    /** Supported list family, if recognized. */
    val protocol: StatusProtocol? = null,
    /** Unrecognized method name, when supplied. */
    val method: String? = null,
    /** Localization key for the reference purpose. Use the typed entry for an extension’s exact name. */
    val purpose: String? = null,
    /** Last observed meaning, including retained or historical evidence. */
    val result: StatusMeaning? = null,
    /** Time of the retained observation, if any. */
    val checkedAt: Instant? = null,
    /** Exclusive end of freshness. An earlier failure may still be visible. */
    val freshUntil: Instant? = null,
    /** Optional exclusive validity bound on the underlying evidence. */
    val validUntil: Instant? = null,
    /** Time of a failed or conflicting attempt. */
    val attemptedAt: Instant? = null,
    /** Failure for this reference. A dated earlier observation can coexist with it. */
    val failure: CheckFailure? = null,
    /** True when a later result contradicts an irreversible earlier observation. */
    val conflict: Boolean = false,
    /** Reason a reference could not be interpreted, when malformed. */
    val problem: ReferenceProblem? = null,
    /** Whether the retained observations are current at the evaluation instant. */
    val freshness: CredentialStatusFreshness = CredentialStatusFreshness.UNKNOWN,
)

private val verificationFailures = setOf(CheckFailure.Reason.INVALID_SIGNATURE, CheckFailure.Reason.REFERENCE_UNAUTHENTICATED,
    CheckFailure.Reason.UNAUTHORIZED_SIGNER, CheckFailure.Reason.INVALID_LIST, CheckFailure.Reason.INVALID_VALIDITY)

private fun CredentialStatusEntry.toPresentation(at: Instant): CredentialStatusReferencePresentation {
    val observation = lastObservation()
    return CredentialStatusReferencePresentation(referenceId, protocol,
        (this as? CredentialStatusEntry.Unsupported)?.method, displayPurpose, meaning,
        observation?.checkedAt, observation?.freshUntil, observation?.validUntil, lastAttemptAt, failure, hasConflict,
        (this as? CredentialStatusEntry.Malformed)?.problem,
        if (observation == null) CredentialStatusFreshness.UNKNOWN else if (observation.isFresh(at)) CredentialStatusFreshness.FRESH else CredentialStatusFreshness.STALE)
}

/** Bounded localization keys, preserving each protocol's purpose vocabulary. */
private val CredentialStatusEntry.displayPurpose: String? get() = when (this) {
    is CredentialStatusEntry.Token -> "token"
    is CredentialStatusEntry.Mso -> "revocation"
    is CredentialStatusEntry.Bitstring -> when (val value = purpose) {
        is BitstringPurpose.Known -> value.value
        is BitstringPurpose.Extension -> "other"
    }
    is CredentialStatusEntry.Legacy -> when (val value = purpose) {
        is LegacyPurpose.Known -> value.value
        is LegacyPurpose.Extension -> "other"
    }
    is CredentialStatusEntry.Unsupported, is CredentialStatusEntry.Malformed -> null
}
