# walt.id Libraries

by [walt.id](https://walt.id)

Comprehensive collection of multiplatform libraries for digital identity, credentials, and cryptography



## Statuses Explained


|                                                                                                                                                                            |                                                                                                                                                                                     |
| -------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| *This project is being actively maintained by the development team at walt.id. Regular updates, bug fixes, and new features are being added.*                              | *This project is not actively maintained. Certain features may be outdated or not working as expected. We encourage users to contribute to the project to help keep it up to date.* |
| *This project is deprecated and no longer maintained. It should not be used in new projects. Please use our alternative libraries or migrate to recommended replacements.* | *This project is still supported by the development team at walt.id, but is planned for deprecation. We encourage users to migrate to using our alternative libraries.*             |


## Overview

This directory contains all the core libraries that power the walt.id identity ecosystem. These libraries are organized by domain and provide multiplatform support (JVM, Android, JavaScript, and iOS) for building digital identity applications, credential management systems, cryptographic operations, and authentication services.

## Library Categories

### [Authentication & Authorization](./auth/)

Libraries for implementing authentication and authorization systems:

- **[🟢 waltid-ktor-authnz](./auth/waltid-ktor-authnz)**: Flexible authentication and authorization framework for Ktor applications with multi-method support
- **[🟢 waltid-permissions](./auth/waltid-permissions)**: Permission management system for access control
- **[🟡 waltid-idpkit](./auth/waltid-idpkit)**: Identity Provider toolkit for OIDC-based authentication with verifiable credentials

### [Cryptography](./crypto/)

Libraries for cryptographic operations and key management:

- **[🟢 waltid-crypto](./crypto/waltid-crypto)**: Multiplatform cryptographic library with support for multiple algorithms and KMS backends
- **[🔨 waltid-crypto2](./crypto/waltid-crypto2)** — Multiplatform key and signature types used by the wallet and its signing providers.
- **[🟢 waltid-cose](./crypto/waltid-cose)**: CBOR Object Signing and Encryption (COSE) implementation
- **[🟢 waltid-x509](./crypto/waltid-x509)**: X.509 certificate handling and validation
- **[🔨 waltid-crypto2-signum](./crypto/waltid-crypto2-signum)** — Mobile managed-key provider for Android Keystore and iOS Keychain or Secure Enclave.
- **[🟡 waltid-crypto-aws](./crypto/waltid-crypto-aws)**: AWS Key Management Service (KMS) integration
- **[🟡 waltid-crypto-azure](./crypto/waltid-crypto-azure)**: Azure Key Vault integration for key management and cryptographic operations
- **[🟡 waltid-crypto-oci](./crypto/waltid-crypto-oci)**: Oracle Cloud Infrastructure (OCI) KMS integration

### [Credentials](./credentials/)

Libraries for working with digital credentials across multiple formats:

- **[🟢 waltid-digital-credentials](./credentials/waltid-digital-credentials)**: Unified abstraction layer for parsing and verifying credentials (W3C, SD-JWT, mdoc)
- **[🟢 waltid-w3c-credentials](./credentials/waltid-w3c-credentials)**: W3C Verifiable Credentials implementation (v1.1 and v2.0)
- **[🟠 waltid-mdoc-credentials](./credentials/waltid-mdoc-credentials)**: ISO/IEC 18013-5:2021 mdoc implementation
- **[🟢 waltid-mdoc-credentials2](./credentials/waltid-mdoc-credentials2)**: Modern mdoc credentials implementation
- **[🟢 waltid-mdoc-proximity](./credentials/waltid-mdoc-proximity)** — Shared mdoc holder session for in-person presentation.
- **[🟢 waltid-mdoc-proximity-mobile](./credentials/waltid-mdoc-proximity-mobile)** — Android and iOS transports for mdoc proximity presentation.
- **[🟢 waltid-mdoc-reader-trust](./credentials/waltid-mdoc-reader-trust)** — Evaluates the trust of an authenticated mdoc reader.
- **[🟢 waltid-credential-status](./credentials/waltid-credential-status)** — Resolves and verifies status-list evidence for credentials.
- **[🟢 waltid-status-list](./credentials/waltid-status-list)** — Kotlin codecs for IETF Token Status Lists.
- **[🟢 waltid-dcql](./credentials/waltid-dcql)**: Digital Credentials Query Language (DCQL) for OpenID4VP 1.0
- **[🟠 waltid-dif-definitions-parser](./credentials/waltid-dif-definitions-parser)**: DIF Presentation Definition parser
- **[🟠 waltid-verification-policies](./credentials/waltid-verification-policies)**: Legacy verification policy system for draft implementations
- **[🟢 waltid-verification-policies2](./credentials/waltid-verification-policies2)**: Modern verification policy system for OpenID4VP 1.0
- **[🟢 waltid-verification-policies2-vp](./credentials/waltid-verification-policies2-vp)**: Verification policies for Verifiable Presentations (VP)
- **[🟢 waltid-holder-policies](./credentials/waltid-holder-policies)**: Policy-based access control for wallet holders
- **[🟢 waltid-digital-credentials-examples](./credentials/waltid-digital-credentials-examples)**: Example credentials for testing and development
- **[🟢 waltid-vical](./credentials/waltid-vical)**: VICAL trust list validation for mdoc credentials
- **[🟢 waltid-trust-registry](./credentials/waltid-trust-registry)**: EU Trusted Lists and Lists of Trusted Entities parsing and querying
- **[🟢 waltid-credential-key-resolver](./credentials/waltid-credential-key-resolver)**: JWT signing key resolution via DID, x5c, or HTTPS well-known metadata

### [Protocols](./protocols/)

Libraries implementing identity and credential protocols:

- **[🟠 waltid-openid4vc](./protocols/waltid-openid4vc)**: OpenID for Verifiable Credentials (OID4VCI, OID4VP, SIOPv2) - draft implementations
- **[🟢 waltid-openid4vci](./protocols/waltid-openid4vci)**: OpenID for Verifiable Credential Issuance (OpenID4VCI) 1.0 OAuth2 provider
- **[🟢 waltid-openid4vci-wallet](./protocols/waltid-openid4vci-wallet)**: OpenID4VCI 1.0 wallet (holder) implementation
- **[🟢 waltid-openid4vp](./protocols/waltid-openid4vp)**: Core OpenID4VP 1.0 library with DCQL support
- **[🟢 waltid-openid4vp-verifier](./protocols/waltid-openid4vp-verifier)**: OpenID4VP 1.0 verifier implementation
- **[🟢 waltid-openid4vp-wallet](./protocols/waltid-openid4vp-wallet)**: OpenID4VP 1.0 wallet implementation
- **[🟢 waltid-openid4vp-clientidprefix](./protocols/waltid-openid4vp-clientidprefix)**: Client ID prefix parsing and authentication for OpenID4VP
- **[🟢 waltid-openid4vp-verifier-openapi](./protocols/waltid-openid4vp-verifier-openapi)**: OpenAPI schema generation for OpenID4VP verifier endpoints
- **[🟢 waltid-18013-7-verifier](./protocols/waltid-18013-7-verifier)**: ISO/IEC 18013-7 Annex C (DC API / Apple Wallet) verifier support
- **[🟢 waltid-openid4vc-wallet](./protocols/waltid-openid4vc-wallet)**: Wallet SDK for OpenID4VCI 1.0 issuance and OpenID4VP 1.0 presentation
- **[🟢 waltid-openid4vc-wallet-mobile](./protocols/waltid-openid4vc-wallet-mobile)** — Standard Kotlin wallet SDK with a SQLCipher-encrypted database.
- **[🟢 waltid-openid4vc-wallet-mobile-core](./protocols/waltid-openid4vc-wallet-mobile-core)** — Kotlin wallet SDK for apps that supply durable storage.
- **[🟢 waltid-openid4vc-wallet-mobile-keys](./protocols/waltid-openid4vc-wallet-mobile-keys)** — Platform signing keys and shared recovery and custody interfaces for both distributions.
- **[🟢 waltid-openid4vc-wallet-persistence-mobile](./protocols/waltid-openid4vc-wallet-persistence-mobile)** — SQLDelight schema, migrations and SQLCipher drivers for the standard wallet.
- **[🟢 waltid-wallet-sdk-ios](./protocols/waltid-wallet-sdk-ios)** — Native Swift wallet API for the standard encrypted database.
- **[🟢 waltid-wallet-sdk-ios-core](./protocols/waltid-wallet-sdk-ios-core)** — The same Swift wallet API with an independent, SQLCipher-free package for host storage.
- **[🟢 waltid-openid4vc-wallet-recovery-blockstore](./protocols/waltid-openid4vc-wallet-recovery-blockstore)** — Optional Android identity recovery through Google Play services Block Store.
- **[🟢 waltid-openid4vc-wallet-recovery-keychain](./protocols/waltid-openid4vc-wallet-recovery-keychain)** — Optional iOS identity recovery through synchronizable Keychain records.
- **[🟢 waltid-openid4vc-wallet-custody-enterprise](./protocols/waltid-openid4vc-wallet-custody-enterprise)** — Optional adapter that copies an eligible identity key to an Enterprise KMS.
- **[waltid-mobile-test-utils](./protocols/waltid-mobile-test-utils)** — Shared fixture clients and annotations for Android wallet tests.
- **[🟢 waltid-openid4vc-wallet-persistence-server](./protocols/waltid-openid4vc-wallet-persistence-server)**: Exposed-based server persistence (SQLite, PostgreSQL)
- **[🟢 waltid-openid4vc-wallet-server](./protocols/waltid-openid4vc-wallet-server)**: Ktor HTTP route handlers for the Wallet SDK

### [SD-JWT](./sdjwt/)

Libraries for Selective Disclosure JWT (SD-JWT) credentials:

- **[🟢 waltid-sdjwt](./sdjwt/waltid-sdjwt)**: Multiplatform SD-JWT implementation with selective disclosure support

### [Web](./web/)

Libraries for web server functionality:

- **[🟢 waltid-ktor-notifications-core](./web/waltid-ktor-notifications-core)**: Core library for Ktor server notifications (SSE, webhooks)
- **[🟢 waltid-ktor-notifications](./web/waltid-ktor-notifications)**: Ktor plugin for session notifications
- **[🟢 waltid-web-data-fetching](./web/waltid-web-data-fetching)**: Configurable HTTP data fetching with caching, retry logic, and URL filtering

### Core Libraries

Standalone libraries providing core functionality:

- **[🟢 waltid-did](./waltid-did)**: Decentralized Identifier (DID) library with support for multiple DID methods
- **[🟠 waltid-core-wallet](./waltid-core-wallet)**: Core wallet helpers for building wallets on top of OpenID4VC
- **[🟢 waltid-library-commons](./waltid-library-commons)**: Common utilities and shared code for walt.id libraries
- **[🟢 waltid-java-compat](./waltid-java-compat)**: Java compatibility layer for Kotlin libraries

## Getting Started

Each library has its own README with detailed documentation. For quick reference:

- **Building a mobile wallet?** Choose the standard or host-managed distribution for Kotlin or Swift in the [mobile wallet catalog](./protocols/README.md#mobile-wallet-libraries).
- **Integrating the shared wallet protocols?** Use [waltid-openid4vc-wallet](./protocols/waltid-openid4vc-wallet) for OpenID4VCI 1.0 issuance and OpenID4VP 1.0 presentation.
- **Working with credentials?** See [waltid-digital-credentials](./credentials/waltid-digital-credentials) for the unified abstraction
- **Need cryptography?** Check [waltid-crypto](./crypto/waltid-crypto) for key management and operations
- **Building authentication?** See [waltid-ktor-authnz](./auth/waltid-ktor-authnz) for flexible auth systems
- **Implementing protocols?** Review [waltid-openid4vci](./protocols/waltid-openid4vci) for credential issuance and [waltid-openid4vp](./protocols/waltid-openid4vp) for presentation

## Multiplatform Support

Most libraries in this directory support multiple platforms:

- **JVM**: Full support for Kotlin/Java applications
- **Android** — Enable Android wallet modules with the `enableAndroidBuild=true` Gradle property.
- **JavaScript**: Browser and Node.js support
- **iOS**: Native iOS support (enabled via `enableIosBuild=true` Gradle property)

Platform-specific implementations are provided inside the multiplatform modules where needed.

## Join the community

- Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
- Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
- Find more indepth documentation on our [docs site](https://docs.walt.id)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)
