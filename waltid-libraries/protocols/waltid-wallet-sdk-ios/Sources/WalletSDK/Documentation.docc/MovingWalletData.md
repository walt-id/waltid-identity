# Moving wallet data

Move selected credentials and retained transaction history between wallets using an encrypted document.

Provision trusted ``MigrationCredentialProfile`` entries on both installations. The default list is empty. During rotation, configure one entry per signer with matching issuer details and permissions. The shared core validates those profiles when the wallet opens. Each identifies the issuer and credential type independently of the file. Direct transfer requires an unbound credential and explicit permission to export its values. PIDs and holder-bound credentials need fresh issuance.

Call ``Wallet/reviewMigrationExport()`` to show the available items. Pass the IDs the user selected to ``MigrationExportReview/export(includingValuesFor:includeHistory:passphrase:to:)`` with a file URL. History is included by default. If the file would exceed 8,192 events or 4 MiB of plaintext, ask the holder whether to leave history on this device. Keep the passphrase only for the active operation.

Open a file with ``Wallet/previewMigrationImport(from:passphrase:)``. Show its authenticated rows, ask separately about history, then call ``MigrationImportReview/restore(itemIDs:restoreHistory:)``. A user who leaves review can call ``MigrationImportReview/discard()``.

Use ``Wallet/pendingMigrationRestores()`` after relaunch. This returns outstanding issuer requests. Each new import checks the current store and skips identical or unselected values. For each receipt call ``MigrationRestore/nextReissuance()``. Open the URL returned by ``MigrationIssuerVisit/begin()``. If the app receives an offer directly, pass it to ``MigrationIssuerVisit/reviewOffer(_:)``. Present the returned normal issuance session and finish its grant or deferred save. The new destination credential completes that request.
