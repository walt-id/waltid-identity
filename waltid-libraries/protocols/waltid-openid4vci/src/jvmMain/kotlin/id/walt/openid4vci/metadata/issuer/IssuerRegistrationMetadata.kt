package id.walt.openid4vci.metadata.issuer

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jwt.SignedJWT
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.text.ParseException

/** Builds the ETSI TS 119 472-3 §4.2.3 extension for publication. The wallet verifies registrar trust. */
fun issuerRegistrationMetadata(certificate: String): JsonObject {
    val message = "issuerRegistrationCertificate must be a compact signed rc-wrp+jwt registration certificate"
    val jwt = try {
        SignedJWT.parse(certificate).also { Json.decodeFromString<JsonObject>(it.payload.toString()) }
    } catch (_: ParseException) {
        throw IllegalArgumentException(message)
    } catch (_: SerializationException) {
        throw IllegalArgumentException(message)
    }
    require(
        jwt.header.type?.type == "rc-wrp+jwt" &&
            jwt.header.algorithm in JWSAlgorithm.Family.SIGNATURE &&
            jwt.header.isBase64URLEncodePayload &&
            jwt.parsedParts.all { it.toString().isNotEmpty() && Base64URL.encode(it.decode()) == it } &&
            jwt.serialize() == certificate
    ) { message }
    return buildJsonObject {
        putJsonArray("issuer_info") {
            addJsonObject {
                put("format", "registration_cert")
                put("data", certificate)
            }
        }
    }
}
