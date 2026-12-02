<div align="center">
<h1>walt.id Mobile Wallet Keys</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Platform signing keys and identity-provider interfaces for both mobile wallet distributions.</p>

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

## Role in the wallet

The [standard mobile SDK](../waltid-openid4vc-wallet-mobile) and [host-managed core](../waltid-openid4vc-wallet-mobile-core) both include this module. It provides wallet key references, signing-key authorization and the Android and iOS platform providers. It also defines the database-key provider interface used when an app supplies a key to the standard SDK. The SQLCipher driver lives in the [mobile persistence adapter](../waltid-openid4vc-wallet-persistence-mobile).

Provider implementations can depend on `id.walt.protocols:waltid-openid4vc-wallet-mobile-keys`. Optional adapters use the shared identity contracts for [Android Block Store recovery](../waltid-openid4vc-wallet-recovery-blockstore), [iOS Keychain recovery](../waltid-openid4vc-wallet-recovery-keychain) and [Enterprise key custody](../waltid-openid4vc-wallet-custody-enterprise). See the [signing identity and recovery guide](../waltid-openid4vc-wallet-mobile/docs/identity-recovery.md) for registration and key ownership.
