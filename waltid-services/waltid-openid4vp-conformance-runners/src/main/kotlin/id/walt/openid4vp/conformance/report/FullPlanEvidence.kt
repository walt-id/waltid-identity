package id.walt.openid4vp.conformance.report

import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.ConformanceReportWriter.Role
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestResponse
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunInfo
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Local gap-run inventory. It deliberately excludes configuration values and fixture keys. */
internal object FullPlanEvidence {
    const val SUITE_REVISION = "23353b36957d6466010de767c812d2c91ed37638"
    const val SUITE_VERSION = "5.3.4"
    private val json = Json { prettyPrint = true; encodeDefaults = true }

    fun requirePinnedSuite(server: JsonObject) {
        val version = server["version"]?.jsonPrimitive?.contentOrNull
        val revision = server["revision"]?.jsonPrimitive?.contentOrNull
        require(version == SUITE_VERSION && revision != null && revision.length >= 7 && SUITE_REVISION.startsWith(revision)) {
            "Full-plan run requires suite $SUITE_VERSION at $SUITE_REVISION; received version=$version revision=$revision"
        }
    }

    @Serializable
    private data class Inventory(
        val executionMode: String = "full-plan",
        val suiteVersion: String = SUITE_VERSION,
        val suiteRevision: String = SUITE_REVISION,
        val server: JsonObject,
        val plan: CreateTestPlanResponse,
        val requestedPlan: String,
        val variant: String?,
        val configurationSha256: String,
    )

    @Serializable
    private data class Coverage(
        val module: CreateTestPlanResponse.Module,
        val status: String,
        val testId: String? = null,
        val suiteStatus: String? = null,
        val suiteResult: String? = null,
        val error: String? = null,
        val resultName: String? = null,
    )

    fun record(
        planId: String, index: Int, module: CreateTestPlanResponse.Module, result: TestPlanResult,
        mode: ConformanceExecutionMode = ConformanceExecutionMode.current,
        reportRoot: String = ConformanceReportWriter.DEFAULT_REPORT_ROOT,
    ) {
        record(planId, index, module, when {
            result.blockerReason != null -> "blocked"
            result.skipReason?.startsWith("Not applicable to this variant:") == true -> "suite-inapplicable"
            result.conformanceResult == "SKIPPED" -> "unexercised"
            result.skipReason != null || result.conformanceResult == "BLOCKED" -> "blocked"
            result.conformanceTestId == "N/A" -> "blocked"
            else -> "executed"
        }, result.conformanceTestId.takeUnless { it.isBlank() || it == "N/A" }, result.conformanceStatus, result.conformanceResult,
            result.blockerReason ?: result.skipReason ?: result.errorMessage, mode = mode, reportRoot = reportRoot,
            resultName = result.testName)
    }

    fun record(
        planId: String, index: Int, module: CreateTestPlanResponse.Module, status: String,
        testId: String? = null, suiteStatus: String? = null, suiteResult: String? = null, error: String? = null,
        mode: ConformanceExecutionMode = ConformanceExecutionMode.current,
        reportRoot: String = ConformanceReportWriter.DEFAULT_REPORT_ROOT,
        resultName: String? = null,
    ) {
        if (mode != ConformanceExecutionMode.FULL_PLAN) return
        require(planId.matches(Regex("[A-Za-z0-9_-]+")) && index >= 0)
        val dir = Path.of(reportRoot, "coverage", planId)
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("$index.json"), json.encodeToString(
            Coverage(module, status, testId, suiteStatus, suiteResult, error, resultName)
        ))
    }

    fun write(
        server: JsonObject, plan: CreateTestPlanResponse, variant: String?, configuration: JsonObject,
        reportRoot: String = ConformanceReportWriter.DEFAULT_REPORT_ROOT,
        requestedPlan: String = plan.name,
    ): HaipPlan? {
        require(plan.id.matches(Regex("[A-Za-z0-9_-]+"))) { "Unexpected suite plan identifier" }
        val dir = Path.of(reportRoot, "plans")
        Files.createDirectories(dir)
        val hash = MessageDigest.getInstance("SHA-256").digest(configuration.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        Files.writeString(dir.resolve("${plan.id}.json"), json.encodeToString(Inventory(
            server = server,
            plan = plan,
            requestedPlan = requestedPlan,
            variant = variant,
            configurationSha256 = hash,
        )))
        plan.modules.forEachIndexed { index, module ->
            record(plan.id, index, module, "blocked", error = "No execution result recorded for this offered module",
                mode = ConformanceExecutionMode.FULL_PLAN, reportRoot = reportRoot)
        }
        check(plan.modules.isNotEmpty()) { "Suite returned an empty full plan; inventory retained at $dir" }
        // The issuer has a separate matrix and evidence policy.
        if (requestedPlan == "oid4vci-1_0-issuer-haip-test-plan" || requestedPlan == "oid4vci-1_0-issuer-test-plan") return null
        val profile = HaipInventory.requirePlan(requestedPlan, variant, plan)
        val instances = ConformanceReportWriter.reportDir(profile.role, reportRoot).resolve("instances")
        Files.createDirectories(instances)
        return HaipPlan(profile, plan, Files.createDirectory(instances.resolve(plan.id)))
    }

    @Serializable
    private data class Instance(
        val testId: String,
        val suiteStatus: String? = null,
        val suiteResult: String? = null,
    )

    /** One client owns one active plan. Never retain the suite configuration returned by /api/info. */
    class HaipPlan(
        private val profile: HaipInventory.Profile,
        private val plan: CreateTestPlanResponse,
        private val directory: Path,
    ) {
        private val indexByTestId = mutableMapOf<String, Int>()

        fun created(planId: String?, name: String?, variant: String?, response: CreateTestResponse) {
            check(planId == plan.id && name == response.name) { "Created test does not match the requested plan and module" }
            val axes = Json.decodeFromString<JsonObject>(checkNotNull(variant))
            val index = plan.modules.indexOfFirst { it.testModule == name && it.variant == axes }
            check(index >= 0) { "Test creation does not match an offered module variant" }
            check(response.id.matches(Regex("[A-Za-z0-9_-]+")) && indexByTestId.putIfAbsent(response.id, index) == null) {
                "Missing, invalid or repeated suite test ID"
            }
            Files.writeString(directory.resolve("$index.json"), json.encodeToString(Instance(response.id)))
        }

        fun requireCreated(testId: String, receivedId: String, name: String): Int {
            val index = checkNotNull(indexByTestId[testId]) { "No created test matches this suite response" }
            check(receivedId == testId && name == plan.modules[index].testModule) {
                "Suite returned another test ID or module at ${plan.id}/$index"
            }
            return index
        }

        fun observed(testId: String, info: TestRunInfo) {
            val index = requireCreated(testId, info.id, info.testName)
            check(info.testId == testId && info.planId == plan.id && info.variant == profile.effective(plan.modules[index])) {
                "Suite test information differs from the created ID, plan or variant at ${plan.id}/$index"
            }
            if (info.status == "FINISHED" || info.status == "INTERRUPTED") {
                Files.writeString(directory.resolve("$index.json"),
                    json.encodeToString(Instance(testId, info.status, info.result)))
            }
        }
    }

    /** Called once after all methods of a role. Only this task's role directory supplies plan IDs. */
    fun requireCompleteRole(
        role: Role,
        mode: ConformanceExecutionMode = ConformanceExecutionMode.current,
        reportRoot: String = ConformanceReportWriter.DEFAULT_REPORT_ROOT,
    ) {
        if (mode != ConformanceExecutionMode.FULL_PLAN || role == Role.VCI_ISSUER) return
        val dir = ConformanceReportWriter.reportDir(role, reportRoot)
        val instances = dir.resolve("instances")
        check(Files.isDirectory(instances)) { "No full plans created for ${role.directoryName}" }
        val plans = Files.list(instances).use { it.toList() }.map { path ->
            val id = path.fileName.toString()
            val inventory = json.decodeFromString<Inventory>(Files.readString(Path.of(reportRoot, "plans", "$id.json")))
            check(inventory.plan.id == id) { "Plan inventory ID mismatch" }
            requirePinnedSuite(inventory.server)
            inventory
        }
        HaipInventory.requireProfiles(role, plans.map { HaipInventory.requirePlan(it.requestedPlan, it.variant, it.plan) })
        val entries = json.decodeFromString<List<ConformanceReportWriter.Entry>>(Files.readString(dir.resolve("results.json")))
        val byId = entries.associateBy { it.testId }
        check(entries.size == byId.size && entries.size == plans.sumOf { it.plan.modules.size }) {
            "Missing, repeated or unexpected final results for ${role.directoryName}"
        }
        val seen = mutableSetOf<String>()
        plans.forEach { inventory ->
            val plan = inventory.plan
            val coverage = Path.of(reportRoot, "coverage", plan.id)
            val tests = instances.resolve(plan.id)
            val indexes = plan.modules.indices.map { "$it.json" }.toSet()
            for (folder in listOf(coverage, tests)) {
                check(Files.list(folder).use { it.map { file -> file.fileName.toString() }.toList().toSet() } == indexes) {
                    "Missing or unexpected module records for ${plan.id} in ${folder.parent.fileName}"
                }
            }
            plan.modules.forEachIndexed { index, module ->
                val row = json.decodeFromString<Coverage>(Files.readString(coverage.resolve("$index.json")))
                val test = json.decodeFromString<Instance>(Files.readString(tests.resolve("$index.json")))
                val entry = byId[test.testId]
                check(seen.add(test.testId) && row.testId == test.testId && row.module == module &&
                    row.status == "executed" && test.suiteStatus == "FINISHED" && test.suiteResult == "PASSED" &&
                    row.suiteStatus == test.suiteStatus && row.suiteResult == test.suiteResult &&
                    entry != null && entry.name == row.resultName && entry.status == "passed" && entry.accepted &&
                    entry.suiteStatus == test.suiteStatus && entry.suiteResult == test.suiteResult) {
                    "Incomplete or inconsistent execution evidence for ${plan.id}/$index"
                }
            }
        }
    }
}
