package examples

import id.walt.credentials.examples.SdJwtExamples
import id.walt.wallet2.data.HolderKeyBindingOrigin
import id.walt.wallet2.data.PublicKeyThumbprint
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

// doc-snippet:start kotlin-card-payload
import id.walt.credentials.CredentialParser
import id.walt.wallet2.data.HolderKeyBinding
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.serializedCredential
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.time.Instant

@Serializable
private data class CardPayload(
    val signed: String,
    val label: String?,
    val addedAt: Instant?,
    val metadata: JsonObject?,
    val binding: HolderKeyBinding?,
)

private fun StoredCredential.encodePayload(): ByteArray =
    Json.encodeToString(CardPayload(serializedCredential, label, addedAt, metadata, holderKeyBinding))
        .encodeToByteArray()

private suspend fun decodeCard(id: String, bytes: ByteArray): StoredCredential {
    val row = Json.decodeFromString<CardPayload>(bytes.decodeToString(throwOnInvalidSequence = true))
    val credential = CredentialParser.detectAndParse(row.signed).second
    return StoredCredential(id, credential, row.label, row.addedAt, row.metadata, row.binding)
}
// doc-snippet:end kotlin-card-payload

// Exercise the public example with synthetic data. Production apps provide encrypted storage.
class StoredCardTest {
    @Test
    fun accountScopedUpsertPreservesOrderAndSignedDataAcrossReopen() = runTest {
        val sql = checkNotNull(javaClass.getResourceAsStream("/wallet-card.sql")).bufferedReader()
            .use { it.readText() }.split(';').map(String::trim).filter(String::isNotEmpty)
        val file = Files.createTempFile("wallet-card", ".db")
        fun open() = DriverManager.getConnection("jdbc:sqlite:$file")
        val issued = SdJwtExamples.sdJwtVcSignedExample2
        val added = Instant.parse("2026-01-01T00:00:00.123Z")
        val card = StoredCredential(
            "pid", CredentialParser.detectAndParse(issued).second, "First", added,
            Json.decodeFromString<JsonObject>("""{"display":{"issuer":"Example"}}"""),
            HolderKeyBinding(keyReference = "opaque", publicKeyThumbprint = PublicKeyThumbprint(value = "example"),
                origin = HolderKeyBindingOrigin.ISSUANCE, createdAt = added),
        )
        try {
            open().use { db ->
                db.createStatement().use { it.execute(sql[0]) }
                db.prepareStatement(sql[1]).use { write ->
                    fun save(wallet: String, value: StoredCredential) {
                        write.setString(1, wallet)
                        write.setString(2, value.id)
                        write.setBytes(3, value.encodePayload())
                        write.executeUpdate()
                    }
                    save("personal", card)
                    save("work", card.copy(label = "Work"))
                    save("personal", card.copy(id = "second"))
                    save("personal", card.copy(label = "Updated"))
                    db.autoCommit = false
                    save("personal", card.copy(label = "Interrupted"))
                    db.rollback()
                }
            }
            open().use { db ->
                db.prepareStatement(sql[2]).use { read ->
                    read.setString(1, "personal")
                    read.executeQuery().use { rows ->
                        check(rows.next())
                        val stored = decodeCard(rows.getString(1), rows.getBytes(2))
                        assertEquals("pid", stored.id)
                        assertEquals("Updated", stored.label)
                        assertEquals(issued, stored.serializedCredential)
                        assertEquals(card.addedAt, stored.addedAt)
                        assertEquals(card.metadata, stored.metadata)
                        assertEquals(card.holderKeyBinding, stored.holderKeyBinding)
                        check(rows.next())
                        assertEquals("second", rows.getString(1))
                        check(!rows.next())
                    }
                }
                db.prepareStatement(sql[5]).use { delete ->
                    delete.setString(1, "personal")
                    delete.setString(2, "pid")
                    assertEquals(1, delete.executeUpdate())
                    assertEquals(0, delete.executeUpdate())
                }
                db.prepareStatement(sql[4]).use { ids ->
                    ids.setString(1, "personal")
                    ids.executeQuery().use { rows -> check(rows.next()); assertEquals("second", rows.getString(1)) }
                }
                db.prepareStatement(sql[3]).use { read ->
                    read.setString(1, "work")
                    read.setString(2, "pid")
                    read.executeQuery().use { rows ->
                        check(rows.next())
                        assertEquals("Work", decodeCard("pid", rows.getBytes(1)).label)
                    }
                }
            }
            assertFailsWith<IllegalArgumentException> { decodeCard("pid", "{".encodeToByteArray()) }
        } finally {
            Files.deleteIfExists(file)
        }
    }
}
