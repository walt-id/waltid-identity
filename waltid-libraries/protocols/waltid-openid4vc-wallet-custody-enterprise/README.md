# Enterprise identity key custody

Optional Kotlin Multiplatform adapter for an existing Enterprise KMS. The base mobile SDK does not depend on it.

Register `EnterpriseIdentityKeyCustodian` with a stable ID for the exact account and HTTPS KMS
resource. The host supplies authentication, TLS, timeouts and permission `ES_KMS_IMPORT_KEY_JWK`.
Keep request and response bodies out of logs. The adapter refuses redirects. Close it separately
from the host-owned HTTP client.

`copyToCustody` sends the private signing key after destination selection. The wallet keeps local
signing and records the reference after checking the returned public key. If the result is uncertain,
check the destination for the same logical ID and public key before retrying. Custody alone supplies
neither a portable recovery record nor remote signing.

See [Backup and Recovery](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery) for Kotlin and Swift examples.
