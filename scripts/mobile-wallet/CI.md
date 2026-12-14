# Prepare and publish a mobile Wallet SDK alpha

Use the [dedicated manual workflow](../../.github/workflows/mobile-wallet-release.yml) on the default branch. The workflow revision and the full reviewed Identity source SHA are separate inputs to the release record. Choose a new numbered alpha. [Alpha01](https://github.com/walt-id/waltid-identity/tree/mobile-wallet/1.4.0-alpha01) is already public.

## Configure publication once

1. Rehearse preparation privately. Retire the iOS repository's build and release workflows in the distribution transition PR. Preserve its main branch, tags, releases and package URL. Prepare a new candidate on the resulting distribution base.
2. Confirm immutable releases are enabled in the distribution repository. Install a GitHub App only there with repository contents write permission. Allow the approved publisher to fast-forward main and create new version tags. Keep protections against replacement.
3. Configure the Identity environment `mobile-wallet-release` for main with required release reviewers. Set `MOBILE_WALLET_APP_CLIENT_ID` and protect `MOBILE_WALLET_APP_PRIVATE_KEY`, `MAVEN_USERNAME` and `MAVEN_PASSWORD`. Allow the final Identity job to create `mobile-wallet/<version>`. Enable the Identity repository variable `MOBILE_WALLET_RELEASES_ENABLED=true` only after the transition and permissions are confirmed.

The App is used only for the distribution commit, release and SwiftPM tag. Build and install jobs have read access. Verify each protected job against the same approved run and digest. Keep a separate record of who approved the public candidate and the final files.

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

Publication is serialized through final tagging. The publisher verifies the run, retained bytes, Maven indexes and distribution base under the shared Maven queue. It takes the source and version from the approved record. It never rebuilds the artifacts.

1. Fast-forward the iOS repository to the reviewed commit. Upload `WalletCore.zip`, `WalletSDK-<version>-static-sites.tar.gz` and `candidate.json` into a draft. Publish only after all digests match. Verify the immutable prerelease and its `walletcore-<version>` tag.
2. Publish the exact Maven files, verify anonymous readback and repeat the consumer checks. Check the public ZIP against the manifest and run the native demo against the package commit.
3. Once both install paths pass, tag that SwiftPM commit. Resolve the exact version in a fresh external package and preserve the matching Identity revision under `mobile-wallet/<version>`.
4. Coordinate the API rollout separately. [Image assembly](../../docs/mobile-sdk-api/versions.py) restores alpha01 and every retained alpha bundle alongside the unversioned roots. Check both new and historical URLs, declarations, deep links, assets, redirects and unversioned routes before sharing the guides. Recheck stable selection and exact availability after maintenance or the next stable release.

If an upload stops, record the last confirmed step and inspect both destinations. Retry publication with the same preparation run and digest. The publisher can resume a matching draft or reuse a verified immutable release. Only missing files with unchanged indexes and matching existing bytes can resume. Stop for unexpected tags, changed assets or a different distribution base. A new preparation attempt needs a new review. Never replace published files. Choose a new version for a changed public build.
