# Signing identity and recovery

Use ``Wallet/signingIdentity`` to create or recover the key and optional DID used by a wallet.

By default the wallet creates a key without a DID. Set `enableHolderDid` in ``SigningIdentityConfiguration`` to create a `did:jwk` for new identities and allow automatic selection. Restoring preserves the original key and any DID.

## Overview

Start with the [backup and recovery guide](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery).
It covers provider setup, entitlements, consent, interruptions and deletion in Swift and Kotlin.
Recovery preserves the original signing identity. Credentials and device-bound keys have separate lifecycles.

### Open or restore

Read ``SigningIdentityManager/state()`` before provisioning. Reuse an active identity. If none exists,
offer ``SigningIdentityManager/discoverRecovery()`` before creating a replacement. Use
``SigningIdentityManager/initialize()`` only when a new P-256 key without backup is acceptable.

For ``SigningIdentityOperationResult/pending(identityID:action:)``, show the outstanding action.
Resume against the original destination. Before cancelling, retain any provider reference the holder
may need to remove a remote copy. Read state again after cleanup. Erasing local data leaves provider copies separate.

### Choose protection

Use the [key authorization guide](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage#key-use-authorization)
to choose prompts and policy. The manager rechecks creation options at execution. For an additional key,
use ``Wallet/keyUseAuthorizationPreflight(keyType:policy:)``.

Secure Enclave keys cannot be restored onto a replacement device. Recoverable identities use the
Keychain or encrypted database. Inspect ``SigningIdentity/authorizationEvidence`` to distinguish native
attributes from an SDK creation record bound to the key. iOS restricts readback of access control
flags and protected accessibility settings. A creation record alone cannot prove hardware origin.

Removing the passcode can invalidate the ownership record of a passcode-bound key even if native
metadata survives. Setting a new passcode cannot restore access. A recoverable identity needs its
independent backup. Handle missing device credentials separately from biometric enrollment and cancellation.

### Choose a destination

- **Backup.** Register an adapter or implement ``IdentityRecoveryProvider``. Keep the account, namespace
  and signed Keychain access group stable across intended devices. Repeated Keychain writes must agree
  on bytes and accessibility. Local readback establishes local availability. Deletion can propagate.
- **Enterprise custody.** Register a destination in ``SigningIdentityConfiguration/keyCustodians`` and use
  ``SigningIdentityManager/custodyOptions(identityID:)`` and ``SigningIdentityManager/copyToCustody(_:)``.
  Check the destination account, key ID and public key before retrying an unverified import.
  Custody keeps local signing and leaves recovery status unchanged.

See [provider registration](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery#register-a-destination)
for product selection and [Enterprise custody](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery#copy-a-key-to-enterprise-custody)
for authorization and import examples. Apply ``SigningIdentityKeyPolicy`` to limit backup, custody
and use of separate proof keys. Native key evidence and OpenID4VCI key attestation are distinct.
