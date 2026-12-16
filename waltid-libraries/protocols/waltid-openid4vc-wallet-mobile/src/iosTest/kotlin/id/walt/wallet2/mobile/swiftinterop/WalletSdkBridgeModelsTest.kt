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
import id.walt.wallet2.mobile.WalletFailure
import id.walt.wallet2.mobile.digitalcredentials.CredentialRegistrationTarget
import id.walt.wallet2.mobile.digitalcredentials.WalletAppGroupAccess
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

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
        assertEquals(WalletFailure.presentationValidation, error.category)
        val details = requireNotNull(error.presentationValidationFailure)
        assertEquals(id.walt.wallet2.mobile.presentation.PresentationErrorCode.invalidRequest, details.errorCode)
        assertEquals(requestError.message, details.message)
        assertEquals("Unbound response destination", details.responseSafetyFailure)
        assertEquals(failure.message, error.message)
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeError(WalletFailure.presentationValidation, "Missing details")
        }
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeError(WalletFailure.invalidInput, "Wrong category", presentationValidationFailure = details)
        }
    }

    @Test
    fun paymentFailuresPreserveTheirTypedReasonAndWalletOwnedMessage() {
        for (reason in id.walt.wallet2.consent.PaymentConsentFailure.entries) {
            val failure = id.walt.wallet2.consent.PaymentConsentException(reason)
            val error = WalletBridgeError.fromThrowable(failure)
            assertEquals(WalletFailure.paymentConsent, error.category)
            assertEquals(reason, error.paymentConsentFailure)
            assertEquals(failure.message, error.message)
        }
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeError(WalletFailure.paymentConsent, "Missing reason")
        }
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeError(WalletFailure.internalFailure, "Wrong category",
                paymentConsentFailure = id.walt.wallet2.consent.PaymentConsentFailure.STALE_CONSENT)
        }
    }


    @Test
    fun mapsThrowableCategoriesWithoutLeakingRawKotlinExceptionTypesAsTheApi() {
        val invalid = WalletBridgeError.fromThrowable(IllegalArgumentException("bad offer"))
        val unknown = WalletBridgeError.fromThrowable(IllegalStateException("boom"))
        val stalePreview = WalletBridgeError.fromThrowable(
            PreviewSessionException(PreviewSessionFailureReason.EXPIRED, "Preview expired")
        )

        assertEquals(WalletFailure.invalidInput, invalid.category)
        assertEquals("bad offer", invalid.message)
        assertEquals("IllegalArgumentException", invalid.causeClass)

        assertEquals(WalletFailure.internalFailure, unknown.category)
        assertEquals("boom", unknown.message)
        assertEquals(WalletFailure.invalidInput, stalePreview.category)
        assertEquals("Preview expired", stalePreview.message)
    }

    @Test
    fun distinguishesMissingKeyFromUnlockAndConfigurationFailures() {
        val error = WalletBridgeError.fromThrowable(
            WalletPersistenceException.DatabaseUnlockFailed(walletId = "wallet-1")
        )

        assertEquals(WalletFailure.databaseUnlockFailed, error.category)
        assertEquals(
            WalletFailure.databaseKeyMissing,
            WalletBridgeError.fromThrowable(WalletPersistenceException.DatabaseKeyMissing("wallet-1")).category,
        )
        assertEquals(
            WalletFailure.unsupportedDatabaseVersion,
            WalletBridgeError.fromThrowable(WalletPersistenceException.UnsupportedDatabaseVersion(4)).category,
        )
        assertEquals(
            WalletFailure.encryptionConfigurationFailed,
            WalletBridgeError.fromThrowable(WalletPersistenceException.EncryptionConfigurationFailed("wallet-1")).category,
        )
        assertEquals("Wallet 'wallet-1' database could not be unlocked", error.message)
        assertEquals("DatabaseUnlockFailed", error.causeClass)
        val busy = WalletBridgeError.fromThrowable(id.walt.wallet2.mobile.WalletStorageInUseException("still open"))
        assertEquals(WalletFailure.storageInUse, busy.category)
        val damaged = WalletBridgeError.fromThrowable(id.walt.wallet2.mobile.history.HistoryIntegrityFailure("entry"))
        assertEquals(WalletFailure.storage, damaged.category)
    }

    @Test
    fun mapsAuthorizationFailuresToDedicatedBridgeCategory() {
        val error = WalletBridgeError.fromThrowable(
            KeyUseAuthorizationException(
                failure = KeyUseAuthorizationFailure.ProtectedKeyUnavailable,
                message = "Protected key unavailable",
            )
        )

        assertEquals(WalletFailure.authorization, error.category)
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
        assertEquals(WalletFailure.internalFailure, failure.error.category)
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
            WalletBridgeError(WalletFailure.authorization, "missing failure")
        }
        assertFailsWith<IllegalArgumentException> {
            WalletBridgeError(
                WalletFailure.internalFailure,
                "unexpected failure field",
                authorizationFailure = KeyUseAuthorizationFailure.AuthorizationNotCompleted,
            )
        }
    }

    @Test
    fun bridgeMapsOptionalCrossProcessAccess() {
        val access = WalletAppGroupAccess("group.example", "TEAM.example")
        val config = WalletBridgeConfiguration(crossProcessAccess = access).toWalletConfiguration()

        assertEquals(access, config.digitalCredentials.crossProcessAccess)
        assertEquals(null, config.digitalCredentials.registry)
        val enabled = WalletBridgeConfiguration(crossProcessAccess = access, registersDigitalCredentials = true)
        assertEquals(CredentialRegistrationTarget.Platform, enabled.toWalletConfiguration().digitalCredentials.registry)
        assertEquals(null, WalletBridgeConfiguration().toWalletConfiguration().digitalCredentials.crossProcessAccess)
    }
}
