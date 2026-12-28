# ``WalletSDK``

Swift-friendly iOS facade for the walt.id mobile wallet SDK.

## Overview

Open a ``Wallet`` to use the native iOS API. Follow the [integration guide](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk) for setup, [receiving credentials](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials) and [presenting credentials](https://docs.walt.id/community-stack/mobile-wallet/present-credentials). For app-owned keys or stores, see [Keys and storage](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage).

For optional providers, see [Keychain recovery](https://ios-sdk.docs.walt.id/documentation/walletsdkkeychainrecovery/) and [Enterprise key custody](https://ios-sdk.docs.walt.id/documentation/walletsdkenterprisecustody/). Each module has the same API with static or dynamic linkage.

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
- ``SigningIdentityPendingAction``
- ``SigningIdentityFailure``
- ``WalletKeyAuthorizationChoice``
- ``IdentityKeyCustodian``
- ``IdentityRecoveryProvider``
- ``WalletKeyType``

### Stored credentials and status

- <doc:MovingWalletData>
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
- ``Wallet/recentIssuanceResults(sessionID:)``
- ``IssuanceReceipt``
- ``Wallet/listDeferredIssuance()``
- ``DeferredCredential``
- ``Wallet/resumeDeferredIssuance(_:)``
- ``Wallet/discardDeferredIssuance(_:)``
- ``IssuanceClientRegistration``
- ``IssuanceRequest``
- ``IssuanceSession``
- ``IssuanceOutcome``
- ``IssuedCredential``
- ``IssuanceCredentialTarget``
- ``IssuanceGrantSession``
- ``CredentialReceiptAuthority``
- ``MetadataDisplay``
- ``WalletAttestationConfiguration``
- ``WalletProviderConfiguration``
- ``KeyAttestationDecision``
- ``KeyAttestationProvider``
- ``KeyAttestationRequest``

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

### System credential providers

- ``DigitalCredentialCapabilities``
- ``DigitalCredentialRegistrationStorage``
- ``CredentialRegistrationResult``
- ``Wallet/refreshDigitalCredentialRegistration()``
- ``Wallet/withdrawDigitalCredentialRegistration()``
- ``WalletCrossProcessAccess``
- ``Wallet/digitalCredentialCapabilities()``
- ``Wallet/previewAnnexCPresentation(parsedRequest:verifiedOrigin:selectedRegistryEntryIDs:)``
- ``Wallet/discardAnnexCPreview(requestID:)``
- ``Wallet/submitAnnexCPresentation(_:)``
- ``Wallet/submitStatusReviewedAnnexCPresentation(_:reviewedStatus:)``
- ``AnnexCReaderPolicy``
- ``AnnexCParsedRequest``
- ``AnnexCDocumentRequest``
- ``AnnexCPresentationPreview``
- ``AnnexCSubmission``
- ``DigitalCredentialResponse``

### Transaction history

- ``Wallet/historyFilters``
- ``Wallet/historyPage(type:cursor:limit:)``
- ``WalletHistorySummary``
- ``Wallet/historyEntry(id:)``
- ``WalletHistoryDetail``
- ``WalletHistoryEntry``
- ``WalletTransactionReceipt``
- ``Wallet/availableHistoryCredentialIDs(entryID:)``
- ``Wallet/historyCredential(entryID:credentialID:)``
- ``Wallet/prepareHistoryReport(id:)``
- ``Wallet/recordReportHandoff(reportID:handoff:)``
- ``Wallet/enrollReceiptVerificationKey()``
- ``Wallet/purgeHistoryEntry(id:)``
- ``Wallet/purgeTransactionHistory()``

### Events, errors and lifecycle

- <doc:ObservingEventsAndErrors>
- ``WalletEvent``
- ``WalletEventPhase``
- ``WalletEventStatus``
- ``WalletError``
