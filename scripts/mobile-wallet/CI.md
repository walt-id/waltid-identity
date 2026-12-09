# Publish a mobile Maven alpha

Run **Mobile Maven alpha** in Identity Actions from `main`. Choose a reviewed Identity commit by its full SHA and a new version such as `1.4.0-alpha01`. The commit can be on a feature branch. It must include the mobile staging and qualification scripts. The workflow and Maven publisher come from the selected revision of `main`.

**Starting the workflow makes the candidate downloadable from this public repository.** Obtain permission before dispatch. The separate Maven approval comes after qualification. Ordinary stack releases keep their existing workflow.

## Configure once

- Merge this workflow on the default branch. Configure the `mobile-maven` GitHub environment to allow only `main` and **require a release reviewer**. Check these rules before adding the environment-only secrets `MOBILE_MAVEN_USERNAME` and `MOBILE_MAVEN_PASSWORD`. Use a publisher scoped to the required release paths. Keep these names out of repository and organization secrets.
- For the current serialization fork, set the masked Actions secret `WALLET_KLIB_SOURCE_ROOT` to its original checkout prefix as described in the selected SDK revision’s clean build instructions. It contains a developer directory name. The path scan remains mandatory.
- Confirm the repository retains unlisted versions, preserves existing indexes during maintenance and rejects overwrites or permits an exclusive publishing window. Coordinate other writers outside the stack release queue.

## Review a candidate

1. The Mac job stages a full build and uploads `mobile-maven` with the versioned repository, build receipt, SHA-256 inventory and project notices. Keep this bundle. The notices cover the source tree. Check the dependencies your app resolves separately. Independent jobs compile KMP consumers, link both Apple targets, build the Compose demo and run the standalone Android journey in debug and optimized apps. Check each result.
2. Download that artifact for hands-on tests. Use its `repository/` directory as the Maven source and the selected SDK revision’s consumer instructions. Install the exact packages in the demo. Check a real browser callback, restart, device approval and cancellation, and compare the reviewed disclosure with the peer result. Record the platforms, formats, grants, trust setup and gaps. No local SDK rebuild is required.
3. Review the matching instructions, API links, notices, third-party versions and limitations. Warn evaluation users that mobile source, binary and data compatibility may change. Use disposable data. Keep Apple claims within the tested deployment range.
4. Preflight checks every destination, the COSE exception and the existing indexes without writing to Maven. Compare the source, version and inventory digest in the job summary with the evidence. Save the original index artifact. Reject the deployment to stop here.
5. Approve the `mobile-maven` deployment only for the reviewed bundle. The Ubuntu job shares the ordinary release queue, rechecks destinations and publishes those files to [releases](https://maven.waltid.dev/releases). It preserves all version indexes. Exact versions are required. No stack tags, images, deployments or Swift releases are created.
6. Check anonymous readback and the repeated public consumer jobs. CI compares the Android and demo runtime reports and repeats the emulator journey. Repeat the remaining hands-on checks before announcing availability. Publish version-matched instructions and recheck stable selection after repository maintenance.

## Recovery and later cuts

Uploads are not atomic. If publication stops, retain the bundle and the original index artifact. Inspect the failure. For a transient failure use **Re-run failed jobs** on that run. Reapprove only the same inventory. Preflight established that every file was absent. The publisher accepts identical files from an interrupted upload and fills gaps. It stops on different bytes or changed indexes. If only public installation failed, retry that check without republishing. Consult the repository operator for any mismatch. Never overwrite or delete a released version.

Use a new dispatch and a new version for each changed public cut. Repeat qualification against that run’s bundle. Align the SDK and its shared modules, refresh the guide pins and check the resolved graph. The COSE snapshot exception is limited to alpha01. Resolve [WAL-1339](https://linear.app/walt-new/issue/WAL-1339) or explicitly review any further exception in both the publisher and the SDK runtime check before alpha02.
