package id.walt.openid4vp.conformance.report

import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.time.Instant
import kotlin.io.path.listDirectoryEntries

/** Gradle finalizes even failed tests. No plan means no observed suite build. */
fun main(args: Array<String>) {
    require(args.size == 9)
    val (directory, task, role) = args
    val root = Path.of(directory)
    val (identity, unified) = args.drop(3).chunked(3)
    val inventories = root.resolve("plans")
    val manifest = buildJsonObject {
        put("runId", root.fileName.toString())
        put("task", task)
        put("role", role)
        putSource("identity", identity)
        putSource("unified", unified)
        put("suiteVersion", FullPlanEvidence.SUITE_VERSION)
        put("suiteRevision", FullPlanEvidence.SUITE_REVISION)
        putJsonArray("plans") {
            if (Files.isDirectory(inventories)) {
                inventories.listDirectoryEntries("*.json").sorted().forEach { add(planReference(it)) }
            }
        }
    }
    Files.writeString(root.resolve("run.json"), Json { prettyPrint = true }.encodeToString(manifest), CREATE_NEW)
}

private fun JsonObjectBuilder.putSource(name: String, source: List<String>) {
    val (revision, trackedChanges, untrackedFiles) = source
    require(revision.matches(Regex("[0-9a-f]{40}")))
    put("${name}Revision", revision)
    put("${name}TrackedChanges", trackedChanges.toBooleanStrict())
    put("${name}UntrackedFiles", untrackedFiles.toBooleanStrict())
}

// Never copy a server object, configuration or parser diagnostics into the run metadata.
private fun planReference(file: Path): JsonObject = try {
    val inventory = Json.parseToJsonElement(Files.readString(file)).jsonObject
    val id = inventory.getValue("plan").jsonObject.getValue("id").jsonPrimitive.content
    check(id.matches(Regex("[A-Za-z0-9_-]+")) && file.fileName.toString() == "$id.json")
    val server = inventory.getValue("server").jsonObject
    FullPlanEvidence.requirePinnedSuite(server)
    buildJsonObject {
        put("id", id)
        put("serverRevision", server.getValue("revision").jsonPrimitive.content)
        server["build_time"]?.jsonPrimitive?.contentOrNull?.let {
            put("buildTime", Instant.parse(it).toString())
        }
    }
} catch (_: Exception) {
    error("Cannot link malformed or mismatched full-plan inventory to this run")
}
