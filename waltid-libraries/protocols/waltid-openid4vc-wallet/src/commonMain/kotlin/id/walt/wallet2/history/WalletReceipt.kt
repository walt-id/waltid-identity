package id.walt.wallet2.history

import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.jose.exportPublicJwk
import id.walt.crypto2.keys.Key
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** A machine-readable, single-entry report and the public material needed to identify the signing key. */
@Serializable
data class WalletReceipt(val jws: String, val verificationKey: JsonObject, val reportId: String? = null)

/** Human-readable rows and the exact UTF-8 payload of a locally prepared receipt. */
@Serializable
data class WalletReceiptReview(val rows: List<HistoryDetailRow>, val signedJson: String)

/** Reads the bytes the wallet is about to share. Recipients authenticate them with [WalletReceiptSigner.verify]. */
fun WalletReceipt.review(): WalletReceiptReview {
    val signedJson = CompactJws.decodeUnverified(jws).payload.decodeToString()
    val payload = Json.parseToJsonElement(signedJson).jsonObject
    fun field(name: String) = payload.getValue(name).jsonPrimitive.content
    require(field("version") == "1")
    val entry = HistoryEntry(
        id = field("transactionIdentifier"), time = field("time"), type = field("transactionType"),
        result = field("transactionResult"), provenance = HistoryProvenance.valueOf(field("provenance")),
        facts = payload["evidence"]?.let { Json.decodeFromJsonElement<HistoryFacts>(it) },
        recordedDetails = payload["sourceRecord"]?.let { Json.decodeFromJsonElement<List<HistoryDetailRow>>(it) }.orEmpty(),
    )
    return WalletReceiptReview(entry.details().rows, signedJson)
}

object WalletReceiptSigner {
    const val MEDIA_TYPE = "wallet-transaction-receipt+jwt"

    /** Enroll this public material through an independently authenticated wallet channel. */
    suspend fun publicVerificationKey(key: Key): JsonObject =
        JsonObject(Jwk.parse(key.exportPublicJwk()).filterKeys { it in setOf("kty", "crv", "x", "y") })

    suspend fun sign(entry: HistoryEntry, key: Key): WalletReceipt {
        require(entry.reportable && entry.provenance != HistoryProvenance.Legacy) { "No authenticated reportable entry" }
        val publicKey = key.exportPublicJwk()
        val kid = Jwk.sha256Thumbprint(publicKey)
        val payload = buildJsonObject {
            put("version", 1)
            put("transactionIdentifier", entry.id)
            put("time", requireNotNull(entry.time))
            put("transactionType", entry.type)
            put("transactionResult", entry.result)
            put("provenance", entry.provenance.name)
            entry.facts?.let { put("evidence", Json.encodeToJsonElement(HistoryFacts.serializer(), it.copy(approvedPayment = emptyMap()))) }
            if (entry.provenance == HistoryProvenance.Imported && entry.facts == null) {
                val categories = entry.recordedDetails.filter { it.label in setOf("Requested", "Shared", "Received", "Recorded party name") }
                if (categories.isNotEmpty()) put("sourceRecord", Json.encodeToJsonElement(categories))
            }
        }
        val compact = CompactJws.sign(payload.toString().encodeToByteArray(), key, JwsAlgorithm.ES256, buildJsonObject {
            put("typ", MEDIA_TYPE)
            put("kid", kid)
        })
        return WalletReceipt(compact, publicVerificationKey(key))
    }

    /** The recipient supplies a key trusted for the wallet-receipt purpose independently of the envelope. */
    suspend fun verify(jws: String, trustedKey: Key): JsonObject {
        val verified = CompactJws.verify(jws, trustedKey, JwsAlgorithm.ES256)
        val header = CompactJws.decodeUnverified(jws).protectedHeader
        require(header["typ"] == JsonPrimitive(MEDIA_TYPE) &&
            header["kid"] == JsonPrimitive(Jwk.sha256Thumbprint(trustedKey.exportPublicJwk())))
        return Json.parseToJsonElement(verified.payload.decodeToString()).jsonObject.also {
            require(it["version"] == JsonPrimitive(1))
        }
    }
}
