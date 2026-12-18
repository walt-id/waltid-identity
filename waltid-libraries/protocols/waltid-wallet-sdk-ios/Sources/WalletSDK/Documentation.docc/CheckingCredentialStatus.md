# Observe and refresh credential status

Read the wallet’s local observations and choose when to contact an issuer.

## Overview

Read ``Wallet/credentialSummaries()`` and use ``CredentialSummary/display(preferredLocales:)`` for offline cards. Keep the row ID with the wallet. The managed store reads display fields without loading signed payloads. Open ``Wallet/credential(id:)`` for details. A missing row returns nil. Match ``CredentialSummary/claimLabels(preferredLocales:)`` to actual values by full path. See [list and detail examples](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk#list-credentials-and-open-a-detail).

``Wallet/credentialStatusSnapshot()`` and ``Wallet/credentialStatuses`` read the same local state. The stream buffers the latest snapshot and updates when evidence becomes stale. Cancelling its consumer releases the native collector. ``Wallet/refreshCredentialStatuses(ids:force:)`` reports independent outcomes for each credential. Read the [Kotlin and Swift status guide](https://docs.walt.id/community-stack/mobile-wallet/check-credential-status) for foreground triggers, platform scheduling, persistence and host UI decisions.

A malformed advisory leaves the credential readable. Swift snapshot and stream decoding can still throw. Preserve the last adverse observation and its time, and show that the current state is unavailable until another snapshot arrives. Restore access and start a new stream after a read failure. Reread local state after interrupted refresh or deletion before deciding whether to retry.

For remote sharing, present the statuses in ``PresentationReview``. A change to a selected advisory can throw ``WalletError/credentialStatusReviewChanged`` before delivery. The revision binds each reference to its exact value and warning. A timestamp-only update preserves consent. For a platform-mediated request, use the revisions rendered for that request.

### Background refresh

Use ``Wallet/setCredentialStatusMaintenance(_:)`` while the foreground wallet is authorized. On background delivery, pass the saved binding and the original App Group and Keychain settings to ``Wallet/refreshDueStatusesForExistingWallet(binding:crossProcessAccess:maxItems:budget:)``. Reconcile a preference change with ``Wallet/reconcileCredentialStatusMaintenance(automaticChecks:resumePaused:)``. Replace scheduled work when the binding changes. Check the current binding before alerting or retiring a task. Reread local state on unlock even after expiration without a result. Acknowledge the version actually displayed from ``CredentialStatusSnapshot/pendingNotices`` with ``Wallet/acknowledgeCredentialStatusNotice(credentialID:version:)``.
