package id.walt.verifierdemo

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import id.walt.verifier.mobile.Engagement
import id.walt.verifierdemo.resources.*
import org.jetbrains.compose.resources.painterResource

// Match the wallet demo's surfaces and brand colours without importing wallet storage or issuance.
@Composable
internal fun VerifierTheme(content: @Composable () -> Unit) {
    val scheme = if (androidx.compose.foundation.isSystemInDarkTheme()) {
        darkColorScheme(
            primary = Color(0xFFADC6FF), onPrimary = Color(0xFF002E69),
            primaryContainer = Color(0xFF002E69), onPrimaryContainer = Color(0xFFD8E2FF),
            surface = Color(0xFF111318), surfaceContainerLow = Color(0xFF1B1D22),
            surfaceContainerHigh = Color(0xFF2B2D33), onSurface = Color(0xFFE2E2E9),
            onSurfaceVariant = Color(0xFFC4C6D0), outlineVariant = Color(0xFF44464F),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF0573F0), onPrimary = Color.White,
            primaryContainer = Color(0xFFD8E2FF), onPrimaryContainer = Color(0xFF002E69),
            surface = Color(0xFFF2F3F7), surfaceContainerLow = Color.White,
            surfaceContainerHigh = Color(0xFFE5E7ED), onSurface = Color(0xFF191C20),
            onSurfaceVariant = Color(0xFF44474F), outlineVariant = Color(0xFFD9DCE3),
        )
    }
    MaterialTheme(
        colorScheme = scheme,
        shapes = Shapes(medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(16.dp)),
        content = content,
    )
}

@Composable
internal fun VerifierHeader(title: String, back: (() -> Unit)? = null, settings: (() -> Unit)? = null) {
    val colors = IconButtonDefaults.filledTonalIconButtonColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (back != null) FilledTonalIconButton(back, colors = colors, shape = CircleShape) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
        }
        Text(
            title, Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
        )
        if (settings != null) FilledTonalIconButton(settings, colors = colors, shape = CircleShape) {
            Icon(Icons.Filled.Settings, "Settings")
        }
    }
}

@Composable
internal fun VerifierHome(
    selected: Preset,
    drafts: List<DraftDocument>,
    choose: (Preset) -> Unit,
    problem: String?,
    openSettings: (() -> Unit)? = null,
    enabled: Boolean,
    start: (Engagement) -> Unit,
) {
    // Keep actions near the bottom when there is room. At large text sizes the whole form scrolls.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Preset.entries.forEach { preset ->
                    val active = selected == preset
                    val summary = if (active && drafts != listOf(preset.document)) {
                        val names = drafts.flatMap { it.fields }.map { it.name }.filter(String::isNotBlank)
                        "Custom request · " + names.joinToString().ifEmpty { "Edit fields in Settings" }
                    } else preset.summary
                    PresetCard(preset, summary, active) { choose(preset) }
                }
            }
            if (drafts != listOf(selected.document)) Text("Choosing a preset replaces your custom fields.", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.weight(1f))
            if (openSettings != null) TextButton(openSettings) { Text("Open system settings") }
            if (problem != null) Text(
                problem, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
            )
            val button = Modifier.fillMaxWidth().heightIn(min = 54.dp)
            Button({ start(Engagement.QR) }, button, enabled) {
                Icon(painterResource(Res.drawable.proximity_qr), null, Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Text("Scan wallet QR", style = MaterialTheme.typography.titleMedium)
            }
            OutlinedButton(
                { start(Engagement.NFC) }, button, enabled,
                border = BorderStroke(1.dp, if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
            ) {
                Icon(painterResource(Res.drawable.proximity_nfc), null, Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Text("Tap wallet with NFC", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
private fun PresetCard(preset: Preset, summary: String, active: Boolean, choose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = colors.surfaceContainerLow,
        contentColor = colors.onSurface,
        border = BorderStroke(if (active) 2.dp else 1.dp, if (active) colors.primary else colors.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().selectable(active, role = Role.RadioButton, onClick = choose)
                .heightIn(min = 96.dp).padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (LocalDensity.current.fontScale < 1.5f) Box(
                Modifier.size(48.dp).background(colors.primaryContainer, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                when (preset) {
                    Preset.AGE -> Icon(painterResource(Res.drawable.settings_shield), null, tint = colors.onPrimaryContainer)
                    Preset.LICENCE -> Icon(painterResource(Res.drawable.settings_id_card), null, tint = colors.onPrimaryContainer)
                    Preset.PID -> Icon(Icons.Filled.Person, null, tint = colors.onPrimaryContainer)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(preset.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(summary, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            if (active) Icon(Icons.Filled.CheckCircle, null, tint = colors.primary)
            else RadioButton(selected = false, onClick = null)
        }
    }
}
