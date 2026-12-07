package id.walt.walletdemo.compose.ui

import id.walt.walletdemo.compose.ui.resources.*
import org.jetbrains.compose.resources.StringResource

/** Android can require a second decision even when the holder prefers the platform picker. */
internal class DigitalCredentialsSettings(
    val requirements: StringResource,
    val skipReview: StringResource = Res.string.settings_skip_review,
    val reviewOn: StringResource = Res.string.settings_review_on,
    val reviewOff: StringResource = Res.string.settings_review_off,
    val description: StringResource = Res.string.settings_review_description,
)

internal expect val digitalCredentialsSettings: DigitalCredentialsSettings
