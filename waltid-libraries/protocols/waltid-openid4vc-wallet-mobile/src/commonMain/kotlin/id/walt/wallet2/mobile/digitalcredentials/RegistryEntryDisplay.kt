package id.walt.wallet2.mobile.digitalcredentials

/**
 * Title, subtitle and artwork displayed by the operating system for a credential.
 *
 * @constructor Supply a title and optional artwork. The display copies any resolved PNG bytes.
 * @param iconPng Resolved picker thumbnail, when already available.
 */
public class RegistryEntryDisplay(
    /** Human-readable picker title. */
    public val name: String,
    /** Secondary picker line. */
    public val subtitle: String = "",
    iconPng: ByteArray? = null,
    /** Image candidates, color and offline fallback derived from credential metadata. */
    public val cardArt: CardArt = CardArt(),
) {
    /** A copy of the resolved picker thumbnail. */
    public val iconPng: ByteArray? get() = icon?.copyOf()

    /** Compares picker text and artwork, including image bytes. */
    public override fun equals(other: Any?): Boolean = other is RegistryEntryDisplay &&
        name == other.name && subtitle == other.subtitle && icon.contentEquals(other.icon) && cardArt == other.cardArt

    /** Hash consistent with content-based artwork equality. */
    public override fun hashCode(): Int = ((name.hashCode() * 31 + subtitle.hashCode()) * 31 + icon.contentHashCode()) * 31 + cardArt.hashCode()

    internal fun withIcon(png: ByteArray) = RegistryEntryDisplay(name, subtitle, png, cardArt)

    private val icon = iconPng?.copyOf()
}

/**
 * Artwork for a platform picker that can fetch or render a credential image.
 *
 * @constructor Captures the URI preference order and copies the optional local PNG. Defaults provide no artwork.
 * @param imageUris Ordered remote image candidates supplied by credential metadata.
 * @param fallbackPng Local thumbnail used when remote artwork is unavailable.
 */
public class CardArt(
    imageUris: List<String> = emptyList(),
    /** Suggested card background color. */
    public val backgroundColor: String? = null,
    fallbackPng: ByteArray? = null,
) {
    /** Snapshot of the remote image candidates in preference order. */
    public val imageUris: List<String> = buildList { addAll(imageUris) }
    /** A copy of the local fallback thumbnail. */
    public val fallbackPng: ByteArray? get() = fallback?.copyOf()

    /** Compares image candidates, background color and fallback bytes. */
    public override fun equals(other: Any?): Boolean = other is CardArt &&
        imageUris == other.imageUris && backgroundColor == other.backgroundColor && fallback.contentEquals(other.fallback)

    /** Hash consistent with content-based artwork equality. */
    public override fun hashCode(): Int = (imageUris.hashCode() * 31 + backgroundColor.hashCode()) * 31 + fallback.contentHashCode()

    private val fallback = fallbackPng?.copyOf()
}
