package id.walt.credentials.status

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlin.time.Instant

/** Issuer meaning, separate from freshness, check failures and verifier acceptance. */
@Serializable
enum class StatusMeaning {
    /** The checked purpose is clear. Check freshness, coverage and later failures separately. */
    CLEAR,
    /** Revocation was reported. Preserve this warning even if a later check conflicts. */
    REVOKED,
    /** Token Status List invalid. This can change on a later check. */
    INVALID,
    /** Suspension was reported. A later check can lift it. */
    SUSPENDED,
    /** The issuer indicates the credential should be refreshed. */
    REFRESH,
    /** Inspect the typed value and apply the issuer profile before displaying a meaning. */
    APPLICATION_SPECIFIC,
    /** The supported draft assigns no current meaning to this code. */
    RESERVED,
}

/** Profile used to interpret one status reference and its value. */
@Serializable
enum class StatusProtocol {
    /** IETF Token Status List with a numeric status code. */
    TOKEN_STATUS_LIST,
    /** One-bit status in the supported mobile security object profile. */
    ISO_MSO_STATUS_LIST,
    /** Revocation by membership in the identifier list referenced by the mobile security object. */
    ISO_MSO_IDENTIFIER_LIST,
    /** W3C Bitstring Status List 1.0 with an explicit purpose. */
    BITSTRING_STATUS_LIST,
    /** Legacy W3C Status List 2021 with a Boolean value. */
    STATUS_LIST_2021,
}

/**
 * Numeric status under [Token Status List draft
 * 21](https://www.ietf.org/archive/id/draft-ietf-oauth-status-list-21.html#section-7.1). Preserve unfamiliar
 * codes.
 */
@Serializable(with = TokenStatusSerializer::class)
sealed interface TokenStatus {
    /** Exact numeric list value. Preserve it even when the meaning is unknown. */
    val code: UByte

    /** Codes with a defined interpretation in the supported draft. */
    enum class Known(
        /** Exact numeric list value. */
        override val code: UByte,
    ) : TokenStatus {
        /** No adverse flag for this purpose. */
        CLEAR(0u),
        /** Invalid at check time. The issuer can change this later. */
        INVALID(1u),
        /** Suspended at check time. */
        SUSPENDED(2u),
    }
    /** Codes 3 and 12 through 15 require an application profile. */
    class ApplicationSpecific private constructor(
        /** Preserve the original numeric value for policy and review. */
        override val code: UByte,
    ) : TokenStatus {
        init { require(code.toInt() == 3 || code.toInt() in 12..15) }
        /** Compare application-specific codes by their numeric value. */
        override fun equals(other: Any?) = other is ApplicationSpecific && code == other.code
        /** Hash of the numeric code. */
        override fun hashCode() = code.hashCode()
        /** Obtain values through [TokenStatus.fromCode]. */
        companion object { internal fun create(code: UByte) = ApplicationSpecific(code) }
    }
    /** Codes 4 through 11 and 16 through 255 have no assigned meaning here. */
    class Reserved private constructor(
        /** Preserve the original numeric value for policy and review. */
        override val code: UByte,
    ) : TokenStatus {
        init { require(code.toInt() in 4..11 || code.toInt() in 16..255) }
        /** Compare reserved codes by their numeric value. */
        override fun equals(other: Any?) = other is Reserved && code == other.code
        /** Hash of the numeric code. */
        override fun hashCode() = code.hashCode()
        /** Obtain values through [TokenStatus.fromCode]. */
        companion object { internal fun create(code: UByte) = Reserved(code) }
    }

    /** Interpret numeric status values. */
    companion object {
        /** Preserve every byte, including application-specific and reserved codes. */
        fun fromCode(code: UByte): TokenStatus = when (code.toInt()) {
            0 -> Known.CLEAR
            1 -> Known.INVALID
            2 -> Known.SUSPENDED
            3, in 12..15 -> ApplicationSpecific.create(code)
            else -> Reserved.create(code)
        }
    }
}

/**
 * Revocation reported by a one-bit status list or an identifier list for the mobile security object in
 * [ISO/IEC 18013-5 edition 2](https://www.iso.org/standard/91081.html).
 */
@Serializable
enum class MsoStatus {
    /** The revocation bit is unset or the identifier is absent from the verified list. */
    CLEAR,
    /** The revocation bit is set or the identifier appears in the verified list. */
    REVOKED,
}

/**
 * Purpose from a [W3C Bitstring Status List
 * entry](https://www.w3.org/TR/vc-bitstring-status-list/#bitstringstatuslistentry). Preserve extensions for
 * profile-specific handling.
 */
@Serializable(with = BitstringPurposeSerializer::class)
sealed interface BitstringPurpose {
    /** Exact, case-sensitive issuer purpose. */
    val value: String
    /** Standard purposes for this profile. */
    enum class Known(
        /** Case-sensitive purpose string. */
        override val value: String,
    ) : BitstringPurpose {
        /** Irreversible revocation flag. */
        REVOCATION("revocation"),
        /** Reversible suspension flag. */
        SUSPENSION("suspension"),
        /** Request to refresh the credential. */
        REFRESH("refresh"),
        /** Interpret the numeric value using the issuer profile. */
        MESSAGE("message"),
    }
    /** A nonblank purpose outside this profile’s known set. */
    class Extension private constructor(
        /** Exact purpose supplied by the issuer. */
        override val value: String,
    ) : BitstringPurpose {
        init { require(value.isNotBlank() && Known.entries.none { it.value == value }) }
        /** Compare exact Bitstring purpose names. */
        override fun equals(other: Any?) = other is Extension && value == other.value
        /** Hash of the case-sensitive purpose. */
        override fun hashCode() = value.hashCode()
        /** Obtain values through [BitstringPurpose.fromValue]. */
        companion object { internal fun create(value: String) = Extension(value) }
    }
    /** Interpret issuer purpose strings. */
    companion object {
        /** Match exactly, preserve unknown names and reject blank input. */
        fun fromValue(value: String): BitstringPurpose = Known.entries.firstOrNull { it.value == value } ?: Extension.create(value)
    }
}

/**
 * Purpose from a [legacy Status List 2021 entry](https://www.w3.org/TR/2023/WD-vc-status-list-20230427/).
 * Preserve extensions for profile-specific handling.
 */
@Serializable(with = LegacyPurposeSerializer::class)
sealed interface LegacyPurpose {
    /** Exact, case-sensitive issuer purpose. */
    val value: String
    /** Standard purposes for this profile. */
    enum class Known(
        /** Case-sensitive purpose string. */
        override val value: String,
    ) : LegacyPurpose {
        /** Irreversible revocation flag. */
        REVOCATION("revocation"),
        /** Reversible suspension flag. */
        SUSPENSION("suspension"),
    }
    /** A nonblank purpose outside this profile’s known set. */
    class Extension private constructor(
        /** Exact purpose supplied by the issuer. */
        override val value: String,
    ) : LegacyPurpose {
        init { require(value.isNotBlank() && Known.entries.none { it.value == value }) }
        /** Compare exact legacy purpose names. */
        override fun equals(other: Any?) = other is Extension && value == other.value
        /** Hash of the case-sensitive purpose. */
        override fun hashCode() = value.hashCode()
        /** Obtain values through [LegacyPurpose.fromValue]. */
        companion object { internal fun create(value: String) = Extension(value) }
    }
    /** Interpret issuer purpose strings. */
    companion object {
        /** Match exactly, preserve unknown names and reject blank input. */
        fun fromValue(value: String): LegacyPurpose = Known.entries.firstOrNull { it.value == value } ?: Extension.create(value)
    }
}

/** Dated value within its owning entry. No duplicated identity, protocol, purpose or meaning. */
@Serializable
class Observation<out V : Any> internal constructor(
    /** Typed list value for this reference. */
    val value: V,
    /** Time of the observation. A later failed attempt does not move it. */
    val checkedAt: Instant,
    /** Exclusive end of freshness, bounded by [validUntil][Observation.validUntil] when present. */
    val freshUntil: Instant,
    /** Exclusive validity bound when available. Validity does not extend freshness. */
    val validUntil: Instant? = null,
) {
    init { require(validUntil == null || freshUntil <= validUntil) }
    /** True from [checkedAt] inclusive to [freshUntil] exclusive. Check the latest attempt separately. */
    fun isFresh(at: Instant): Boolean = checkedAt <= at && at < freshUntil
    internal fun historical(at: Instant) = Observation(value, checkedAt, minOf(freshUntil, at), validUntil)
    /** Compare the typed value and all time bounds. */
    override fun equals(other: Any?) = other is Observation<*> && value == other.value && checkedAt == other.checkedAt &&
        freshUntil == other.freshUntil && validUntil == other.validUntil
    /** Includes the value and observation times. */
    override fun hashCode() = listOf(value, checkedAt, freshUntil, validUntil).hashCode()
}

/** Latest attempt for one supported reference. A failure or conflict can retain an older warning. */
@OptIn(ExperimentalSerializationApi::class)
@JsonClassDiscriminator("type")
@Serializable
sealed interface Check<out V : Any> {
    /** No check result is available to this reader. */
    @Serializable @SerialName("not_checked")
    data object NotChecked : Check<Nothing>
    /** Latest check produced an observation. Evaluate freshness at display time. */
    @Serializable @SerialName("observed")
    class Observed<out V : Any> internal constructor(
        /** Dated result of the most recent successful check. */
        val observation: Observation<V>,
    ) : Check<V> {
        /** Compare the complete dated observation. */
        override fun equals(other: Any?) = other is Observed<*> && observation == other.observation
        /** Hash of the dated observation. */
        override fun hashCode() = observation.hashCode()
    }
    /** The latest attempt failed. Keep any earlier observation with its original time. */
    @Serializable @SerialName("failed")
    class Failed<out V : Any> internal constructor(
        /** Time of the latest attempt, independent of the original observation time. */
        val attemptedAt: Instant,
        /** Category of the failed check, with timing information when known. */
        val cause: CheckFailure,
        /** Earlier dated value, if retained. Keep its time and any adverse warning visible. */
        val previous: Observation<V>? = null,
    ) : Check<V> {
        /** Compare the attempt time, cause and retained observation. */
        override fun equals(other: Any?) = other is Failed<*> && attemptedAt == other.attemptedAt && cause == other.cause && previous == other.previous
        /** Includes both the failure and any previous evidence. */
        override fun hashCode() = listOf(attemptedAt, cause, previous).hashCode()
    }
    /** The latest response contradicts a retained irreversible warning. */
    @Serializable @SerialName("conflict")
    class Conflict<out V : Any> internal constructor(
        /** Time of the latest attempt, independent of the original observation time. */
        val attemptedAt: Instant,
        /** Original irreversible observation with its check time. */
        val retained: Observation<V>,
    ) : Check<V> {
        /** Compare the attempt time and the original warning. */
        override fun equals(other: Any?) = other is Conflict<*> && attemptedAt == other.attemptedAt && retained == other.retained
        /** Includes the attempt time and retained observation. */
        override fun hashCode() = 31 * attemptedAt.hashCode() + retained.hashCode()
    }
}

/** Returns the most recent retained value, including historical evidence after failure or conflict. */
fun <V : Any> Check<V>.lastObservation(): Observation<V>? = when (this) {
    Check.NotChecked -> null
    is Check.Observed -> observation
    is Check.Failed -> previous
    is Check.Conflict -> retained
}

/** Reason a check could not supply a new trusted observation. A previous observation can still exist. */
@Serializable(with = CheckFailureSerializer::class)
sealed interface CheckFailure {
    /**
     * The credential is not yet valid. Retry no earlier than [validFrom].
     *
     * @constructor Supply the credential’s inclusive validity start.
     */
    @Serializable data class NotYetValid(
        /** Earliest validity instant for this credential. */
        val validFrom: Instant,
    ) : CheckFailure
    /**
     * The transport is throttled. Honor [retryAt] and the host retry policy.
     *
     * @constructor Supply the earliest known retry instant, or null when unknown.
     */
    @Serializable data class RateLimited(
        /** Earliest known retry time, or null if unspecified. */
        val retryAt: Instant? = null,
    ) : CheckFailure
    /** Other failure categories. Separate transport retries from evidence and authorization problems. */
    @Serializable enum class Reason : CheckFailure {
        /** Credential validity has ended. */
        CREDENTIAL_EXPIRED,
        /** List retrieval failed. Retry according to host policy. */
        TRANSPORT,
        /** A request or resolution exceeded its budget. */
        TIMEOUT,
        /** The credential or its reference could not be authenticated. */
        REFERENCE_UNAUTHENTICATED,
        /** The proof type cannot be checked by this resolver. */
        UNSUPPORTED_PROOF,
        /** Signature verification failed. */
        INVALID_SIGNATURE,
        /** The signer was not authorized for this list. */
        UNAUTHORIZED_SIGNER,
        /** Signed validity constraints failed. */
        INVALID_VALIDITY,
        /** The list, response or index could not be interpreted for this reference. */
        INVALID_LIST,
        /** A processing or size limit was exceeded. */
        RESOURCE_LIMIT,
    }
}

/** Stable category for interchange. Inspect the typed failure for any retry or validity time. */
val CheckFailure.code: String get() = when (this) {
    is CheckFailure.NotYetValid -> "NOT_YET_VALID"
    is CheckFailure.RateLimited -> "RATE_LIMITED"
    is CheckFailure.Reason -> name
}

/** Why one advertised reference could not be interpreted. */
@Serializable
enum class ReferenceProblem {
    /** A reference lacks required fields or has invalid values. */
    MALFORMED,
    /** This reference exceeds a configured processing bound. */
    RESOURCE_LIMIT,
    /** References disagree about how the same locator should be interpreted. */
    CONFLICTING_REFERENCE,
}
/** Why discovery could not establish the complete set of advertised references. */
@Serializable
enum class DiscoveryProblem {
    /** The status container or its signed source could not be read. */
    MALFORMED_CONTAINER,
    /** The container exceeded a processing limit. Discovery could not safely enumerate the references. */
    RESOURCE_LIMIT,
}

/** One discovered reference. The resolver binds its identity, profile and typed value together. */
@Serializable(with = CredentialStatusEntrySerializer::class)
sealed class CredentialStatusEntry {
    /** Opaque identity within this credential. Match by ID rather than array position. */
    abstract val referenceId: String

    /** Token Status List entry with an exact numeric result. */
    @Serializable
    class Token internal constructor(
        /** Opaque identity within this credential. */
        override val referenceId: String,
        /** Latest attempt and any retained observation for this reference. */
        val check: Check<TokenStatus>,
    ) : CredentialStatusEntry() {
        init { require(referenceId.isNotBlank()); require(check !is Check.Conflict || irreversible) }
    }
    /** One revocation reference from the mobile security object, with its own list and check. */
    @Serializable
    class Mso internal constructor(
        /** Opaque identity within this credential. */
        override val referenceId: String,
        /** Latest attempt and any retained observation for this reference. */
        val check: Check<MsoStatus>,
        /** The MSO’s one-bit status list or identifier list. Older records default to the one-bit list. */
        val protocol: StatusProtocol = StatusProtocol.ISO_MSO_STATUS_LIST,
    ) : CredentialStatusEntry() {
        internal constructor(referenceId: String, check: Check<MsoStatus>) : this(referenceId, check, StatusProtocol.ISO_MSO_STATUS_LIST)
        init {
            require(protocol == StatusProtocol.ISO_MSO_STATUS_LIST || protocol == StatusProtocol.ISO_MSO_IDENTIFIER_LIST)
            require(referenceId.isNotBlank())
            require(check !is Check.Conflict || irreversible)
        }
    }
    /** W3C Bitstring entry with a purpose-specific numeric value. */
    @Serializable
    class Bitstring internal constructor(
        /** Opaque identity within this credential. */
        override val referenceId: String,
        /** Issuer purpose used to interpret the value. */
        val purpose: BitstringPurpose,
        /** Latest attempt and any retained observation for this reference. */
        val check: Check<UByte>,
    ) : CredentialStatusEntry() {
        init { require(referenceId.isNotBlank()); require(check !is Check.Conflict || irreversible) }
    }
    /** Legacy Status List 2021 entry with a purpose-specific Boolean flag. */
    @Serializable
    class Legacy internal constructor(
        /** Opaque identity within this credential. */
        override val referenceId: String,
        /** Issuer purpose used to interpret the value. */
        val purpose: LegacyPurpose,
        /** Latest attempt and any retained observation for this reference. */
        val check: Check<Boolean>,
    ) : CredentialStatusEntry() {
        init { require(referenceId.isNotBlank()); require(check !is Check.Conflict || irreversible) }
    }
    /** An advertised method outside the resolver’s supported profiles. */
    @Serializable
    class Unsupported internal constructor(
        /** Opaque identity within this credential. */
        override val referenceId: String,
        /** Advertised method identifier. Treat it as untrusted input. */
        val method: String,
    ) : CredentialStatusEntry() {
        init { require(referenceId.isNotBlank() && method.isNotBlank()) }
    }
    /** A reference that could not be parsed or safely processed. */
    @Serializable
    class Malformed internal constructor(
        /** Opaque identity within this credential. */
        override val referenceId: String,
        /** Reason this reference could not be checked. */
        val problem: ReferenceProblem,
    ) : CredentialStatusEntry() {
        init { require(referenceId.isNotBlank()) }
    }

    /** Compare identity, profile and all typed evidence, including dates. */
    final override fun equals(other: Any?): Boolean = other is CredentialStatusEntry && referenceId == other.referenceId && when (this) {
        is Token -> other is Token && check == other.check
        is Mso -> other is Mso && protocol == other.protocol && check == other.check
        is Bitstring -> other is Bitstring && purpose == other.purpose && check == other.check
        is Legacy -> other is Legacy && purpose == other.purpose && check == other.check
        is Unsupported -> other is Unsupported && method == other.method
        is Malformed -> other is Malformed && problem == other.problem
    }
    /** Hash identity and the evidence used by equality. */
    final override fun hashCode(): Int = 31 * referenceId.hashCode() + when (this) {
        is Token -> check.hashCode()
        is Mso -> 31 * protocol.hashCode() + check.hashCode()
        is Bitstring -> 31 * purpose.hashCode() + check.hashCode()
        is Legacy -> 31 * purpose.hashCode() + check.hashCode()
        is Unsupported -> method.hashCode()
        is Malformed -> problem.hashCode()
    }
}

/** Discovery can find zero or more references or fail to enumerate the container. Absence cannot prove clear status. */
@Serializable(with = CredentialStatusSerializer::class)
sealed interface CredentialStatus {
    /** Discovery succeeded. Inspect each entry, including unsupported and malformed references. */
    class References internal constructor(entries: List<CredentialStatusEntry>) : CredentialStatus {
        /** Detached entries in discovery order. An empty list means no reference was provided. */
        val entries: List<CredentialStatusEntry> = StatusListSnapshot(entries)
        init { require(this.entries.map { it.referenceId }.distinct().size == this.entries.size) }
        /** Compare the entries in discovery order. For consent, use the evaluated advisory revision. */
        override fun equals(other: Any?) = other is References && entries == other.entries
        /** Hash of the ordered entries. */
        override fun hashCode() = entries.hashCode()
    }
    /**
     * Discovery failed. Show the limitation even though [entries] is empty.
     *
     * @constructor Supply the reason the complete reference set could not be established.
     */
    @Serializable
    data class DiscoveryFailed(
        /** Why discovery could not enumerate all references. */
        val problem: DiscoveryProblem,
    ) : CredentialStatus

    /** Build the successful-discovery variant. */
    companion object {
        /** Copy [entries] in order. Reject duplicate reference IDs. An empty list means no references. */
        fun references(entries: List<CredentialStatusEntry> = emptyList()): CredentialStatus = References(entries)
    }
}

/** Enumerate entries. Also check for [CredentialStatus.DiscoveryFailed], which returns an empty list here. */
val CredentialStatus.entries: List<CredentialStatusEntry> get() = when (this) {
    is CredentialStatus.References -> entries
    is CredentialStatus.DiscoveryFailed -> emptyList()
}

/**
 * Failure carrying a typed [reason]. Keep the underlying cause private.
 *
 * @constructor Supply the status failure and an optional diagnostic cause.
 */
class CredentialStatusException(
    /** Safe category and timing information, independent of exception text. */
    val reason: CheckFailure,
    cause: Throwable? = null,
) : Exception(reason.code, cause)

/** A detached read-only collection: downcasts cannot mutate the validated snapshot. */
internal class StatusListSnapshot<T>(values: Collection<T>) : AbstractList<T>() {
    private val values = values.toList()
    override val size: Int get() = values.size
    override fun get(index: Int): T = values[index]
}
