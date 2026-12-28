package id.walt.wallet2.mobile.migration

import id.walt.credentials.CredentialParser
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.formats.SdJwtCredential
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.issuance.CredentialReceiptAuthority
import id.walt.wallet2.issuance.CredentialReceiptTrust
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import org.kotlincrypto.hash.sha2.SHA256

internal val migrationJson = Json { ignoreUnknownKeys = true }

internal fun migrationDigest(value: String): String = SHA256().digest(value.encodeToByteArray()).toHexString()

internal fun StoredCredential.originalValue(): String? = when (val parsed = credential) {
    is SdJwtCredential -> parsed.signedWithDisclosures ?: parsed.signed
    is MdocsCredential -> parsed.signed
    else -> null
}

/** A verified issuer can assign a stable credential ID even when the disclosure set differs. */
internal fun StoredCredential.migrationIdentity(): String? {
    val sd = credential as? SdJwtCredential ?: return null
    val signed = sd.originalCredentialData ?: sd.credentialData
    val identity = listOf("iss", "vct", "jti").map { field ->
        (signed[field] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.content ?: return null
    }
    return migrationDigest(JsonArray(identity.map(::JsonPrimitive)).toString())
}

private fun StoredCredential.credentialType(): String? = when (val parsed = credential) {
    is SdJwtCredential -> (parsed.credentialData["vct"] as? JsonPrimitive)?.contentOrNull
    is MdocsCredential -> parsed.docType
    else -> null
}

internal fun MigrationCredentialProfile.valueItem(record: StoredCredential, id: String): MigrationItem {
    val sd = record.credential as SdJwtCredential
    val claims = sd.originalCredentialData ?: sd.credentialData
    fun time(key: String) = (claims[key] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }?.toLong()
    return MigrationItem(id, credentialType, issuerName, MigrationAction.RestoreFromFile,
        validFrom = time("nbf") ?: time("iat"), validUntil = time("exp"), credentialName = credentialName)
}

internal class MigrationInventory(
    profiles: List<MigrationCredentialProfile>,
    private val receiptTrust: CredentialReceiptTrust? = null,
) {
    internal class Entry(val item: MigrationItem, val reference: CredentialInfo?, val value: PortableCredential? = null)
    internal class Verified(val profile: MigrationCredentialProfile, val stored: StoredCredential)
    private val authorities = profiles.groupBy {
        Triple(it.authority.credentialIssuer, it.credentialType, it.authority::class)
    }.values.associate { group ->
        val profile = group.first()
        require(group.all {
            it.descriptor() == profile.descriptor() && it.permitsValueTransfer == profile.permitsValueTransfer &&
                it.credentialName == profile.credentialName
        }) { "Overlapping issuer keys must share the same migration descriptor, credential name and transfer policy" }
        profile to CredentialReceiptTrust(group.map { it.authority })
    }

    suspend fun describe(record: StoredCredential): Entry {
        val verified = authenticate(record)
        val type = record.credentialType() ?: record.credential.format
        val profile = verified?.profile ?: authorities.keys.singleOrNull { candidate ->
            candidate.credentialType == type && authorities.getValue(candidate).authenticatesOrigin(candidate.authority.credentialIssuer, record)
        }
        if (profile == null) return Entry(MigrationItem(record.id, type, record.credential.issuer, MigrationAction.Unavailable), null)
        val reference = profile.descriptor()
        val value = record.originalValue()?.takeIf { verified != null && transferable(record, profile) }?.let { PortableCredential(record.credential.format, it) }
        val item = if (value != null) profile.valueItem(record, record.id)
            else MigrationItem(record.id, type, profile.issuerName, MigrationAction.RequestFromIssuer, credentialName = profile.credentialName)
        return Entry(item, reference, value)
    }

    suspend fun prepare(value: PortableCredential): Verified? {
        if (value.format != "dc+sd-jwt") return null
        val parsed = try { CredentialParser.detectAndParse(value.credential).second }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { return null }
        if (parsed.format != value.format) return null
        val stored = StoredCredential("migration-" + migrationDigest(value.credential), parsed)
        val verified = authenticate(stored) ?: return null
        if (stored.originalValue() != value.credential || !transferable(stored, verified.profile)) return null
        if (receiptTrust?.permitsRegistration(verified.stored) == false) return null
        val name = verified.profile.credentialName ?: return verified
        val metadata = buildJsonObject {
            putJsonArray("credentialDisplay") { addJsonObject { put("name", name) } }
            putJsonArray("issuerDisplay") { addJsonObject { put("name", verified.profile.issuerName) } }
        }
        return Verified(verified.profile, verified.stored.copy(metadata = metadata))
    }

    suspend fun authenticatesIssuedCredential(record: StoredCredential, reference: CredentialInfo): Boolean {
        val expected = issuerFor(reference) ?: return false
        return authenticate(record)?.profile == expected
    }

    private suspend fun authenticate(stored: StoredCredential): Verified? {
        val type = stored.credentialType() ?: return null
        val verified = authorities.mapNotNull { (profile, trust) ->
            if (profile.credentialType != type) return@mapNotNull null
            try { Verified(profile, trust.authenticateForStorage(profile.authority.credentialIssuer, stored)) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: id.walt.wallet2.trust.IssuerNotTrustedException) { null }
        }
        return verified.singleOrNull()
    }

    private fun transferable(record: StoredCredential, profile: MigrationCredentialProfile): Boolean {
        // All mdocs accepted by the current receipt verifier have an MSO device key.
        val sd = record.credential as? SdJwtCredential ?: return false
        return profile.permitsValueTransfer && profile.issuerType != MigrationIssuerType.PIDProvider &&
            record.holderKeyBinding == null && "cnf" !in sd.credentialData &&
            sd.originalCredentialData?.containsKey("cnf") != true
    }

    fun issuerFor(ref: CredentialInfo): MigrationCredentialProfile? = authorities.keys.singleOrNull { profile ->
        val expected = profile.descriptor()
        val identifiers = when (val id = ref.issuerIdentifier) { is JsonArray -> id.toList(); else -> listOf(id) }
        expected.credentialIdentifier == ref.credentialIdentifier && expected.format == ref.format &&
            expected.issuerIdentifier in identifiers && expected.issuerType == ref.issuerType && expected.supplyPointURL == ref.supplyPointURL
    }

    private fun MigrationCredentialProfile.descriptor(): CredentialInfo = CredentialInfo(
        credentialType, if (authority is CredentialReceiptAuthority.Mdoc) "mso_mdoc" else "dc+sd-jwt", JsonPrimitive(issuerName),
        buildJsonObject { put("type", identifierScheme); put("identifier", identifier) }, issuerType.name, supplyPointURL)
}
