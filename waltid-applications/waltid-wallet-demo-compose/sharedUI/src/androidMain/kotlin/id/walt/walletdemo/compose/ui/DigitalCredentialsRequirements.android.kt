package id.walt.walletdemo.compose.ui

import id.walt.walletdemo.compose.ui.resources.*

internal actual val digitalCredentialsSettings: DigitalCredentialsSettings = DigitalCredentialsSettings(
    requirements = Res.string.settings_dc_requirements_android,
    skipReview = Res.string.settings_skip_review_android,
    reviewOn = Res.string.settings_review_on_android,
    reviewOff = Res.string.settings_review_off_android,
    description = Res.string.settings_review_description_android,
)
