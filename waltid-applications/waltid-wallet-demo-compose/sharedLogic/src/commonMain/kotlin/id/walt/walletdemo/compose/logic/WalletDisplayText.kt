package id.walt.walletdemo.compose.logic

import io.ktor.http.Url

internal enum class WalletDeepLinkScheme {
    CredentialOffer, PresentationRequest, AuthorizationCallback;

    companion object {
        fun parse(rawUrl: String): WalletDeepLinkScheme? =
            when (rawUrl.substringBefore(':', missingDelimiterValue = "").lowercase()) {
                "openid-credential-offer" -> CredentialOffer
                in walletPresentationSchemes -> PresentationRequest
                "openid" -> AuthorizationCallback
                "http", "https" -> AuthorizationCallback.takeIf { hasAuthorizationResponseParameter(rawUrl) }
                else -> null
            }

        private fun hasAuthorizationResponseParameter(rawUrl: String): Boolean {
            val query = rawUrl.substringAfter('?', "").substringBefore('#')
            return query.split('&').any { parameter ->
                parameter.startsWith("code=") || parameter.startsWith("error=")
            }
        }
    }
}

/** Portal "Open in Wallet" hands the raw OpenID URL to the web wallet in `link`. */
fun incomingWalletPageLink(pageUrl: String): String? {
    val link = runCatching { Url(pageUrl).parameters["link"] }.getOrNull()?.trim().orEmpty()
    if (link.isEmpty()) return null
    return when (WalletDeepLinkScheme.parse(link)) {
        WalletDeepLinkScheme.CredentialOffer, WalletDeepLinkScheme.PresentationRequest -> link
        else -> null
    }
}

data class WalletBatchSuggestion(val offerUrl: String, val copies: Int)

fun incomingWalletBatchSuggestion(pageUrl: String): WalletBatchSuggestion? {
    val offer = incomingWalletPageLink(pageUrl) ?: return null
    if (WalletDeepLinkScheme.parse(offer) != WalletDeepLinkScheme.CredentialOffer) return null
    val copies = Url(pageUrl).parameters["copies"]?.toIntOrNull() ?: return null
    // Larger batches can still be selected explicitly during review.
    return WalletBatchSuggestion(offer, copies).takeIf { copies in 2..10 }
}

internal object WalletDisplayText {
    const val ReviewPresentationRequest = "Review presentation request"
    const val ReviewPresentationError = "Review presentation error"
    const val StartingWallet = "Starting wallet..."
    const val ResolvingCredentialOffer = "Resolving credential offer..."
    const val ReviewCredentialOffer = "Review credential offer"
    const val CredentialOfferDeclined = "Credential offer declined"
    const val ReceivingCredential = "Receiving credential..."
    const val ResolvingPresentation = "Resolving presentation..."
    const val PresentingCredential = "Presenting credential..."
    const val DecliningPresentation = "Declining presentation..."
    const val SetupPin = "Set up a PIN to unlock the wallet"
    const val UnlockPin = "Enter PIN to unlock the wallet"
    const val WalletNotReady = "Wallet not ready"
    const val BootstrappingWallet = "Bootstrapping wallet..."
    const val WalletReady = "Wallet ready"
    const val PresentationSent = "Presentation sent"
    const val VerifierNotified = "Verifier notified"
    const val PresentationReviewCancelled = "Presentation review cancelled"
    const val PresentationRejected = "Presentation rejected"
    const val PresentationFinishedWithoutVerifierConfirmation = "Presentation finished without verifier confirmation"
    const val RejectionFinishedWithoutVerifierConfirmation = "Rejection finished without verifier confirmation"
    const val PresentationContinuationFailed = "Could not deliver the verifier response"
    const val ReceiveFailed = "Receive failed"
    const val PreviewFailed = "Preview failed"
    const val PresentFailed = "Present failed"
    const val RejectFailed = "Reject failed"
    const val BootstrapFailed = "Bootstrap failed"
    const val ResetWalletFailed = "Reset wallet failed"
    const val SigningProtectionChangeFailed = "Signing protection change failed"
    const val DeleteCredentialFailed = "Delete credential failed"
    const val InvalidOfferUrl = "invalid offer URL"
    const val InvalidRequestUrl = "invalid request URL"
    const val SelectCredentialForEveryRequest = "select a credential for every requested credential"
    const val PinMustContain4Digits = "PIN must contain four digits"
    const val PinConfirmationDoesNotMatch = "PIN confirmation does not match"
    const val WrongPin = "Wrong PIN"
    const val UnlockWithBiometrics = "Unlock the wallet"
    const val EnableBiometricUnlock = "Enable biometric unlock"
    const val BiometricUnlockNotAuthorized = "Biometric unlock was not authorized. Use the PIN instead."
    const val BiometricNotEnrolled = "Set up a strong biometric in device settings, then try again."
    const val DeviceCredentialNotSet = "Set up a device PIN or passcode in settings, then try again."
    const val BiometricUnavailable = "Strong biometric authentication is not available on this device."
    const val SigningProtectionUnsupported = "This signing protection is not supported on this device."
    const val ReceivedCredentialsUnavailable = "received credentials are not available locally"
    const val UnexpectedError = "Unexpected error"

    fun receivedCredentials(count: Int): String = "Received $count credential(s)"

    fun walletUnitRevoked(credentialName: String?): String =
        "Cannot receive ${credentialName ?: "the credential"}. Your provider deactivated this wallet on this device. Contact them to set it up again."

    fun failure(prefix: String, reason: String): String = "$prefix: $reason"

    fun failure(prefix: String, error: Throwable): String =
        failure(prefix, safeFailureMessage(error))

    fun safeFailureMessage(error: Throwable): String = when (error) {
        is WalletDemoProviderActionRequired -> error.instruction
        is ReviewedOfferReadFailure, is WalletDemoKeyOperationException, is WalletDemoPresentationReviewChanged -> error.message ?: UnexpectedError
        else -> platformWalletFailureMessage(error) ?: UnexpectedError
    }

    fun biometricSigningUnavailable(
        availability: WalletDemoSigningProtectionAvailability,
        canChooseNoBiometricSigning: Boolean,
    ): String {
        val reason = when (availability) {
            WalletDemoSigningProtectionAvailability.Available -> return ""
            WalletDemoSigningProtectionAvailability.BiometricNotEnrolled -> "no strong biometric is enrolled"
            WalletDemoSigningProtectionAvailability.DeviceCredentialNotSet ->
                return "$DeviceCredentialNotSet Restoring device security does not restore invalidated signing keys."
            WalletDemoSigningProtectionAvailability.BiometricUnavailable -> "strong biometric authentication is unavailable"
            WalletDemoSigningProtectionAvailability.Unsupported -> "the device cannot currently authorize it"
        }
        val alternative = if (canChooseNoBiometricSigning) {
            " To change signing approval, reset the wallet and set up a new key. This removes local credentials."
        } else {
            " Biometric signing is required by app configuration."
        }
        return "This wallet uses biometric signing, but $reason. Check the device's biometric settings. " +
            "A key invalidated by enrollment changes cannot be used again.$alternative"
    }
}

/** Counts returned progress; a pending target may later yield several credential copies. */
internal fun WalletDemoIssuanceOutcome.partialProgressSummary(): String? = when (this) {
    is WalletDemoIssuanceOutcome.Deferred -> issuanceProgressSummary(storedCredentialIds.size, credentials.size)
    is WalletDemoIssuanceOutcome.Failed -> {
        if (storedCredentialIds.isNotEmpty() || deferredCredentials.isNotEmpty() || failedTargetCount > 0) {
            issuanceProgressSummary(storedCredentialIds.size, deferredCredentials.size, failedTargetCount, notAttemptedTargetCount)
        } else null
    }
    else -> null
}

private fun issuanceProgressSummary(saved: Int, pending: Int, failed: Int = 0, notAttempted: Int = 0): String =
    "Saved credentials: $saved. Pending targets: $pending." +
        if (failed > 0) " Failed targets: $failed. Not attempted: $notAttempted." else ""

fun WalletDemoIssuanceOutcome.Failed.messageWithProgress(): String =
    partialProgressSummary()?.let { "$message\n$it" } ?: message

/** Offer preparation hasn't submitted a request. Its recovery action can safely refer to reopening the link. */
fun offerPreparationMessage(error: Throwable): String = when (error) {
    is WalletDemoProviderActionRequired -> error.instruction
    else -> platformWalletFailureMessage(error, openingOffer = true) ?: "Could not open this credential offer. Try again or contact the issuer."
}

internal expect fun platformWalletFailureMessage(error: Throwable, openingOffer: Boolean = false): String?
