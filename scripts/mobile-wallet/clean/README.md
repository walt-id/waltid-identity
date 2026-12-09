# Build under a neutral path

Kotlin stores absolute filenames for both checked-in and generated sources in JS and Native KLIBs. Rebuild them from the selected commit. Editing binary strings after compilation would invalidate the staged hashes.

Inline functions can also carry paths from an already compiled dependency. For alpha01, set `WALLET_KLIB_SOURCE_ROOT` to the original checkout prefix ending in `kotlinx.serialization` from the published `kotlinx-serialization-core` KLIB. Find it in the archive's IR string tables by looking for `/core/commonMain/src/kotlinx/serialization/SerialFormat.kt`. Keep the prefix private. For Actions, use a masked repository secret of the same name. The directory need not exist on your machine.

During staging, Kotlin writes paths under that prefix relative to it. This keeps the source filenames for debugging. The same path scan still applies to every file. Recheck the prefix when changing the dependency.

On macOS, set `JAVA_HOME` to JDK 21, set `ANDROID_HOME` and select the intended Xcode. Allow Gradle to provision the JDK 17 library toolchain if needed. Use the repository root and a new output directory.

```sh
python3 scripts/mobile-wallet/stage.py --revision "$(git rev-parse HEAD)" \
  --version 1.4.0-rehearsal --output /tmp/wallet-sample --sample
```

The sample accepts a rehearsal version and stages only DCQL for JS and iOS arm64. The build downloads dependencies again and uses two workers.

For a full run, omit `--sample` and supply the intended `MAJOR.MINOR.PATCH-alphaNN` version. The wrapper rejects other version formats before starting Gradle. Full runs use `stageMobileWallet` and require the wrapper, scanner and Maven verifier to match the selected commit.

The wrapper exports the commit under `/tmp/walt-wallet-stage`, ignores working-tree edits and uses fresh home, Gradle, Kotlin/Native, Maven and temporary directories. It disables the build and configuration caches. Only one run can own that path. After an interrupted run, check for active builds and inspect any leftover directory before moving it aside. Use a new output directory for each attempt.

A successful run produces `repository/` and `build.json` with the source commit, version, scope, tasks and tool versions. Full runs export only versioned files and bind the SHA-256 of `inventory.sha256` to the receipt. Treat any run without a receipt as incomplete. Keep both files alongside the repository. A fixed source path does not pin external downloads or guarantee byte-identical archives. Repeat the [release checks](../README.md) on the exact bytes being considered.

To repeat the scan independently, run `python3 scripts/mobile-wallet/clean/check_paths.py REPOSITORY`. It checks plain files and nested ZIP contents, including AARs, JARs and KLIBs, for common home paths, the current home, Codex worktrees and macOS user temporary paths. A hit or unreadable archive fails the check. These literal markers cannot detect every custom path or encoding. Inspect any additional workspace prefixes specific to the release host.

Run the offline regression tests with `python3 -m unittest discover -s scripts/mobile-wallet/clean`.
