// Reads backups of this app (also from the browser extension) and of Tomato Notes 1.4, and writes this app's own
package notesync.app.data

import java.io.BufferedReader
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject

private const val FORMAT = "notesync"
private const val ID_BYTES = 20
private const val TOMATO_PREFIX = "ENC3:"
private const val ITERATIONS = 310_000
private val TYPES = mapOf("TYPE_TEXT" to TEXT, "TYPE_CHECKLIST" to CHECKLIST, "TYPE_COUNTER" to COUNTER)

fun needsPassword(text: String) = text.startsWith(TOMATO_PREFIX)

// A backup is text with one line for each part, so a phone never has to hold all of it:
// 1. {"format":"notesync","version":1,"encrypted":true}
// 2. all records, as JSON   3. and on: one image each, its id (20 bytes) and then its file
// From line 2 on in base64, and encrypted with the key that notes are synced with (keys = null: not encrypted).
// Made on the main thread, written on another. Without the people: their keys open all their notes.
class Backup(notes: Notes) {
    private val files = notes.images
    private val images = notes.allImages().map { it.id }
    private val entries = notes.allEntries().filter { it.record.kind != "person" }

    fun write(out: OutputStream, keys: Keys?) {
        var line = 1
        fun add(bytes: ByteArray) {
            line++
            out.write(Base64.getEncoder().encode(keys?.encryptBytes("backup|$line", bytes) ?: bytes))
            out.write('\n'.code)
        }
        out.write("""{"format":"$FORMAT","version":1,"encrypted":${keys != null}}""".toByteArray())
        out.write('\n'.code)
        val records = entries.map { JsonObject(it.record.toJson() + it.space?.let { space -> mapOf("space" to JsonPrimitive(space)) }.orEmpty()) }
        add(JsonArray(records).toString().toByteArray())
        for (id in images) {
            files.read(id)?.let { add(id.toByteArray() + it) }
        }
    }
}

sealed interface Imported {
    // The number of notes added or changed
    data class Count(val notes: Int) : Imported
    data object NotABackup : Imported
    // Encrypted with another pairing code
    data object Locked : Imported
    // One of Tomato Notes, see openTomatoBackup
    class NeedsPassword(val text: String) : Imported
}

private fun countOf(count: Int?) = count?.let { Imported.Count(it) } ?: Imported.NotABackup

// Reads on another thread and changes the notes on the one it is called on. Throws an IOException when reading fails.
// now: for the check of the stamps, see checkRecord
suspend fun importBackup(notes: Notes, reader: BufferedReader, keys: Keys?, now: Long = System.currentTimeMillis()): Imported {
    val first = withContext(Dispatchers.IO) { reader.readLine() }.orEmpty()
    val header = (parse(first) as? JsonObject)?.takeIf { it.text("format") == FORMAT }
    if (header != null) {
        return importOwn(notes, reader, header.primitive("encrypted")?.booleanOrNull == true, keys, now)
    }
    val text = withContext(Dispatchers.IO) { first + "\n" + reader.readText() }
    return if (needsPassword(text)) Imported.NeedsPassword(text) else countOf(importTomatoBackup(notes, text))
}

private suspend fun importOwn(notes: Notes, reader: BufferedReader, isEncrypted: Boolean, keys: Keys?, now: Long): Imported {
    if (isEncrypted && keys == null) {
        return Imported.Locked
    }
    var line = 1
    // Null when it is damaged or needs another key
    fun open(text: String): ByteArray? = try {
        val bytes = Base64.getDecoder().decode(text)
        if (isEncrypted) keys!!.decryptBytes("backup|$line", bytes) else bytes
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: GeneralSecurityException) {
        null
    }

    val json = withContext(Dispatchers.IO) {
        line++
        reader.readLine()?.let(::open)?.let { parse(it.decodeToString()) }
    } ?: return if (isEncrypted) Imported.Locked else Imported.NotABackup
    val count = importRecords(notes, json, now) ?: return Imported.NotABackup
    val wanted = notes.allImages().map { it.id }.toMutableSet()
    withContext(Dispatchers.IO) {
        wanted.removeAll { notes.images.has(it) }
        while (wanted.isNotEmpty()) {
            val text = reader.readLine() ?: break
            line++
            // A damaged one is left out. The others are fine.
            val part = open(text)?.takeIf { it.size > ID_BYTES } ?: continue
            val id = part.decodeToString(0, ID_BYTES)
            if (wanted.remove(id)) {
                notes.images.save(id, part.copyOfRange(ID_BYTES, part.size))
            }
        }
    }
    notes.imagesArrived()
    return Imported.Count(count)
}

private fun importRecords(notes: Notes, json: JsonElement, now: Long): Int? {
    val records = readRecords(json, now) ?: return null
    val spaces = (json as JsonArray).map { it.jsonObject }.mapNotNull { record -> record.text("space")?.let { record.text("id")!! to it } }.toMap()
    if (!spaces.values.all(::isId)) {
        return null
    }
    val changed = notes.adopt(records, spaces)
    val ids = records.filter { it.id in changed }.mapTo(mutableSetOf()) { it.text("note").ifEmpty { it.id } }
    return notes.records("note").count { it.id in ids }
}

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

// Returns the number of notes added, or null when the text is not a backup
fun importTomatoBackup(notes: Notes, text: String): Int? {
    val data = parse(text)
    val list = (data as? JsonArray ?: (data as? JsonObject)?.get("notes") as? JsonArray)?.map { it as? JsonObject ?: return null } ?: return null
    if (list.any { it.text("title") == null || it.text("value") == null || it.text("type") !in TYPES }) {
        return null
    }
    return importTomatoNotes(notes, list)
}

// A file can come from anywhere, so the same checks as for what the server sends
private fun readRecords(json: JsonElement?, now: Long): List<Record>? = try {
    (json as? JsonArray)?.map { checkRecord(it, now) }?.takeIf { records -> records.all { isId(it.id) } }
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
