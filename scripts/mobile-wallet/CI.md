# Prepare and publish a mobile Wallet SDK alpha

Use the [dedicated manual workflow](../../.github/workflows/mobile-wallet-release.yml) on the default branch. The workflow revision and the full reviewed Identity source SHA are separate inputs to the release record. Choose a new numbered alpha. [Alpha01](https://github.com/walt-id/waltid-identity/tree/mobile-wallet/1.4.0-alpha01) is already public.

Stack Stage and Promote share the [version check](../../.github/workflows/version.yml). After stripping an optional leading `v`, both reject numbered mobile alphas and the image aliases `stable` and `latest`. Stage tags images with the supplied version, so accepting an alias could replace a public image before Promote verifies it.

Before enabling mobile releases, link the [merged 1.3.x backport](https://github.com/walt-id/waltid-identity/pull/2699) in the cutover record and note that the 1.1.x and 1.2.x backports are deferred.

If either older line needs a patch, backport the version check and [SDK docs safeguards](#preserve-published-api-references) before running Stage or Promote on that line. Update any pinned version workflow too. Verify that both entry points reject reserved versions and accept a normal patch from the correct branch.

## Configure release access once

The SDK team qualifies the source and consumers. The existing Identity release maintainers own the workflow and approve both sharing a candidate and publishing its files. Configure both GitHub environments for the `main` branch only, with required reviewers from those maintainers. Prevent self-review and administrator bypass. Ensure another reviewer is available when a maintainer starts a run.

| Environment | Approval | Configuration |
|---|---|---|
| `mobile-wallet-candidate` | Share a specific version and source SHA | No secrets. The gate reads the run's approval history before either build starts. |
| `mobile-wallet-release` | Publish an approved run and inventory digest | Set the variable `MOBILE_WALLET_APP_CLIENT_ID` and the secrets `MOBILE_WALLET_APP_PRIVATE_KEY`, `MAVEN_USERNAME` and `MAVEN_PASSWORD` here only. |

1. Install an organization-owned GitHub App only on [the iOS distribution repository](https://github.com/walt-id/waltid-wallet-sdk-ios) with repository Contents read and write access. Confirm the final Identity job can create `mobile-wallet/<version>` with its own token.
2. After a private rehearsal on the integrated revision, pause the old iOS publishers and merge the distribution transition. Require one approval for human changes to `main`, dismiss stale approvals and require the `snapshot` check. Allow only the App to bypass that review rule for direct updates and to create new tags. Keep immutable releases and the separate protections against forced pushes, deletion and tag changes without exceptions.
3. Prepare a fresh candidate against the resulting iOS commit. Set the Identity repository variable `MOBILE_WALLET_RELEASES_ENABLED=true` only after verifying the handover and permissions. This switch controls publication only.

## Prepare

Use [local staging](README.md#private-rehearsal) for a private rehearsal. **Get permission before a hosted preparation.** Signed-in readers can download artifacts as soon as the builds upload them. Merging and pushing cannot start this workflow.

```sh
gh workflow run mobile-wallet-release.yml -R walt-id/waltid-identity --ref main \
  -f operation=prepare -f version="${NEW_VERSION:?}" -f revision="${REVIEWED_SHA:?}"
```

After dispatch checks, another release maintainer reviews the version and full source SHA in `mobile-wallet-candidate`. A missing independent approval stops preparation before any build or upload. If the gate fails, check the environment reviewers and the run's approval history before trying again.

Check the consumer results, [device journeys](qualification/README.md), notices, exact and dynamic version resolution and [COSE decision](README.md#cose-exception-for-evaluation-alphas). Preserve the successful run, `mobile-maven`, `mobile-apple`, `mobile-record`, the runtime reports and approval outside Actions storage. The record includes the original Maven index bytes or explicit absence for each module.

Use the candidate's Identity revision for guide snippets and its exact Maven coordinate, Swift package URL, version and reference URLs for the installation guide. The generated SwiftPM commit differs from the Identity revision. Review the proposed distribution tree and compare its checksum with the staged WalletCore ZIP.

## Publish

Record explicit approval for that preparation run and the SHA-256 of **candidate.json** in its summary. The digest covers the Identity and workflow revisions, run attempt, artifacts, indexes, notices and reports. The inner Maven inventory and Actions archive have different digests. Workflow dispatch access alone does not establish a separate review.

```sh
gh workflow run mobile-wallet-release.yml -R walt-id/waltid-identity --ref main \
  -f operation=publish -f candidate_run="${CANDIDATE_RUN:?}" \
  -f inventory_sha256="${APPROVED_SHA256:?}"
```

For each `mobile-wallet-release` approval, check the same run ID and digest for publication, SwiftPM tagging and Identity tagging. Record these approvals separately from permission to share the candidate. Publication is serialized through final tagging. The publisher verifies the run, retained bytes, Maven indexes and distribution base under the shared Maven queue. It takes the source and version from the approved record. It never rebuilds the artifacts.

1. Fast-forward the iOS repository to the reviewed commit. Upload `WalletCore.zip`, `WalletSDK-<version>-static-sites.tar.gz` and `candidate.json` into a draft. Publish only after all digests match. Verify the immutable prerelease and its `walletcore-<version>` tag.
2. Publish the exact Maven files, verify anonymous readback and repeat the consumer checks. Check the public ZIP against the manifest and run the native demo against the package commit.
3. Once both install paths pass, tag that SwiftPM commit. Resolve the exact version in a fresh external package and preserve the matching Identity revision under `mobile-wallet/<version>`.
4. Coordinate the [API rollout](#preserve-published-api-references) separately. Check new and historical URLs, declarations, deep links, assets, redirects and unversioned routes before sharing the guides.

If an upload stops, record the last confirmed step and inspect both destinations. Retry publication with the same preparation run and digest. The publisher can resume a matching draft or reuse a verified immutable release. Only missing files with unchanged indexes and matching existing bytes can resume. Stop for unexpected tags, changed assets or a different distribution base. A new preparation attempt needs a new review. Never replace published files. Choose a new version for a changed public build.

An [interrupted GitHub upload](https://docs.github.com/en/rest/releases/assets#upload-a-release-asset) can reserve a filename. On the same approved, unpublished draft, a retry rechecks the asset ID and removes only an expected zero-byte `starter` without a digest. It verifies removal before uploading the approved file. Never use `--clobber`.

## Check Maven resolution

The candidate records what an existing Gradle consumer resolves for `id.walt.protocols:waltid-openid4vc-wallet-jvm` with `1.3.0` and `1.+` independently. Publication refreshes both selections before the first write and after anonymous readback. A difference from `mobile-record/evidence/maven-selection.txt` stops the workflow. Retain the `maven-selections-<attempt>` reports with the release record.

After repository maintenance or the next stable release, repeat the check from the Identity root with JDK 21 and compare with the retained reports.

```sh
./gradlew -p scripts/mobile-wallet/qualification --refresh-dependencies checkMavenSelection
```

The exact pin must stay fixed. Account for any change to the dynamic selection with an intentional stable release. Investigate an indexed alpha immediately. Recheck the exact SDK installation and COSE dependency too.

## Preserve published API references

[Image assembly](../../docs/mobile-sdk-api/versions.py) restores alpha01 and each checksummed WalletCore release bundle alongside the unversioned roots. Before changing any stable tags, [Promote](../../.github/workflows/promote.yml) fetches that inventory again under the shared release lock. It checks every retained Kotlin and Swift file in both Linux architectures and passes the verified image digest through to production.

If a new SDK ships after staging, keep the current sites live. Refresh the staged docs image from the same stack sources with all retained releases and repeat the check before promotion. For a separate docs rollout, run this check with authenticated GitHub CLI and Docker access, then deploy that exact digest under the release lock.

```sh
python3 docs/mobile-sdk-api/versions.py --verify-image "waltid/waltid-sdk-docs@${DIGEST:?}"
```

Maintenance workflows must enforce the same check or leave both the live SDK docs deployment and its `stable` and `latest` tags untouched. Before sharing guides, rehearse staging the previous image, rolling out the new SDK references and confirming that promotion rejects the older image.
