package id.walt.registration

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateTrustStore
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.certificate.x509.validation.X509CertificateChain
import id.walt.certificate.x509.validation.X509CertificateChainValidator
import id.walt.certificate.x509.validation.validator.X509CertificateSigningKeyUsageValidator
import id.walt.certificate.x509.validation.validator.X509CertificateValidityValidator
import id.walt.crypto.keys.Key
import id.walt.crypto.utils.Base64Utils.decodeFromBase64
import id.walt.crypto2.keys.Key as Crypto2Key
import id.walt.crypto2.jose.preferredJwsAlgorithm
import id.walt.crypto2.jose.CompactJws
import id.walt.dcql.models.DcqlQuery
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * A signed rc-wrp+jwt. Parsing establishes structure only; use [validate] before trusting permissions.
 * Fields not interpreted here are preserved so registry identity, purpose and status are not lost.
 * ETSI TS 119 475 V1.2.1, clauses 5.2.2 and 5.2.4.
 */
class RegistrationCertificate private constructor(
    val jwt: String,
    val claims: JsonObject,
    val certificateChain: List<X509Certificate>,
) {
    val subject: String get() = requireNotNull(claims.string("sub"))
    val credentials: List<RegistrationCredential> get() = (claims["credentials"] as? JsonArray).orEmpty().map {
        RegistrationCredential.fromJson(it.jsonObject)
    }

    fun requireAuthorizedRequest(query: DcqlQuery) {
        require(JsonPrimitive(SERVICE_PROVIDER) in (claims["entitlements"] as JsonArray)) {
            "Registration certificate does not grant the service provider entitlement"
        }
        credentials.requireCovers(query)
    }

    /** Signature validation alone does not establish registrar trust or check revocation. */
    suspend fun verifySignature() {
        requireSigningKeyUsage(certificateChain)
        val key = certificateChain.first().restoreSubjectPublicKey(X509CertificateUtil.services.cryptoRuntime)
        CompactJws.verify(jwt, key, CompactJws.decodeUnverified(jwt).algorithm)
    }

    /**
     * The caller supplies wallet-controlled registrar trust and the authenticated relying-party identity.
     * A status reference requires a status checker: it must authenticate the list and reject non-zero status.
     */
    suspend fun validate(
        trustStore: X509CertificateTrustStore,
        expectedSubject: String,
        now: Instant = Clock.System.now(),
        checkStatus: (suspend (RegistrationCertificate) -> Unit)? = null,
    ) {
        validateWithSignerTrust(expectedSubject, now, checkStatus) { chain ->
            val certificateUtil = X509CertificateUtil {
                addValidators(X509CertificateValidityValidator(clock = object : Clock {
                    override fun now(): Instant = now
                }))
            }
            require(certificateUtil.validateCertificateChain(chain, trustStore).valid) {
                "Registration certificate signer does not reach a trusted registrar"
            }
        }
    }

    /** The caller must authenticate the complete signer chain against its own registrar authority. */
    suspend fun validateWithSignerTrust(
        expectedSubject: String,
        now: Instant = Clock.System.now(),
        checkStatus: (suspend (RegistrationCertificate) -> Unit)? = null,
        authorizeSigner: suspend (List<X509Certificate>) -> Unit,
    ) {
        require(subject == expectedSubject) { "Registration certificate subject does not match the authenticated relying party" }
        verifySignature()
        authorizeSigner(certificateChain)
        require(certificateChain.all { now >= it.data.validity.notBefore && now < it.data.validity.notAfter }) {
            "Registration certificate signing chain is outside its validity interval"
        }
        val issuedAt = claims.timestamp("iat")
        require(issuedAt <= now) { "Registration certificate was issued in the future" }
        claims["exp"]?.let {
            val expiresAt = claims.timestamp("exp")
            require(now < expiresAt) {
                "Registration certificate is expired or has an invalid validity interval"
            }
        }
        claims["nbf"]?.let { require(claims.timestamp("nbf") <= now) { "Registration certificate is not yet valid" } }
        if ("status" in claims) requireNotNull(checkStatus) {
            "A registration certificate status checker is required"
        }(this)
    }

    companion object {
        const val TYPE = "rc-wrp+jwt"
        const val SERVICE_PROVIDER = "https://uri.etsi.org/19475/Entitlement/Service_Provider"
        // ETSI TS 119 475 V1.2.1, GEN-5.2.4-03 and Annex A.2.
        private val recognizedEntitlements = setOf(
            "Service_Provider", "QEAA_Provider", "Non_Q_EAA_Provider", "PUB_EAA_Provider", "PID_Provider",
            "QCert_for_ESeal_Provider", "QCert_for_ESig_Provider", "rQSealCDs_Provider", "rQSigCDs_Provider",
            "ESig_ESeal_Creation_Provider",
        ).mapTo(mutableSetOf()) { "https://uri.etsi.org/19475/Entitlement/$it" }


        fun parse(jwt: String): RegistrationCertificate {
            val decoded = CompactJws.decodeUnverified(jwt)
            require(decoded.protectedHeader.string("typ") == TYPE) { "Expected rc-wrp+jwt" }
            val chain = requireNotNull(decoded.protectedHeader["x5c"] as? JsonArray) { "Registration certificate requires x5c" }
            require(chain.isNotEmpty()) { "Registration certificate requires a non-empty x5c chain" }
            val certificates = parseCertificateChain(chain)
            val claims = Json.parseToJsonElement(decoded.payload.decodeToString(throwOnInvalidSequence = true)).jsonObject
            validateClaims(claims)
            return RegistrationCertificate(jwt, claims, certificates)
        }

        /** Generates a compact registration JWT from registry values, using a registrar-owned signing key. */
        suspend fun generate(claims: JsonObject, signingKey: Key, x5c: List<String>): String =
            generateSigned(claims, x5c) { headers -> signingKey.signJws(claims.toString().encodeToByteArray(), headers) }

        /** Supports software and managed crypto2 signers without requiring an application keychain. */
        suspend fun generate(claims: JsonObject, signingKey: Crypto2Key, x5c: List<String>): String =
            generateSigned(claims, x5c) { headers ->
                CompactJws.sign(claims.toString().encodeToByteArray(), signingKey, signingKey.preferredJwsAlgorithm(), headers)
            }

        private suspend fun generateSigned(claims: JsonObject, x5c: List<String>, sign: suspend (JsonObject) -> String): String {
            validateClaims(claims)
            require(x5c.isNotEmpty()) { "Registrar certificate chain is required" }
            requireSigningKeyUsage(parseCertificateChain(JsonArray(x5c.map(::JsonPrimitive))))
            val jwt = sign(buildJsonObject {
                put("typ", TYPE)
                put("x5c", JsonArray(x5c.map(::JsonPrimitive)))
            })
            parse(jwt).verifySignature() // Refuse a signing key that does not match the supplied leaf.
            return jwt
        }

        private fun parseCertificateChain(chain: JsonArray): List<X509Certificate> = chain.map { value ->
            val encoded = requireNotNull((value as? JsonPrimitive)?.takeIf { it.isString }?.content) { "Invalid x5c certificate" }
            X509CertificateUtil.parseCertificateDerEncoded(ByteString(encoded.decodeFromBase64()))
        }.also {
            require(X509CertificateChain.of(it).isProvidedLeafFirst) {
                "Registration x5c must be ordered leaf first without duplicate certificates"
            }
        }

        private suspend fun requireSigningKeyUsage(chain: List<X509Certificate>) {
            val result = X509CertificateChainValidator(
                listOf(X509CertificateSigningKeyUsageValidator()), InMemoryTrustStore(),
            ).validate(X509CertificateUtil.services.cryptoRuntime, chain)
            require(result.valid) { "Registration certificate key usage does not permit signing" }
        }

        private fun validateClaims(claims: JsonObject) {
            val issuedAt = claims.timestamp("iat")
            claims["exp"]?.let {
                val expiresAt = claims.timestamp("exp")
                require(expiresAt > issuedAt && expiresAt <= issuedAt.plus(1, DateTimeUnit.YEAR, TimeZone.UTC)) {
                    "Registration certificate expiration must follow issuance by at most twelve months"
                }
            }
            require(!claims.string("sub").isNullOrBlank()) { "Registration certificate requires a registered sub" }
            val entitlements = claims["entitlements"] as? JsonArray
            require(!entitlements.isNullOrEmpty() && entitlements.all { it is JsonPrimitive && it.isString && it.content.isNotBlank() }) {
                "Registration certificate requires non-empty entitlements"
            }
            require(entitlements.any { (it as JsonPrimitive).content in recognizedEntitlements }) {
                "Registration certificate requires a recognized Annex A.2 entitlement"
            }
            claims["credentials"]?.let { value ->
                require(value is JsonArray) { "Registered credentials must be an array" }
                value.forEach { RegistrationCredential.fromJson(it.jsonObject) }
            }
        }
    }
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.timestamp(key: String): Instant {
    val value = get(key) as? JsonPrimitive
    val seconds = value?.takeUnless { it.isString }?.content?.toLongOrNull()
    require(seconds != null && seconds >= 0) { "Registration certificate requires an integer $key" }
    return Instant.fromEpochSeconds(seconds)
}
