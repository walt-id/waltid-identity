# Moving wallet data

Move selected credentials and retained transaction history between wallets using an encrypted document.

Provision trusted ``MigrationCredentialProfile`` entries in the destination's issuance configuration. Each profile identifies the issuer and credential type independently of the file. Direct transfer requires an unbound credential and explicit permission to export its values. PIDs and holder-bound credentials need fresh issuance.

Call ``Wallet/reviewMigrationExport()`` to show the available items. Pass the IDs the user selected to ``Wallet/exportMigration(_:includingValuesFor:passphrase:to:)`` with a file URL. Keep the passphrase only for the active operation.

Open a file with ``Wallet/previewMigrationImport(from:passphrase:)``. Show its authenticated rows, ask separately about history, then call ``MigrationImportReview/restore(itemIDs:restoreHistory:)``. A user who leaves review can call ``MigrationImportReview/discard()``.

Use ``Wallet/pendingMigrationRestores()`` after relaunch. For each receipt call ``MigrationRestore/nextReissuance()``. Open a selected issuer service, then submit its credential offer through the wallet. Present the returned normal issuance session and finish its grant or deferred save. The new destination credential completes that request.
