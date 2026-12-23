<div align="center">
<h1>walt.id Integration Tests</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Integration test suite for walt.id Community Stack services</p>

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

## Current service test entry point

The former tests in this module targeted Issuer1, Verifier1 and Wallet1. Those implementations and their draft-protocol test fixtures have been retired.

This module remains an aggregate entry point for the maintained service suites:

```bash
./gradlew :waltid-services:waltid-integration-tests:test
```

Run the command from the unified-build root. It runs the Issuer2, Verifier2 and Wallet2 test tasks, including the integration scenarios maintained alongside those services. New service tests belong in the corresponding service's `src/test/kotlin` directory. Protocol library tests and the conformance runners remain separate.

The wallet-migration tool is retained and has its own test task:

```bash
./gradlew :waltid-services:waltid-wallet-migration:test
```

## Join the community

* Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
* Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
* Find more indepth documentation on our [docs site](https://docs.walt.id)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

<div align="center">
<img src="../../assets/walt-banner.png" alt="walt.id banner" />
</div>
