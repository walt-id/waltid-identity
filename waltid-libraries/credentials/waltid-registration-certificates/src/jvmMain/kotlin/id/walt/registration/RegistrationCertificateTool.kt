package id.walt.registration

import id.walt.certificate.x509.PemUtil
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.crypto.keys.DirectSerializedKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import id.walt.dcql.models.DcqlQuery
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    try {
        runBlocking { runRegistrationTool(args.toList()) }
    } catch (_: Exception) {
        System.err.println("Registration command failed. Expected: generate <claims.json> <key.json> <chain.pem> <output.jwt>, or validate <certificate.jwt> <roots.pem> <registered-subject> [query.json].")
        exitProcess(1)
    }
}

/** Local-file tooling. Validation fails closed if a certificate requires a remote status check. */
internal suspend fun runRegistrationTool(args: List<String>) {
    fun read(index: Int) = Files.readString(Path.of(args[index]))
    when (args.firstOrNull()) {
        "generate" -> {
            require(args.size == 5) { "Expected claims, key, chain and output paths" }
            val claims = Json.parseToJsonElement(read(1)).jsonObject
            val key = Json.decodeFromString<DirectSerializedKey>(read(2)).key
            val chain = PemUtil.spitPemChain(read(3)).map {
                X509CertificateUtil.parseCertificatePem(it).encodedDer.toByteArray().encodeToBase64()
            }
            val jwt = RegistrationCertificate.generate(claims, key, chain)
            Files.writeString(Path.of(args[4]), jwt)
        }
        "validate" -> {
            require(args.size in 4..5) { "Expected certificate, roots and registered subject, optionally a DCQL query" }
            val registration = RegistrationCertificate.parse(read(1).trim())
            val roots = PemUtil.spitPemChain(read(2)).map(X509CertificateUtil::parseCertificatePem)
            registration.validate(InMemoryTrustStore(roots), args[3])
            if (args.size == 5) registration.requireAuthorizedRequest(Json.decodeFromString<DcqlQuery>(read(4)))
        }
        else -> error("Unknown registration command")
    }
}
