package id.walt.mdoc.issuance

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** The origin of an mDL birth year retained from offer creation through signing. */
@Serializable
sealed interface MdlBirthYear {
    @Serializable
    @SerialName("id.walt.credentials.issuance.MdlBirthYear.Inherited")
    data object Inherited : MdlBirthYear

    @Serializable
    @SerialName("id.walt.credentials.issuance.MdlBirthYear.Explicit")
    data class Explicit(val value: JsonElement) : MdlBirthYear
}
