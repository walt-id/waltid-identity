package id.walt.wallet2.mobile.digitalcredentials

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import androidx.credentials.DigitalCredential
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.registry.digitalcredentials.mdoc.MdocEntry
import androidx.credentials.registry.digitalcredentials.mdoc.MdocField
import androidx.credentials.registry.digitalcredentials.openid4vp.OpenId4VpRegistry
import androidx.credentials.registry.digitalcredentials.sdjwt.SdJwtClaim
import androidx.credentials.registry.digitalcredentials.sdjwt.SdJwtEntry
import androidx.credentials.registry.provider.ClearCredentialRegistryException
import androidx.credentials.registry.provider.ClearCredentialRegistryRequest
import androidx.credentials.registry.provider.ClearCredentialRegistryResponse
import androidx.credentials.registry.provider.RegisterCreationOptionsException
import androidx.credentials.registry.provider.RegisterCreationOptionsRequest
import androidx.credentials.registry.provider.RegisterCreationOptionsResponse
import androidx.credentials.registry.provider.RegisterCredentialsException
import androidx.credentials.registry.provider.RegisterCredentialsRequest
import androidx.credentials.registry.provider.RegisterCredentialsResponse
import androidx.credentials.registry.provider.RegistryManager
import androidx.credentials.registry.provider.digitalcredentials.DigitalCredentialEntry
import androidx.credentials.registry.provider.digitalcredentials.DigitalCredentialRegistry
import androidx.credentials.registry.provider.digitalcredentials.VerificationEntryDisplayProperties
import androidx.credentials.registry.provider.digitalcredentials.VerificationFieldDisplayProperties
import id.walt.cose.coseCompliantCbor
import id.walt.wallet2.mobile.AndroidCredentialPickerDisplay
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Android Credential Manager metadata registry adapter.
 *
 * Credential Manager can retain metadata after process death and reboot. The wallet supplies a type
 * label and the app icon. Claim paths alone support presence queries and require review in the app.
 * Use the wallet's withdrawal operation to remove earlier entries.
 *
 * @constructor Select what the wallet may share with Credential Manager.
 * @param context Android application or activity context.
 * @param includeClaimValues Send eligible decoded scalars for exact matching and display. This can
 * include subject identifiers and nested claims. The picker can summarize compound fields by
 * count. Recognized media remain paths. No values or counts are shown by default.
 * @param fetchRemoteArtwork Allow separate HTTPS requests to credential or issuer artwork servers.
 * These servers can observe the request. The app icon is available without a download.
 */
public class AndroidDigitalCredentialRegistry(
    context: Context,
    includeClaimValues: Boolean = false,
    fetchRemoteArtwork: Boolean = false,
) : CredentialRegistry {
    private val pickerDisplay = AndroidCredentialPickerDisplay(context.applicationContext)
    internal val projection = RegistryProjection.Android(includeClaimValues, fetchRemoteArtwork, pickerDisplay::label)

    // The same adapter can be supplied to wallets with different reader policies. Never mutate
    // configuration on the shared instance. An empty Annex C replacement retires earlier entries.
    internal fun forWallet(annexCEnabled: Boolean): CredentialRegistry =
        if (annexCEnabled) this else object : CredentialRegistry by this {
            override val capabilities: DigitalCredentialCapabilities
                get() = this@AndroidDigitalCredentialRegistry.capabilities.let { current ->
                    current.copy(capabilities = current.capabilities.map {
                        if (it.protocol == DigitalCredentialProtocols.ISO_MDOC_ANNEX_C) {
                            it.copy(supported = false, unsupportedReason = "Configure an Annex C reader policy")
                        } else it
                    })
                }

            override suspend fun replace(registryId: String, records: List<RegistryEntry>): CredentialRegistrationResult =
                this@AndroidDigitalCredentialRegistry.replace(
                    registryId, records, ::registerCredentials, ::fetchRegistryIconBytes, annexCEnabled = false,
                )
        }

    /**
     * Replaces the entries for [registryId], including clearing them for an empty list. Direct callers
     * supply picker text and optional icons, so keep personal details out of [RegistryEntry.display].
     * A direct call publishes both protocols. When opened through Wallet, Annex C receives entries
     * only when a reader policy was configured.
     * If enabled, remote artwork can replace thumbnails after initial publication. A failed replacement
     * can leave earlier entries in one or both registries.
     */
    override suspend fun replace(
        registryId: String,
        records: List<RegistryEntry>,
    ): CredentialRegistrationResult = replace(registryId, records, ::registerCredentials, ::fetchRegistryIconBytes)

    internal suspend fun replace(
        registryId: String,
        records: List<RegistryEntry>,
        publish: suspend (RegisterCredentialsRequest) -> Unit,
        fetchIcon: suspend (String) -> ByteArray?,
        annexCEnabled: Boolean = true,
    ): CredentialRegistrationResult = replacementMutex.withLock {
        currentCoroutineContext().ensureActive()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            presentation = Publication.NONE
            return@withLock CredentialRegistrationResult.Unavailable("The wallet requires Android 11 (API 30)")
        }
        presentation = Publication.NONE
        val result = registerRecords(registryId, records, publish, annexCEnabled)
        if (!projection.fetchRemoteArtwork || !result.available || records.none { it.display.iconPng == null && it.display.cardArt.imageUris.isNotEmpty() }) {
            return@withLock result
        }
        val refreshed = withTimeoutOrNull(RegistryIconFetchTimeoutMs) {
            coroutineScope {
                records.map { record -> async { record.withResolvedThumbnail(fetchIcon) } }.awaitAll()
            }
        } ?: return@withLock result
        val changed = refreshed.indices.any { index ->
            !refreshed[index].display.iconPng.contentEquals(records[index].display.iconPng)
        }
        if (changed) {
            // Optional artwork cannot invalidate the already acknowledged metadata.
            registerRecords(registryId, refreshed, publish, annexCEnabled)
        }
        return@withLock result
    }

    /**
     * Clears the two presentation registries for [registryId]. Other wallets and the app-wide
     * issuance advertisement remain in place. Clearing an already absent registry also succeeds.
     */
    override suspend fun withdraw(registryId: String): CredentialRegistrationResult = withdraw(registryId) { request ->
        publication.publish<ClearCredentialRegistryResponse, ClearCredentialRegistryException> { callback ->
            registryManager.clearCredentialRegistryAsync(request, Runnable::run, callback)
        }
    }

    @OptIn(ExperimentalDigitalCredentialApi::class)
    internal suspend fun withdraw(
        registryId: String,
        clear: suspend (ClearCredentialRegistryRequest) -> Unit,
    ): CredentialRegistrationResult = replacementMutex.withLock {
        currentCoroutineContext().ensureActive()
        val request = ClearCredentialRegistryRequest(
            ClearCredentialRegistryRequest.PerTypeConfig(
                isDeleteAll = false,
                type = DigitalCredential.TYPE_DIGITAL_CREDENTIAL,
                registryIds = listOf(registryId, "$registryId-annex-c"),
            ),
        )
        presentation = Publication.NONE
        try {
            clear(request)
            CredentialRegistrationResult.Applied(0)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            CredentialRegistrationResult.Unavailable(failure.message ?: "Credential Manager could not remove entries")
        }
    }

    /**
     * Advertises OpenID4VCI issuance capability to Credential Manager.
     *
     * Independent of [replace]: creation options describe what the wallet can receive, not which
     * credentials it currently holds.
     */
    @OptIn(ExperimentalDigitalCredentialApi::class)
    override suspend fun registerCreationOptions(): CredentialRegistrationResult =
        registerCreationOptions(::publishCreationOptions)

    @OptIn(ExperimentalDigitalCredentialApi::class)
    internal suspend fun registerCreationOptions(
        publish: suspend (RegisterCreationOptionsRequest) -> Unit,
    ): CredentialRegistrationResult {
        creationRegistrationAvailable = false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return CredentialRegistrationResult.Unavailable("The wallet requires Android 11 (API 30)")
        }
        return runCatching {
            val matcher = applicationContext.assets.open(OPENID4VCI_MATCHER_ASSET).use { it.readBytes() }
            publish(
                object : RegisterCreationOptionsRequest(
                    creationOptions = encodeOpenId4VciCreationOptions(
                        entryId = OPENID4VCI_CREATION_REGISTRY_ID,
                        applicationName = applicationDisplayName(),
                        subtitle = "Save a credential to this wallet",
                        explainer = "Save a credential to this wallet.",
                        icon = applicationIconPng,
                    ),
                    matcher = matcher,
                    type = DigitalCredential.TYPE_DIGITAL_CREDENTIAL,
                    id = OPENID4VCI_CREATION_REGISTRY_ID,
                ) {},
            )
            creationRegistrationAvailable = true
            CredentialRegistrationResult.Applied(1)
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            CredentialRegistrationResult.Unavailable(error.message ?: error::class.simpleName ?: "Creation-option registration failed")
        }
    }

    /** Current Android platform and registry availability. */
    override val capabilities: DigitalCredentialCapabilities
        get() {
            val platformAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            val acknowledged = presentation
            val openIdAvailable = platformAvailable && acknowledged != Publication.NONE
            val annexAvailable = platformAvailable && acknowledged == Publication.BOTH
            val creationAvailable = platformAvailable && creationRegistrationAvailable
            fun reason(available: Boolean, operation: String): String? = when {
                !platformAvailable -> "The wallet requires Android 11 (API 30)"
                !available -> "No successful $operation registration in the latest attempt"
                else -> null
            }
            return DigitalCredentialCapabilities(
                platform = "Android Credential Manager",
                platformAvailable = platformAvailable,
                minimumOsVersion = "Android 11 (API 30)",
                registrationAvailable = annexAvailable,
                capabilities = listOf(
                    DigitalCredentialCapability(
                        protocol = DigitalCredentialProtocols.OPENID4VP_UNSIGNED,
                        credentialFormats = listOf(
                            DigitalCredentialFormat.MDOC,
                            DigitalCredentialFormat.SD_JWT_VC,
                        ),
                        requestProtection = listOf(DigitalCredentialRequestProtection.UNSIGNED),
                        // response_mode=dc_api and dc_api.jwt respectively.
                        responseProtection = listOf(
                            DigitalCredentialResponseProtection.UNENCRYPTED,
                            DigitalCredentialResponseProtection.JWE,
                        ),
                        supported = openIdAvailable,
                        unsupportedReason = reason(openIdAvailable, "OpenID4VP"),
                    ),
                    DigitalCredentialCapability(
                        protocol = DigitalCredentialProtocols.OPENID4VP_SIGNED,
                        credentialFormats = listOf(
                            DigitalCredentialFormat.MDOC,
                            DigitalCredentialFormat.SD_JWT_VC,
                        ),
                        requestProtection = listOf(DigitalCredentialRequestProtection.SIGNED),
                        responseProtection = listOf(
                            DigitalCredentialResponseProtection.UNENCRYPTED,
                            DigitalCredentialResponseProtection.JWE,
                        ),
                        supported = openIdAvailable,
                        unsupportedReason = reason(openIdAvailable, "OpenID4VP"),
                    ),
                    DigitalCredentialCapability(
                        protocol = DigitalCredentialProtocols.OPENID4VP_MULTISIGNED,
                        credentialFormats = listOf(
                            DigitalCredentialFormat.MDOC,
                            DigitalCredentialFormat.SD_JWT_VC,
                        ),
                        requestProtection = listOf(DigitalCredentialRequestProtection.MULTISIGNED),
                        responseProtection = listOf(DigitalCredentialResponseProtection.UNENCRYPTED),
                        supported = false,
                        unsupportedReason = MULTISIGNED_UNSUPPORTED_REASON,
                    ),
                    DigitalCredentialCapability(
                        protocol = DigitalCredentialProtocols.ISO_MDOC_ANNEX_C,
                        credentialFormats = listOf(DigitalCredentialFormat.MDOC),
                        requestProtection = listOf(
                            DigitalCredentialRequestProtection.UNSIGNED,
                            DigitalCredentialRequestProtection.READER_AUTHENTICATED,
                        ),
                        responseProtection = listOf(DigitalCredentialResponseProtection.HPKE),
                        supported = annexAvailable,
                        unsupportedReason = reason(annexAvailable, "Annex C"),
                    ),
                    DigitalCredentialCapability(
                        protocol = DigitalCredentialProtocols.OPENID4VCI_V1,
                        credentialFormats = listOf(
                            DigitalCredentialFormat.MDOC,
                            DigitalCredentialFormat.SD_JWT_VC,
                        ),
                        requestProtection = listOf(DigitalCredentialRequestProtection.UNSIGNED),
                        responseProtection = listOf(DigitalCredentialResponseProtection.UNENCRYPTED),
                        supported = creationAvailable,
                        unsupportedReason = reason(creationAvailable, "creation"),
                    ),
                ),
            )
        }

    @OptIn(ExperimentalSerializationApi::class)
    internal fun encodeAnnexCCredentialDatabase(
        records: List<RegistryEntry>,
    ): ByteArray = coseCompliantCbor.encodeToByteArray(
        AndroidAnnexCCredentialDatabase(
            protocols = listOf(DigitalCredentialProtocols.ISO_MDOC_ANNEX_C),
            credentials = records
                .filter { it.format == DigitalCredentialFormat.MDOC }
                .map { record ->
                    AndroidAnnexCCredential(
                        title = record.display.name,
                        subtitle = record.display.subtitle,
                        bitmap = record.entryIconPng(),
                        mdoc = AndroidAnnexCMdoc(
                            documentId = registryLookupId(record.registryEntryId),
                            docType = record.type,
                            namespaces = record.fields
                                .onEach { require(it.path.size == 2) { "mdoc registry fields require namespace and element paths" } }
                                .groupBy { it.path[0] }
                                .mapValues { (_, fields) ->
                                    fields.associate { field ->
                                        val value = field.matcherValue()
                                        val rawValue = value?.content.orEmpty()
                                        field.path[1] to listOf(
                                            pickerDisplay.label(field.path[1]),
                                            field.displayValue(value).orEmpty(),
                                            rawValue.takeIf { it.length < MAX_MATCHER_VALUE_LENGTH }.orEmpty(),
                                        )
                                    }
                                },
                        ),
                    )
                },
        )
    )
    /**
     * Binary creation-options database understood by Google's OpenID4VCI issuance matcher.
     *
     * Layout matches AndroidX's OpenId4VciRegistry: little-endian JSON offset, then optional icon
     * bytes, then JSON metadata whose package-info icon offsets point into that blob.
     */
    internal fun encodeOpenId4VciCreationOptions(
        entryId: String,
        applicationName: String,
        subtitle: String?,
        explainer: String?,
        icon: ByteArray,
    ): ByteArray {
        val jsonOffset = 4 + icon.size
        val json = buildJsonObject {
            put("entry_id", entryId)
            putJsonArray("entries") {
                add(buildJsonObject {
                    if (subtitle != null) put("subtitle", subtitle)
                    if (explainer != null) {
                        putJsonObject("explainer") {
                            put("default", explainer)
                        }
                    }
                })
            }
            putJsonObject("filter") {
                putJsonObject("Pass") {}
            }
            putJsonArray("preferred_protocols") {
                OPENID4VCI_CREATE_PROTOCOLS.forEach { protocol ->
                    add(JsonPrimitive(protocol))
                }
            }
            putJsonObject("package_info") {
                put("name", applicationName)
                if (icon.isNotEmpty()) {
                    putJsonArray("icon") {
                        add(JsonPrimitive(4))
                        add(JsonPrimitive(4 + icon.size))
                    }
                }
            }
        }.toString().encodeToByteArray()
        return ByteArrayOutputStream(jsonOffset + json.size).use { out ->
            val offsetBytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(jsonOffset).array()
            out.write(offsetBytes)
            out.write(icon)
            out.write(json)
            out.toByteArray()
        }
    }
    private fun RegistryField.matcherValue(): JsonPrimitive? =
        if (projection.includeClaimValues) valueJson.registryScalar() else null

    private fun RegistryField.displayValue(scalar: JsonPrimitive?): String? =
        if (projection.includeClaimValues) pickerDisplay.value(valueJson, scalar) else null

    internal fun RegistryEntry.toAndroidEntry(): DigitalCredentialEntry {
        val display = setOf(
            VerificationEntryDisplayProperties(
                this.display.name,
                this.display.subtitle,
                entryIconBitmap(),
                null,
                null,
            )
        )
        val pickerId = if (projection.includeClaimValues) registryEntryId else registryLookupId(registryEntryId)
        return when (format) {
            DigitalCredentialFormat.MDOC -> MdocEntry(
                docType = type,
                fields = fields.map { field ->
                    require(field.path.size == 2) { "mdoc registry fields require namespace and element paths" }
                    val value = field.matcherValue()
                    MdocField(
                        namespace = field.path[0],
                        identifier = field.path[1],
                        fieldValue = value?.toPlatformValue(),
                        fieldDisplayPropertySet = setOf(
                            VerificationFieldDisplayProperties(pickerDisplay.label(field.path[1]), field.displayValue(value))
                        ),
                    )
                },
                entryDisplayPropertySet = display,
                id = pickerId,
            )

            DigitalCredentialFormat.SD_JWT_VC -> SdJwtEntry(
                verifiableCredentialType = type,
                claims = fields.map { field ->
                    val value = field.matcherValue()
                    SdJwtClaim(
                        path = field.path,
                        value = value?.toPlatformValue(),
                        fieldDisplayPropertySet = setOf(
                            VerificationFieldDisplayProperties(pickerDisplay.label(field.path), field.displayValue(value))
                        ),
                        isSelectivelyDisclosable = field.selectivelyDisclosable,
                    )
                },
                entryDisplayPropertySet = display,
                id = pickerId,
            )
        }
    }
    internal fun advertisedOpenId4VpProtocols(): List<String> = listOf(
        OpenId4VpRegistry.PROTOCOL_OPENID4VP_1_0_SIGNED,
        OpenId4VpRegistry.PROTOCOL_OPENID4VP_1_0_UNSIGNED,
    )

    private val applicationContext: Context = context.applicationContext

    private val registryManager: RegistryManager = RegistryManager.create(applicationContext)

    /** Host app icon shown in the Credential Manager wallet / credential picker. */
    private val applicationIcon: Bitmap = loadApplicationIcon(applicationContext)

    private val applicationIconPng: ByteArray = applicationIcon.toPngBytes()

    // Writes always run in this order. A failed or cancelled second write leaves the first acknowledged.
    private enum class Publication { NONE, OPEN_ID, BOTH }

    @Volatile private var presentation = Publication.NONE
    @Volatile private var creationRegistrationAvailable = false

    private suspend fun registerRecords(
        registryId: String,
        records: List<RegistryEntry>,
        publish: suspend (RegisterCredentialsRequest) -> Unit,
        annexCEnabled: Boolean,
    ): CredentialRegistrationResult {
        return runCatching {
            val entries = records.map { it.toAndroidEntry() }
            // Both signed and unsigned requests are supported. Multisigned requests are unsupported.
            val openId4Vp = OpenId4VpRegistry(
                credentialEntries = entries,
                id = registryId,
                supportedProtocols = advertisedOpenId4VpProtocols(),
            )
            // Same registry bytes, different matcher. See OPENID4VP-MATCHER.md for why AndroidX's
            // embedded matcher cannot serve a transaction data request alongside a second credential.
            publish(
                AndroidOpenId4VpRegistry(
                    id = registryId,
                    credentials = openId4Vp.credentials,
                    matcher = applicationContext.assets.open(OPENID4VP_MATCHER_ASSET).use { it.readBytes() },
                )
            )
            if (presentation == Publication.NONE) presentation = Publication.OPEN_ID
            publish(
                AndroidAnnexCRegistry(
                    id = "$registryId-annex-c",
                    credentials = encodeAnnexCCredentialDatabase(if (annexCEnabled) records else emptyList()),
                    matcher = applicationContext.assets.open(ANNEX_C_MATCHER_ASSET).use { it.readBytes() },
                )
            )
            presentation = Publication.BOTH
            CredentialRegistrationResult.Applied(records.map { it.registryEntryId }.distinct().size)
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            CredentialRegistrationResult.Unavailable(error.message ?: error::class.simpleName ?: "Credential registration failed")
        }
    }

    private suspend fun registerCredentials(request: RegisterCredentialsRequest) {
        publication.publish<RegisterCredentialsResponse, RegisterCredentialsException> { callback ->
            registryManager.registerCredentialsAsync(request, null, Runnable::run, callback)
        }
    }

    private suspend fun publishCreationOptions(request: RegisterCreationOptionsRequest) {
        publication.publish<RegisterCreationOptionsResponse, RegisterCreationOptionsException> { callback ->
            registryManager.registerCreationOptionsAsync(request, null, Runnable::run, callback)
        }
    }

    private fun applicationDisplayName(): String =
        applicationContext.packageManager
            .getApplicationLabel(applicationContext.applicationInfo)
            .toString()
            .ifBlank { applicationContext.packageName }

    private suspend fun RegistryEntry.withResolvedThumbnail(fetchIcon: suspend (String) -> ByteArray?): RegistryEntry {
        if (display.iconPng != null || display.cardArt.imageUris.isEmpty()) return this
        val png = RegistryIcons.resolveIconPng(art = display.cardArt, fetchHttps = fetchIcon)
        return copy(display = display.withIcon(png))
    }

    private fun RegistryEntry.entryIconBitmap(): Bitmap =
        this.display.iconPng?.decodeRegistryIcon() ?: applicationIcon

    private fun RegistryEntry.entryIconPng(): ByteArray =
        display.iconPng?.decodeRegistryIcon()?.toPngBytes() ?: applicationIconPng

    private companion object {
        // A process can have multiple wallet handles (main UI and Credential Manager activities).
        val replacementMutex = Mutex()
        val publication = AndroidRegistryPublication()
        // Vendored, not a dependency; package-qualified so it cannot collide with another library's
        // copy in the application asset merge. See ANNEX-C-MATCHER.md.
        private const val ANNEX_C_MATCHER_ASSET = "id/walt/wallet2/mobile/identitycredentialmatcher.wasm"
        // Vendored OpenID4VCI creation matcher. See OPENID4VCI-MATCHER.md.
        private const val OPENID4VCI_MATCHER_ASSET = "id/walt/wallet2/mobile/issuance.wasm"
        private const val OPENID4VCI_CREATION_REGISTRY_ID = "openid4vci"

        // Vendored, not a dependency. See OPENID4VP-MATCHER.md.
        internal const val OPENID4VP_MATCHER_ASSET = "id/walt/wallet2/mobile/openid4vpmatcher.wasm"





        private const val MULTISIGNED_UNSUPPORTED_REASON =
            "The wallet does not support JWS JSON Serialization request objects"
    }
}

@Serializable
@OptIn(ExperimentalSerializationApi::class)
internal data class AndroidAnnexCCredential(
    val title: String,
    val subtitle: String,
    @ByteString val bitmap: ByteArray,
    val mdoc: AndroidAnnexCMdoc,
)

@Serializable
internal data class AndroidAnnexCCredentialDatabase(
    val protocols: List<String>,
    val credentials: List<AndroidAnnexCCredential>,
)

@Serializable
internal data class AndroidAnnexCMdoc(
    val documentId: String,
    val docType: String,
    val namespaces: Map<String, Map<String, List<String>>>,
)

/** Raw registry request because AndroidX does not yet ship an Annex C registry builder. */
private class AndroidAnnexCRegistry(
    id: String,
    credentials: ByteArray,
    matcher: ByteArray,
) : DigitalCredentialRegistry(id = id, credentials = credentials, matcher = matcher)

/**
 * AndroidX's OpenID4VP registry bytes with a different matcher. Keeps `OpenId4VpRegistry` as the sole
 * serializer of the registry format, so only the matcher binary is ours. See OPENID4VP-MATCHER.md.
 */
private class AndroidOpenId4VpRegistry(
    id: String,
    credentials: ByteArray,
    matcher: ByteArray,
) : DigitalCredentialRegistry(id = id, credentials = credentials, matcher = matcher)
