package id.walt.openid4vp.conformance.testplans

import id.walt.openid4vp.conformance.report.FullPlanEvidence
import id.walt.openid4vp.conformance.report.TerminalLog
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.http.IssuerInterface
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse
import id.walt.openid4vp.conformance.testplans.httpdata.TestLogEntry
import id.walt.openid4vp.conformance.testplans.plans.vci.issuer.*
import id.walt.openid4vp.conformance.testplans.runner.IssuerTestPlanRunner
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal object HaipIssuerMatrix {
    private const val BATCH = "oid4vci-1_0-issuer-batch-issuance"
    private const val INVALID_JWT_SIGNATURE = "oid4vci-1_0-issuer-fail-invalid-jwt-proof-signature"

    // Each created plan already contains both response encryption groups.
    val variants = expandIssuerProofModes(
        IssuerVariantMatrix.haip().distinctBy { it.testPlanCreationVariant() },
        listOf("jwt", "attestation"),
    )
    // The suite derives its callback from the plan alias. Each plan exercises two wallet clients.
    internal class Registration(index: Int) {
        val alias = "haip-registered-callback-$index"
        val callback = "https://localhost:8443/test/a/$alias/callback"
        val clients = mapOf("client" to "haip-registered-client-$index", "client2" to "haip-registered-second-client-$index")

        fun configure(base: JsonObject) = buildJsonObject {
            base.forEach { (name, value) -> put(name, value) }
            put("alias", alias)
            for ((key, id) in clients) {
                putJsonObject(key) {
                    base.getValue(key).jsonObject.forEach { (name, value) -> put(name, value) }
                    put("client_id", id)
                }
            }
        }
    }

    val registrations = variants.indices.map(::Registration)
    val registeredCallbacks = buildJsonObject {
        for (registration in registrations) {
            for (id in registration.clients.values) put(id, registration.callback)
        }
    }

    private val json = Json { prettyPrint = true; encodeDefaults = true }

    @Serializable
    data class Finding(val level: String, val condition: String?, val message: String?, val entryId: String?)

    @Serializable
    data class Case(val module: String, val variant: JsonObject, val outcome: String = "blocked",
        val testId: String? = null, val status: String? = null, val result: String? = null,
        val detail: String? = "Pending execution", val findings: List<Finding> = emptyList(),
        val successfulChecks: List<String> = emptyList(), val evidenceError: String? = null)

    @Serializable
    data class Report(val format: String, val flow: String, val proof: String, val planId: String? = null,
        val error: String? = "Pending plan creation", val cases: List<Case> = emptyList(),
        val coverageProblems: List<String> = emptyList()) {
        fun withInventory(id: String, offered: List<Case>, batchRequired: Boolean) = copy(
            planId = id, error = null, cases = offered,
            coverageProblems = HaipIssuerMatrix.coverageProblems(offered, batchRequired),
        )
    }

    private class Plan(val file: Path, var report: Report) {
        lateinit var runner: IssuerTestPlanRunner
        fun save() {
            val tmp = file.resolveSibling("${file.fileName}.tmp")
            Files.writeString(tmp, json.encodeToString(report))
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun requireCompleteSelection(environment: Map<String, String>) {
        val incompatible = setOf("MODULE_GROUPS", "MODULES", "ADDITIONAL_MODULES", "EXCLUDED_MODULES",
            "VARIANTS", "VARIANT_ID", "DISCOVERY_ONLY", "MATRIX", "ISSUANCE_MODE", "PROOF_MODES")
        environment.filterKeys { it.startsWith("OPENID4VCI_CONFORMANCE_") }.forEach { (key, value) ->
            val selector = key.removePrefix("OPENID4VCI_CONFORMANCE_")
            require(value.isBlank() || (selector !in incompatible && !selector.startsWith("FILTER_"))) {
                "Full issuer run does not accept $key"
            }
        }
    }

    fun configurationId(variant: IssuerVariant): String {
        val base = if (variant.credentialFormat == "mdoc") "org.iso.18013.5.1.mDL.haip" else "identity_credential_haip"
        return if (variant.credentialProofType == "attestation") "$base.attestation" else base
    }

    fun inventory(modules: List<CreateTestPlanResponse.Module>) = modules.map { Case(it.testModule, it.variant) }

    @Serializable
    private data class ModuleGroup(val variant: JsonObject, val modules: List<String>)

    // Minimum inventory observed in every issuer plan on the pinned stock suite.
    // Always execute the suite's own list, including any additional cases.
    internal val requiredCases by lazy {
        val resource = requireNotNull(javaClass.getResource("/haip-issuer-5.3.4.json"))
        json.decodeFromString<List<ModuleGroup>>(resource.readText()).flatMap { group ->
            group.modules.map { Case(it, group.variant) }
        }
    }

    fun coverageProblems(cases: List<Case>, batchRequired: Boolean): List<String> {
        val offered = cases.mapTo(mutableSetOf()) { it.module to it.variant }
        return requiredCases.filter { batchRequired || it.module != BATCH }
            .filterNot { (it.module to it.variant) in offered }
            .map { "Missing HAIP case ${it.module} ${it.variant}" }
    }

    fun outcome(module: IssuerVariantModuleRunResult): String = when {
        module.status == "INTERRUPTED" && module.result == "FAILED" -> "failed"
        module.status != "FINISHED" -> "blocked"
        module.result == "FAILED" -> "failed"
        module.result == "WARNING" -> "warning"
        module.result == "REVIEW" -> "review"
        module.result == "SKIPPED" -> "skipped"
        module.accepted && module.status == "FINISHED" && module.result == "PASSED" -> "passed"
        module.result == "PASSED" && module.error != null -> "failed"
        else -> "blocked"
    }

    // Only the dedicated HAIP issuer plan uses these applicability rules.
    fun acceptanceProblems(report: Report, batchRequired: Boolean): List<String> = buildList {
        report.error?.let { add(it) }
        addAll(report.coverageProblems)
        val passed = report.cases.filter { it.outcome == "passed" }
        if (passed.isEmpty()) add("No executed passes")
        if (batchRequired && passed.none { it.module == BATCH }) add("Missing batch issuance pass")

        for (case in report.cases) {
            // Intermediate screenshot prompts remain in findings after a terminal pass.
            if (case.outcome == "passed") continue
            if (case.outcome == "skipped" && case.status == "FINISHED" && case.result == "SKIPPED") {
                if (case.module == INVALID_JWT_SIGNATURE && report.proof == "attestation") continue
                if (case.module == BATCH && !batchRequired) continue
            }
            add("${case.module} (${case.testId}): ${case.outcome}")
        }
    }

    suspend fun run(root: Path, issuerUrl: String, suite: ConformanceInterface, clientKeys: JsonObject,
        keyAttester: JsonObject, sdJwtRoot: String, mdocRoot: String, metadata: JsonObject, batchConfigured: Boolean) {
        requireCompleteSelection(System.getenv())
        FullPlanEvidence.requirePinnedSuite(suite.getServerInfo())
        val batchRequired = batchConfigured || "batch_credential_issuance" in metadata
        val plans = variants.map { variant ->
            val proof = requireNotNull(variant.credentialProofType)
            Plan(root.resolve("${variant.credentialFormat}-${variant.authorizationCodeFlowVariant}-$proof.json"),
                Report(variant.credentialFormat, variant.authorizationCodeFlowVariant, proof)).also { it.save() }
        }
        IssuerInterface(issuerUrl.substringBeforeLast('/')).use { issuer ->
            plans.zip(variants).forEachIndexed { index, (plan, variant) ->
                try {
                    val id = configurationId(variant)
                    requireIssuerConfigurationPreflight(preflightIssuerConfigurations(metadata, listOf(variant)) { id })
                    val config = Oid4vciIssuerVariantPlan(issuerUrl, id, variant, "https://client-attestation.example.com",
                        clientKeys, credentialProofTypeHint = variant.credentialProofType, keyAttesterJwks = keyAttester,
                        credentialTrustAnchorPem = if (variant.credentialFormat == "mdoc") mdocRoot else sdJwtRoot,
                        statusListTrustAnchorPem = sdJwtRoot).config
                    val profile = issuer.listProfiles().single { it.credentialConfigurationId == id }
                    require(profile.profileId == config.credentialProfileId)
                    val created = suite.createTestPlan(suite.createTestPlanUrlWithConfig(config.testPlanCreationUrl),
                        registrations[index].configure(config.testPlanCreationConfiguration), root.toString())
                    plan.runner = IssuerTestPlanRunner(config, suite, issuer)
                    plan.report = plan.report.withInventory(created.id, inventory(created.modules), batchRequired)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    plan.report = plan.report.copy(error = e.message ?: e.javaClass.simpleName)
                }
                plan.save()
            }
            // Complete one plain happy flow per profile before starting the rest of the offered cases.
            for (smoke in listOf(true, false)) coroutineScope {
                plans.filter { it.report.planId != null }.map { plan ->
                    async(Dispatchers.IO) { runCases(plan, suite, root, smoke) }
                }.awaitAll()
            }
        }
        val problems = plans.flatMap { plan ->
            acceptanceProblems(plan.report, batchRequired).map { "${plan.file.fileName}: $it" }
        }
        check(problems.isEmpty()) { "Outstanding issuer results in $root\n${problems.joinToString("\n")}" }
    }

    private suspend fun runCases(plan: Plan, suite: ConformanceInterface, root: Path, smoke: Boolean) {
        for ((i, case) in plan.report.cases.withIndex()) {
            val isSmoke = plan.report.proof == "jwt" && case.module == "oid4vci-1_0-issuer-happy-flow" &&
                case.variant["vci_credential_encryption"]?.jsonPrimitive?.content == "plain"
            if (isSmoke != smoke) continue
            val result = try {
                execute(plan, case, suite)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                case.copy(detail = e.message ?: e.javaClass.simpleName)
            }
            plan.report = plan.report.copy(cases = plan.report.cases.toMutableList().apply { set(i, result) })
            plan.save()
            FullPlanEvidence.record(requireNotNull(plan.report.planId), i,
                CreateTestPlanResponse.Module(case.module, variant = case.variant), result.outcome,
                result.testId, result.status, result.result, result.detail, reportRoot = root.toString())
        }
    }

    private suspend fun execute(plan: Plan, case: Case, suite: ConformanceInterface): Case {
        val module = plan.runner.runModuleRetryingGateway(requireNotNull(plan.report.planId), case.module, case.variant, plan.report.proof)
        val result = case.copy(outcome = outcome(module), testId = module.testId, status = module.status,
            result = module.result, detail = module.failureSummary ?: module.error)
        return collectEvidence(result, suite::getTestLog)
    }

    private fun Case.missingEvidence(reason: String) = copy(
        outcome = if (outcome == "passed" || outcome == "skipped") "blocked" else outcome,
        evidenceError = reason,
    )

    internal suspend fun collectEvidence(result: Case, readLog: suspend (String) -> List<TestLogEntry>): Case {
        val testId = result.testId?.takeIf { it.isNotBlank() } ?: return result.missingEvidence("Missing suite test ID")
        val log = try {
            readLog(testId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return result.missingEvidence("Could not read suite log: ${e.javaClass.simpleName}")
        }
        if (log.isEmpty()) return result.missingEvidence("Suite returned an empty test log")
        val terminal = TerminalLog.summarize(testId, log)
        terminal.error?.let { return result.missingEvidence(it) }
        // A blocked test can still be waiting for a screenshot without a completion marker.
        if ((result.status == "FINISHED" || result.status == "INTERRUPTED") &&
            !terminal.matchesTerminal(testId, result.module, result.status, result.result)) {
            return result.missingEvidence("Terminal log is incomplete or disagrees with suite information")
        }
        val pendingEvidence = log.filter { it.isPendingUpload }.mapNotNull { it.src }.distinct()
        val detail = if (result.outcome == "blocked" && pendingEvidence.isNotEmpty())
            "Suite is waiting for image evidence: ${pendingEvidence.joinToString()}" else result.detail
        return result.copy(
            detail = detail,
            successfulChecks = log.filter { it.result == "SUCCESS" }.mapNotNull { it.src }.distinct(),
            findings = log.filter { it.result in setOf("WARNING", "REVIEW", "FAILURE") }
            .map { Finding(requireNotNull(it.result), it.src, it.msg, it.id) })
    }
}
