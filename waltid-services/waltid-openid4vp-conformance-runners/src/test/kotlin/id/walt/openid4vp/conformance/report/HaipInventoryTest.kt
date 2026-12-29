package id.walt.openid4vp.conformance.report

import id.walt.openid4vp.conformance.SimulatedHolder
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.report.ConformanceReportWriter.Entry
import id.walt.openid4vp.conformance.report.ConformanceReportWriter.Role
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse.Module
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestResponse
import id.walt.openid4vp.conformance.testplans.httpdata.TestLogEntry
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunInfo
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.walt.openid4vp.conformance.testplans.plans.vci.wallet.VciWalletModuleApplicability
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.RevocationCheck
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierRejection
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletModuleApplicability
import id.walt.openid4vp.conformance.testplans.runner.req.ExpectedModuleOutcome
import id.walt.openid4vp.conformance.testplans.runner.req.ExpectedVerifierOutcome
import id.walt.verifier2.data.Verification2Session.VerificationSessionStatus
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.OID4VPErrorCode
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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

    @Test
    fun simulatedHolderCanOnlyNotifyOnceForEachOfThe24ExpectedWalletCases() = runTest {
        val tests = fixtures.filter { it.role == Role.VP_WALLET }.flatMap { fixture ->
            fixture.plan.modules.indices.map { fixture.info(it).copy(status = "WAITING", result = null) }
        }
        var current = tests.first()
        val holder = SimulatedHolder { current }
        val selected = tests.filter { test ->
            val mode = test.variant.getValue("response_mode").jsonPrimitive.content
            val error = when {
                mode == "direct_post.jwt" && test.testName.endsWith("-missing-nonce") -> OID4VPErrorCode.INVALID_REQUEST
                mode == "direct_post.jwt" && test.testName.endsWith("-unknown-transaction-data-type") ->
                    OID4VPErrorCode.INVALID_TRANSACTION_DATA
                mode == "dc_api.jwt" && test.testName.endsWith("-request-object-typ") -> OID4VPErrorCode.INVALID_REQUEST
                mode == "dc_api.jwt" && (test.testName.endsWith("-claim-not-in-credential") ||
                    test.testName.endsWith("-required-non-matching-credential")) -> OID4VPErrorCode.ACCESS_DENIED
                else -> null
            }
            assertEquals(error != null, test.testName in holder.modules(mode))
            if (error == null) return@filter false
            current = test.copy(status = "INTERRUPTED")
            assertFalse(holder.notifyVerifier(test.id, mode, error))
            current = test
            assertFalse(holder.notifyVerifier("other", mode, error))
            assertFalse(holder.notifyVerifier(test.id, mode, OID4VPErrorCode.entries.first { it != error }))
            assertTrue(holder.notifyVerifier(test.id, mode, error))
            assertFalse(holder.notifyVerifier(test.id, mode, error))
            true
        }
        for (dcApi in listOf(false, true)) {
            val results = selected.filter { (it.variant["response_mode"] == JsonPrimitive("dc_api.jwt")) == dcApi }
                .map { TestPlanResult(conformanceTestId = it.id) }
            assertEquals(if (dcApi) 20 else 4, results.size)
            holder.checkResults(results, dcApi)
            assertFailsWith<IllegalStateException> { holder.checkResults(results.dropLast(1) + results.first(), dcApi) }
        }
    }

    private val verifier get() = fixtures.filter { it.role == Role.VP_VERIFIER }
    private fun Fixture.write(plan: CreateTestPlanResponse = this.plan) = checkNotNull(
        FullPlanEvidence.write(server, plan, selectors.toString(), empty, root.toString(), requestedPlan = this.plan.name)
    )

    private fun Fixture.run(): List<Entry> {
        val evidence = write()
        val results = plan.modules.mapIndexed { index, module ->
            val info = info(index)
            val action = when (role) {
                Role.VCI_WALLET -> VciWalletModuleApplicability.expectedWalletStatus(module.testModule)
                Role.VP_WALLET -> WalletModuleApplicability.expectedWalletStatus(module.testModule)
                else -> null
            }
            // Model a complete archive. Actual revocation sessions still lack this confirmation.
            val rejection = VerifierRejection.entries.singleOrNull { it.module == module.testModule }?.name
                ?: RevocationCheck.entries.singleOrNull { it.module == module.testModule }?.name
            val status = when {
                role != Role.VP_VERIFIER -> null
                rejection != null -> VerificationSessionStatus.FAILED
                else -> VerificationSessionStatus.SUCCESSFUL
            }
            val expected = status?.let {
                ExpectedModuleOutcome.forOutcome(if (rejection == null) ExpectedVerifierOutcome.ACCEPT else ExpectedVerifierOutcome.REJECT)
            }
            val attempts = Files.createDirectories(root.resolve("attempts/${plan.id}"))
            Files.writeString(attempts.resolve("$index.json"), kotlinx.serialization.json.Json.encodeToString(
                listOf(FullPlanAttempts.Attempt(1, info.id, true, "COMPLETED", info.status, info.result,
                    walletStatus = action, expectedWalletStatus = action, verifierStatus = status?.name,
                    confirmedVerifierRejection = rejection))))
            evidence.created(plan.id, module.testModule, module.variant.toString(),
                CreateTestResponse(info.id, info.testName, "https://suite.example"))
            evidence.observed(info.id, info)
            evidence.collected(TerminalLog.summarize(info.id, listOf(TestLogEntry(testId = info.id, src = module.testModule, result = "FINISHED", testModuleResult = "PASSED"))))
            val result = TestPlanResult(info.testName, info.id, info.status, info.result,
                walletStatus = action, expectedWalletStatus = action, verifierStatus = status, expected = expected,
                confirmedVerifierRejection = rejection)
            assertEquals(result, evidence.recordResult(index, result))
            result
        }
        ConformanceReportWriter.writeTestPlanResults(role, results, producer = plan.id, mode = full, reportRoot = root.toString())
        val report = root.resolve("${role.directoryName}/results.json")
        return Json.decodeFromString<List<Entry>>(Files.readString(report)).filter { it.producer == plan.id }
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
    fun vciPassCannotHideMissingOrConflictingWalletActions() {
        val role = Role.VCI_WALLET
        val plans = fixtures.filter { it.role == role }
        val entries = plans.flatMap { it.run() }
        val first = entries.first()
        for (replacement in listOf(first.copy(walletStatus = "PASSED"), first.copy(expectedWalletStatus = null))) {
            assertFailsWith<IllegalStateException> { finish(role, listOf(replacement) + entries.drop(1)) }
        }
        val planId = plans.first().plan.id
        for (folder in listOf("attempts", "coverage")) {
            val path = root.resolve("$folder/$planId/0.json")
            val original = Files.readString(path)
            Files.writeString(path, original.replace(checkNotNull(first.walletStatus), "PASSED"))
            assertFailsWith<IllegalStateException> { finish(role, entries) }
            Files.writeString(path, original)
        }
        finish(role, entries)
    }

    // Keep the accepted flag, suite pass and test IDs intact. Exercise each record alone and
    // all three together so matching but inverted observations cannot validate each other.
    private fun rejectChanges(role: Role, entry: Entry, vararg fields: Pair<String, String?>) {
        val index = checkNotNull(entry.testId).substringAfterLast('-')
        val paths = listOf("attempts/${entry.producer}/$index.json", "coverage/${entry.producer}/$index.json",
            "${role.directoryName}/results.json").map { root.resolve(it) }
        fun change(row: JsonObject): JsonObject {
            if (row["testId"] != JsonPrimitive(entry.testId)) return row
            val updated = row.toMutableMap()
            fields.forEach { (key, value) ->
                if (value == null) updated.remove(key) else updated[key] = JsonPrimitive(value)
            }
            return JsonObject(updated)
        }
        val originals = paths.associateWith { Files.readString(it) }
        for (targets in paths.map { listOf(it) } + listOf(paths)) {
            for (file in targets) {
                val json = Json.parseToJsonElement(originals.getValue(file))
                val changed = if (json is JsonObject) change(json) else JsonArray(json.jsonArray.map { change(it.jsonObject) })
                Files.writeString(file, changed.toString())
            }
            assertFailsWith<IllegalStateException>("Changes to $targets") {
                FullPlanEvidence.requireCompleteRole(role, full, root.toString())
            }
            targets.forEach { Files.writeString(it, originals.getValue(it)) }
        }
    }

    @Test
    fun vpWalletChecksBothActionsForEachOfferedVariant() {
        val role = Role.VP_WALLET
        val entries = fixtures.filter { it.role == role }.flatMap { it.run() }
        val presented = entries.last { it.name.endsWith("-wallet-happy-flow") }
        val rejected = entries.last { it.name.endsWith("-negative-test-missing-nonce") }
        assertEquals("PRESENTED", presented.walletStatus)
        assertEquals("REJECTED", rejected.walletStatus)
        for ((entry, opposite) in listOf(presented to "REJECTED", rejected to "PRESENTED")) {
            rejectChanges(role, entry, "expectedWalletStatus" to null)
            rejectChanges(role, entry, "walletStatus" to null)
            rejectChanges(role, entry, "walletStatus" to opposite)
            rejectChanges(role, entry, "expectedWalletStatus" to opposite, "walletStatus" to opposite)
        }
        FullPlanEvidence.requireCompleteRole(role, full, root.toString())
    }

    @Test
    fun vpVerifierRequiresTheDeclaredDecisionAndTheSpecificRejection() {
        val role = Role.VP_VERIFIER
        val entries = verifier.flatMap { it.run() }
        val accepted = entries.first { it.name.endsWith("-request-uri-method-post") }
        val rejected = entries.single { it.name.endsWith("-wrong-vct") }
        assertEquals("SUCCESSFUL", accepted.verifierStatus)
        assertEquals("FAILED", rejected.verifierStatus)
        for (entry in listOf(accepted, rejected)) {
            rejectChanges(role, entry, "verifierStatus" to null)
            rejectChanges(role, entry, "verifierStatus" to "UNUSED")
            rejectChanges(role, entry, "verifierStatus" to "EXPIRED")
        }
        rejectChanges(role, accepted, "verifierStatus" to "FAILED", "confirmedVerifierRejection" to "NONCE")
        rejectChanges(role, rejected, "verifierStatus" to "SUCCESSFUL", "confirmedVerifierRejection" to null)
        rejectChanges(role, rejected, "confirmedVerifierRejection" to "NONCE")
        for (entry in entries.filter { it.verifierStatus == "FAILED" }) {
            rejectChanges(role, entry, "confirmedVerifierRejection" to null)
        }
        FullPlanEvidence.requireCompleteRole(role, full, root.toString())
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
        val pass = TestPlanResult(first.name, checkNotNull(first.testId), "FINISHED", "PASSED",
            verifierStatus = VerificationSessionStatus.valueOf(checkNotNull(first.verifierStatus)),
            confirmedVerifierRejection = first.confirmedVerifierRejection)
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

    @Test
    fun missingOrReplacedTerminalLogCannotHideBehindAnAcceptedReport() {
        val entries = verifier.flatMap { it.run() }
        val planId = verifier.first().plan.id
        val path = root.resolve("vp-verifier/instances/$planId/0.json")
        val row = Json.parseToJsonElement(Files.readString(path)).jsonObject
        val (id, value) = row.getValue("terminalLogs").jsonObject.entries.single()
        val log = value.jsonObject
        for (replacement in listOf(null, JsonObject(log + ("testId" to JsonPrimitive("other"))),
            JsonObject(log + ("entries" to JsonPrimitive(0))), JsonObject(log + ("conditions" to empty)))) {
            val changed = if (replacement == null) row - "terminalLogs"
                else row + ("terminalLogs" to JsonObject(mapOf(id to replacement)))
            Files.writeString(path, JsonObject(changed).toString())
            assertFailsWith<IllegalStateException> { finish(Role.VP_VERIFIER, entries) }
        }
    }

    private suspend fun Fixture.exercise(
        status: String = "FINISHED",
        verdict: String? = "PASSED",
        logStatus: HttpStatusCode = HttpStatusCode.OK,
        blocker: String? = null,
        logBody: (String) -> String,
    ): Pair<TestPlanResult, TerminalLog> {
        val dir = Files.createTempDirectory(root, "evidence-")
        val info = info(0).copy(status = status, result = verdict)
        val id = info.testId
        val module = plan.modules.first()
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        var logReads = 0
        var polls = 0
        val client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/server" -> respond(server.toString(), headers = headers)
                "/api/plan" -> respond(Json.encodeToString(plan), headers = headers)
                "/api/runner" -> respond(Json.encodeToString(CreateTestResponse(id, info.testName, "https://suite.example")), headers = headers)
                "/api/info/$id" -> {
                    val observed = if (polls++ == 0) info.copy(status = "WAITING", result = null) else info
                    respond(Json.encodeToString(observed), headers = headers)
                }
                "/api/log/$id" -> {
                    logReads++
                    respond(logBody(id), logStatus, headers)
                }
                else -> error("Unexpected request")
            }
        }) { install(ContentNegotiation) { json() } }
        val result = ConformanceInterface("suite.example", 443, client).use { suite ->
            val url = suite.createTestPlanUrlWithConfig {
                append("planName", plan.name)
                append("variant", selectors.toString())
            }
            suite.createTestPlan(url, empty, dir.toString(), full)
            suite.createTest(suite.buildCreateTestUrl(plan.id, module.testModule, module.variant))
            val waiting = suite.getTestRunInfo(id)
            assertEquals(0, logReads)
            val observed = if (blocker != null) waiting else {
                suite.waitForTestStatus(id, shouldBeWaiting = false)
                suite.getTestRunInfo(id).also {
                    // The wallet response and transport retry checks must never see another test's log.
                    assertTrue(suite.getTestLog(id).all { entry -> entry.testId == id })
                }
            }
            val result = TestPlanResult(info.testName, id, observed.status, observed.result, blockerReason = blocker)
            suite.recordResult(0, when (role) {
                Role.VP_VERIFIER -> result.copy(verifierStatus = VerificationSessionStatus.SUCCESSFUL)
                Role.VP_WALLET -> result.copy(walletStatus = "PRESENTED", expectedWalletStatus = "PRESENTED")
                Role.VCI_WALLET -> VciWalletModuleApplicability.expectedWalletStatus(module.testModule).let {
                    result.copy(walletStatus = it, expectedWalletStatus = it)
                }
                Role.VCI_ISSUER -> error("Issuer has its own evidence policy")
            })
        }
        assertEquals(1, logReads)
        val instance = Json.parseToJsonElement(Files.readString(dir.resolve("${role.directoryName}/instances/${plan.id}/0.json"))).jsonObject
        assertEquals(JsonPrimitive(status), instance["suiteStatus"])
        assertEquals(JsonPrimitive(verdict), instance["suiteResult"])
        val terminalLog = Json.decodeFromString<TerminalLog>(instance.getValue("terminalLogs").jsonObject.getValue(id).toString())
        val coverage = Json.parseToJsonElement(Files.readString(dir.resolve("coverage/${plan.id}/0.json"))).jsonObject
        assertEquals(JsonPrimitive(if (result.blockerReason == null) "executed" else "blocked"), coverage["status"])
        Files.walk(dir).use { paths ->
            assertTrue(paths.filter { Files.isRegularFile(it) }.noneMatch { "canary" in Files.readString(it) })
        }
        return result to terminalLog
    }

    @Test
    fun allRolesRequireTheTerminalLogAndPreserveIntermediateFindingsSeparately() = runTest {
        for (fixture in fixtures.distinctBy { it.role }) {
            val (result, log) = fixture.exercise { id -> """[
                {"testId":"$id","src":"ExpectRedirectUriErrorPage","result":"REVIEW","msg":"canary","upload":"canary"},
                {"testId":"$id","src":"ExpectRedirectUriErrorPage","result":"REVIEW","img":"canary"},
                {"testId":"$id","src":"net.openid.conformance.condition.client.DecryptResponse","result":"SUCCESS","claims":{"vp_token":"canary"}},
                {"testId":"$id","src":"canary","result":"WARNING","_id":"canary"},
                {"testId":"$id","src":"EnsureHttpStatusCodeIs200","result":"FAILURE","actual":"canary"},
                {"testId":"$id","src":"canary","result":"canary","requirements":["canary"]},
                {"testId":"$id","src":"${fixture.plan.modules.first().testModule}","result":"FINISHED","testmodule_result":"PASSED"}
            ]""" }
            assertTrue(result.isAccepted(mode = full))
            assertTrue(log.matches(result.conformanceTestId))
            assertEquals(7, log.entries)
            assertEquals(mapOf("REVIEW" to 2), log.conditions["ExpectRedirectUriErrorPage"])
            assertEquals(mapOf("SUCCESS" to 1), log.conditions["DecryptResponse"])
            assertEquals(mapOf("FAILURE" to 1), log.conditions["EnsureHttpStatusCodeIs200"])
            assertEquals(mapOf("WARNING" to 1, "OTHER" to 1, "FINISHED" to 1), log.conditions["OTHER"])
        }
    }

    @Test
    fun finishedSuitePassRequiresTheMatchingCompletionEvent() = runTest {
        val fixture = verifier.first()
        val module = fixture.plan.modules.first().testModule
        for (marker in listOf(
            """"src":"$module","result":"INFO"""",
            """"src":"$module","result":"FINISHED","testmodule_result":"FAILED"""",
            """"src":"wrong-module","result":"FINISHED","testmodule_result":"PASSED"""",
        )) {
            val (result, _) = fixture.exercise { id -> """[{"testId":"$id",$marker}]""" }
            assertEquals("PASSED", result.conformanceResult)
            assertNotNull(result.blockerReason)
            assertFalse(result.isAccepted(mode = full))
        }
    }

    @Test
    fun missingEmptyMixedAndUnreadableLogsBlockTheResultBeforeReporting() = runTest {
        for (body in listOf("[]", "[{}]", "null", "canary", """[{"testId":"canary"}]""",
            """[{"testId":"ID"},{"testId":"canary"}]""", """[{"testId":"ID"},{}]""")) {
            val (result, log) = verifier.first().exercise { id -> body.replace("ID", id) }
            assertNotNull(log.error)
            assertEquals(log.error, result.blockerReason)
            assertFalse(result.isAccepted(mode = full))
            assertFalse(result.passed)
            assertEquals("PASSED", result.conformanceResult)
            assertEquals(VerificationSessionStatus.SUCCESSFUL, result.verifierStatus)
            assertFailsWith<IllegalStateException> {
                ConformanceReportWriter.failIfNeededFromTestPlanResults(Role.VP_VERIFIER, listOf(result), mode = full)
            }
        }
        for (fixture in fixtures.distinctBy { it.role }) {
            val (result, log) = fixture.exercise(logStatus = HttpStatusCode.NotFound) { "canary" }
            assertEquals("Terminal suite log unavailable", log.error)
            if (fixture.role == Role.VP_WALLET) assertEquals("PRESENTED", result.walletStatus)
            if (fixture.role == Role.VCI_WALLET) assertEquals(result.expectedWalletStatus, result.walletStatus)
            assertFalse(result.isAccepted(mode = full))
        }
    }

    @Test
    fun terminalReviewsInterruptionsAndExistingBlockersRemainUnaccepted() = runTest {
        val fixture = verifier.first()
        val (review, reviewLog) = fixture.exercise(verdict = "REVIEW") { id -> """[{"testId":"$id","result":"REVIEW"},
            {"testId":"$id","src":"${fixture.plan.modules.first().testModule}","result":"FINISHED","testmodule_result":"REVIEW"}]""" }
        assertFalse(review.isAccepted(mode = full))
        assertNull(review.blockerReason)
        assertEquals("REVIEW", review.conformanceResult)
        assertEquals(2, reviewLog.entries)
        val (failed, _) = fixture.exercise(verdict = "FAILED") { "[]" }
        assertEquals("FAILED", failed.conformanceResult)
        assertNotNull(failed.blockerReason)
        val (interrupted, log) = fixture.exercise("INTERRUPTED", null) { "[]" }
        assertEquals("INTERRUPTED", interrupted.conformanceStatus)
        assertNull(interrupted.conformanceResult)
        assertEquals("Empty terminal suite log", log.error)
        assertFalse(interrupted.isAccepted(mode = full))
        val (cancelled, _) = fixture.exercise("INTERRUPTED", null, blocker = "Real evidence required") { "[]" }
        assertEquals("Real evidence required", cancelled.blockerReason)
        assertEquals("INTERRUPTED", cancelled.conformanceStatus)
        assertFalse(cancelled.isAccepted(mode = full))
    }

    @Test
    fun aRetryCannotOverwriteAnEarlierTerminalLogOrEraseItsFailure() {
        val fixture = verifier.first()
        val info = fixture.info(0)
        val module = fixture.plan.modules.first()
        val evidence = fixture.write()
        val interrupted = info.copy(status = "INTERRUPTED", result = null)
        val retry = info.copy(testId = "retry", id = "retry")
        for (attempt in listOf(interrupted, retry)) {
            evidence.created(info.planId, info.testName, module.variant.toString(),
                CreateTestResponse(attempt.id, info.testName, "https://suite.example"))
            assertTrue(evidence.observed(attempt.id, attempt))
            val entries = if (attempt == retry) listOf(TestLogEntry(testId = retry.id, src = module.testModule, result = "FINISHED", testModuleResult = "PASSED")) else emptyList()
            evidence.collected(TerminalLog.summarize(attempt.id, entries))
        }
        val result = evidence.recordResult(0, TestPlanResult(info.testName, retry.id, "FINISHED", "PASSED"))
        assertFalse(result.isAccepted(mode = full))
        val file = root.resolve("vp-verifier/instances/${info.planId}/0.json")
        val row = Json.parseToJsonElement(Files.readString(file)).jsonObject
        assertEquals(setOf(info.id, retry.id), row.getValue("terminalLogs").jsonObject.keys)
    }
}
