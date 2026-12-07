<div align="center">
<h1>walt.id Wallet SDK - Mobile Persistence Layer</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Platform signing keys and database key contracts for the walt.id Wallet SDK</p>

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

## Use the mobile wallet

Start with the [storage guide](https://docs.walt.id/community-stack/mobile-wallet/keys-and-storage)
for database keys, Android backup exclusions, custom stores, and erasure. The
[Kotlin API reference](https://sdk.docs.walt.id/wallet-mobile/waltid-openid4vc-wallet-persistence-mobile/)
describes the platform key contracts. Swift apps use the
[WalletSDK types](https://ios-sdk.docs.walt.id/documentation/walletsdk/).

The [mobile SDK](../waltid-openid4vc-wallet-mobile) includes this module. It owns
the encrypted database even if the app supplies its own credential or DID store.
Use a fresh database for the first public release. Leave preview files and keys
in their original location. Keep the app and any extensions that share a wallet
on the same SDK revision.

## Work on storage

Platform signing and key protection live here. The
[SQLDelight schema](../waltid-openid4vc-wallet-mobile/src/commonMain/sqldelight/id/walt/wallet2/persistence/db/WalletPersistence.sq),
drivers and migrations are internal to the mobile SDK. When changing them, check
opening, reopening and erasing a wallet with each key source on both platforms.
See the [development guide](../../../docs/mobile-wallet-development.md).

## Related Libraries

- **[waltid-openid4vc-wallet](../waltid-openid4vc-wallet)** — Core wallet library (store interfaces)
- **[waltid-openid4vc-wallet-mobile](../waltid-openid4vc-wallet-mobile)** — Mobile wallet and encrypted storage
- **[waltid-openid4vc-wallet-persistence-server](../waltid-openid4vc-wallet-persistence-server)** — Server-side Exposed persistence

## Join the community

* Connect and get the latest updates: [Discord](https://discord.gg/AW8AgqJthZ) | [Newsletter](https://walt.id/newsletter) | [YouTube](https://www.youtube.com/channel/UCXfOzrv3PIvmur_CmwwmdLA) | [LinkedIn](https://www.linkedin.com/company/walt-id/)
* Get help, request features and report bugs: [GitHub Issues](https://github.com/walt-id/waltid-identity/issues)
* Find more in-depth documentation on our [docs site](https://docs.walt.id)

## License

Licensed under the [Apache License, Version 2.0](https://github.com/walt-id/waltid-identity/blob/main/LICENSE)

<div align="center">
<img src="../../../assets/walt-banner.png" alt="walt.id banner" />
</div>
