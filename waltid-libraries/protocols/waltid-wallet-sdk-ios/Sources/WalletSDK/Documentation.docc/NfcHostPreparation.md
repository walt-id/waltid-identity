# ``IOSNfcHostPlatformAdapter/prepare(router:sessionScope:)``

Prepares a Core NFC card session for the Kotlin proximity transport.

The generated method forwards to the adapter's transport implementation. The wallet installs
the adapter and prepares NFC engagement for Swift apps.

- Parameters:
  - router: Receives card commands and deactivation events for this session.
  - sessionScope: Required by the Kotlin protocol. The Swift adapter manages its own session lifetime.
