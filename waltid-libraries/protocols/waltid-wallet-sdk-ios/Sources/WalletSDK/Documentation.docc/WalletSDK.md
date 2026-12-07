# ``WalletSDK``

Swift-friendly iOS facade for the walt.id mobile wallet SDK.

## Overview

Open a ``Wallet`` to use the native iOS API. Follow the [integration guide](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk) for setup, [receiving credentials](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials) and [presenting credentials](https://docs.walt.id/community-stack/mobile-wallet/present-credentials). For app-owned keys or stores, see [Keys and storage](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage).

## Topics

### Open and configure a wallet

- ``Wallet/init(configuration:)``
- ``Wallet/close()``
- ``Wallet/deleteLocalData()``
- ``Wallet``
- ``WalletConfiguration``
- ``WalletConfiguration/KeyAuthorization``
- ``WalletConfiguration/Issuance``
- ``WalletConfiguration/Presentation``

### Signing identity and keys

- <doc:IdentityRecovery>
- ``SigningIdentityManager``
- ``SigningIdentity``
- ``SigningIdentityConfiguration``
- ``IdentityRecoveryProvider``
- ``WalletKeyType``

### Stored credentials and status

- <doc:CheckingCredentialStatus>
- ``Wallet/credentialSummaries()``
- ``Wallet/credential(id:)``
- ``Wallet/credentials()``
- ``CredentialSummary``
- ``Credential``
- ``CredentialStatusRecord``
- ``WalletPersistence``
- ``DatabaseKeySource``
- ``DatabaseEncryptionKeyProvider``
- ``DatabaseEncryptionKey``
- ``WalletCredentialStore``
- ``WalletDidStore``
- ``StoredCredential``
- ``StoredDid``

### Issue credentials

- ``Wallet/startIssuance(_:)``
- ``Wallet/resumeIssuance(_:)``
- ``Wallet/pendingIssuanceSigning(_:)``
- ``Wallet/retryIssuanceSigning(sessionID:)``
- ``Wallet/declineIssuanceSigning(sessionID:)``
- ``IssuanceRetry``
- ``IssuanceSigningReview``
- ``PendingIssuanceTarget``
- ``Wallet/completeAuthorization(_:callback:)``
- ``Wallet/resumeDeferredIssuance(_:)``
- ``IssuanceClientRegistration``
- ``IssuanceRequest``
- ``IssuanceSession``
- ``IssuanceOutcome``
- ``IssuanceGrantSession``
- ``CredentialReceiptAuthority``
- ``MetadataDisplay``
- ``WalletAttestationConfiguration``

### Present credentials

- ``Wallet/previewPresentation(request:)``
- ``Wallet/reviewPresentation(previewHandle:selection:did:)``
- ``Wallet/submitPresentation(_:)``
- ``Wallet/rejectPresentation(previewHandle:error:errorDescription:)``
- ``PresentationPreviewResult``
- ``PresentationSelection``
- ``PresentationReview``
- ``ReviewedPresentationClaims``
- ``PresentationResult``

### Nearby presentation

- <doc:ProximityPresentation>
- ``ProximityConfiguration``
- ``ProximityReaderTrustSettings``
- ``ProximityReaderTrustSettingsCodec``
- ``ProximityReaderTrustImportPreview``
- ``ProximityConfiguredReaderTrustEvaluator``
- ``ProximityCRLRevocationEvaluator``
- ``IOSNfcHostPlatformAdapter``

### System credential providers

- ``DigitalCredentialCapabilities``
- ``DigitalCredentialRegistrationStorage``
- ``CredentialRegistrationResult``
- ``Wallet/refreshDigitalCredentialRegistration()``
- ``WalletCrossProcessAccess``
- ``AnnexCPresentationPreview``
- ``AnnexCSubmission``
- ``DigitalCredentialResponse``

### Events, errors and lifecycle

- <doc:ObservingEventsAndErrors>
- ``WalletEvent``
- ``WalletEventPhase``
- ``WalletEventStatus``
- ``WalletError``
