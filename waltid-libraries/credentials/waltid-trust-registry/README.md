<div align="center">
 <h1>Kotlin Multiplatform Trust Registry library</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Load, validate, normalize, and resolve ETSI trust lists</p>

<a href="https://walt.id/community">
<img src="https://img.shields.io/badge/Join-The Community-blue.svg?style=flat" alt="Join community!" />
</a>
<a href="https://www.linkedin.com/company/walt-id/">
<img src="https://img.shields.io/badge/-LinkedIn-0072b1?style=flat&logo=linkedin" alt="Follow walt_id" />
</a>

  <h2>Status</h2>
  <p align="center">
    <img src="https://img.shields.io/badge/🟢%20Actively%20Maintained-success?style=for-the-badge&logo=check-circle" alt="Status: Actively Maintained" />
    <br/>
    <em>This project is being actively maintained by the development team at walt.id.<br />Regular updates, bug fixes, and new features are being added.</em>
  </p>
</div>

## Overview

Kotlin/JVM library for loading trust lists and resolving certificates, certificate chains, and provider identifiers against a normalized trust model.

URL imports, refreshes and content uploads accept the same five document forms. Use the URL of the individual list.
The loader selects the parser from the body, even when the URL has no file extension or the HTTP media type is missing
or misleading. It accepts a leading UTF-8 byte order mark.

| Response body | How the registry processes it |
|---|---|
| ETSI TS 119 612 national trust list XML | Reads `TrustServiceStatusList` and imports providers, services and identities |
| ETSI TS 119 612 List of Trusted Lists (LoTL) XML | Identifies the LoTL by `TSLType` and counts pointers without following them |
| ETSI TS 119 602 V1.1.1 LoTE XML | Validates `ListOfTrustedEntities` against the Annex A.2.1 XSD |
| ETSI TS 119 602 V1.1.1 LoTE JSON | Validates the Annex A.1 schema and requires an explicit policy permitting unsigned data |
| Compact JWS (often served as `.jwt`) | Applies the signature policy to the original token and validates the embedded LoTE JSON against the same schema |

Both TS 119 612 forms require `SchemeInformation` with a `TSLVersionIdentifier` even when signature checks are disabled.
XML inputs support enveloped XMLDSig. Compact JWS verification supports `ES256`, `ES384` and `ES512` with an `x5c`
certificate chain. A directory index, HTML page, certificate bundle, detached signature, JWS JSON serialization,
encrypted token or archive cannot be imported as a list.

For an Annex D JSON PID provider list, save the registry's returned `entityId` for provider lookup.
The registry scopes it to the source and uses a single recognized registration identifier in
`TETradeName` when available. Otherwise it identifies the specific provider entry. Reordering,
adding or removing other providers preserves the ID. An entry change can invalidate an ID based on
entry content. Duplicate PID provider IDs prevent the refreshed list from replacing the active one.
After upgrading and refreshing an existing list, look up saved PID providers again to obtain their new IDs.

For ETSI TS 119 602 Annex E JSON lists, only the wallet solution issuance and revocation services
can be approved by listing. The registry checks the list type, status determination approach and history
period. A trusted certificate decision includes `WALLET_PROVIDER_ENTRY` with a source-scoped entry digest.
Its `metadata.walletSolution` is the SHA-256 digest of the signed service names keyed by lower-case language,
sorted and encoded as a compact JSON object. Ambiguous solutions cannot authorize delegation.
Refresh stored lists and resolve saved wallet provider IDs again after upgrading.

## Standards status

| Area | Status |
|---|---|
| TS 119 602 Annex A.1 JSON syntax | ETSI JSON Schema validation and normalization implemented |
| TS 119 602 Annex A.2.1 XML syntax | Offline ETSI XSD validation and normalization implemented |
| TS 119 602 Annex A.2.2 / TS 119 612 XML | Ingestion implemented |
| RFC 7515 compact JWS integrity | Implemented for embedded ECDSA payloads |
| TS 119 602 profile rules, annexes D–I | Conformance test expansion required |
| JAdES Baseline B / XAdES-B-B profile validation | Not complete; cryptographic signature validation alone is not a conformance claim |

The library must not be described as fully ETSI-conformant until the remaining profile rules and AdES validation are
implemented and verified against an independent conformance suite.

## Security model

Loading a document and trusting its contents are separate operations. A source is stored only when it satisfies its configured `SourceAcceptancePolicy`; resolution also verifies that the source was admitted.

| Policy | Accepted sources |
|---|---|
| `REQUIRE_AUTHENTICATED` | Valid signature from an independently trusted signer |
| `REQUIRE_VALID_SIGNATURE` | Valid signature; signer authorization may be unevaluated |
| `ALLOW_UNSIGNED` | Signed sources are verified; unsigned sources are explicitly allowed |
| `ALLOW_UNVERIFIED` | Verification is explicitly disabled |

`SourceLoadOptions()` defaults to `REQUIRE_AUTHENTICATED`. Invalid signatures are never activated by the first three policies.

The resulting `SourceAssurance` records:

- signature status: absent, unchecked, valid, invalid, or unsupported;
- signer trust: trusted, untrusted, unevaluated, or not applicable;
- the resulting authenticity state and whether the source was admitted.

`AUTHENTICATED` means both signature integrity and signer authorization were established. `INTEGRITY_VERIFIED` does not claim that the signer is trusted.

## Dependency

```kotlin
repositories {
    mavenLocal()
    maven("https://maven.waltid.dev/releases")
}

dependencies {
    implementation("id.walt.credentials:waltid-trust-registry:<version>")
}
```

To test an unpublished local build:

```bash
./gradlew \
  :waltid-libraries:credentials:waltid-trust-registry:publishToMavenLocal
```

Use the local project version, currently `1.0.0-SNAPSHOT`, in the consuming project.

## Usage

Create an in-memory registry:

```kotlin
val registry = DefaultTrustRegistryService(InMemoryTrustStore())
```

### Authenticated compact-JWS LoTE

The signer certificate is configured independently; the certificate embedded in `x5c` is not trusted by itself.

```kotlin
val result = registry.loadSourceFromUrl(
    sourceId = "wallet-providers",
    url = "https://example.org/wallet-providers.jwt",
    options = SourceLoadOptions(
        acceptancePolicy = SourceAcceptancePolicy.REQUIRE_AUTHENTICATED,
        trustedSignerCertificates = listOf(trustedSignerCertificatePem)
    )
)

check(result.success) { result.error.orEmpty() }
check(result.assurance?.authenticityState == AuthenticityState.AUTHENTICATED)
```

### TSL XML signature integrity

This validates XMLDSig integrity but does not authorize the embedded signer certificate:

```kotlin
val result = registry.loadSourceFromUrl(
    sourceId = "at-tsl",
    url = "https://www.signatur.rtr.at/vertrauensliste.xml",
    options = SourceLoadOptions(
        acceptancePolicy = SourceAcceptancePolicy.REQUIRE_VALID_SIGNATURE
    )
)

check(result.success) { result.error.orEmpty() }
check(result.assurance?.authenticityState == AuthenticityState.INTEGRITY_VERIFIED)
```

For `AUTHENTICATED`, use `REQUIRE_AUTHENTICATED` and configure independently trusted TSL signer certificates.

The parser distinguishes a national trust list from the EU List of Trusted Lists (LoTL):

```kotlin
val source = registry.listSources().first { it.sourceId == "at-tsl" }
check(source.format == TrustListFormat.ETSI_TS_119_612_TRUST_LIST_XML)
```

For the EU LoTL, `source.format` is `ETSI_TS_119_612_LIST_OF_TRUST_LISTS_XML` and
`result.pointersLoaded` reports the number of `OtherTSLPointer` entries. The library does not automatically fetch the
member-state lists referenced by those pointers; register and load each required national list explicitly.

### Explicitly allow an unsigned list

Unsigned LoTE inputs require an explicit policy:

```kotlin
val result = registry.loadSourceFromContent(
    sourceId = "wallet-providers",
    content = loteJson,
    options = SourceLoadOptions(
        acceptancePolicy = SourceAcceptancePolicy.ALLOW_UNSIGNED
    )
)

check(result.success) { result.error.orEmpty() }
check(result.assurance?.signatureStatus == SignatureStatus.NOT_PRESENT)
```

### Resolve trust

```kotlin
val decision = registry.resolveCertificateChain(
    certificateChainPemOrDer = presentedLeafFirstChain,
    instant = Clock.System.now(),
    expectedEntityType = TrustedEntityType.PID_PROVIDER
)

when (decision.decision) {
    TrustDecisionCode.TRUSTED -> println(decision.matchedEntity?.legalName)
    else -> println(decision.evidence)
}
```

Certificate-chain resolution can build a path from a presented leaf to a registry-owned trust anchor; the presented chain does not need to contain that anchor. A presented certificate that matches the registry only by fingerprint counts when it is the leaf, or when the leaf validates to it through the presented chain.

## Source lifecycle

```text
fetch → process compact JWS if present → identify document → verify XML signature if applicable → parse
      → apply acceptance policy → atomically activate → resolve
```

URL imports remember the URL and signer configuration for refresh after the registry admits the source. A rejected replacement leaves the last accepted source and its refresh settings available. `RefreshResult` provides an `errorCode`, details, and source assurance where available.

## Compatibility and scope

- Boolean `validateSignature` loading methods remain temporarily available but are deprecated. New integrations should use `SourceLoadOptions`.
- Persisted sources created before the assurance model must be refreshed or migrated; missing assurance is treated as not admitted.
- Compact JWS support validates embedded payloads and pinned X.509 signers; it is not full JAdES support.
- `InMemoryTrustStore` is thread-safe but not persistent. Production deployments should provide a persistent `TrustStore` implementation.
- Certificate-chain resolution reads its candidate anchors through `TrustStore.findCertificateIdentitiesByCanonicalSubject`, keyed by `ServiceIdentity.canonicalSubjectSha256Hex` (SHA-256 of the certificate subject's RFC 2253 canonical name, set when a source loads). A persistent store should index that field and also return identities without one; the default implementation lists every certificate identity.

Useful public test sources:

- Austria TSL: `https://www.signatur.rtr.at/vertrauensliste.xml`
- Italy TSL: `https://eidas.agid.gov.it/TL/TSL-IT.xml`
- EU LoTL: `https://ec.europa.eu/tools/lotl/eu-lotl.xml`

## Tests

```bash
./gradlew \
  :waltid-libraries:credentials:waltid-trust-registry:jvmTest
```

Network tests are disabled by default. Enable them explicitly with `RUN_NETWORK_TESTS=true`.

Normative references:

- ETSI TS 119 602 V1.1.1: <https://www.etsi.org/deliver/etsi_ts/119600_119699/119602/01.01.01_60/ts_119602v010101p.pdf>
- ETSI schemas, pinned in the implementation to commit `e84f427f0cde99513b574ef4b5a155ac4a38eab6`:
  <https://forge.etsi.org/rep/esi/x19_60201_lists_of_trusted_entities>
- ETSI TS 119 612 V2.4.1: <https://www.etsi.org/deliver/etsi_ts/119600_119699/119612/02.04.01_60/ts_119612v020401p.pdf>
