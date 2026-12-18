package id.walt.walletdemo.compose.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.draw.rotate
import id.walt.walletdemo.compose.ui.LocalWalletVisualPreferences
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import coil3.compose.SubcomposeAsyncImage
import id.walt.walletdemo.compose.logic.WalletDemoMetadataDisplay

@Composable
internal fun ReviewMetadataSection(
    title: String,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable () -> Unit,
) {
    WalletSection(title = title, modifier = modifier) {
        Column(Modifier.padding(contentPadding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            content()
        }
    }
}

/**
 * Issuer or verifier identity. Tapping the box reveals technical details inline.
 */
@Composable
internal fun ExpandableMetadataCard(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    toggleTestTag: String? = null,
    warning: Boolean = false,
    summaryDescription: String? = null,
    summary: @Composable () -> Unit,
    details: @Composable () -> Unit,
) {
    val action = if (expanded) "Hide $title details" else "Show $title details"
    val rotation by animateFloatAsState(if (expanded) 180f else 0f,
        WalletMotion.disclosure(LocalWalletVisualPreferences.current.reduceMotion), label = "metadata-chevron")
    ReviewMetadataSection(title = title, modifier = modifier) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (toggleTestTag != null) Modifier.testTag(toggleTestTag) else Modifier)
                    .clickable(role = Role.Button, onClickLabel = action, onClick = onToggle)
                    .semantics(mergeDescendants = true) {
                        if (summaryDescription != null) contentDescription = "$summaryDescription. $action"
                        stateDescription = listOfNotNull("Warning".takeIf { warning },
                            if (expanded) "Expanded" else "Collapsed").joinToString(", ")
                    }
                    .heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    summary()
                }
                if (warning) Icon(Icons.Filled.Warning, contentDescription = null,
                    tint = MaterialTheme.colorScheme.error)
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    modifier = Modifier.rotate(rotation),
                    contentDescription = action.takeIf { summaryDescription == null },
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            WalletExpandableContent(expanded) {
                Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    MetadataRowDivider()
                    details()
                }
            }
        }
    }
}

@Composable
internal fun MetadataIdentityRow(
    display: WalletDemoMetadataDisplay?,
    fallbackName: String,
    supportingText: String? = null,
    modifier: Modifier = Modifier,
) {
    val name = display?.name?.takeIf { it.isNotBlank() } ?: fallbackName
    val logoUri = display?.logoUri?.takeIf(RasterImageSupport::isHttpsDisplayImageUrl)

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .then(if (logoUri == null) Modifier.background(
                    MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            if (logoUri != null) {
                SubcomposeAsyncImage(
                    model = logoUri,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                    success = { state ->
                        Image(
                            painter = state.painter,
                            contentDescription = display.logoAltText ?: "$name logo",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                        )
                    },
                    loading = {},
                    error = {},
                )
            } else {
                MetadataLogoFallback(name)
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
            )
            supportingText?.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun MetadataLogoFallback(name: String) {
    Text(
        text = name.firstOrNull()?.uppercase() ?: "?",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
}

internal data class MetadataDetailItem(
    val label: String,
    val value: String?,
    val linkUri: String? = null,
)

@Composable
internal fun MetadataDetailList(
    items: List<MetadataDetailItem>,
    modifier: Modifier = Modifier,
) {
    val visibleItems = items.filter { !it.value.isNullOrBlank() }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        visibleItems.forEachIndexed { index, item ->
            if (index > 0) MetadataRowDivider()
            MetadataDetailLine(item)
        }
    }
}

@Composable
private fun MetadataDetailLine(item: MetadataDetailItem) {
    val value = item.value?.takeIf { it.isNotBlank() } ?: return
    val linkUri = item.linkUri?.takeIf(::isHttpsUrl)
    val uriHandler = LocalUriHandler.current

    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(
            text = item.label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = if (linkUri != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            textDecoration = if (linkUri != null) TextDecoration.Underline else TextDecoration.None,
            modifier = if (linkUri != null) Modifier.clickable { uriHandler.openUri(linkUri) } else Modifier,
        )
    }
}

@Composable
internal fun MetadataRowDivider() {
    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        thickness = 0.5.dp,
    )
}

private fun isHttpsUrl(value: String): Boolean = value.trim().startsWith("https://", ignoreCase = true)
