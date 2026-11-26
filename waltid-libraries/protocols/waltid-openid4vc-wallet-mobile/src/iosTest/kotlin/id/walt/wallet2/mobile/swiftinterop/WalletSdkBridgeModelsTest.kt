package id.walt.wallet2.mobile.swiftinterop

import id.walt.crypto2.keys.KeyUseAuthorizationException
import id.walt.crypto2.keys.KeyUseAuthorizationFailure
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.KeyUseAuthorizationReuseEnforcement
import id.walt.crypto2.keys.KeyUseAuthorizationReuseTimeoutValidation
import id.walt.crypto2.keys.KeyUseAuthorizationSupport
import id.walt.crypto2.keys.KeyUseAuthorizationUnsupportedReason
import id.walt.wallet2.handlers.PreviewSessionException
import id.walt.wallet2.handlers.PreviewSessionFailureReason
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlinx.coroutines.CancellationException

class WalletSdkBridgeModelsTest {
    @Test
    fun unsafePresentationErrorsRetainBothFailuresThroughTheBridge() {
        val requestError = id.waltid.openid4vp.wallet.PresentationRequestError(
            id.waltid.openid4vp.wallet.WalletPresentFunctionality2.OID4VPErrorCode.INVALID_REQUEST,
            "Authorization Request nonce is required",
        )
        val failure = id.waltid.openid4vp.wallet.UnsafePresentationErrorResponseException(
            requestError, IllegalArgumentException("Unbound response destination"),
        )
        val error = WalletBridgeError.fromThrowable(failure)
        assertEquals(WalletBridgeErrorCategory.presentationValidation, error.category)
        val details = requireNotNull(error.presentationValidationFailure)
        assertEquals(id.walt.wallet2.mobile.presentation.MobileWalletPresentationErrorCode.invalidRequest, details.errorCode)
        assertEquals(requestError.message, details.message)
        assertEquals("Unbound response destination", details.responseSafetyFailure)
        assertEquals(failure.message, error.message)
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeError(WalletBridgeErrorCategory.presentationValidation, "Missing details")
        }
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeError(WalletBridgeErrorCategory.invalidInput, "Wrong category", presentationValidationFailure = details)
        }
    }

    @Test
    fun paymentFailuresPreserveTheirTypedReasonAndWalletOwnedMessage() {
        for (reason in id.walt.wallet2.consent.PaymentConsentFailure.entries) {
            val failure = id.walt.wallet2.consent.PaymentConsentException(reason)
            val error = WalletBridgeError.fromThrowable(failure)
            assertEquals(WalletBridgeErrorCategory.paymentConsent, error.category)
            assertEquals(reason, error.paymentConsentFailure)
            assertEquals(failure.message, error.message)
        }
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeError(WalletBridgeErrorCategory.paymentConsent, "Missing reason")
        }
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeError(WalletBridgeErrorCategory.internalFailure, "Wrong category",
                paymentConsentFailure = id.walt.wallet2.consent.PaymentConsentFailure.STALE_CONSENT)
        }
    }


    @Test
    fun mapsThrowableCategoriesWithoutLeakingRawKotlinExceptionTypesAsTheApi() {
        val invalid = WalletBridgeError.fromThrowable(IllegalArgumentException("bad offer"))
        val cancelled = WalletBridgeError.fromThrowable(CancellationException("cancelled"))
        val unknown = WalletBridgeError.fromThrowable(IllegalStateException("boom"))
        val stalePreview = WalletBridgeError.fromThrowable(
            PreviewSessionException(PreviewSessionFailureReason.EXPIRED, "Preview expired")
        )

        assertEquals(WalletBridgeErrorCategory.invalidInput, invalid.category)
        assertEquals("bad offer", invalid.message)
        assertEquals("IllegalArgumentException", invalid.causeClass)

        assertEquals(WalletBridgeErrorCategory.cancelled, cancelled.category)
        assertEquals("cancelled", cancelled.message)

        assertEquals(WalletBridgeErrorCategory.internalFailure, unknown.category)
        assertEquals("boom", unknown.message)
        assertEquals(WalletBridgeErrorCategory.invalidInput, stalePreview.category)
        assertEquals("Preview expired", stalePreview.message)
    }

    @Test
    fun mapsPersistenceFailuresToStorageCategory() {
        val error = WalletBridgeError.fromThrowable(
            WalletPersistenceException.DatabaseUnlockFailed(walletId = "wallet-1")
        )

        assertEquals(WalletBridgeErrorCategory.storage, error.category)
        assertEquals("Wallet 'wallet-1' database could not be unlocked", error.message)
        assertEquals("DatabaseUnlockFailed", error.causeClass)

        val requiredDid = WalletBridgeError.fromThrowable(WalletPersistenceException.RequiredHolderDidDatabase())
        assertEquals(WalletBridgeErrorCategory.storage, requiredDid.category)
        assertContains(requiredDid.message, "Open a fresh wallet")
    }

    @Test
    fun mapsAuthorizationFailuresToDedicatedBridgeCategory() {
        val error = WalletBridgeError.fromThrowable(
            KeyUseAuthorizationException(
                failure = KeyUseAuthorizationFailure.ProtectedKeyUnavailable,
                message = "Protected key unavailable",
            )
        )

        assertEquals(WalletBridgeErrorCategory.authorization, error.category)
        assertEquals(KeyUseAuthorizationFailure.ProtectedKeyUnavailable, error.authorizationFailure)
    }

    @Test
    fun resultWrapperCarriesSuccessOrTypedFailure() {
        val success: WalletBridgeResult<List<String>> = WalletBridgeResult.Success(listOf("credential-1"))
        val failure: WalletBridgeResult<List<String>> = WalletBridgeResult.Failure(
            WalletBridgeError.fromThrowable(IllegalStateException("offline"))
        )

        assertIs<WalletBridgeResult.Success<List<String>>>(success)
        assertEquals(listOf("credential-1"), success.value)

        assertIs<WalletBridgeResult.Failure>(failure)
        assertEquals(WalletBridgeErrorCategory.internalFailure, failure.error.category)
    }

    @Test
    fun bridgePreflightRequiresFailureExactlyWhenUnsupported() {
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeKeyPreflight(supported = true, failure = KeyUseAuthorizationUnsupportedReason.BiometricUnavailable)
        }
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeKeyPreflight(supported = false)
        }
    }

    @Test
    fun bridgeTimedAuthorizationPolicyPreservesTimeoutAndProviderValidation() {
        val timed = WalletBridgeKeyUseAuthorizationPolicy(
            type = WalletBridgeKeyUseAuthorizationPolicyType.BiometricTimedReuse,
            timeoutSeconds = 10,
        )

        assertEquals(KeyUseAuthorizationPolicy.BiometricTimedReuse(10), timed.toCorePolicy())

        val preflight = KeyUseAuthorizationSupport.Supported(
            effectivePolicy = KeyUseAuthorizationPolicy.BiometricTimedReuse(10),
            reuseEnforcement = KeyUseAuthorizationReuseEnforcement.ProviderProcess,
            timeoutValidation = KeyUseAuthorizationReuseTimeoutValidation.ProviderConfigurationOnly,
        ).toBridgeModel()

        assertEquals(timed, preflight.effectivePolicy)
        assertEquals(
            WalletBridgeKeyUseAuthorizationReuseEnforcement.ProviderProcess,
            preflight.reuseEnforcement,
        )
        assertEquals(
            WalletBridgeKeyUseAuthorizationReuseTimeoutValidation.ProviderConfigurationOnly,
            preflight.timeoutValidation,
        )
    }

    @Test
    fun bridgePreflightRejectsIncompleteTimedMetadataButKeepsAxesOrthogonal() {
        val policy = WalletBridgeKeyUseAuthorizationPolicy(
            type = WalletBridgeKeyUseAuthorizationPolicyType.BiometricTimedReuse,
            timeoutSeconds = 10,
        )

        assertFailsWith<IllegalArgumentException> {
            WalletBridgeKeyPreflight(supported = true, effectivePolicy = policy)
        }
        val valid = WalletBridgeKeyPreflight(
            supported = true,
            effectivePolicy = policy,
            reuseEnforcement = WalletBridgeKeyUseAuthorizationReuseEnforcement.PlatformKeyStore,
            timeoutValidation = WalletBridgeKeyUseAuthorizationReuseTimeoutValidation.ProviderConfigurationOnly,
        )
        assertEquals(
            WalletBridgeKeyUseAuthorizationReuseTimeoutValidation.ProviderConfigurationOnly,
            valid.timeoutValidation,
        )
    }

    @Test
    fun bridgeErrorRequiresAuthorizationFailureExactlyForAuthorizationCategory() {
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeError(WalletBridgeErrorCategory.authorization, "missing failure")
        }
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeError(
                WalletBridgeErrorCategory.internalFailure,
                "unexpected failure field",
                authorizationFailure = KeyUseAuthorizationFailure.AuthorizationNotCompleted,
            )
        }
    }

    @Test
    fun bridgeRequiresCompleteCrossProcessConfiguration() {
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeConfiguration(appGroupIdentifier = "group.example").toMobileWalletConfig()
        }

        val config = WalletBridgeConfiguration(
            appGroupIdentifier = "group.example",
            keychainAccessGroup = "TEAM.example",
        ).toMobileWalletConfig()

        assertEquals("group.example", config.digitalCredentials.crossProcessAccess?.appGroupIdentifier)
        assertEquals("TEAM.example", config.digitalCredentials.crossProcessAccess?.keychainAccessGroup)
    }
}
