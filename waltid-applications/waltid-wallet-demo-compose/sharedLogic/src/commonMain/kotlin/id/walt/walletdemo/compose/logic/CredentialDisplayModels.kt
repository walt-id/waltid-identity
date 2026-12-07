package id.walt.walletdemo.compose.logic

import kotlin.time.Instant

data class CredentialDetails(
    val summary: CredentialSummary,
    val groups: List<ClaimGroup>,
    /** Issuer display from stored sidecar metadata (`issuerDisplay`), when available. */
    val issuerDisplay: WalletDemoMetadataDisplay? = null,
    /** Credential configuration display from stored sidecar metadata (`credentialDisplay`), when available. */
    val credentialDisplay: WalletDemoMetadataDisplay? = null,
)

data class ClaimGroup(
    /** Stable semantic identity, independent of localized headings. */
    val id: String,
    val title: String,
    val items: List<ClaimItem>,
    val initiallyExpanded: Boolean = true,
    val transactionType: String? = null,
    val authorizer: WalletDemoPresentationCredentialSelection? = null,
)

class ClaimItemPath private constructor(
    private val renderedId: RenderedClaimPath,
) {
    val id: String = renderedId.value

    fun indexedChild(index: Int): ClaimItemPath =
        ClaimItemPath(
            renderedId = renderedId.indexed(index),
        )

    fun child(name: String): ClaimItemPath =
        ClaimItemPath(
            renderedId = renderedId.child(name),
        )

    companion object {
        fun root(): ClaimItemPath = ClaimItemPath(renderedId = RenderedClaimPath.raw(ClaimPathRoot.Root.id))

        fun topLevel(name: String): ClaimItemPath = ClaimItemPath(renderedId = RenderedClaimPath.raw(claimPathKey(name)))
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ClaimItemPath) return false

        return id == other.id
    }

    override fun hashCode(): Int =
        id.hashCode()

    override fun toString(): String =
        "ClaimItemPath(id=$id)"
}

private data class RenderedClaimPath(
    private val root: String,
    private val operations: List<PathOperation> = emptyList(),
) {
    val value: String
        get() = buildString {
            append(root)
            operations.forEach { operation ->
                when (operation) {
                    is PathOperation.Child -> {
                        val key = claimPathKey(operation.name)
                        if (!key.startsWith("[")) append('.')
                        append(key)
                    }
                    is PathOperation.Index -> append('[').append(operation.value).append(']')
                }
            }
        }

    fun child(name: String): RenderedClaimPath =
        copy(operations = operations + PathOperation.Child(name))

    fun indexed(index: Int): RenderedClaimPath =
        copy(operations = operations + PathOperation.Index(index))

    companion object {
        fun raw(value: String): RenderedClaimPath = RenderedClaimPath(root = value)
    }
}

private sealed interface PathOperation {
    data class Child(val name: String) : PathOperation
    data class Index(val value: Int) : PathOperation
}

enum class ClaimLabelSource { Wallet, IssuerMetadata, Request }

data class ClaimItem(
    val path: ClaimItemPath,
    val pathComponents: List<String> = emptyList(),
    val label: String,
    val value: DisplayValue,
    val rawValue: String? = null,
    val roles: Set<ClaimRole> = emptySet(),
    val labelSource: ClaimLabelSource = ClaimLabelSource.Wallet,
    val displayOrder: Int? = null,
)

sealed interface DisplayValue {
    /** Keep the instant independent of the viewer's locale and time zone until rendering. */
    data class InstantValue(val value: Instant) : DisplayValue
    data class Text(val value: String) : DisplayValue
    data class NumberValue(val value: String) : DisplayValue
    data class BooleanValue(val value: Boolean) : DisplayValue
    data class ObjectValue(val entries: List<ClaimItem>) : DisplayValue
    data class ListValue(
        val values: List<DisplayValue>,
        /** Display-only metadata for concrete source indexes; never reorders the values. */
        val labels: Map<Int, String> = emptyMap(),
    ) : DisplayValue
    /** Encoded media stays unresolved until a visible claim requests it. */
    class DeferredImage internal constructor(val byteCount: Int? = null, private val decode: () -> DisplayValue) : DisplayValue {
        fun resolve(): DisplayValue = decode()
    }

    data class Image(
        val encoded: String,
        val bytes: ByteArray,
        val mimeType: String,
        val byteCount: Int,
    ) : DisplayValue {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Image) return false

            return encoded == other.encoded &&
                    bytes.contentEquals(other.bytes) &&
                    mimeType == other.mimeType &&
                    byteCount == other.byteCount
        }

        override fun hashCode(): Int {
            var result = encoded.hashCode()
            result = 31 * result + bytes.contentHashCode()
            result = 31 * result + mimeType.hashCode()
            result = 31 * result + byteCount
            return result
        }
    }
    data class DecodedText(val value: String) : DisplayValue
    data class Raw(val value: String) : DisplayValue
    data object NullValue : DisplayValue
}

private fun claimPathKey(name: String): String =
    if (name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) name
    else "[${kotlinx.serialization.json.JsonPrimitive(name)}]"
