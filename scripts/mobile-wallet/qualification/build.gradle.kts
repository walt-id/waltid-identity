import org.gradle.api.artifacts.component.ModuleComponentIdentifier

// Probe an existing JVM consumer of a shared SDK dependency on the public release repository.
repositories {
    maven("https://maven.waltid.dev/releases")
}

val module = "id.walt.protocols:waltid-openid4vc-wallet-jvm"
val stable = "1.3.0"
val dynamic = "1.+"
val selections = listOf(stable, dynamic).associateWith { selector ->
    // Keep the pin and the dynamic selector out of each other's conflict resolution.
    configurations.detachedConfiguration(dependencies.create("$module:$selector")).apply {
        isTransitive = false
        attributes {
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
            attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        }
    }.incoming.artifacts
}

val report = providers.gradleProperty("report").map { file(it) }.orNull
tasks.register("checkMavenSelection") {
    doLast {
        val resolved = selections.mapValues { (_, artifacts) ->
            val artifact = artifacts.artifacts.single()
            val id = artifact.id.componentIdentifier as ModuleComponentIdentifier
            check(artifact.file.isFile && "${id.group}:${id.module}" == module)
            id.version
        }
        val text = resolved.entries.joinToString("\n", postfix = "\n") { (selector, version) ->
            "$module:$selector -> $module:$version"
        }
        print(text)
        report?.writeText(text)
        check(resolved[stable] == stable && resolved.getValue(dynamic).matches(Regex("""1\.\d+\.\d+"""))) {
            "Expected stable Maven releases"
        }
    }
}
