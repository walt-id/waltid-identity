package id.walt.openid4vp.conformance.report

import id.walt.openid4vp.conformance.config.ConformanceExecutionMode.CI
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode.FULL_PLAN
import id.walt.openid4vp.conformance.report.ConformanceReportWriter.Role
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.test.*

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class FullPlanRunManifestTest {
    @TempDir
    lateinit var base: Path

    private val identity = "a".repeat(40)
    private val unified = "b".repeat(40)
    private val wallet = "haipFullPlanVpWalletTest"

    private fun finish(root: Path, task: String = wallet, role: Role = Role.VP_WALLET) {
        main(arrayOf(root.toString(), task, role.directoryName, identity, "true", "false", unified, "false", "true"))
    }

    private fun start(role: Role): Path {
        val root = Files.createTempDirectory(base, "run-${role.directoryName}-")
        val key = "conformance.fullPlan.reportRoot"
        val previous = System.setProperty(key, root.toString())
        try {
            assertEquals("build/reports/openid-conformance", ConformanceReportWriter.defaultReportRoot(CI))
            assertEquals(root.toString(), ConformanceReportWriter.defaultReportRoot(FULL_PLAN))
        } finally {
            if (previous == null) System.clearProperty(key) else System.setProperty(key, previous)
        }
        return root
    }

    private fun complete(task: String, role: Role, planId: String): Path {
        val root = start(role)
        val inventory = buildJsonObject {
            putJsonObject("plan") { put("id", planId) }
            putJsonObject("server") {
                put("version", FullPlanEvidence.SUITE_VERSION)
                put("revision", FullPlanEvidence.SUITE_REVISION.take(7))
                put("build_time", "2026-01-01T00:00:00Z")
                put("external_ip", "do-not-export")
            }
            put("variant", "do-not-export")
        }
        Files.writeString(Files.createDirectory(root.resolve("plans")).resolve("$planId.json"), inventory.toString())
        FullPlanEvidence.record(planId, 0, CreateTestPlanResponse.Module("module"), "executed", "test-$planId",
            mode = FULL_PLAN, reportRoot = root.toString())
        ConformanceReportWriter.write(role, listOf(ConformanceReportWriter.Entry("module", "passed",
            testId = "test-$planId", accepted = true)), root.toString(), producer = "profile", mode = FULL_PLAN)
        finish(root, task, role)
        return root
    }

    @Test
    fun consecutiveRunsAndAnotherRoleRetainOnlyTheirOwnPlansCoverageAndSummaries() {
        val first = complete(wallet, Role.VP_WALLET, "first")
        val second = complete(wallet, Role.VP_WALLET, "second")
        val verifier = complete("haipFullPlanVerifierTest", Role.VP_VERIFIER, "third")
        for ((root, role, id) in listOf(
            Triple(first, Role.VP_WALLET, "first"),
            Triple(second, Role.VP_WALLET, "second"),
            Triple(verifier, Role.VP_VERIFIER, "third"),
        )) {
            assertEquals("$id.json", root.resolve("plans").listDirectoryEntries().single().fileName.toString())
            assertEquals(id, root.resolve("coverage").listDirectoryEntries().single().fileName.toString())
            assertTrue(Files.readString(root.resolve("coverage/$id/0.json")).contains("test-$id"))
            val dir = root.resolve(role.directoryName)
            assertTrue(Files.exists(dir.resolve("summary.md")))
            val row = Json.parseToJsonElement(Files.readString(dir.resolve("results.json"))).jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("test-$id"), row["testId"])
            val text = Files.readString(root.resolve("run.json"))
            assertFalse(text.contains("do-not-export"))
            val manifest = Json.parseToJsonElement(text).jsonObject
            assertEquals(JsonPrimitive(root.fileName.toString()), manifest["runId"])
            assertEquals(JsonPrimitive(role.directoryName), manifest["role"])
            assertEquals(JsonPrimitive(identity), manifest["identityRevision"])
            assertEquals(JsonPrimitive(unified), manifest["unifiedRevision"])
            assertEquals(JsonPrimitive(true), manifest["identityTrackedChanges"])
            assertEquals(JsonPrimitive(false), manifest["identityUntrackedFiles"])
            assertEquals(JsonPrimitive(false), manifest["unifiedTrackedChanges"])
            assertEquals(JsonPrimitive(true), manifest["unifiedUntrackedFiles"])
            assertEquals(JsonPrimitive(FullPlanEvidence.SUITE_REVISION), manifest["suiteRevision"])
            val plan = manifest.getValue("plans").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(id), plan["id"])
            assertEquals(JsonPrimitive("2026-01-01T00:00:00Z"), plan["buildTime"])
        }
    }

    @Test
    fun setupFailureCannotInheritCoverageOrReplaceAPreviousManifest() {
        val first = complete(wallet, Role.VP_WALLET, "first")
        val previous = Files.readString(first.resolve("run.json"))
        val failed = start(Role.VP_WALLET)
        finish(failed)
        val manifest = Json.parseToJsonElement(Files.readString(failed.resolve("run.json"))).jsonObject
        assertEquals(JsonPrimitive(wallet), manifest["task"])
        assertTrue(manifest.getValue("plans").jsonArray.isEmpty())
        assertFalse(Files.exists(failed.resolve("coverage")))
        assertFalse(Files.exists(failed.resolve("vp-wallet")))
        assertFailsWith<FileAlreadyExistsException> { finish(first) }
        assertEquals(previous, Files.readString(first.resolve("run.json")))
    }

    @Test
    fun mismatchedPlanFilenameCannotBeLinkedToTheRun() {
        val first = complete(wallet, Role.VP_WALLET, "first")
        val next = start(Role.VP_WALLET)
        Files.copy(first.resolve("plans/first.json"), Files.createDirectory(next.resolve("plans")).resolve("other.json"))
        assertFailsWith<IllegalStateException> { finish(next) }
        assertFalse(Files.exists(next.resolve("run.json")))
    }

    @Test
    fun malformedServerBuildDoesNotEchoPrivateData() {
        val first = complete(wallet, Role.VP_WALLET, "first")
        val next = start(Role.VP_WALLET)
        val inventory = Files.readString(first.resolve("plans/first.json"))
        Files.writeString(Files.createDirectory(next.resolve("plans")).resolve("first.json"),
            inventory.replace("2026-01-01T00:00:00Z", "do-not-export"))
        val failure = assertFailsWith<IllegalStateException> { finish(next) }
        assertFalse(failure.stackTraceToString().contains("do-not-export"))
    }
}
