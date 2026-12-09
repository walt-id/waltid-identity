# Publish a mobile Maven alpha

Use [Release candidate on manual push](../../.github/workflows/release-candidate.yml) in Identity. Supplying `mobile_wallet_sha` selects only the mobile Maven jobs. **Leaving it empty starts the ordinary stack release**, including tags and deployments. An alpha version alone does not select mobile.

The workflow, SDK, consumer checks and publisher all come from the selected branch at the same commit. Review that commit before dispatch. The build stops if the supplied SHA differs from the commit GitHub selects.

## Configure publication

- In the `mobile-maven` GitHub environment, require a release reviewer and allow only the reviewed release branch. For the first cut this can be `feature/wal-1970-mobile-wallet-alpha`. Switch the rule to `main` once the workflow lands there. Restrict changes to the publishing branch and check who may approve deployments.
- After configuring protection, add `MOBILE_MAVEN_USERNAME` and `MOBILE_MAVEN_PASSWORD` **only to that environment**. Use a publisher scoped to the required release paths. Ordinary stack credentials are independent.
- For the current serialization fork, set the masked repository Actions secret `WALLET_KLIB_SOURCE_ROOT` to the original checkout prefix as described in the [clean build instructions](clean/README.md). The path scan remains mandatory.
- Confirm that Maven retains unlisted versions, preserves existing indexes during maintenance and rejects overwrites or permits an exclusive publishing window. Coordinate other writers outside the stack release queue. Keep the approved COSE snapshot available.

## Start a candidate

**Get permission before dispatch.** Anyone with read access to this public repository can download the candidate from Actions. Maven publication needs separate approval.

The manual workflow already exists on the default branch. For a cut before merge, [select the reviewed branch](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow) with the GitHub CLI. The web form on main may only show the stack input. If GitHub rejects the mobile input, stop. Never retry with just the version.

Set `REVIEWED_SHA` to the full 40-character commit you reviewed. Run the following only after authorization.

```sh
gh workflow run release-candidate.yml --repo walt-id/waltid-identity \
  --ref feature/wal-1970-mobile-wallet-alpha \
  -f release_version=1.4.0-alpha01 \
  -f mobile_wallet_sha="${REVIEWED_SHA:?Set the reviewed commit first}"
```

For later cuts select the approved branch (normally `main`), its reviewed commit and a fresh version. Confirm the run title starts with **Mobile Maven** and check its commit. Only the upload job enters the shared release queue.

## Review a candidate

1. The Mac job stages a full build and uploads `mobile-maven` with the versioned repository, build receipt, SHA-256 inventory and project notices. Keep this bundle. The notices cover the source tree. Check the dependencies your app resolves separately. Independent jobs compile KMP consumers, link both Apple targets, build the Compose demo and run the standalone Android journey in debug and optimized apps. Check each result.
2. Download that artifact for hands-on tests. Use its `repository/` directory as the Maven source and the selected SDK revision’s consumer instructions. Install the exact packages in the demo. Check a real browser callback, restart, device approval and cancellation, and compare the reviewed disclosure with the peer result. Record the platforms, formats, grants, trust setup and gaps. No local SDK rebuild is required.
3. Review the matching instructions, API links, notices, third-party versions and limitations. Warn evaluation users that mobile source, binary and data compatibility may change. Use disposable data. Keep Apple claims within the tested deployment range.
4. Preflight checks every destination, the COSE exception and the existing indexes without writing to Maven. Review the publishing code at the run commit. Compare the source, version and inventory digest in the job summary with the evidence. Save the original index artifact. Reject the deployment to stop here.
5. Approve the `mobile-maven` deployment only for the reviewed bundle. The Ubuntu job shares the ordinary release queue, rechecks destinations and publishes those files to [releases](https://maven.waltid.dev/releases). It preserves all version indexes. Exact versions are required. No stack tags, images, deployments or Swift releases are created.
6. Check anonymous readback and the repeated public consumer jobs. CI compares the Android and demo runtime reports and repeats the emulator journey. Repeat the remaining hands-on checks before announcing availability. Publish version-matched instructions and recheck stable selection after repository maintenance.

## Recovery and later cuts

Uploads are not atomic. If publication stops, retain the bundle and the original index artifact. Inspect the failure. For a transient failure use **Re-run failed jobs** on that run. Reapprove only the same inventory. Preflight established that every file was absent. The publisher accepts identical files from an interrupted upload and fills gaps. It stops on different bytes or changed indexes. If only public installation failed, retry that check without republishing. Consult the repository operator for any mismatch. Never overwrite or delete a released version.

Use a new dispatch and a new version for each changed public cut. Repeat qualification against that run’s bundle. Align the SDK and its shared modules, refresh the guide pins and check the resolved graph. The COSE snapshot exception is limited to alpha01. Resolve [WAL-1339](https://linear.app/walt-new/issue/WAL-1339) or explicitly review any further exception in both the publisher and the SDK runtime check before alpha02.
