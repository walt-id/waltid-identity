package id.walt.wallet2.mobile.credentials

import id.walt.did.dids.DidService
import id.walt.did.dids.resolver.LocalResolver

/** Foreground authorization for the managed wallet's automatic background status checks. */
public enum class CredentialStatusMaintenancePreference {
    /** Remove the opt-in and retire its current authorization. */
    OFF,
    /** Preserve an existing opt-in while retiring its active authorization. */
    PAUSED,
    /** Permit work for this wallet under its current or a new authorization. */
    ENABLED,
}

/**
 * A foreground preference and the opaque binding an authorized host can persist privately.
 *
 * @property preference The preference committed to the managed wallet.
 * @property binding The opaque grant for the current wallet, present only when enabled.
 */
public class CredentialStatusMaintenanceEnrollment internal constructor(
    public val preference: CredentialStatusMaintenancePreference,
    public val binding: String?,
)

/** Result of one due-only pass. It contains no wallet, credential, endpoint, or key identifiers. */
public sealed interface CredentialStatusMaintenanceResult {
    /**
     * Redacted progress from one pass, including work committed before the SDK budget expired.
     *
     * @property checked Completed attempts, including attempts with per-credential errors.
     * @property unchanged Entries that required no new observation or lost a concurrent update.
     * @property remaining Entries deferred or left unexamined in this inventory rotation.
     * @property hasNewNotice Whether this pass committed a new retainable adverse change.
     */
    public data class Finished(
        public val checked: Int,
        public val unchanged: Int,
        public val remaining: Int,
        public val hasNewNotice: Boolean = false,
    ) : CredentialStatusMaintenanceResult

    /** A transient platform/storage failure or the end of the operation's execution budget. */
    public data object Deferred : CredentialStatusMaintenanceResult

    /** The granted wallet is missing, incompatible, or no longer authorized under this binding. */
    public data object Ineligible : CredentialStatusMaintenanceResult
}

internal interface StatusEnrollment {
    fun retire()
    fun get(): CredentialStatusMaintenanceEnrollment?
    fun reconcile(automaticChecks: Boolean, resumePaused: Boolean): CredentialStatusMaintenanceEnrollment?
    fun set(preference: CredentialStatusMaintenancePreference): CredentialStatusMaintenanceEnrollment?
}

// Bump the version if the built-in status authorization or resolver configuration changes.
internal suspend fun managedCredentialStatusTrustPolicy(): String? {
    val methods = DidService.resolverMethods.toMap()
    val resolver = methods.values.distinct().singleOrNull() as? LocalResolver ?: return null
    if (resolver.getSupportedMethods().getOrNull() != methods.keys) return null
    return "waltid.mobile.status.v1:" + methods.keys.sorted().joinToString(",")
}
