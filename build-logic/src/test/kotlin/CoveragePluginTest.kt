import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.gradle.testkit.runner.GradleRunner
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class CoveragePluginTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `coverage is off unless requested`() {
        val root = fixture()
        val tasks = runner(root, "tasks", "--all").build().output
        assertFalse("koverXmlReport" in tasks, tasks)
    }

    @Test
    fun `report runs only the test tasks a normal build runs`() {
        val root = fixture()
        val output = runner(root, ":koverXmlReport", "--dry-run", "-Pwaltid.coverage=true").build().output
        val scheduled = output.lineSequence().filter { it.endsWith(" SKIPPED") }.map { it.removeSuffix(" SKIPPED") }.toSet()
        assertTrue(":lib:test" in scheduled, output)
        assertTrue(":lib:checkedTest" in scheduled, output)
        assertTrue(":lib-examples:test" in scheduled, output)
        assertFalse(":lib:liveTest" in scheduled, output)
        assertFalse(":test" in scheduled, output)
    }

    @Test
    fun `merged report counts tests of other modules and leaves out excluded code`() {
        val root = fixture()
        runner(root, ":koverXmlReport", ":koverHtmlReport", "-Pwaltid.coverage=true").build()
        val report = root.resolve("build/reports/kover/report.xml").readText()

        // Greeter is only exercised by the tests of the examples project.
        val greeter = Regex("""<sourcefile name="Greeter.kt">.*?<counter type="LINE" missed="(\d+)" covered="(\d+)"/>""", RegexOption.DOT_MATCHES_ALL)
            .find(report) ?: error("Greeter.kt is missing from the report:\n$report")
        assertTrue(greeter.groupValues[2].toInt() > 0, report)
        assertFalse("Example.kt" in report, "Examples must not be reported:\n$report")
        assertFalse("BuildConfig" in report, "Generated BuildConfig must not be reported:\n$report")

        // The HTML report is rendered with FreeMarker, whose version build-logic overrides.
        val html = root.resolve("build/reports/kover/html").walk().filter { it.extension == "html" }.toList()
        assertTrue(html.any { "Greeter" in it.readText() }, "Greeter is missing from the HTML report: $html")

        // Instrumenting dependencies too exhausts the heap of large test suites.
        val agentArguments = root.resolve("lib-examples/build/tmp/test/kover-agent.args").readLines()
        assertTrue("include=id.walt.*" in agentArguments, agentArguments.joinToString("\n"))
    }

    @Test
    fun `report root leaves out private projects but keeps the credit of their tests`() {
        val root = fixture()
        root.resolve("settings.gradle.kts").appendText("""

            include(":private-api")
            project(":private-api").projectDir = file("private/api")
        """.trimIndent())
        root.writeSource("private/api/build.gradle.kts", """
            plugins { id("org.jetbrains.kotlin.jvm") }
            dependencies {
                implementation(project(":lib"))
                testImplementation(kotlin("test"))
            }
            tasks.withType<Test>().configureEach { useJUnitPlatform() }
        """.trimIndent())
        root.writeSource("private/api/src/main/kotlin/id/walt/secret/Secret.kt", """
            package id.walt.secret

            import id.walt.fixture.Greeter

            fun secret(): String = Greeter().greet("secret")
        """.trimIndent())
        root.writeSource("private/api/src/test/kotlin/id/walt/secret/SecretTest.kt", """
            package id.walt.secret

            import kotlin.test.Test
            import kotlin.test.assertEquals

            class SecretTest {
                @Test
                fun greets() = assertEquals("Hello, secret", secret())
            }
        """.trimIndent())
        // Only the private project may exercise Greeter here.
        root.resolve("lib-examples/src/test").deleteRecursively()

        runner(root, ":koverXmlReport", "-Pwaltid.coverage=true", "-Pwaltid.coverage.report-root=lib").build()
        val report = root.resolve("build/reports/kover/report.xml").readText()
        assertFalse("secret" in report.lowercase(), "Private code must not be reported:\n$report")
        val covered = Regex("""<sourcefile name="Greeter.kt">.*?<counter type="LINE" missed="\d+" covered="(\d+)"/>""", RegexOption.DOT_MATCHES_ALL)
            .find(report)?.groupValues?.get(1) ?: error("Greeter.kt is missing from the report:\n$report")
        assertTrue(covered.toInt() > 0, report)
    }

    @Test
    fun `can be applied from the build script like the Unified Build root does`() {
        val root = fixture()
        root.resolve("build.gradle.kts").writeText("""
            plugins {
                id("org.jetbrains.kotlin.jvm") apply false
                id("waltid.kotlin-warnings")
            }
            if (file("lib").isDirectory) apply(plugin = "waltid.coverage")
        """.trimIndent())
        assertFalse("koverXmlReport" in runner(root, "tasks", "--all").build().output)
        val output = runner(root, ":koverXmlReport", "--dry-run", "-Pwaltid.coverage=true").build().output
        assertTrue(":lib:test SKIPPED" in output, output)
        assertFalse(":lib:liveTest SKIPPED" in output, output)
    }

    private fun runner(root: File, vararg arguments: String) = GradleRunner.create()
        .withProjectDir(root)
        .withPluginClasspath()
        .withArguments(*arguments, "--console=plain", "--configuration-cache", "-Pkotlin.compiler.execution.strategy=in-process", "-Dorg.gradle.jvmargs=-Xmx1g")

    private fun fixture(): File {
        val root = temporaryFolder.newFolder()
        // Like the Identity and Unified Build settings: repositories come from settings.
        root.resolve("settings.gradle.kts").writeText("""
            rootProject.name = "coverage-fixture"
            include(":lib", ":lib-examples")
            dependencyResolutionManagement { repositories { mavenCentral() } }
        """.trimIndent())
        root.resolve("build.gradle.kts").writeText("""
            plugins {
                id("org.jetbrains.kotlin.jvm") apply false
                id("waltid.coverage")
            }
        """.trimIndent())

        val testSetup = """
            plugins { id("org.jetbrains.kotlin.jvm") }
            dependencies { testImplementation(kotlin("test")) }
            tasks.withType<Test>().configureEach { useJUnitPlatform() }
        """.trimIndent()

        root.writeSource("lib/build.gradle.kts", """
            $testSetup
            val sourceSet = sourceSets.getByName("test")
            fun Test.useTestSources() {
                testClassesDirs = sourceSet.output.classesDirs
                classpath = sourceSet.runtimeClasspath
            }
            // A suite that check runs, and one that only runs on request.
            val checkedTest = tasks.register<Test>("checkedTest") { useTestSources() }
            tasks.register<Test>("liveTest") { useTestSources() }
            tasks.named("check") { dependsOn(checkedTest) }
        """.trimIndent())
        root.writeSource("lib/src/main/kotlin/id/walt/fixture/Greeter.kt", """
            package id.walt.fixture

            class Greeter {
                fun greet(name: String): String = "Hello, " + name
            }
        """.trimIndent())
        root.writeSource("lib/src/main/kotlin/id/walt/fixture/BuildConfig.kt", """
            package id.walt.fixture

            object BuildConfig {
                const val NAME = "fixture"
                fun describe(): String = "BuildConfig " + NAME
            }
        """.trimIndent())

        root.writeSource("lib-examples/build.gradle.kts", """
            $testSetup
            dependencies { implementation(project(":lib")) }
        """.trimIndent())
        root.writeSource("lib-examples/src/main/kotlin/id/walt/fixture/examples/Example.kt", """
            package id.walt.fixture.examples

            import id.walt.fixture.Greeter

            fun example(): String = Greeter().greet("example")
        """.trimIndent())
        root.writeSource("lib-examples/src/test/kotlin/id/walt/fixture/examples/ExampleTest.kt", """
            package id.walt.fixture.examples

            import kotlin.test.Test
            import kotlin.test.assertEquals

            class ExampleTest {
                @Test
                fun greets() = assertEquals("Hello, example", example())
            }
        """.trimIndent())
        return root
    }

    private fun File.writeSource(path: String, text: String) {
        resolve(path).apply { parentFile.mkdirs() }.writeText(text + "\n")
    }
}
