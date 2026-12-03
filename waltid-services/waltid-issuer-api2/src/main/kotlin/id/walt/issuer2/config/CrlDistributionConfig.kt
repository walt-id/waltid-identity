package id.walt.issuer2.config

data class CrlDistributionConfig(
    val points: List<CrlDistributionPoint>,
    val refreshIntervalSeconds: Long = 30,
) {
    init {
        require(refreshIntervalSeconds > 0) { "CRL refresh interval must be positive" }
        require(points.distinctBy { it.name }.size == points.size) { "CRL distribution point names must be unique" }
    }
}

data class CrlDistributionPoint(
    val name: String,
    val trustedCaCertificatePem: String,
    val sourceFile: String? = null,
    val sourceDerBase64: String? = null,
) {
    init {
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*"))) { "Invalid CRL distribution point name" }
        require(trustedCaCertificatePem.isNotBlank()) { "Empty trusted CA for $name" }
        require(sourceFile == null || sourceDerBase64 == null) { "Configure only one CRL source for $name" }
        require(sourceDerBase64 == null || sourceDerBase64.isNotBlank()) { "Empty inline CRL for $name" }
        require(sourceFile == null || sourceFile.isNotBlank()) { "Empty CRL source file for $name" }
    }
}
