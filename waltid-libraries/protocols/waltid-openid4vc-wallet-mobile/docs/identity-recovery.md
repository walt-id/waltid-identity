# Signing identities and recovery

For app integration use [Backup and Recovery](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery),
[Keys and Storage](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage) and the
[Kotlin](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet-mobile/id.walt.wallet2.mobile.identity/index.html)
or [Swift](https://ios-sdk.docs.walt.id/documentation/walletsdk/signingidentitymanager/) reference.
This note covers native implementation constraints and qualification. For the byte format,
derivation and independent fixture see [the recovery format](identity-recovery-format.md).
For test setup see [recovery testing](recovery-testing.md).

## Platform capabilities

Availability is evaluated at runtime. Android hardware choices require a temporary native-key probe
and inspection of actual backing; the probe is removed and never becomes a wallet identity. “Supported” below describes implemented API behavior, not a
claim that every vendor, OS release or hardware combination has been physically verified.

| Configuration | Android | iOS |
| --- | --- | --- |
| Hardware-generated P-256 | Keystore TEE/StrongBox, observed after creation | Secure Enclave |
| Recoverable key in hardware | Native import where supported; origin remains imported | **Unavailable** |
| Recoverable native key | Keystore import with observed protection | Ordinary Keychain import, software signing |
| Encrypted-database P-256 | Supported; private/public consistency checked on reopen | Supported |
| Current enrollment / any biometric | Native authorization; enrollment invalidation is a separate policy | Keychain access control |
| Device credential / biometric-or-credential | API 30+ native authorization and AndroidX interaction | Device passcode / Keychain user presence |
| Timed authorization | Keystore timeout, independently read back | Process-local LAContext reuse across handle reloads, fixed non-sliding interval; no independent timeout readback |
| StrongBox required/preferred/discouraged | Configurable; required backing must be observed | Inapplicable |
| Unlocked device, validity dates, usage limit | Configurable within native API support; activation consumes one signature | Accessibility controls instead of Android flags |
| Keychain accessibility / access group | Inapplicable | Configurable; local signing item and recovery item are independent |
| Native generation attestation | Fresh challenge input; evidence returned for external verification | Unavailable for arbitrary signing keys in this backend |
| Recovery adapter | Optional Block Store artifact | Optional synchronizable Keychain artifact / Swift product |

Android usage dates and available presence/confirmation/usage-count metadata are read back.
Unlocked-device enforcement is passed to the OS; older public `KeyInfo` APIs cannot independently
read it back. Usage counts are best-effort native observations, not synchronized counters owned by
the SDK. A one-use identity key is unavailable because activation must first prove possession.
Future-dated/expired keys are also unavailable for immediate identity activation.

Protected Confirmation signs its own confirmation structure, so it is not offered for arbitrary
JOSE/COSE identity signatures. Trusted physical-presence controls without a supported interaction
path are likewise unavailable. Application-password and composite-AND Keychain ACL workflows are
not exposed by this identity service; it does not substitute the wallet PIN for a native credential.
On affected iOS versions, querying an ordinary biometric-only Keychain entry while Face ID is
unenrolled can leave it unavailable after re-enrollment, even with `biometryAny`. Apple DTS has
[identified a related reset symptom as a possible OS bug](https://developer.apple.com/forums/thread/774790).
The SDK checks biometric availability before protected-key lookup and use, returning temporary
unavailability without querying the entry when biometrics are unavailable. Passcode-capable policies
remain usable. This guard does not weaken native authorization or restore entries already lost;
retain an independent recovery record when key continuity is required. Direct native access outside
the SDK must also avoid this trigger. Temporary failures do not imply permanent invalidation, and
reopening never silently replaces the signing key.

Missing device credentials are reported as `DeviceCredentialNotSet`, separately from missing
biometric enrollment and cancelled authorization. After a native authorization failure, the SDK
checks current availability to distinguish these conditions; successful native timed reuse is unchanged.
On iOS, a key configured with `WHEN_PASSCODE_SET_DEVICE_ONLY` also has a passcode-bound ownership
record. Removing the passcode removes the record required to reopen or use the key, even if native
token metadata remains. Re-enabling the passcode does not restore that record. Recovery is explicit
and requires a retained backup; Secure Enclave keys cannot be recovered.

Android on-body authentication is not offered as a stronger authorization guarantee. These limits
are explicit; arbitrary native flags are not accepted and then ignored.

## Persistence and credential binding

The encrypted database journals preparation and backup submission before publishing the active
identity association. Native aliases are fresh per installation/attempt; the logical key ID, exact
optional DID and public key remain unchanged during recovery. Deleting one installation cannot delete the
other installation's native alias. Cleanup only targets the operation's owned key material.

For the supported starting store, see [first installation and upgrades](https://docs.walt.id/community-stack/mobile-wallet/troubleshooting#install-or-upgrade).
For proof key restrictions, see [credential key selection](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage#choose-the-credential-proof-key).

## Standards and assurance boundaries

- Preserve exact `did:jwk` serialization; compare public keys without substituting a thumbprint for
  the DID. The [did:jwk specification](https://github.com/quartzjer/did-jwk/blob/main/spec.md) is a DID
  method specification, not a W3C Recommendation.
- P-256/JWK and ES256 use [RFC 7518 §§3.4, 6.2](https://www.rfc-editor.org/rfc/rfc7518.html).
  The private/public pair and possession of the original key are checked before activation.
- The recovery derivation uses [RFC 5869](https://www.rfc-editor.org/rfc/rfc5869.html) as a primitive;
  the record/derivation scheme is private and versioned. This is not a FIPS validation or an
  EUDI-standard backup format. A focused cryptographic review is required before release.
- [OpenID4VCI 1.0 §12.2.4 and Appendix D](https://openid.net/specs/openid-4-verifiable-credential-issuance-1_0.html)
  distinguish issuer-required key-attestation JWTs from native evidence. Required key attestation
  needs an eligible provider. Configure the built-in provider or supply `keyAttestationProviderResolver`
  in Kotlin or `keyAttestationProvider` in Swift. [Receive credentials](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials)
  explains provider selection and verification.
- EUDI/HAIP suitability cannot be inferred from hardware presence. Generated origin, migration/export
  restrictions, user authorization, attestation verification and ecosystem policy remain distinct.
  See [ARF 3.0.0, WUA and migration requirements](https://github.com/eu-digital-identity-wallet/eudi-doc-architecture-and-reference-framework/blob/6373eee10b6e80225c7ce706a5ff1775fb799b22/docs/annexes/annex-2/annex-2.02-high-level-requirements-by-topic.md).
  Restricted profiles should use hardware-generated, nonrecoverable keys and issuer reissuance.

Native behavior follows [Apple's Enclave lifecycle](https://developer.apple.com/documentation/security/protecting-keys-with-the-secure-enclave),
[Android Keystore](https://developer.android.com/privacy-and-security/keystore),
[Android KeyInfo](https://developer.android.com/reference/android/security/keystore/KeyInfo),
[Block Store](https://developer.android.com/identity/block-store) and
[Keychain synchronization](https://developer.apple.com/documentation/security/ksecattrsynchronizable).

The design follows the separation of common operations and native settings used by
[Multipaz](https://github.com/openwallet-foundation/multipaz/blob/44184f39a4cccbd9644f50253387703c23194772/multipaz/src/commonMain/kotlin/org/multipaz/securearea/SecureArea.kt),
[EUDI Android](https://github.com/eu-digital-identity-wallet/eudi-lib-android-wallet-core/blob/6533dd10ae838df35037c02f1fde0679647e5839/CustomizeSecureArea.md) and
[EUDI iOS](https://github.com/eu-digital-identity-wallet/eudi-lib-ios-wallet-kit/blob/d45cc689ca5734dc39c161c17ef3e52ed9d46345/Sources/EudiWalletKit/EudiWalletKit.docc/SecureAreas.md).
These source comparisons do not establish tested interoperability or certification. Native operations
extend the existing A-SIT Signum integration (Indispensable 3.24.0, Supreme 0.15.0).

## Optional Enterprise key custody

Follow [Copy a Key to Enterprise Custody](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery#copy-a-key-to-enterprise-custody).
Keep response limits, redirect refusal and public-only receipt extraction together. A local JWK
backend can return private material from `import/jwk`. Use a synthetic marker when testing that
diagnostics, exceptions and results keep it private.

## Evidence limits

Physical-device coverage and local provider round trips must be distinguished from OS device-loss
recovery. TEE and StrongBox protection, local recovery, cross-device synchronization and cloud
restore require separate evidence. The [qualification record](recovery-qualification.md) describes
the tested capabilities and remaining gaps. Do not infer hardware or transport qualification from
a simulator run or a synchronizable local put/get. No formal EUDI, HAIP, eIDAS or FIPS qualification
is claimed.

### Native implementation and authorization evidence

`PlatformKeyConfiguration` and `PlatformKeyFacts` describe behavior and observations without exposing
the signing library. `keyFacts.authorizationEvidence` distinguishes native authorization attributes
(Android) from an SDK creation record bound to the native key (iOS). Neither is hardware attestation.
A requested configuration is not itself evidence of the key's protection.

The iOS adapter uses stable Signum for the supported generated Secure Enclave configurations and an
Apple Keychain implementation for import/export, access groups, passcode-set-only accessibility and
per-key timed reuse. Its recorded backend and namespace remain fixed for the key's lifetime. Keys
with absent or inconsistent creation records are rejected; recovery creates a fresh entry containing
the original key.

Cancellation and failed authentication return no signature. Known native failures map to the wallet's
authorization failure categories and retain native diagnostics. Unexpected faults remain distinguishable.
iOS uses the native authorization path described above alongside Signum.
