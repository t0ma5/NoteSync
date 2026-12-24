// Reads backups of this app (also from the browser extension) and of Tomato Notes 1.4, and writes this app's own
package tomato.notes.sync.data

import java.security.GeneralSecurityException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject

private const val FORMAT = "tomato-notes-sync"
private const val TOMATO_PREFIX = "ENC3:"
private const val ITERATIONS = 310_000
private val TYPES = mapOf("TYPE_TEXT" to TEXT, "TYPE_CHECKLIST" to CHECKLIST, "TYPE_COUNTER" to COUNTER)
private val ID = Regex("[0-9a-z]{20}")
private val STAMP = Regex("[0-9a-z]{21}")

fun needsPassword(text: String) = text.startsWith(TOMATO_PREFIX)

// Without the people: their keys open all their notes, and a backup is a readable file
fun makeBackup(notes: Notes): String = JsonObject(
    mapOf("format" to JsonPrimitive(FORMAT), "version" to JsonPrimitive(1), "records" to JsonArray(notes.allEntries().filter { it.record.kind != "person" }.map { JsonObject(it.record.toJson() + it.space?.let { space -> mapOf("space" to JsonPrimitive(space)) }.orEmpty()) }))
).toString()

// Tomato Notes: salt (16) | iv (12) | AES-256-GCM, key from PBKDF2-HMAC-SHA256. Slow on purpose. Null for a wrong password.
fun openTomatoBackup(text: String, password: String): String? = try {
    val all = Base64.getMimeDecoder().decode(text.removePrefix(TOMATO_PREFIX).trim())
    val spec = PBEKeySpec(password.toCharArray(), all.copyOfRange(0, 16), ITERATIONS, 256)
    val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, all, 16, 12))
    String(cipher.doFinal(all, 28, all.size - 28))
} catch (_: GeneralSecurityException) {
    null
} catch (_: IllegalArgumentException) {
    null
} catch (_: IndexOutOfBoundsException) {
    null
}

private fun parse(text: String): JsonElement? = try {
    Json.parseToJsonElement(text)
} catch (_: IllegalArgumentException) {
    null
}

private fun JsonObject.primitive(name: String) = this[name] as? JsonPrimitive
private fun JsonObject.text(name: String) = primitive(name)?.takeIf { it.isString }?.content
private fun JsonObject.number(name: String) = primitive(name)?.doubleOrNull ?: 0.0

// Returns the number of notes added or changed, or null when the text is not a backup
fun importBackup(notes: Notes, text: String): Int? {
    val data = parse(text)
    if (data is JsonObject && data.text("format") == FORMAT) {
        val records = readRecords(data["records"]) ?: return null
        val spaces = (data["records"] as JsonArray).map { it.jsonObject }.mapNotNull { json -> json.text("space")?.let { json.text("id")!! to it } }.toMap()
        if (!spaces.values.all(ID::matches)) {
            return null
        }
        val changed = notes.adopt(records, spaces)
        val ids = records.filter { it.id in changed }.mapTo(mutableSetOf()) { if (it.kind == "item") it.text("note") else it.id }
        return notes.records("note").count { it.id in ids }
    }
    val list = (data as? JsonArray ?: (data as? JsonObject)?.get("notes") as? JsonArray)?.map { it as? JsonObject ?: return null } ?: return null
    if (list.any { it.text("title") == null || it.text("value") == null || it.text("type") !in TYPES }) {
        return null
    }
    return importTomatoNotes(notes, list)
}

private fun readRecords(json: JsonElement?): List<Record>? = try {
    (json as? JsonArray)?.map(Record::fromJson)
        ?.takeIf { records -> records.all { record -> ID.matches(record.id) && record.f.values.all { STAMP.matches(it.stamp) } } }
} catch (_: IllegalArgumentException) {
    null
} catch (_: NoSuchElementException) {
    null
} catch (_: IndexOutOfBoundsException) {
    null
}

// What makes two notes the same note, so importing a backup twice adds nothing
private data class Signature(val type: String, val title: String, val body: String, val rows: List<String>)

private fun importTomatoNotes(notes: Notes, list: List<JsonObject>): Int {
    val known = notes.records("note").mapTo(mutableSetOf()) { note ->
        Signature(note.text("type"), note.text("title"), note.text("body"), notes.rows(note.id).map { it.text("text") }.sorted())
    }
    // Imported notes go below the ones already here
    var order = notes.records("note").maxOfOrNull { it.text("order") }.orEmpty()
    val now = System.currentTimeMillis()
    val clock = notes.clock
    val records = mutableListOf<Record>()
    var count = 0
    for (note in list.sortedBy { it.number("sortOrder") }) {
        val title = note.text("title").orEmpty()
        val value = note.text("value").orEmpty()
        val oldType = TYPES.getValue(note.text("type")!!)
        val rows = if (oldType == TEXT) null else readRows(value)
        // A checklist that can't be read keeps its raw text
        val type = if (rows == null) TEXT else oldType
        val body = if (type == TEXT) value else ""
        if (!known.add(Signature(type, title, body, rows.orEmpty().map { it.text("title").orEmpty() }.sorted()))) {
            continue
        }
        order = orderBetween(order, null)
        val created = Record(newId(), "note").with(
            mapOf(
                "type" to type, "title" to title, "pinned" to (note.number("pinned") != 0.0 || note.primitive("pinned")?.booleanOrNull == true),
                "tags" to note.text("tags").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
                "readOnly" to (note.primitive("isReadOnly")?.booleanOrNull == true), "order" to order, "created" to now, "trashed" to 0,
            ) + if (type == TEXT) mapOf("body" to body) else emptyMap(),
            clock,
        )
        records += created
        var rowOrder = ""
        rows.orEmpty().forEach { row ->
            rowOrder = orderBetween(rowOrder, null)
            val state = if (type == COUNTER) "count" to row.number("count").toLong() else "done" to (row.primitive("isDone")?.booleanOrNull == true)
            val time = row.number("dateCreated").toLong().takeIf { it > 0 } ?: now
            records += Record(newId(), "item")
                .with(mapOf("note" to created.id, "text" to row.text("title").orEmpty(), state, "order" to rowOrder, "created" to time), clock)
        }
        count++
    }
    notes.adopt(records)
    return count
}

private fun readRows(value: String): List<JsonObject>? =
    (parse(value.ifEmpty { "[]" }) as? JsonArray)?.mapNotNull { row -> (row as? JsonObject)?.takeIf { it.text("title") != null } }
