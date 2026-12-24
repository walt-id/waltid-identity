package id.walt.openid4vci.metadata.issuer

import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.metadata.issuer.signing.CertificateMetadataSigner
import id.walt.openid4vci.metadata.issuer.signing.MetadataJwtSigner
import id.walt.registration.RegistrationCertificate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import javax.naming.ldap.LdapName
import javax.security.auth.x500.X500Principal

/** Checks publication inputs. Wallets independently establish trust in the registrar and check status. */
class IssuerRegistration private constructor(private val claims: JsonObject, certificate: String) {
    val metadata: JsonObject = buildJsonObject {
        putJsonArray("issuer_info") {
            addJsonObject {
                put("format", "registration_cert")
                put("data", certificate)
            }
        }
    }

    companion object {
        fun parse(certificate: String): IssuerRegistration {
            val claims = verifiedClaims(certificate)
            return IssuerRegistration(claims, certificate)
        }

        private fun verifiedClaims(certificate: String): JsonObject = try {
            val registration = RegistrationCertificate.parse(certificate)
            // Preserve the synchronous JVM configuration API; shared cryptography also serves mobile callers.
            runBlocking { registration.verifySignature() }
            registration.claims
        } catch (_: Exception) {
            // Parser and JOSE exceptions can contain the supplied certificate.
            throw IllegalArgumentException("issuerRegistrationCertificate requires a compact rc-wrp+jwt signed by its x5c leaf")
        }
    }

    fun warnings(signer: MetadataJwtSigner?, configurations: Map<String, CredentialConfiguration>): List<String> = buildList {
        val leaf = (signer as? CertificateMetadataSigner)?.leafCertificate
        if (leaf == null) {
            add("The metadata signer has no access certificate chain (x5c)")
        } else {
            addAll(identityWarnings(X500Principal(leaf.data.subjectDnRaw.toByteArray())))
        }
        val attestations = (claims["provides_attestations"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        for ((id, configuration) in configurations) {
            if (attestations.none { it.covers(configuration) }) {
                add("Registration provides_attestations does not declare coverage for credential configuration $id")
            }
        }
    }

    private fun identityWarnings(principal: X500Principal): List<String> = buildList {
        // ETSI TS 119 475 tables 1 and 3 map registered identities to access certificate subject attributes.
        val names = mapOf("2.5.4.97" to "organizationIdentifier", "2.5.4.5" to "serialNumber")
        val subject = LdapName(principal.getName(X500Principal.RFC2253, names))
        fun attribute(name: String) = subject.rdns.firstNotNullOfOrNull { it.toAttributes().get(name)?.get() as? String }
        val identifier = attribute("organizationIdentifier") ?: attribute("serialNumber")
        if (identifier != claims.string("sub")) add("Registration sub does not match the access certificate provider identifier")
        val name = claims.string("name") ?: claims.string("sub_ln")
        if (name == null || name != attribute("cn")) add("Cannot match the registered service name to the access certificate common name")
        if (claims.string("country")?.let { it != attribute("c") } == true) {
            add("Registration country does not match the access certificate country")
        }
    }
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.covers(configuration: CredentialConfiguration): Boolean {
    if (string("format") != configuration.format.value) return false
    val meta = get("meta") as? JsonObject ?: return false
    return when (configuration.format) {
        CredentialFormat.MSO_MDOC -> configuration.doctype != null && meta.string("doctype_value") == configuration.doctype
        CredentialFormat.SD_JWT_VC -> JsonPrimitive(configuration.vct) in (meta["vct_values"] as? JsonArray).orEmpty()
        else -> false
    }
}
