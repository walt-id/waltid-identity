package id.walt.wallet2.mobile.migration

import id.walt.wallet2.issuance.CredentialReceiptAuthority
import id.walt.wallet2.mobile.issuance.IssuanceSession
import io.ktor.http.Url
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Independently provisioned issuer information for one migration credential type.
 * The issuer service, legal identifier and transfer permission come from issuer onboarding.
 * The receipt authority authenticates each credential before its values can enter a file or a wallet.
 */
@Serializable
public class MigrationCredentialProfile(
    /** Authenticates the signed issuer and credential format. */
    public val authority: CredentialReceiptAuthority,
    /** Signed SD-JWT VC type or mdoc document type. */
    public val credentialType: String,
    /** Issuer display name supplied during trusted onboarding. */
    public val issuerName: String,
    /** Scheme of the issuer's legal identifier. */
    public val identifierScheme: String,
    /** Legal identifier within the configured scheme. */
    public val identifier: String,
    /** Role of the authorized issuing organization. */
    public val issuerType: MigrationIssuerType,
    /** Issuer service where a user can request a new credential. */
    public val supplyPointURL: String,
    /** Whether an unbound credential may carry its original signed values. */
    public val permitsValueTransfer: Boolean = false,
) {
    init {
        require(listOf(credentialType, issuerName, identifierScheme, identifier).all(String::isNotBlank))
        val service = Url(supplyPointURL)
        val localService = service.protocol.name == "http" && service.host in setOf("127.0.0.1", "localhost", "[::1]")
        require((service.protocol.name == "https" || localService) && service.host.isNotBlank() && service.user == null && service.password == null &&
            service.parameters.isEmpty() && service.fragment.isEmpty())
        require(!permitsValueTransfer || issuerType != MigrationIssuerType.PIDProvider)
    }
}

/** Issuer roles defined by TS10 §3.19.1. */
public enum class MigrationIssuerType { PIDProvider, QEAAProvider, NonQEAAProvider, PubEEAProvider }

/** Action supported for one reviewed item. */
@Serializable
public enum class MigrationAction { RestoreFromFile, RequestFromIssuer, Unavailable }

/** Display information for consent. IDs belong to one review. */
@Serializable
public data class MigrationItem internal constructor(
    /** Opaque identifier for this item or restore receipt. */
    public val id: String,
    /** Signed SD-JWT VC type or mdoc document type. */
    public val credentialType: String,
    /** Issuer name available for the review. */
    public val issuer: String?,
    /** Operation available to the destination. */
    public val action: MigrationAction,
)

/** Snapshot of the inventory, retained history and coverage available for export. */
public class MigrationExportReview internal constructor(
    internal val token: String,
    /** Credential entries for this review or receipt. */
    public val items: List<MigrationItem>,
    /** Number of retained transaction records. */
    public val historyCount: Int,
    /** True when records before the database upgrade were unavailable. */
    public val historyStartsAfterUpgrade: Boolean,
)

/** Authenticated snapshot owned by the wallet that opened the file. */
public class MigrationImportReview internal constructor(
    internal val token: String,
    /** Credential entries for this review or receipt. */
    public val items: List<MigrationItem>,
    /** Number of retained transaction records. */
    public val historyCount: Int,
    private val release: suspend (String) -> Unit,
) {
    /** Releases the authenticated snapshot when a user backs out. */
    public suspend fun discard(): Unit = release(token)
}

/** The chosen review items and independent consent to restore history. */
public data class MigrationImportSelection(
    /** IDs selected in the authenticated review. */
    public val itemIds: Set<String>,
    /** Explicit permission to merge the file's transaction log. */
    public val restoreHistory: Boolean,
)

/** Durable per-item disposition. */
@Serializable
public enum class MigrationDisposition { Restored, Skipped, Conflict, Pending, Reissued }

/** Destination receipt for one selected item. */
@Serializable
public data class MigrationItemResult(
    /** Reviewed credential associated with this result. */
    public val item: MigrationItem,
    /** Outcome of the latest durable operation. */
    public val disposition: MigrationDisposition,
)

/** Durable restore receipt. Use the wallet to reopen pending work after launch. */
public class MigrationRestore internal constructor(
    /** Opaque identifier for this item or restore receipt. */
    public val id: String,
    /** Credential entries for this review or receipt. */
    public val items: List<MigrationItemResult>,
    private val next: suspend (String) -> MigrationReissuanceStep,
) {
    /** Returns the next selected PID or attestation, using durable save state. */
    public suspend fun nextReissuance(): MigrationReissuanceStep = next(id)
}

/** Work a host can present after the local restore commit. */
public sealed interface MigrationReissuanceStep {
    /** Open the independently configured issuer service and return its real offer to the wallet. */
    public data class VisitIssuer(
        /** Credential awaiting reissuance. */
        public val item: MigrationItem,
        /** Independently provisioned issuer service where the holder can authenticate. */
        public val serviceURL: String,
    ) : MigrationReissuanceStep
    /** Show ordinary issuance consent for the correlated offer. */
    public class ReviewOffer(
        /** Normal wallet issuance session to present to the holder. */
        public val session: IssuanceSession,
    ) : MigrationReissuanceStep
    /** Show the normal deferred-receipt action for this issuer request. */
    public data class ResumeDeferred(
        /** Stable handle accepted by the wallet's deferred issuance API. */
        public val continuationId: String,
    ) : MigrationReissuanceStep
    /** Continue the existing callback or reconcile an uncertain outcome using the same session. */
    public data class AwaitingIssuance(
        /** Issuance session correlated with this selected credential. */
        public val sessionId: String,
    ) : MigrationReissuanceStep
    /** Issuer registration or receipt trust is unavailable on this wallet. */
    public data class Unavailable(
        /** Credential whose trusted issuer service is unavailable. */
        public val item: MigrationItem,
    ) : MigrationReissuanceStep
    /** All selected work has reached a terminal disposition. */
    public data object Complete : MigrationReissuanceStep
}

@Serializable
internal data class CredentialInfo(
    val credentialIdentifier: String,
    val format: String,
    val issuerName: JsonElement,
    val issuerIdentifier: JsonElement,
    val issuerType: String,
    val supplyPointURL: String,
)

@Serializable
internal data class PortableCredential(val format: String, val credential: String)

@Serializable
internal data class MigrationData(
    val transactionLog: List<JsonObject>,
    val listOfCredentials: List<CredentialInfo>,
    val nonDeviceBoundCredentials: List<PortableCredential>,
)

@Serializable
internal data class JournalItem(val display: MigrationItem, val reference: CredentialInfo? = null, val staged: PortableCredential? = null)
