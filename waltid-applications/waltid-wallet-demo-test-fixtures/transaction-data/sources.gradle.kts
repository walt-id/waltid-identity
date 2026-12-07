import org.gradle.api.file.Directory

// Bundle the same local schemas as the Swift demo. Discovery supplies names only.
val apps = extra["demoApplications"] as Directory
val profiles = apps.file("waltid-wallet-demo-shared-ios/Sources/WalletDemoSharingUI/Resources/TransactionProfiles.json")
val generate = tasks.register("generateDemoTransactionProfiles") {
    inputs.file(profiles)
    outputs.dir(layout.buildDirectory.dir("generated/demoTransactions/kotlin"))
    doLast {
        val json = inputs.files.singleFile.readText().replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\r", "\\r").replace("\n", "\\n").replace("$", "\\$")
        val output = outputs.files.singleFile.resolve("DemoTransactionProfiles.kt")
        output.parentFile.mkdirs()
        output.writeText("package id.walt.walletdemo.transactions\n\ninternal const val DEMO_TRANSACTION_PROFILES = \"$json\"\n")
    }
}
extra["demoTransactionSources"] = files(apps.dir("waltid-wallet-demo-test-fixtures/transaction-data/kotlin"), generate)
