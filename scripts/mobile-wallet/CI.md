# Prepare and publish a mobile Wallet SDK alpha

Use the [dedicated manual workflow](../../.github/workflows/mobile-wallet-release.yml) on the default branch. The workflow revision and the full reviewed Identity source SHA are separate inputs to the release record. Choose a new numbered alpha. [Alpha01](https://github.com/walt-id/waltid-identity/tree/mobile-wallet/1.4.0-alpha01) is already public.

## Prepare

For a private rehearsal, use [local staging](README.md#private-rehearsal). **Get permission before a hosted preparation.** Readers of this public repository can download the artifacts. Merging and pushing cannot start this workflow.

```sh
gh workflow run mobile-wallet-release.yml -R walt-id/waltid-identity --ref main \
  -f operation=prepare -f version="${NEW_VERSION:?}" -f revision="${REVIEWED_SHA:?}"
```

Check the consumer results, [device journeys](qualification/README.md), notices, exact and dynamic version resolution and [COSE decision](README.md#cose-exception-for-evaluation-alphas). Preserve the successful run, `mobile-maven`, `mobile-apple`, `mobile-record`, the runtime reports and approval outside Actions storage. The record includes the original Maven index bytes or explicit absence for each module.

Use the candidate's Identity revision for guide snippets and its exact Maven coordinate, Swift package URL, version and reference URLs for the installation guide. The generated SwiftPM commit differs from the Identity revision. Review the proposed distribution tree and compare its checksum with the staged WalletCore ZIP.

## Publish

Record explicit approval for that preparation run and the SHA-256 of **candidate.json** in its summary. The digest covers the Identity and workflow revisions, run attempt, artifacts, indexes, notices and reports. The inner Maven inventory and Actions archive have different digests. Workflow dispatch access alone does not establish a separate review.

```sh
gh workflow run mobile-wallet-release.yml -R walt-id/waltid-identity --ref main \
  -f operation=publish -f candidate_run="${CANDIDATE_RUN:?}" \
  -f inventory_sha256="${APPROVED_SHA256:?}"
```

The publisher verifies the run and retained bytes under the shared Maven queue. It takes the source and version from the approved record. It never rebuilds. Check anonymous readback, public installs and runtime comparisons before sharing the guides. Recheck stable selection and exact availability after maintenance or the next stable release.

If an upload stops, investigate before retrying the publication with the same preparation run and digest. Only missing files with unchanged indexes and matching existing bytes can resume. A new preparation attempt needs a new review. Never replace published files. Choose a new version for a changed public build.
