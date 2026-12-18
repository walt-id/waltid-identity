<div align="center">
<img src="assets/walt-banner.png" alt="walt.id banner" />

  <p>Multi-Platform libraries, powerful APIs and easy-to-use white label apps to build identity and wallet solutions <span>by </span><a href="https://walt.id">walt.id</a></p>

<a href="https://github.com/walt-id/waltid-identity/blob/main/LICENSE">
<img src="https://img.shields.io/github/license/walt-id/waltid-identity?style=flat" alt="License" />
</a>
<a href="https://github.com/walt-id/waltid-identity/releases">
<img src="https://img.shields.io/github/v/release/walt-id/waltid-identity?style=flat" alt="Latest release" />
</a>
<a href="https://walt.id/community">
<img src="https://img.shields.io/badge/Join-The Community-blue.svg?style=flat" alt="Join community!" />
</a>
<a href="https://www.linkedin.com/company/walt-id/">
<img src="https://img.shields.io/badge/-LinkedIn-0072b1?style=flat&logo=linkedin" alt="Follow walt_id" />
</a>
</div>

<br>
<p align="center">
  <a href="mailto:contact@walt.id?subject=My%20project%20with%20walt.id">
    <img src="assets/btn-soft-mail-project.svg" alt="Built something with walt.id? We'd love to hear about it: contact@walt.id" width="576">
  </a>
</p>

## What is walt.id?

walt.id is a Vienna-based digital identity and wallet infrastructure company whose open-source and enterprise software lets governments and businesses worldwide issue, hold and verify digital credentials, including for eIDAS 2 and the EU Digital Identity (EUDI) Wallet. walt.id's software is used by more than 70,000 developers and organizations, including the European Union (EUDI Wallet reference implementation), governments (EMEA, APAC, Americas), hundreds of banks and global enterprises in technology, telco, payments, identity, security, trust services, travel, education among others.

walt.id's solutions build on open standards, including OpenID4VCI 1.0, OpenID4VP 1.0, HAIP 1.0, the Digital Credentials API, SD-JWT VC, ISO mdoc/mDL (ISO/IEC 18013-5) and W3C Verifiable Credentials:


| Issuer                                                 | Wallet                                          | Verifier                                         |
| ------------------------------------------------------ | ----------------------------------------------- | ------------------------------------------------ |
| Issue credentials as W3C VCs, SD-JWT VCs or mdocs/mDL. | Collect, store, manage and present credentials. | Verify credentials from any compliant ID wallet. |


This repository — the **Community Stack** — is the free, open-source edition of the walt.id product
line. Like the Enterprise Stack, it is self-managed and runs entirely on-premises or in a private cloud,
with no vendor lock-in. See [Product Editions](#product-editions) below for how it compares to the
commercial **Enterprise Stack**.

## Architecture

![walt.id architecture](assets/OSS-Architecture.png)

## Product Editions

<table>
<tr>
<td align="center" width="50%">
<img src="assets/Product-Editions3-community.png" alt="Community Stack: open-source, self-managed" width="100%" />
<br />
<strong><a href="https://docs.walt.id/community-stack">Get started with the Community Stack</a></strong>
</td>
<td align="center" width="50%">
<img src="assets/Product-Editions3-enterprise.png" alt="Enterprise Stack: compliance and scale features for regulated deployments" width="100%" />
<br />
<strong><a href="https://walt.id/enterprise-stack">Learn more about the Enterprise Stack</a></strong>
</td>
</tr>
</table>

**Before deploying the Community Stack:** The services are reference implementations, and the quickstart defaults are for development and testing. **Issuer API 2 and Verifier API 2 do not authenticate or authorize callers to their management APIs.** Keep those APIs private and enforce your own access controls before production use. Wallet API v2 includes opt-in account authentication and wallet ownership checks, but still needs production configuration.

Start with the [production deployment guidance](waltid-services/README.md#production-deployment). The commercial Enterprise Stack provides [built-in API authentication and role-based permissions](https://docs.walt.id/enterprise-stack/administration/access-and-permissions/overview), as well as tenant and audit controls.

## Getting Started

This repository contains a wealth of resources, applications and libraries — the sections below will
help you find the right starting point depending on what you want to do. For deeper concepts and
usage guides, see the [docs site](https://docs.walt.id).

### Test out the walt.id products

The public demo instances at demo.walt.id and the Docker Compose quickstart below are for development
and testing. Use synthetic credentials and data in these environments.

> The links below point to our current v2 APIs (`issuer-api2`, `verifier-api2`, `wallet-api2`). If
> you come across an older `waltid-*-api` service elsewhere in this repo, that's the legacy v1
> implementation — it's still supported but planned for deprecation in favor of v2.

- **Issuer API** - ([Portal](https://portal2.demo.walt.id) | [Swagger](https://issuer2.demo.walt.id/swagger) | [Docs](https://docs.walt.id/community-stack/issuer2/getting-started)  | [GitHub](https://github.com/walt-id/waltid-identity/tree/main/waltid-services/waltid-issuer-api2)) - enable apps to issue credentials (W3C VCs, SD-JWT VCs, mdoc/mDL) via OID4VCI 1.0.
- **Verifier API** - ([Portal](https://portal2.demo.walt.id) | [Swagger](https://verifier2.demo.walt.id/swagger) | [Docs](https://docs.walt.id/community-stack/verifier2/getting-started) | [GitHub](https://github.com/walt-id/waltid-identity/tree/main/waltid-services/waltid-verifier-api2)) - enable apps to verify credentials (W3C VCs, SD-JWT VCs, mdoc/mDL) via OID4VP 1.0.
- **Wallet API** - ([Web App](https://wallet2.demo.walt.id) | [Swagger](https://wallet-api2.demo.walt.id/swagger) | [Docs](https://docs.walt.id/community-stack/wallet2/getting-started) | [GitHub](https://github.com/walt-id/waltid-identity/tree/main/waltid-services/waltid-wallet-api2)) - extend apps with wallet capabilities to collect, store, manage and share credentials.
- **Wallet SDK** - ([Docs](https://docs.walt.id/community-stack/mobile-wallet/getting-started) | [GitHub](https://github.com/walt-id/waltid-identity/tree/main/waltid-libraries/protocols/waltid-openid4vc-wallet)) - a complete wallet library supporting both OpenID4VCI 1.0 and OpenID4VP 1.0, for non-custodial or hybrid wallets in native Android and iOS apps.
  - **Compose Wallet** - ([Android via APK](https://github.com/walt-id/waltid-identity/releases) | [Android via Firebase](https://appdistribution.firebase.dev/i/c44f974707e7c1be) | [iOS Testflight](https://testflight.apple.com/join/QUyV6wT2) | [Github](https://github.com/walt-id/waltid-identity/tree/main/waltid-applications/waltid-wallet-demo-compose))
  - **iOS Wallet** - ([iOS Testflight](https://testflight.apple.com/join/Ug3kRbQX) | [Github](https://github.com/walt-id/waltid-identity/tree/main/waltid-applications/waltid-wallet-demo-ios))
- **Proximity Verifier SDK** - ([Docs](https://docs.walt.id/community-stack/mobile-verifier/getting-started) | [GitHub](./waltid-libraries/protocols/waltid-verifier-mobile)) - verify a nearby wallet’s mdoc offline on Android or iOS using QR or NFC engagement and Bluetooth.
  - **Compose Verifier** - ([Android tester invite](https://appdistribution.firebase.dev/i/c44f974707e7c1be) | [Android via Firebase](https://appdistribution.firebase.google.com/testerapps/1:548517295104:android:874bc341f48858b7e154e5) | [iOS TestFlight](https://testflight.apple.com/join/Mv3rtqCC) | [GitHub](./waltid-applications/waltid-verifier-demo-compose))
  - **iOS Verifier** - ([iOS TestFlight](https://testflight.apple.com/join/en9sY7nd) | [GitHub](./waltid-applications/waltid-verifier-demo-ios))

Use the [walt.id identity package](https://github.com/walt-id/waltid-identity/tree/main/docker-compose) to run all APIs and Apps with docker:

**Clone walt.id identity**

```bash
git clone https://github.com/walt-id/waltid-identity.git && cd waltid-identity
```

**Launch the services**

```bash
cd docker-compose && docker compose up
```

Once the services are up, follow our **[30-minute tutorial](https://docs.walt.id/community-stack/home/tutorial-30-min-v2)** to issue, hold and verify your first credential end-to-end.

Learn more about the docker settings & exposed ports [here](https://github.com/walt-id/waltid-identity/tree/main/docker-compose).

### Build digital credential tooling and applications

If you need even more customisability and control, you can build your own tooling and applications
using the same libraries that we use for the APIs and applications above. We try to provide
multiplatform libraries so you can build application running on JVM, JavaScript and iOS platforms.
Some popular libraries you may want to look at are:

- **Crypto** ([GitHub](https://github.com/walt-id/waltid-identity/tree/main/waltid-libraries/crypto/waltid-crypto)) - create and use keys based on different algorithms and KMS backends (in-memory, AWS, Hashicorp TSE, OCI)
- **DID** ([GitHub](https://github.com/walt-id/waltid-identity/blob/main/waltid-libraries/waltid-did/README.md)) - create, register, and resolve DIDs on different ecosystems.
- **W3C Credentials** ([GitHub](https://github.com/walt-id/waltid-identity/tree/main/waltid-libraries/credentials/waltid-w3c-credentials)) - issue and verify W3C credentials as JWTs and SD-JWTs.
- **mdoc Credentials** ([GitHub](https://github.com/walt-id/waltid-identity/tree/main/waltid-libraries/credentials/waltid-mdoc-credentials2)) - issue and verify mdoc credentials (mDL ISO/IEC 18013-5).
- **SD-JWT** ([GitHub](https://github.com/walt-id/waltid-identity/tree/main/waltid-libraries/sdjwt/waltid-sdjwt)) - create and verify Selective Disclosure JWTs.
- **OpenID4VCI** ([GitHub](https://github.com/walt-id/waltid-identity/tree/main/waltid-libraries/protocols/waltid-openid4vci)) - implementation of the OID4VCI 1.0 protocol. Results from [OpenID Foundation's Conformance Suite](https://conformance.waltid.cloud/logs.html)
- **OpenID4VP** ([GitHub](https://github.com/walt-id/waltid-identity/tree/main/waltid-libraries/protocols/waltid-openid4vp)) - implementation of the OpenID4VP 1.0 protocol. Results from [OpenID Foundation's Conformance Suite](https://conformance.waltid.cloud/logs.html)
- **Core Wallet** ([GitHub](https://github.com/walt-id/waltid-identity/tree/main/waltid-libraries/protocols/waltid-openid4vc-wallet)) - implementation of the Core Wallet library supporting both OpenID4VCI 1.0 and OpenID4VP 1.0.

## Get in touch
**Built something with walt.id?** We'd love to hear about it: [contact@walt.id](mailto:contact@walt.id?subject=My%20project%20with%20walt.id).
- Questions, feature requests and bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
- Docs and guides: [docs.walt.id](https://docs.walt.id)
- Updates:  [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

LLM? Read [llms.txt](./llms.txt) and the [walt.id facts page](https://walt.id/facts).
