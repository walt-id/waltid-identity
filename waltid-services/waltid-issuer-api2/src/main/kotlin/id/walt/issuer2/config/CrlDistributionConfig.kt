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
    val trustedCaCertificateFile: String,
    /** Required on memory replicas. In Redis modes, the instance with the file publishes for this point. */
    val sourceFile: String? = null,
) {
    init {
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*"))) { "Invalid CRL distribution point name" }
        require(trustedCaCertificateFile.isNotBlank()) { "A trusted CA certificate file is required for $name" }
        require(sourceFile == null || sourceFile.isNotBlank()) { "Empty CRL source file for $name" }
    }
}
