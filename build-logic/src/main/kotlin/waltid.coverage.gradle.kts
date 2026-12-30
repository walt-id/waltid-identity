import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension

// Code coverage with Kover for the Identity and Unified Build roots.
//
// Off by default: once Kover is applied it instruments every JVM test task, which slows tests
// down and changes their build cache keys. Turn it on for a build with -Pwaltid.coverage=true.
// The root then merges every subproject, so tests in one module (for example the Enterprise
// integration tests, which start the API in-process) count towards the classes of another.
//
//   ./gradlew build -Pwaltid.coverage=true :koverXmlReport :koverHtmlReport
//
// -Pwaltid.coverage.projects=:a,:b merges only those projects. The report tasks depend on the
// tests of every merged project, so a build that tests only some modules should list them.
//
// -Pwaltid.coverage.report-root=waltid-identity reports only projects inside that directory. The
// tests of the other merged projects still run and count towards the reported classes. A public
// repository must set it: the reports otherwise name the classes and methods of private projects.

check(project == rootProject) { "Apply waltid.coverage to the root project only, not to ${project.path}." }

val coverageEnabled = providers.gradleProperty("waltid.coverage").orNull.toBoolean()
val coverageProjects: Set<String>? = providers.gradleProperty("waltid.coverage.projects").orNull
    ?.split(',')
    ?.map(String::trim)
    ?.filter(String::isNotEmpty)
    ?.toSet()

// An allowlist by directory, so a new private project stays out without anyone listing it here.
val unreportedProjects: List<String> = providers.gradleProperty("waltid.coverage.report-root").orNull
    ?.let { reportRoot ->
        val directory = rootDir.resolve(reportRoot).canonicalFile
        check(directory.isDirectory) { "waltid.coverage.report-root is not a directory: $directory" }
        subprojects.filterNot { it.projectDir.canonicalFile.startsWith(directory) }.map { it.path }
    }.orEmpty()

// Code that is not product code. Tests in these projects still run instrumented and count
// towards the classes they exercise; only their own classes are left out of the reports.
val excludedProjects = listOf(
    // Examples and demo applications
    "*-examples",
    "*:waltid-usage-examples",
    "*:waltid-wallet-demo-compose*",
    "*:waltid-wallet-demo-ios",
    "*:waltid-enterprise-api-development",
    // OpenAPI documentation and example payloads only
    "*:waltid-openid4vp-verifier-openapi",
    // Test harnesses and fixtures
    "*:waltid-service-commons-test",
    "*:waltid-e2e-tests",
    "*:waltid-integration-tests",
    "*:waltid-openid4vp-conformance-runners",
    "*:waltid-mobile-test-utils",
    "*:waltid-ades-test",
    "*:waltid-enterprise-integration-tests",
    "*:waltid-license-test",
)

// The agent otherwise instruments every class the tests load, dependencies included. That exhausted
// the heap of the Enterprise integration tests and slowed them down. Only our classes are reported.
val instrumentedClasses = listOf(
    "id.walt.*",
    "id.waltid.*",
    // CBOR serializer in waltid-mdoc-credentials
    "cbor.*",
    // waltid-java-compat, no package declaration
    "JavaResult*",
)

fun taskName(dependency: Any?): String? = when (dependency) {
    is String -> dependency.substringAfterLast(':')
    is Task -> dependency.name
    is TaskProvider<*> -> dependency.name
    else -> null
}

// Names of the tasks each project's `check` declares a dependency on. Collected once all projects
// are configured: realizing `check` later, while Kover filters the Test tasks, fails the build.
val checkDependencies = mutableMapOf<String, Set<String>>()

if (coverageEnabled) {
    pluginManager.apply("org.jetbrains.kotlinx.kover")

    // Coverage is reported, not enforced: keep the per-project koverVerify tasks out of `check`.
    allprojects {
        pluginManager.withPlugin("org.jetbrains.kotlinx.kover") {
            extensions.configure<KoverProjectExtension> {
                reports.total.verify.onCheck.set(false)
            }
        }
    }

    gradle.projectsEvaluated {
        subprojects.forEach { subproject ->
            checkDependencies[subproject.path] = subproject.tasks.findByName("check")
                ?.dependsOn.orEmpty().mapNotNull(::taskName).toSet()
        }
    }

    extensions.configure<KoverProjectExtension> {
        // The root only aggregates. The Unified Build root applies Kotlin JVM without sources;
        // leaving it out keeps its empty compile and test tasks out of the report's dependencies.
        currentProject {
            instrumentation { disabledForAll.set(true) }
            sources { excludedSourceSets.addAll("main", "test") }
        }

        merge {
            if (coverageProjects == null) {
                subprojects()
            } else {
                subprojects { it.path in coverageProjects }
            }

            // Production code only: other source sets (ITB tests, the license generator tool) are
            // not part of a normal build, and the report would otherwise compile them.
            sources {
                includedSourceSets.add("main")
            }

            // Kover instruments, and the reports depend on, every Test task of a project. Keep that
            // to the tasks a normal build runs: `test`, `jvmTest` and Test tasks that `check` depends
            // on. Suites run on request (live payment demo, browsers, conformance, other databases)
            // stay out of the report and are not started by it.
            instrumentation {
                includedClasses.addAll(instrumentedClasses)
                val target = project
                disabledForTestTasks.addAll(target.provider {
                    val checked = checkDependencies[target.path].orEmpty()
                    target.tasks.withType<Test>().names
                        .filterNot { it == "test" || it == "jvmTest" || it in checked }
                        .toSet()
                })
            }
        }

        reports {
            filters {
                excludes {
                    projects.addAll(excludedProjects)
                    projects.addAll(unreportedProjects)
                    classes(
                        // Generated by the BuildConfig plugin
                        "*.BuildConfig",
                        "*.BuildConfig\$*",
                        // Generated by kotlinx.serialization
                        "*\$\$serializer",
                    )
                    // Generated by SQLDelight
                    packages("id.walt.wallet2.persistence.db")
                    annotatedBy("*.Generated", "*.GeneratedCode")
                }
            }
        }
    }
}
