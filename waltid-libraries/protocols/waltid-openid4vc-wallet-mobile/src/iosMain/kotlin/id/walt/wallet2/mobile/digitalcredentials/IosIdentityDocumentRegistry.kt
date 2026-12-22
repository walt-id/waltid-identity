package id.walt.wallet2.mobile.digitalcredentials

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSUserDefaults

/**
 * One mdoc credential projected into Apple's IdentityDocumentServices registration model.
 *
 * Carries document *identity* and *type* only - no claim values, no portrait, no issuer-signed
 * payload, no key material - because the shared App Group container is readable by every process in
 * the group and survives app deletion.
 *
 * @constructor Pair the stable registry ID with the ISO document type. Keep claims out of the shared projection.
 */
@Serializable
public data class IosIdentityDocumentProjectionRecord(
    /**
     * `MobileDocumentRegistration.documentIdentifier` for this credential. Always the wallet's stable
     * [RegistryEntry.registryEntryId].
     */
    public val documentIdentifier: String,
    /** ISO mdoc doctype registered with Apple, for example `org.iso.18013.5.1.mDL`. */
    public val documentType: String,
)

/**
 * Desired IdentityDocumentServices registration state of the one wallet that owns this App Group.
 *
 * One wallet rather than a union of several: Apple hands the provider extension the parsed request,
 * the requesting origin, `sendResponse` and `cancel`, but not the matched registration's
 * `documentIdentifier`, so an extension cannot tell which wallet a request was registered for. The
 * wallet that refreshed last is the active one, and [walletId] identifies the database
 * the extension must open.
 *
 * @constructor Supply all desired registrations for the active wallet. An empty list requests removal of its
 * managed registrations.
 */
@Serializable
public data class IosIdentityDocumentProjectionState(
    /** Wallet whose credentials these registrations resolve to. */
    public val walletId: String,
    /** Desired registrations, one per presentable mdoc credential. */
    public val registrations: List<IosIdentityDocumentProjectionRecord>,
)

/**
 * Outcome of reading the shared projection, with "absent" and "unreadable" kept apart.
 *
 * Reconciliation removes registrations, so only [Published] is authoritative: collapsing the other two
 * into an empty state would unregister every managed document whenever the container is unwritten or
 * corrupt.
 */
public sealed interface IosIdentityDocumentProjectionResult {
    /** No wallet has published a projection into this App Group yet. Apple's store must be left alone. */
    public data object Missing : IosIdentityDocumentProjectionResult

    /**
     * A projection exists but could not be decoded, so the wallet's intent is unknown.
     *
     * @constructor Report the decoding problem. Preserve existing registrations when the intended state is
     * unreadable.
     */
    public data class Malformed(
        /** Decoder message. */
        public val reason: String,
    ) : IosIdentityDocumentProjectionResult

    /**
     * The active wallet's authoritative desired state.
     *
     * An empty [IosIdentityDocumentProjectionState.registrations] instructs the host to remove its
     * managed registrations, including when the holder withdraws cards that remain in the wallet.
     *
     * @constructor Supply the complete desired state, including an explicit empty list for removal.
     */
    public data class Published(
        /** Desired registration state as the wallet published it. */
        public val state: IosIdentityDocumentProjectionState,
    ) : IosIdentityDocumentProjectionResult
}

/**
 * App-to-extension desired-state bridge for Apple's IdentityDocumentServices registration store.
 *
 * This publishes what the wallet *wants* registered; only Swift can talk to
 * `IdentityDocumentProviderRegistrationStore`, so the host app and the provider extension read this
 * state and reconcile Apple's actual registrations against it. The desired state is written regardless
 * of the reported authorization status, so authorizing the provider later lets
 * `performRegistrationUpdates()` rebuild Apple's registry without reissuing any credential.
 *
 * @constructor Select one wallet for the shared App Group. The host reconciles the saved projection with Apple's
 * registration store.
 * @param appGroupIdentifier App Group holding the projection; null disables Apple registration.
 * @param walletId Wallet this registry projects, published with the projection.
 */
@OptIn(ExperimentalForeignApi::class)
public class IosIdentityDocumentRegistry(
    private val appGroupIdentifier: String?,
    private val walletId: String,
) : CredentialRegistry {
    /**
     * Publishes one desired Apple registration per presentable mdoc credential in [records].
     *
     * The published state *replaces* whatever the App Group held, including another wallet's
     * projection - see [IosIdentityDocumentProjectionState].
     *
     * [CredentialRegistrationResult.entryCount] counts desired registrations
     * written, not registrations Apple has accepted, because applying them is Swift's job.
     *
     * [registryId] is unused: Apple's store is keyed by document identifier alone.
     */
    override suspend fun replace(
        registryId: String,
        records: List<RegistryEntry>,
    ): CredentialRegistrationResult = projectionMutex.withLock {
        currentCoroutineContext().ensureActive()
        val group = appGroupIdentifier
            ?: return@withLock CredentialRegistrationResult.Unavailable("An App Group is required")
        // Only mdoc reaches Apple: IdentityDocumentServices registers ISO mobile documents, and an
        // SD-JWT VC has no doctype to register under.
        val projection = records
            .filter { it.format == DigitalCredentialFormat.MDOC }
            .distinctBy { it.registryEntryId }
            .map {
                IosIdentityDocumentProjectionRecord(
                    documentIdentifier = it.registryEntryId,
                    documentType = it.type,
                )
            }

        save(group, projection)
    }

    /**
     * Saves an empty desired set only if the shared projection belongs to this wallet.
     * A missing, malformed or different wallet's projection is left untouched.
     * The host must reconcile a saved result with Identity Document Services.
     */
    override suspend fun withdraw(registryId: String): CredentialRegistrationResult = projectionMutex.withLock {
        currentCoroutineContext().ensureActive()
        val group = appGroupIdentifier
            ?: return@withLock CredentialRegistrationResult.Unavailable("An App Group is required")
        val current = readDesiredRegistrations(group)
        if (current !is IosIdentityDocumentProjectionResult.Published || current.state.walletId != walletId) {
            return@withLock CredentialRegistrationResult.Unavailable("No readable registration for this wallet in the App Group")
        }
        save(group, emptyList())
    }

    private fun save(group: String, projection: List<IosIdentityDocumentProjectionRecord>): CredentialRegistrationResult {
        val persisted = runCatching { writeProjection(group, projection) }
        persisted.exceptionOrNull()?.let { failure ->
            return CredentialRegistrationResult.Unavailable(failure.message ?: "Identity document projection could not be persisted")
        }

        return CredentialRegistrationResult.ProjectionSaved(
            entryCount = projection.size,
            reason = unavailableReason(registrationStatus),
        )
    }

    /** Current iOS platform and registration availability. */
    override val capabilities: DigitalCredentialCapabilities
        get() {
            val status = registrationStatus
            val platformAvailable = ios26Available && status != null && status != IosIdentityDocumentRegistrationStatus.NOT_SUPPORTED
            val reason = unavailableReason(status)
            val registrationAvailable = reason == null
            return DigitalCredentialCapabilities(
                platform = "iOS IdentityDocumentServices",
                platformAvailable = platformAvailable,
                minimumOsVersion = "iOS/iPadOS 26",
                registrationAvailable = registrationAvailable,
                capabilities = listOf(
                    DigitalCredentialCapability(
                        protocol = DigitalCredentialProtocols.ISO_MDOC_ANNEX_C,
                        credentialFormats = listOf(DigitalCredentialFormat.MDOC),
                        requestProtection = listOf(
                            DigitalCredentialRequestProtection.UNSIGNED,
                            DigitalCredentialRequestProtection.READER_AUTHENTICATED,
                        ),
                        responseProtection = listOf(DigitalCredentialResponseProtection.HPKE),
                        supported = registrationAvailable,
                        unsupportedReason = reason,
                    ),
                    DigitalCredentialCapability(
                        protocol = DigitalCredentialProtocols.OPENID4VP_UNSIGNED,
                        credentialFormats = emptyList(),
                        requestProtection = listOf(DigitalCredentialRequestProtection.UNSIGNED),
                        responseProtection = emptyList(),
                        supported = false,
                        unsupportedReason = "IdentityDocumentServices exposes ISO 18013-7 mobile-document requests, not OpenID4VP",
                    ),
                    DigitalCredentialCapability(
                        protocol = DigitalCredentialProtocols.OPENID4VP_SIGNED,
                        credentialFormats = emptyList(),
                        requestProtection = listOf(DigitalCredentialRequestProtection.SIGNED),
                        responseProtection = emptyList(),
                        supported = false,
                        unsupportedReason = "IdentityDocumentServices does not expose OpenID4VP to third-party wallets",
                    ),
                    DigitalCredentialCapability(
                        protocol = DigitalCredentialProtocols.OPENID4VP_MULTISIGNED,
                        credentialFormats = emptyList(),
                        requestProtection = listOf(DigitalCredentialRequestProtection.MULTISIGNED),
                        responseProtection = emptyList(),
                        supported = false,
                        unsupportedReason = "IdentityDocumentServices does not expose OpenID4VP to third-party wallets",
                    ),
                ),
            )
        }

    /** Shared-defaults contract between the wallet core, the iOS host app, and its provider extension. */
    public companion object {
        /** Shared-defaults key for [IosIdentityDocumentProjectionState]. Rebuild the app and extension together. */
        public const val PROJECTION_STATE_KEY: String = "id.walt.wallet.identity-document-projection.v1"
        /**
         * Reads the active wallet's desired state from [appGroupIdentifier].
         *
         * Returns a result rather than a list because both callers - the host app's scene-activation
         * task and Apple's `performRegistrationUpdates()` - run where a thrown error is swallowed, so
         * the missing/malformed/published distinction has to survive in the return value.
         */
        public fun readDesiredRegistrations(appGroupIdentifier: String): IosIdentityDocumentProjectionResult =
            readProjectionState(NSUserDefaults(suiteName = appGroupIdentifier))

        /**
         * Records the runtime registration authorization Swift observed, for [capabilities] to read.
         */
        public fun reportRegistrationStatus(
            appGroupIdentifier: String,
            status: IosIdentityDocumentRegistrationStatus,
        ) {
            NSUserDefaults(suiteName = appGroupIdentifier)
                .setObject(status.storedValue, forKey = REGISTRATION_STATUS_KEY)
        }
        internal const val REGISTRATION_STATUS_KEY: String = "id.walt.wallet.identity-document-registration-status.v1"

        // Wallet replacement can leave two process-local handles draining at the same time.
        private val projectionMutex = Mutex()

        private val projectionJson = Json { ignoreUnknownKeys = true }

        private fun readProjectionState(defaults: NSUserDefaults): IosIdentityDocumentProjectionResult {
            val stored = defaults.stringForKey(PROJECTION_STATE_KEY)
                ?: return IosIdentityDocumentProjectionResult.Missing
            return runCatching {
                projectionJson.decodeFromString(IosIdentityDocumentProjectionState.serializer(), stored)
            }.fold(
                onSuccess = { IosIdentityDocumentProjectionResult.Published(it) },
                onFailure = { failure ->
                    IosIdentityDocumentProjectionResult.Malformed(
                        failure.message ?: "The identity document projection could not be decoded",
                    )
                },
            )
        }
    }

    private val ios26Available: Boolean
        get() = NSProcessInfo.processInfo.operatingSystemVersion.useContents { majorVersion >= 26 }

    private val registrationStatus: IosIdentityDocumentRegistrationStatus?
        get() = appGroupIdentifier
            ?.let { NSUserDefaults(suiteName = it) }
            ?.stringForKey(REGISTRATION_STATUS_KEY)
            ?.let(IosIdentityDocumentRegistrationStatus::fromStoredValue)

    private fun unavailableReason(status: IosIdentityDocumentRegistrationStatus?): String? = when {
        !ios26Available -> "IdentityDocumentServices requires iOS/iPadOS 26"
        appGroupIdentifier == null -> "An App Group is required"
        status == null -> "IdentityDocumentServices runtime status has not been reported"
        status == IosIdentityDocumentRegistrationStatus.NOT_SUPPORTED -> "IdentityDocumentServices is not supported on this device"
        status == IosIdentityDocumentRegistrationStatus.NOT_AUTHORIZED -> "IdentityDocumentServices registration is not authorized"
        status == IosIdentityDocumentRegistrationStatus.NOT_DETERMINED -> "IdentityDocumentServices registration authorization is not determined"
        else -> null
    }

    private fun writeProjection(
        group: String,
        projection: List<IosIdentityDocumentProjectionRecord>,
    ) {
        // The reconciler needs an explicit empty list before it may remove published entries.
        val defaults = NSUserDefaults(suiteName = group)
        val desired = IosIdentityDocumentProjectionState(walletId, projection)
        val encoded = projectionJson.encodeToString(IosIdentityDocumentProjectionState.serializer(), desired)
        defaults.setObject(encoded, forKey = PROJECTION_STATE_KEY)
        check(defaults.stringForKey(PROJECTION_STATE_KEY) == encoded) {
            "Could not read back the desired registrations in the App Group"
        }
    }
}

/**
 * Runtime authorization state of Apple's IdentityDocumentServices provider registration.
 *
 * Mirrors `IdentityDocumentProviderRegistrationStore.Status`, which only Swift can read. Each
 * [storedValue] is the stable identifier written to the shared App Group container, so it is a
 * cross-language wire value and must not be derived from the enum-entry name.
 */
public enum class IosIdentityDocumentRegistrationStatus(
    /** Stable identifier persisted in the shared container. */
    public val storedValue: String,
) {
    /** The user authorized this wallet as an identity-document provider. */
    AUTHORIZED("authorized"),
    /** The user has not yet been asked. */
    NOT_DETERMINED("notDetermined"),
    /** The user declined, or authorization was revoked. */
    NOT_AUTHORIZED("notAuthorized"),
    /** This device cannot act as an identity-document provider. */
    NOT_SUPPORTED("notSupported"),
    ;

    internal companion object {
        fun fromStoredValue(value: String): IosIdentityDocumentRegistrationStatus? =
            entries.firstOrNull { it.storedValue == value }
    }
}
