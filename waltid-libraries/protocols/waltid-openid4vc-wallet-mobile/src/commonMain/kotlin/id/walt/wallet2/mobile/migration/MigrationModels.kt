package id.walt.wallet2.mobile.migration

import id.walt.crypto.utils.requireHttpEndpoint
import id.walt.wallet2.issuance.CredentialReceiptAuthority
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletFailure
import id.walt.wallet2.mobile.issuance.DeferredIssuanceId
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.wallet2.mobile.issuance.IssuanceSessionId
import io.ktor.http.parseUrl
import kotlinx.io.Sink
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Independently provisioned issuer information for one migration credential type.
 * The issuer service, legal identifier and transfer permission come from issuer onboarding.
 * Supply one profile per overlapping signer with identical issuer details and transfer permissions.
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
    /** Local display name for this credential type. Never included in the exported document. */
    public val credentialName: String? = null,
) {
    init {
        require(credentialName == null || credentialName.isNotBlank())
        require(listOf(credentialType, issuerName, identifierScheme, identifier).all(String::isNotBlank))
        require(supplyPointURL.none(Char::isWhitespace)) { "Issuer service URL contains whitespace" }
        val service = requireNotNull(parseUrl(supplyPointURL)) { "Invalid issuer service URL" }
        requireHttpEndpoint(supplyPointURL.replaceBefore(':', service.protocol.name), "Migration issuer service")
        val loopback = service.host in setOf("127.0.0.1", "localhost", "[::1]")
        require(service.host.isNotBlank() && service.port in 1..65535 && (service.protocol.name == "https" || loopback)) {
            "Configure an HTTPS issuer service or a loopback test service"
        }
        require(!permitsValueTransfer || (issuerType != MigrationIssuerType.PIDProvider && authority is CredentialReceiptAuthority.SdJwtVc)) {
            "Only non-PID SD-JWT VC profiles can permit value transfer"
        }
    }
}

/** Issuer roles defined by TS10 §3.19.1. */
public enum class MigrationIssuerType { PIDProvider, QEAAProvider, NonQEAAProvider, PubEEAProvider }

/** Action supported for one reviewed item. */
@Serializable
public enum class MigrationAction { RestoreFromFile, RequestFromIssuer, Unavailable }

/** Display information for consent. Review IDs are scoped to the review. Receipts return durable item IDs. */
@Serializable
@ConsistentCopyVisibility
public data class MigrationItem internal constructor(
    /** Opaque identifier for this item or restore receipt. */
    public val id: String,
    /** Signed SD-JWT VC type or mdoc document type. */
    public val credentialType: String,
    /** Issuer name available for the review. */
    public val issuer: String?,
    /** Operation available to the destination. */
    public val action: MigrationAction,
    /** Verified start of validity or issuance time, in Unix seconds, when supplied. */
    public val validFrom: Long? = null,
    /** Verified expiry in Unix seconds, when supplied. */
    public val validUntil: Long? = null,
    /** One-based position among items with the same displayed name or fallback type. */
    public val reviewNumber: Int? = null,
    /** Display name provided by the wallet's own issuer registration, when available. */
    public val credentialName: String? = null,
) {
    /** Keep review tokens, issuer names and credential identifiers out of diagnostics. */
    override fun toString(): String = "MigrationItem(action=$action)"
}

/** Snapshot of the inventory and retained history available for export. */
public class MigrationExportReview internal constructor(
    internal val token: String,
    /** Credential entries for this review or receipt. */
    public val items: List<MigrationItem>,
    /** Number of retained transaction records. */
    public val historyCount: Int,
    private val wallet: Wallet,
) {
    /** Writes the selected credential values and history to a borrowed sink. The host closes and publishes it.
     * If [WalletFailure.classify] returns [WalletFailure.historyTooLarge], offer to retry with [includeHistory] set to false.
     * @param includeValuesFor IDs from [items] whose signed values the holder chose to transfer.
     * @param passphrase Holder-selected passphrase of 16–128 UTF-8 bytes. See [validExportPassphrase].
     * @param destination Writable document sink supplied by the host.
     * @param includeHistory Include all retained transactions. Set to false to leave them in the source wallet only.
     */
    public suspend fun export(
        includeValuesFor: Set<String>, passphrase: CharArray, destination: Sink, includeHistory: Boolean = true,
    ): Unit = wallet.exportMigration(this, includeValuesFor, passphrase, destination, includeHistory)
}

/** Authenticated snapshot owned by the wallet that opened the file. */
public class MigrationImportReview internal constructor(
    internal val token: String,
    /** Credential entries for this review or receipt. */
    public val items: List<MigrationItem>,
    /** Number of retained transaction records. */
    public val historyCount: Int,
    private val wallet: Wallet,
) {
    /** Releases the authenticated snapshot when a user backs out. */
    public suspend fun discard(): Unit = wallet.discardMigrationReview(token)

    /** Restores the selected items to the wallet that opened this review.
     * @param itemIds IDs chosen from [items].
     * @param restoreHistory Whether the holder consented to merge this file's history.
     */
    public suspend fun restore(itemIds: Set<String>, restoreHistory: Boolean): MigrationRestore =
        wallet.restoreMigration(this, itemIds, restoreHistory)
}

/** Outcome for this attempt or the state of a previously selected issuer request. */
@Serializable
public enum class MigrationDisposition { Restored, Skipped, Conflict, Pending, Reissued }

/** Destination receipt for one selected item. */
@Serializable
public class MigrationItemResult internal constructor(
    /** Reviewed credential associated with this result. */
    public val item: MigrationItem,
    /** Outcome of the latest durable operation. */
    public val disposition: MigrationDisposition,
)

/** Counts from the committed history merge. */
@Serializable
public class MigrationHistoryResult internal constructor(
    /** New transactions stored by this attempt. */
    public val added: Int,
    /** Identical transactions already in this wallet. */
    public val alreadyPresent: Int,
    /** Entries previously erased from this wallet and therefore skipped. */
    public val suppressed: Int,
)

/** One result per reviewed item. Unselected items and identical values already present are skipped.
 * Reopening pending work returns only outstanding issuer requests for the document. */
public class MigrationRestore internal constructor(
    /** Opaque identifier for this item or restore receipt. */
    public val id: String,
    /** Credential entries for this review or receipt. */
    public val items: List<MigrationItemResult>,
    private val wallet: Wallet,
    /** Absent when history was not selected or when resuming issuer work. */
    public val history: MigrationHistoryResult? = null,
) {
    /** Returns the next outstanding request for this document, including earlier selections, PID first. */
    public suspend fun nextReissuance(): MigrationReissuanceStep = wallet.nextMigrationReissuance(id)

    /** With explicit consent, set aside this unavailable PID and continue the other requests. */
    public suspend fun postponeUnavailable(itemId: String): MigrationReissuanceStep {
        wallet.postponeMigrationItem(id, itemId)
        return nextReissuance()
    }
}

/** Work a host can present after the local restore commit. */
public sealed interface MigrationReissuanceStep {
    /** Open the independently configured issuer service and return its real offer to the wallet. */
    public class VisitIssuer internal constructor(
        /** Credential awaiting reissuance. */
        public val item: MigrationItem,
        private val wallet: Wallet,
        private val restoreId: String,
    ) : MigrationReissuanceStep {
        /** Records this visit before returning the trusted service URL for the host to open. */
        public suspend fun begin(): String = wallet.beginMigrationIssuerVisit(restoreId, item.id)

        /** Checks the returned [offer] against this visit and opens its ordinary issuance session. */
        public suspend fun reviewOffer(offer: IssuanceRequest): IssuanceSession =
            wallet.submitMigrationOffer(restoreId, item.id, offer)
    }
    /** Show ordinary issuance consent for the correlated offer. */
    public class ReviewOffer internal constructor(
        /** Normal wallet issuance session to present to the holder. */
        public val session: IssuanceSession,
    ) : MigrationReissuanceStep
    /** Show the normal deferred-receipt action for this issuer request. */
    public class ResumeDeferred internal constructor(
        /** Stable handle accepted by the wallet's deferred issuance API. */
        public val continuationId: DeferredIssuanceId,
    ) : MigrationReissuanceStep
    /** Continue the existing callback or reconcile an uncertain outcome using the same session. */
    public class AwaitingIssuance internal constructor(
        /** Issuance session correlated with this selected credential. */
        public val sessionId: IssuanceSessionId,
    ) : MigrationReissuanceStep
    /** Issuer registration or receipt trust is unavailable on this wallet. */
    public class Unavailable internal constructor(
        /** Credential whose trusted issuer service is unavailable. */
        public val item: MigrationItem,
        /** Whether the holder can set this PID aside to continue another selected request. */
        public val canPostpone: Boolean,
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
internal data class PortableCredential(val format: String, val credential: String) {
    override fun toString(): String = "PortableCredential(<redacted>)"
}

@Serializable
internal data class MigrationData(
    val transactionLog: List<JsonObject>,
    val listOfCredentials: List<CredentialInfo>,
    val nonDeviceBoundCredentials: List<PortableCredential>,
) {
    override fun toString(): String = "MigrationData(<redacted>)"
}

@Serializable
internal data class JournalItem(val display: MigrationItem, val reference: CredentialInfo? = null, val staged: PortableCredential? = null) {
    init {
        require(reference == null || staged == null)
        when (display.action) {
            MigrationAction.RequestFromIssuer -> require(reference != null)
            MigrationAction.RestoreFromFile -> require(reference == null)
            MigrationAction.Unavailable -> Unit
        }
    }
}
