# Publish a mobile Maven alpha

Use [Release candidate on manual push](../../.github/workflows/release-candidate.yml) twice on the same reviewed commit. **Leaving all mobile fields empty starts a stack release.** Before merge, use the CLI to [select the branch](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow). Stop if GitHub rejects the mobile inputs.

The upload uses the existing stack Maven credentials. Confirm write access, retention of unlisted versions, preservation of indexes during maintenance and protection against concurrent writes.

[Alpha01](https://github.com/walt-id/waltid-identity/tree/mobile-wallet/1.4.0-alpha01) is already public. Choose an unused version. Replace the [COSE snapshot](README.md#cose-exception-for-140-alpha01) or explicitly approve and update its version check before the next cut.

## 1. Build

Get permission first. Anyone with read access to this public repository can download the candidate. Set `REVIEWED_SHA` to the full commit you reviewed.

```sh
branch=feature/wal-1970-mobile-wallet-alpha
version="${NEW_VERSION:?Set an unused mobile version}"
gh workflow run release-candidate.yml -R walt-id/waltid-identity --ref "$branch" \
  -f release_version="$version" -f mobile_wallet_sha="${REVIEWED_SHA:?}"
```

Wait for **Build mobile Maven** to succeed. It checks the packages, consumers and Maven destinations without publishing. Keep the run, `mobile-maven` bundle, original `mobile-indexes` and reports. [Try the exact packages](qualification/README.md) on device. Review the guide, notices, limitations and smoke results.

## 2. Publish

**Dispatching again with the two extra inputs authorizes upload.** Anyone with workflow write access can do this. Record approval first. Take the run ID and SHA-256 of `inventory.sha256` from the successful preflight summary. The Actions archive has a different digest.

```sh
gh workflow run release-candidate.yml -R walt-id/waltid-identity --ref "${branch:?}" \
  -f release_version="${version:?}" -f mobile_wallet_sha="${REVIEWED_SHA:?}" \
  -f mobile_candidate_run="${CANDIDATE_RUN:?}" -f mobile_inventory_sha256="${INVENTORY_SHA256:?}"
```

**Publish mobile Maven** checks the run, revision, receipt, files and original indexes. It uploads those files to `https://maven.waltid.dev/releases`, reads them back anonymously and repeats the consumer checks against public Maven. Confirm the results before sharing the guides. Recheck stable selection after repository maintenance.

- If the branch moved, select a reviewed branch at the same commit or qualify a new build.
- If an upload stops, investigate and retry failed jobs in the publication run. Keep both runs’ artifacts. Only identical files and unchanged indexes can be resumed.
- For changed public builds, use a fresh version and repeat both steps. Use `main` after merge when appropriate. Update guide pins and resolve or reassess the alpha01 COSE exception before alpha02.
