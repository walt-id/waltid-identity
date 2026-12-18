package id.walt.openid4vp.conformance.report

import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.ConformanceReportWriter.Entry
import id.walt.openid4vp.conformance.report.ConformanceReportWriter.Role
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse.Module
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestResponse
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunInfo
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class HaipInventoryTest {
    @TempDir lateinit var root: Path
    private val full = ConformanceExecutionMode.FULL_PLAN
    private val server = buildJsonObject { put("version", "5.3.4"); put("revision", "23353b3") }
    private val empty = buildJsonObject {}

    private data class Fixture(val role: Role, val selectors: JsonObject, val plan: CreateTestPlanResponse) {
        fun info(index: Int): TestRunInfo {
            val module = plan.modules[index]
            val id = "${plan.id}-$index"
            val axes = buildJsonObject {
                selectors.forEach { (key, value) -> put(key, value) }
                module.variant.forEach { (key, value) -> put(key, value) }
                when (role) {
                    Role.VP_WALLET -> put("credential_type", "custom")
                    Role.VCI_WALLET -> put("grant_management", "disabled")
                    else -> Unit
                }
            }
            return TestRunInfo(id, id, module.testModule, axes, Instant.fromEpochSeconds(0),
                config = buildJsonObject { put("private_key", "must-never-be-stored") },
                owner = TestRunInfo.Owner("local", "test"), planId = plan.id, status = "FINISHED",
                result = "PASSED", version = "5.3.4")
        }
    }

    // Reconstruct the two wire shapes (submitted selectors and offered module variants) in
    // reverse CSV order. No configuration, execution ID or outcome comes from a live suite.
    private val fixtures = checkNotNull(javaClass.getResourceAsStream("/haip/expected-cases-5.3.4.csv"))
        .bufferedReader().use { it.readLines() }.drop(1).map { it.split(',') }
        .groupBy { listOf(it[0], it[1], it[2], it[3], it[6]) }.values.mapIndexed { index, rows ->
            val first = rows.first()
            val role = when {
                first[0].startsWith("oid4vci") -> Role.VCI_WALLET
                first[0].contains("verifier") -> Role.VP_VERIFIER
                else -> Role.VP_WALLET
            }
            val selectors = buildJsonObject {
                put("credential_format", first[1])
                if (role == Role.VCI_WALLET) {
                    put("vci_authorization_code_flow_variant", first[2])
                    put("vci_credential_offer_variant", first[3].ifEmpty { "by_value" })
                } else put("response_mode", first[6])
            }
            val modules = rows.reversed().map { row ->
                Module(row[10], variant = buildJsonObject {
                    if (role == Role.VCI_WALLET) {
                        put("client_auth_type", "client_attestation")
                        put("sender_constrain", "dpop")
                        put("fapi_client_type", "plain_oauth")
                        put("fapi_profile", "vci_haip")
                        put("fapi_request_method", "unsigned")
                        put("fapi_response_mode", "plain_response")
                        put("authorization_request_type", "simple")
                        put("vci_grant_type", "authorization_code")
                        put("vci_credential_issuance_mode", row[4])
                        put("vci_credential_encryption", row[5])
                    } else {
                        put("vp_profile", "haip")
                        put("client_id_prefix", row[7])
                        put("request_method", row[8])
                    }
                })
            }
            Fixture(role, selectors, CreateTestPlanResponse("plan-$index", first[0], modules))
        }

    private val verifier get() = fixtures.filter { it.role == Role.VP_VERIFIER }
    private fun Fixture.write(plan: CreateTestPlanResponse = this.plan) = checkNotNull(
        FullPlanEvidence.write(server, plan, selectors.toString(), empty, root.toString(), requestedPlan = this.plan.name)
    )

    private fun Fixture.run(): List<Entry> {
        val evidence = write()
        return plan.modules.mapIndexed { index, module ->
            val info = info(index)
            evidence.created(plan.id, module.testModule, module.variant.toString(),
                CreateTestResponse(info.id, info.testName, "https://suite.example"))
            evidence.observed(info.id, info)
            val result = TestPlanResult(info.testName, info.id, info.status, info.result)
            FullPlanEvidence.record(plan.id, index, module, result, full, root.toString())
            Entry(info.testName, "passed", info.result, info.status, info.id, accepted = true, executionMode = full.value)
        }
    }

    private fun finish(role: Role, entries: List<Entry>) {
        ConformanceReportWriter.write(role, entries.reversed(), root.toString(), mergeExisting = false, mode = full)
        FullPlanEvidence.requireCompleteRole(role, full, root.toString())
    }

    @Test
    fun fullMatrixReconcilesIndependentlyOfOrderWithDistinctIdsPerRepeatedModule() {
        val profiles = fixtures.groupBy { it.role }
        assertEquals(mapOf(Role.VCI_WALLET to List(6) { 23 }, Role.VP_WALLET to listOf(17, 17, 41, 41),
            Role.VP_VERIFIER to listOf(7, 14)), profiles.mapValues { (_, plans) -> plans.map { it.plan.modules.size }.sorted() })
        profiles.forEach { (role, plans) -> finish(role, plans.flatMap { it.run() }) }
        Files.walk(root).use { paths ->
            assertTrue(paths.filter { Files.isRegularFile(it) }.noneMatch { "must-never-be-stored" in Files.readString(it) })
        }
    }

    @Test
    fun truncatedUnknownAndWrongPlanRetainTheObservedInventory() {
        val fixture = verifier.first()
        val plan = fixture.plan
        val short = plan.copy(modules = plan.modules.take(1))
        assertFailsWith<IllegalStateException> { fixture.write(short) }
        assertTrue(Files.readString(root.resolve("plans/${plan.id}.json")).contains(short.modules.single().testModule))
        assertTrue(Files.readString(root.resolve("coverage/${plan.id}/0.json")).contains("blocked"))
        assertFailsWith<IllegalStateException> { fixture.write(plan.copy(name = "other", id = "other")) }
        assertFailsWith<IllegalStateException> { fixture.write(plan.copy(id = "extra", modules = plan.modules + Module("unknown"))) }
    }

    @Test
    fun replacingSignedWithUnsignedOrChangingAxesFailsEvenAtTheExpectedSize() {
        val fixture = fixtures.first { it.plan.modules.size == 41 }
        val plan = fixture.plan
        val signed = plan.modules.single { it.testModule.endsWith("-happy-flow") &&
            it.variant["request_method"] == JsonPrimitive("request_uri_signed") && !it.testModule.contains("alternate") }
        val unsigned = plan.modules.single { it.testModule == signed.testModule &&
            it.variant["request_method"] == JsonPrimitive("request_uri_unsigned") }
        for (replacement in listOf(unsigned, signed.withAxis("credential_format", "wrong"),
            signed.withAxis("credential_type", "mdl"), signed.withAxis("client_id_prefix", "web-origin"))) {
            assertFailsWith<IllegalStateException> {
                fixture.write(plan.copy(modules = plan.modules.map { if (it == signed) replacement else it }))
            }
        }
        assertFailsWith<IllegalStateException> { fixture.copy(selectors = empty).write() }
    }

    private fun Module.withAxis(name: String, value: String) = copy(variant = JsonObject(variant + (name to JsonPrimitive(value))))

    @Test
    fun missingDeferredBatchAndChangedDpopFail() {
        val fixture = fixtures.first { it.role == Role.VCI_WALLET }
        val plan = fixture.plan
        val batch = plan.modules.single { it.testModule.endsWith("-batch-credential-issuance") &&
            it.variant["vci_credential_issuance_mode"] == JsonPrimitive("deferred") }
        assertFailsWith<IllegalStateException> { fixture.write(plan.copy(modules = plan.modules - batch)) }
        assertFailsWith<IllegalStateException> {
            fixture.write(plan.copy(modules = plan.modules - batch + batch.withAxis("sender_constrain", "mtls")))
        }
    }

    @Test
    fun missingAndRepeatedProfilesFailEvenIfEveryDeliveredCasePassed() {
        val fixture = verifier.first()
        val results = fixture.run()
        assertFailsWith<IllegalStateException> { finish(fixture.role, results) }
        val duplicate = fixture.copy(plan = fixture.plan.copy(id = "duplicate"))
        assertFailsWith<IllegalStateException> { finish(fixture.role, results + duplicate.run()) }
    }

    @Test
    fun wrongCreatedOrObservedIdentityAndVariantCannotBeCredited() {
        val fixture = verifier.first()
        val evidence = fixture.write()
        val module = fixture.plan.modules.first()
        val info = fixture.info(0)
        fun create(id: String, name: String) = evidence.created(fixture.plan.id, module.testModule,
            module.variant.toString(), CreateTestResponse(id, name, "https://suite.example"))
        assertFailsWith<IllegalStateException> { create(info.id, "wrong") }
        assertFailsWith<IllegalStateException> { create("", info.testName) }
        create(info.id, info.testName)
        assertFailsWith<IllegalStateException> { create(info.id, info.testName) }
        assertFailsWith<IllegalStateException> { evidence.requireCreated("never-created", info.id, info.testName) }
        for (changed in listOf(info.copy(id = "wrong"), info.copy(testId = "wrong"), info.copy(testName = "wrong"),
            info.copy(planId = "wrong"), info.copy(variant = module.variant))) {
            assertFailsWith<IllegalStateException> { evidence.observed(info.id, changed) }
        }
    }

    @Test
    fun missingExecutionSkipAndSwappedOrRepeatedIdsCannotHideBehindAnAcceptedReport() {
        val role = Role.VP_VERIFIER
        val entries = verifier.flatMap { it.run() }
        val first = entries.first()
        val second = entries[1]
        assertFailsWith<IllegalStateException> { finish(role, listOf(first, first) + entries.drop(2)) }
        assertFailsWith<IllegalStateException> { finish(role, listOf(first.copy(testId = "wrong")) + entries.drop(1)) }
        val fixture = verifier.first()
        val plan = fixture.plan
        val module = plan.modules.first()
        val pass = TestPlanResult(first.name, checkNotNull(first.testId), "FINISHED", "PASSED")
        for (row in listOf(pass.copy(conformanceTestId = checkNotNull(second.testId)),
            pass.copy(skipReason = "Not applicable to this variant: excluded"), pass.copy(conformanceResult = "SKIPPED"),
            pass.copy(conformanceTestId = "N/A", blockerReason = "not started"))) {
            FullPlanEvidence.record(plan.id, 0, module, row, full, root.toString())
            assertFailsWith<IllegalStateException> { finish(role, entries) }
        }
        FullPlanEvidence.record(plan.id, 0, module, pass, full, root.toString())
        finish(role, entries)
        Files.delete(root.resolve("vp-verifier/instances/${plan.id}/0.json"))
        assertFailsWith<IllegalStateException> { finish(role, entries) }
    }

    @Test
    fun onlyWalletAndVerifierFullPlanRunsRequireTheMatrix() {
        FullPlanEvidence.requireCompleteRole(Role.VP_WALLET, ConformanceExecutionMode.CI, root.toString())
        FullPlanEvidence.requireCompleteRole(Role.VCI_ISSUER, full, root.toString())
        assertNull(FullPlanEvidence.write(server, CreateTestPlanResponse("issuer", "oid4vci-1_0-issuer-haip-test-plan",
            listOf(Module("issuer-case"))), null, empty, root.toString()))
        assertFailsWith<IllegalStateException> { FullPlanEvidence.requireCompleteRole(Role.VP_WALLET, full, root.toString()) }
    }
}
