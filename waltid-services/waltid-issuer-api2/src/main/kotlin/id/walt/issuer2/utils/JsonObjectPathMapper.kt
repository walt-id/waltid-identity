package id.walt.issuer2.utils

import id.walt.credentials.issuance.IssuerClaimPathMapping
import kotlinx.serialization.json.JsonObject

object JsonObjectPathMapper {
    fun validateJsonObjectContainsPaths(
        jsonObject: JsonObject,
        jsonPathList: List<String>,
    ) = IssuerClaimPathMapping.validateDestination(jsonObject, jsonPathList)

    fun fromSourceToDestinationJsonPathsMap(
        source: JsonObject,
        destination: JsonObject,
        jsonPathMapConfig: Map<String, String>,
    ): JsonObject = IssuerClaimPathMapping.map(source, destination, jsonPathMapConfig)
}
