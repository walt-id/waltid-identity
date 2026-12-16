# Registration certificates

Shared Kotlin Multiplatform utilities for `rc-wrp+jwt` registration certificates. The module generates and verifies compact JWTs, checks registrar chains against caller-supplied trust, binds the registered subject, and compares DCQL requests with registered permissions. JVM file tooling is included.

The wire fields follow [ETSI TS 119 475 V1.2.1, section 5.2](https://www.etsi.org/deliver/etsi_ts/119400_119499/119475/01.02.01_60/ts_119475v010201p.pdf). Registry credentials use singular `claim`, not the DCQL field `claims`. The existing DCQL models supply format metadata and claim paths.

## Generate

Supply the registrar's `Key` (legacy or crypto2), its certificate chain as Base64 DER strings, and registry values:

```kotlin
val token = RegistrationCertificate.generate(registryClaims, registrarKey, registrarChain)
```

The supplied key must match the leaf certificate, and its key usage must permit signing when restricted. Supply each certificate once, leaf first and followed by its issuer. Generation rejects invalid claim intervals before signing; optional `exp` must be later than `iat` and no more than twelve calendar months later. Claims include `sub`, non-empty `entitlements` and integer `iat`. The original identity, purpose, status and other registry fields are retained. The utility does not authorize an operator to issue registrations or replace a national registry's registration process.

## Validate and check a request

```kotlin
val certificate = RegistrationCertificate.parse(token)
certificate.validate(
    trustStore = registrarTrust,
    expectedSubject = authenticatedRelyingPartyIdentifier,
    checkStatus = registrationStatusChecker,
)
certificate.requireAuthorizedRequest(dcqlQuery)
```

`parse` checks structure, not trust. `verifySignature` checks the JWT signature and the leaf certificate's signing key usage; Issuer2 uses it when publishing an externally issued registration in metadata. Wallet callers use `validate` with wallet-controlled registrar anchors and the identity established by verifier authentication, rather than taking either from the registration itself. Time checks cover `iat`, optional `nbf` and `exp`, the twelve-month maximum and the signing chain's validity at the caller's `now`. Certificates carrying a status reference require an application-supplied checker that authenticates and evaluates it; absence of that checker fails validation. No status request is made automatically by this module.

Request authorization requires the service-provider entitlement. Every requested type and attribute, including optional alternatives, must be registered. Entries can jointly cover a request. Mandatory-only requests for SD-JWT and mdoc still require a registered credential type. Unrestricted non-selectively-disclosable credentials do not fit an attribute permission. Array-index wildcards cover array elements, not arbitrary object properties; value restrictions cannot be widened. A missing registered `claim` does not grant unrestricted access.

This module handles compact JWT registrations. CWT registrations and unrecognized critical JOSE extensions are rejected. It does not claim complete JAdES validation or qualified trust-service certification. Wallet enforcement and its configuration are tracked in WAL-1506; requiring a certificate when none is supplied is WAL-1845.

## File tooling

Run from the unified-build root, using absolute input paths or paths relative to that root:

```sh
./gradlew :waltid-libraries:credentials:waltid-registration-certificates:registrationTool \
  --args='generate registry.json registrar-key.json registrar-chain.pem registration.jwt'

./gradlew :waltid-libraries:credentials:waltid-registration-certificates:registrationTool \
  --args='validate registration.jwt trusted-roots.pem registered-subject query.json'
```

`registrar-key.json` is a `DirectSerializedKey` in the maintained walt.id key format. Generate writes the token to the output file. Validate takes the authenticated registered subject and optionally a DCQL query; it exits unsuccessfully on invalid input. The file tool has no remote status checker, so registrations with a status reference require the Kotlin API and a configured checker.

## Tests

```sh
./gradlew :waltid-libraries:credentials:waltid-registration-certificates:jvmTest \
  :waltid-libraries:credentials:waltid-registration-certificates:jsNodeTest
```
