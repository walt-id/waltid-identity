# walt.id convention plugins

## What build logic convention plugin to choose for what?

**Choose ... - if ...**

### Module types

#### Backends

- `waltid.ktorbackend` - You have a Ktor backend
    - \+ `waltid.ktordocker` - The ktor backend shall provide a Docker container
- `waltid.backend` - You have a non-ktor backend
    - (unfinished - as does not appear to exist anywhere within our modules)
- (`waltid.backend.base`)

#### Libraries

- `waltid.jvm.library` - You have a JVM library
- `waltid.jvm.servicelib` - You have a module that acts as a service library (library managing
  services), requires at minimum service JVM
- `waltid.jvm.library.base` - JVM library base
- `waltid.multiplatform.library` - You have a multiplatform library
- `waltid.multiplatform.library.jvm` - You have a multiplatform library, but for now it exclusively
  provides JVM sources
- (`waltid.multiplatform.library.common.gradle.kts`) - Common base for all multiplatform libraries
- (`waltid.jvm.library.base.gradle.kts`) - JVM library base
- (`waltid.base.library.gradle.kts`) - Library base
  

### Module traits

#### ABI validation with optional iOS targets

`waltid.optional-ios-abi` keeps a single complete ABI baseline in `api/` for modules whose iOS
targets depend on `enableIosBuild`. With iOS disabled, it prepares a temporary reference without
the iOS targets; all other declarations remain checked by Kotlin's ABI validator. With iOS enabled,
validation uses the complete baseline. Run `updateKotlinAbi -PenableIosBuild=true` on macOS to update
these baselines; updates with iOS disabled are rejected to preserve the iOS declarations.

#### Publishing

- `waltid.publish.maven` - The module shall be published to a Maven repository (no matter if JVM,
  Multiplatform, etc...; configured automagically)
- `waltid.publish.npm` - The module shall be published to a NPM repository

#### Android

- `waltid.mobile.base` - Common settings for mobile libraries with platform-specific targets
- `waltid.mobile.library` - Android/iOS libraries
- `waltid.full.library` - Libraries targeting JVM, Android, JavaScript and iOS

These conventions enable their Android targets through `enableAndroidBuild`. Android apps configure `com.android.application` directly; see the [Compose demo host](../waltid-applications/waltid-wallet-demo-compose/androidApp/build.gradle.kts).

#### Dependency analysis

- `waltid.licensereport.gradle.kts` - Generates NOTICE / THIRD-PARTY-NOTICE attribution reports (opt-in for identity via `-PenableLicenseReport=true`; always on for enterprise-api). Does not fail the build on disallowed licenses.
- `waltid.licensee.gradle.kts` - Licensee policy enforcement (`app.cash.licensee`). Attached to `check`. Run `./gradlew licensee` to execute every module's check. Product policy is selected by project path, or overridden with `-Pwaltid.licensee.policy=apache|binary|saas`:
  - `apache` — identity libraries and OSS services (Apache-2.0 product). Permissive licenses plus weak copyleft (EPL, CDDL, MPL, GPL with classpath exception). Plain GPL and LGPL are not allowed.
  - `binary` — shipped Enterprise binaries. Apache set plus LGPL. Does not allow GPL.
  - `saas` — license server. Same set as `binary`. Plain GPL and AGPL are not allowed.

The Android policy records exceptions for the exact Google Play Services, ML Kit and
SQLCipher versions used by the existing Android dependency graphs. Review the relevant
terms and update the allowlist when those dependencies change. Version-specific
exceptions appear in the validation reports and keep the dependencies in the inventory.

#### Misc

- `waltid.base.gradle.kts` - Base for all types
- `waltid.mokkery.gradle.kts` - Use mocking

## Kotlin compiler warnings

The Identity and Unified Build roots apply `waltid.kotlin-warnings` once for all projects.
The convention makes missing experimental opt-ins errors in production and test
compilations, including enabled JVM, JS, Android, and native targets. A module that
applies Kotlin directly receives the same policy as a convention-based module,
without declaring another plugin. Keep explicit plugin versions in the root's
`plugins` block when those plugins are also dependencies of build logic.

Use a local `@OptIn` when an implementation intentionally uses an experimental API.
Applying the experimental marker itself makes the declaration experimental for its
callers. Avoid module-wide opt-ins, which hide unintended experimental API use in
both production and test code.

Once a module's supported production and test compilations are warning-free,
enable the stricter policy in its build script:

```kotlin
kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}
```

This also rejects new deprecated API usages. Migrate legacy APIs deliberately;
compatibility tests and adapters may need to keep exercising deprecated entry
points. Any necessary suppression should be local and explain the compatibility
contract it preserves.

Compiler options are described in the [Kotlin warning documentation](https://kotlinlang.org/docs/compiler-reference.html#warning-management).

## Code coverage

The Identity and Unified Build roots apply `waltid.coverage`. It does nothing unless the build
sets `-Pwaltid.coverage=true`, because Kover instruments every JVM test it touches, which slows the
tests and changes their cache keys. With the property set, the root applies
[Kover](https://github.com/Kotlin/kotlinx-kover) to every subproject and merges their coverage.
A test in one module therefore counts towards the classes of another. For example, the Enterprise
integration tests start the API in-process and count towards the API.

```shell
./gradlew build :koverXmlReport :koverHtmlReport -Pwaltid.coverage=true
# Only some projects; the report runs the tests of every project it merges:
./gradlew :koverXmlReport -Pwaltid.coverage=true -Pwaltid.coverage.projects=:waltid-libraries:sdjwt:waltid-sdjwt
```

To report only the projects inside one directory, add `-Pwaltid.coverage.report-root=<dir>`. The tests
of the other projects still run and count. Identity's CI sets it to `waltid-identity`: its artifacts are
public, so they must not describe Enterprise or License code. The `coverage-report` action checks this
again and publishes nothing if the Identity report contains classes of another repository.

The merged reports are written to `build/reports/kover/` of the root build. The convention:

- measures the `main` source set (for multiplatform modules, the JVM target) and instruments only
  `test`, `jvmTest` and the `Test` tasks that `check` depends on, so on-demand suites (live payment
  demo, browsers, conformance, other databases) neither run nor count;
- instruments only walt.id classes; instrumenting dependencies as well slows the tests and can exhaust
  their heap. Add new root packages to `instrumentedClasses` in the convention, or they report 0%;
- leaves examples, demo apps, OpenAPI example modules and test harnesses out of the reports, as well
  as generated BuildConfig, SQLDelight and `$$serializer` classes;
- does not add `koverVerify` to `check`: coverage is reported, not enforced.

In CI, the `coverage-report` action (`.github/actions/coverage-report`) summarizes the merged
report in the job summary. It shows coverage of the lines a pull request adds or changes against a
70% target, total coverage per repository compared with the latest summary from `main`, and coverage
per module. It adds a warning when coverage is low, or when the summary or an upload fails, but does not
fail the job. Changed lines are the diff between the base and head commits of the workflow event. If the
build checked out another commit, they are listed as not measured.

The workflows turn coverage on only if `.github/scripts/ci/coverage-supported.sh` succeeds, because the
Unified Build and Identity checkouts can come from different revisions.
