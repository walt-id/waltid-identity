# Crypto1 retirement - WAL-1932

The migration and removal changes are separate drafts. The migration moves shared utilities and current credential mappings out of legacy modules and uses the maintained JOSE parser in current token-processing paths. The removal draft retires the approved v1 services and modules, ports current integration fixtures, and removes Java COSE from the maintained service runtime graphs.

Crypto1 remains in those runtime graphs. Crypto2 is experimental, and removing crypto1 requires more than replacing imports.

## Remaining boundaries

| Area | Remaining work |
| --- | --- |
| Configuration and persistence | API2 and Enterprise still accept `DirectSerializedKey`, `KeySerialization` and legacy provider records. Define the replacement configuration contract and migrate existing records before removing these readers. |
| DID and credential key resolution | Current modules retain legacy `Key` APIs alongside crypto2 resolvers. Move callers to the crypto2 APIs, then review removal of published compatibility methods. |
| Credential, COSE and X.509 APIs | Signing, verification and certificate helpers retain legacy key overloads. Their removal needs a public API compatibility decision as well as caller migration. |
| Remote and hardware keys | Preserve AWS, Azure, OCI and platform-backed behavior. A working local-JWK conversion does not establish that remote, HSM or non-exportable keys migrate correctly. |
| Wallet storage and mobile SDK | Verify persisted provider bindings, key authorization and recovery across restart. Keep Kotlin/Swift API parity and native ABI checks in the release gate. |

The existing `waltid-crypto2-migration-v1` module provides one-way conversion of persisted keys. Local JWK conversion works offline; remote records require an explicitly registered provider-aware migrator. It does not provide a reverse conversion.

Retired Enterprise resources are a separate deployment boundary. The removal draft refuses startup while those resources remain and preserves their stored data. Operators need a migration path before deploying that draft.

## Validation before removing crypto1

- Run `./gradlew test allTests` from the unified build with the configured Keycloak OAuth client secret and the pinned live conformance suite. Report environment-backed checks separately when their prerequisites are unavailable.
- Exercise Issuer2, Verifier2 and Wallet2 through their HTTP routes with local and supported remote keys, including credential issuance, holder binding, revocation and presentation verification.
- Load configuration through the real startup path. Migrate stored keys and resources, reconstruct service state, and verify signing and verification still work with MongoDB and PostgreSQL persistence.
- Cover missing keys, unsupported providers, invalid signatures and insufficient key permissions without converting client errors into HTTP 500 responses.
- Run Android/iOS device tests, Swift bridge tests and ABI checks for hardware keys, recovery and authorization prompts.
- Inspect the runtime classpaths of all three OSS API2 services and Enterprise. Removing Java COSE and removing crypto1 are separate dependency checks.

Published legacy overloads, configuration readers and provider support remain release work; the current drafts do not establish complete crypto1 removal.
