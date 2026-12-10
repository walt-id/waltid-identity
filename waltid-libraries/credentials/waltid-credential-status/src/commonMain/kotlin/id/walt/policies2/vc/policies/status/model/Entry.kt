package id.walt.policies2.vc.policies.status.model

import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable


sealed interface StatusReference { val uri: String }

//todo: maybe use waltid-status-list models?
sealed class StatusEntry : StatusReference {
    abstract val index: ULong
    abstract override val uri: String
}

/** ISO/IEC DIS 18013-5:2025 section 12.3.6.4 identifies an MSO by bytes, not a bit index. */
data class IdentifierListEntry(val identifier: ByteString, override val uri: String) : StatusReference

@Serializable
data class W3CEntry(
    val id: String? = null,
    val type: String,
    @SerialName("statusPurpose")
    val purpose: String,
    @SerialName("statusListIndex")
    override val index: ULong,
    @SerialName("statusSize")
    val size: Int = 1,
    @SerialName("statusListCredential")
    override val uri: String,
    @SerialName("statusMessage")
    val statuses: List<Status>? = null,
    @SerialName("statusReference")
    val reference: String? = null,
) : StatusEntry() {
    @Serializable
    data class Status(
        @SerialName("status")
        val type: String,
        val message: String,
    )
}

@Serializable
data class IETFEntry(
    @SerialName("status_list")
    val statusList: StatusListField,
) : StatusEntry() {
    override val index: ULong = statusList.index
    override val uri: String = statusList.uri

    @Serializable
    data class StatusListField(
        @SerialName("idx")
        val index: ULong,
        val uri: String,
    )
}
