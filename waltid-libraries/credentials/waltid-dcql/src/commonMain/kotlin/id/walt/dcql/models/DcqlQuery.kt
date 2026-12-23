package id.walt.dcql.models

import id.walt.dcql.models.meta.MsoMdocMeta
import id.walt.dcql.models.meta.SdJwtVcMeta
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

/**
 * Represents the top-level DCQL query structure.
 * See: Section 6 of OpenID4VP spec
 */
@Serializable
data class DcqlQuery(
    val credentials: List<CredentialQuery>,
    @SerialName("credential_sets")
    val credentialSets: List<CredentialSetQuery>? = null,
) {

    fun precheck() {
        if (credentials.isEmpty()) {
            throw IllegalArgumentException("Requested dcql query: credentials cannot be empty")
        }

        if (credentials.any { it.id.isEmpty() }) {
            throw IllegalArgumentException("Requested dcql query: credential has empty id")
        }
        credentials.forEach { credential ->
            require(isValidIdentifier(credential.id)) {
                "Requested dcql query: credential id '${credential.id}' must consist of alphanumeric, underscore, or hyphen characters"
            }
        }
        if (credentials.map { it.id }.distinct().size != credentials.size) {
            throw IllegalArgumentException("Requested dcql query: credential IDs must be unique")
        }

        /* // See OSS #1270
        if (credentials.any { it.meta == NoMeta }) {
            throw IllegalArgumentException("Requested dcql query: credential has no meta field")
        }*/

        if (credentials.any { it.claims != null && it.claims.isEmpty() }) {
            throw IllegalArgumentException("Requested dcql query: claims was set, but has no elements")
        }

        credentials.forEach { credential ->
            val claims = credential.claims.orEmpty()
            val claimIds = claims.mapNotNull { it.id }
            claimIds.forEach { claimId ->
                require(isValidIdentifier(claimId)) {
                    "Requested dcql query: claim id '$claimId' must consist of alphanumeric, underscore, or hyphen characters"
                }
            }
            require(claimIds.distinct().size == claimIds.size) {
                "Requested dcql query: claim IDs must be unique"
            }
            if (credential.claimSets != null && credential.claimSets.isEmpty()) {
                throw IllegalArgumentException("Requested dcql query: claim_sets was set, but has no elements")
            }
            credential.claimSets?.forEach { claimSet ->
                require(claimSet.isNotEmpty()) {
                    "Requested dcql query: claim-set alternatives must not be empty"
                }
                require(claimSet.distinct().size == claimSet.size) {
                    "Requested dcql query: claim-set alternatives must not contain duplicate claim IDs"
                }
                require(claimSet.all { it in claimIds }) {
                    "Requested dcql query: claim-set references an unknown claim ID"
                }
            }
            credential.claimSets?.let { claimSets ->
                require(claimSets.map { it.toSet() }.distinct().size == claimSets.size) {
                    "Requested dcql query: claim-set alternatives must not be duplicated independent of order"
                }
            }
        }

        credentialSets?.let { sets ->
            if (sets.isEmpty()) {
                throw IllegalArgumentException("Requested dcql query: credential_sets was set, but has no elements")
            }
            val credentialIds = credentials.map { it.id }.toSet()
            sets.forEach { set ->
                require(set.options.flatten().all { it in credentialIds }) {
                    "Requested dcql query: credential set references an unknown credential ID"
                }
            }
        }

        credentials.filter { it.format == CredentialFormat.MSO_MDOC }
            .flatMap { it.claims.orEmpty() }
            .forEach { claim ->
                require(claim.path.size == 2) {
                    "mso_mdoc Claims Query path must contain exactly namespace and data element identifier"
                }
                require(claim.path.all { it is JsonPrimitive && it.isString }) {
                    "mso_mdoc Claims Query path elements must be strings"
                }
            }
    }

    companion object {
        /**
         * OpenID4VP §6.1 / §6.3: credential and claim identifiers are non-empty
         * strings of alphanumeric characters, `_`, or `-`.
         */
        val IDENTIFIER_PATTERN = Regex("^[A-Za-z0-9_-]+$")

        fun isValidIdentifier(id: String): Boolean =
            id.isNotEmpty() && IDENTIFIER_PATTERN.matches(id)
    }

    object DcqlQueryExamples {

        /** The following shows a query where an ID and an address are requested; either can come from an mDL or a photoid Credential. */
        val EXAMPLE_CREDENTIAL_SET_MDL_OR_PHOTOID = DcqlQuery(
            credentials = listOf(
                // mDL ID + Address
                CredentialQuery(
                    id = "mdl-id",
                    format = CredentialFormat.MSO_MDOC,
                    meta = MsoMdocMeta("org.iso.18013.5.1.mDL"),
                    claims = listOf(
                        ClaimsQuery(id = "given_name", pathStrings = listOf("org.iso.18013.5.1", "given_name")),
                        ClaimsQuery(id = "family_name", pathStrings = listOf("org.iso.18013.5.1", "family_name")),
                        ClaimsQuery(id = "portrait", pathStrings = listOf("org.iso.18013.5.1", "portrait"))
                    )
                ),
                CredentialQuery(
                    id = "mdl-address",
                    format = CredentialFormat.MSO_MDOC,
                    meta = MsoMdocMeta("org.iso.18013.5.1.mDL"),
                    claims = listOf(
                        ClaimsQuery(id = "resident_address", pathStrings = listOf("org.iso.18013.5.1", "resident_address")),
                        ClaimsQuery(id = "resident_country", pathStrings = listOf("org.iso.18013.5.1", "resident_country"))
                    )
                ),

                // PhotoID ID + Address
                CredentialQuery(
                    id = "photo_card-id",
                    format = CredentialFormat.MSO_MDOC,
                    meta = MsoMdocMeta("org.iso.23220.photoid.1"),
                    claims = listOf(
                        ClaimsQuery(id = "given_name", pathStrings = listOf("org.iso.23220.photoid.1", "given_name")),
                        ClaimsQuery(id = "family_name", pathStrings = listOf("org.iso.23220.photoid.1", "family_name")),
                        ClaimsQuery(id = "portrait", pathStrings = listOf("org.iso.23220.photoid.1", "portrait"))
                    )
                ),
                CredentialQuery(
                    id = "photo_card-address",
                    format = CredentialFormat.MSO_MDOC,
                    meta = MsoMdocMeta("org.iso.23220.photoid.1"),
                    claims = listOf(
                        ClaimsQuery(id = "resident_address", pathStrings = listOf("org.iso.23220.photoid.1", "resident_address")),
                        ClaimsQuery(id = "resident_country", pathStrings = listOf("org.iso.23220.photoid.1", "resident_country"))
                    )
                )
            ),
            credentialSets = listOf(
                CredentialSetQuery(
                    // Either mdl-id or photo_card id
                    options = listOf(
                        listOf("mdl-id"),
                        listOf("photo_card-id")
                    )
                ),
                CredentialSetQuery(
                    required = false,
                    // Optional: either mld-address or photo_card-address
                    options = listOf(
                        listOf("mdl-address"),
                        listOf("photo_card-address")
                    )
                )
            )
        )

        val EXAMPLE_SDJWT_PID = DcqlQuery(
            credentials = listOf(
                CredentialQuery(
                    id = "pid",
                    format = CredentialFormat.DC_SD_JWT,
                    meta = SdJwtVcMeta(listOf("https://credentials.example.com/identity_credential")),
                    claims = listOf(
                        ClaimsQuery(pathStrings = listOf("given_name")),
                        ClaimsQuery(pathStrings = listOf("family_name")),
                        ClaimsQuery(pathStrings = listOf("address", "street_address"))
                    )
                )
            )
        )

        val EXAMPLE_EUDI_PID = DcqlQuery(
            credentials = listOf(
                CredentialQuery(
                    id = "pid",
                    format = CredentialFormat.MSO_MDOC,
                    meta = MsoMdocMeta("eu.europa.ec.eudi.pid.1"),
                    claims = listOf(
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "family_name")),
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "given_name")),
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "birth_date")),
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "age_birth_year")),
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "age_over_18")),
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "age_over_21")),
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "family_name_birth")),
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "given_name_birth")),
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "birth_place")),
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "birth_country")),
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "issuance_date")),
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "expiry_date")),
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "issuing_authority")),
                        ClaimsQuery(pathStrings = listOf("eu.europa.ec.eudi.pid.1", "issuing_country")),
                    )
                )
            )
        )

        /**
         * Requests the same PID attributes from either an SD-JWT VC PID or an ISO mdoc PID.
         * Both options request an issuer-provided `age_over_18` claim. The SD-JWT option
         * accepts the PID birth-date claim from either the current or the earlier schema.
         */
        val EXAMPLE_SDJWT_OR_ISO_PID = DcqlQuery(
            credentials = listOf(
                CredentialQuery(
                    id = "sdjwt_pid",
                    format = CredentialFormat.DC_SD_JWT,
                    meta = SdJwtVcMeta(
                        vctValues = listOf(
                            "eu.europa.ec.eudi.pid.1",
                            "urn:eudi:pid:1",
                        )
                    ),
                    claims = listOf(
                        ClaimsQuery(id = "family_name", pathStrings = listOf("family_name")),
                        ClaimsQuery(id = "given_name", pathStrings = listOf("given_name")),
                        ClaimsQuery(id = "birthdate", pathStrings = listOf("birthdate")),
                        ClaimsQuery(id = "birth_date", pathStrings = listOf("birth_date")),
                        ClaimsQuery(id = "age_over_18", pathStrings = listOf("age_over_18")),
                        ClaimsQuery(id = "issuing_country", pathStrings = listOf("issuing_country")),
                    ),
                    claimSets = listOf(
                        listOf("family_name", "given_name", "birthdate", "age_over_18", "issuing_country"),
                        listOf("family_name", "given_name", "birth_date", "age_over_18", "issuing_country"),
                    )
                ),
                CredentialQuery(
                    id = "iso_pid",
                    format = CredentialFormat.MSO_MDOC,
                    meta = MsoMdocMeta("eu.europa.ec.eudi.pid.1"),
                    claims = listOf(
                        ClaimsQuery(id = "family_name", pathStrings = listOf("eu.europa.ec.eudi.pid.1", "family_name")),
                        ClaimsQuery(id = "given_name", pathStrings = listOf("eu.europa.ec.eudi.pid.1", "given_name")),
                        ClaimsQuery(id = "birth_date", pathStrings = listOf("eu.europa.ec.eudi.pid.1", "birth_date")),
                        ClaimsQuery(id = "age_over_18", pathStrings = listOf("eu.europa.ec.eudi.pid.1", "age_over_18")),
                        ClaimsQuery(id = "issuing_country", pathStrings = listOf("eu.europa.ec.eudi.pid.1", "issuing_country")),
                    )
                ),
            ),
            credentialSets = listOf(
                CredentialSetQuery(
                    options = listOf(
                        listOf("sdjwt_pid"),
                        listOf("iso_pid"),
                    )
                )
            )
        )
    }

}
