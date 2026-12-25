// Markdown files as notes: those of the export, single or as the whole zip, and those of other apps. The same rules as in
// extension/src/import.js.
package notesync.app.data

import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

private val COUNT = Regex("""[-*+]\s+(.*):\s+(-?\d{1,15})""")
private val IMAGE = Regex("""!\[[^\]]*\]\((?:<([^<>]+)>|([^()\s]+))\)""")
private val FIELD = Regex("""([\w-]+):(?:\s+(.*))?""")
private val FIELD_ITEM = Regex("""\s*-\s+(.*)""")
private val HEADING = Regex("""#\s+(.*)""")
private val MARKDOWN = Regex("""\.(?:md|markdown)$""", RegexOption.IGNORE_CASE)
private val NOTES_FILE = Regex("""\.(?:md|markdown|zip)$""", RegexOption.IGNORE_CASE)
private val NUMBERED = Regex(""" \d+$""")
private val UNTITLED = Regex("""Untitled(?: \d+)?""")

// All the texts of one zip: more may not fit into memory
private const val LARGEST_TEXTS = 50_000_000

fun isMarkdown(name: String) = NOTES_FILE.containsMatchIn(name)

// A note from a file. images: their paths.
data class Page(val content: Content, val type: String, val tags: List<String>, val images: List<String>)

private class FieldValue(val value: String) {
    val list = mutableListOf<String>()
}

private fun unquoted(text: String) =
    if (text.length > 1 && text.first() in "\"'" && text.last() == text.first()) text.substring(1, text.length - 1) else text

private fun readTags(field: FieldValue): List<String> {
    val quoted = if (!field.value.startsWith("[")) null else try {
        (Json.parseToJsonElement(field.value) as? JsonArray)?.map { (it as JsonPrimitive).content }
    } catch (_: IllegalArgumentException) {
        // Without quotes, as most apps write it
        null
    } catch (_: ClassCastException) {
        null
    }
    val tags = quoted ?: (field.value.removePrefix("[").removeSuffix("]").split(',') + field.list)
    return tags.map { unquoted(it.trim()).trim().removePrefix("#") }.filter { it.isNotEmpty() }.distinct()
}

// The block between two --- at the start, when it holds nothing but fields. Returns the fields and the lines after it.
private fun readFields(lines: List<String>): Pair<Map<String, FieldValue>, List<String>> {
    val end = if (lines.first().trimEnd() == "---") lines.drop(1).indexOfFirst { it.trimEnd() == "---" } + 1 else 0
    val fields = mutableMapOf<String, FieldValue>()
    var last: FieldValue? = null
    for (line in lines.subList(minOf(1, end), end)) {
        val field = FIELD.matchEntire(line)
        val item = FIELD_ITEM.matchEntire(line)
        if (field != null) {
            last = FieldValue(field.groupValues[2].trim())
            fields[field.groupValues[1].lowercase()] = last
        } else if (item != null && last != null) {
            last.list += item.groupValues[1]
        } else if (line.isNotBlank() && !line.first().isWhitespace()) {
            return emptyMap<String, FieldValue>() to lines
        }
    }
    return fields to if (end > 0) lines.drop(end + 1) else lines
}

// hasFile(path): whether the zip holds this image
fun readMarkdown(name: String, text: String, hasFile: (String) -> Boolean = { false }): Page {
    val (fields, rest) = readFields(text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').split('\n'))
    val images = mutableListOf<String>()
    var lines = rest.filter { line ->
        val path = IMAGE.matchEntire(line.trim())?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
        if (path != null && hasFile(path)) {
            images += path
            false
        } else {
            true
        }
    }.dropWhile { it.isBlank() }
    var title = fields["title"]?.let { unquoted(it.value) }
    val heading = lines.firstOrNull()?.let(HEADING::matchEntire)?.groupValues?.get(1)?.trim()
    if (heading != null && (title == null || title == heading)) {
        title = heading
        lines = lines.drop(1).dropWhile { it.isBlank() }
    }
    val wanted = fields["type"]?.value
    val full = lines.filter { it.isNotBlank() }
    var body: String? = null
    var rows = emptyList<Content.Row>()
    val type = if (wanted == COUNTER && full.all(COUNT::matches)) {
        rows = full.map { COUNT.matchEntire(it)!!.groupValues }.map { (_, row, count) -> Content.Row(row.trim(), JsonPrimitive(count.toLong())) }
        COUNTER
    } else if (wanted != TEXT && (full.isNotEmpty() || wanted == CHECKLIST) && full.all(ONLY_TASK::matches)) {
        rows = full.map { ONLY_TASK.matchEntire(it)!!.groupValues }.map { (_, box, row) -> Content.Row(row.trim(), JsonPrimitive(box != " ")) }
        CHECKLIST
    } else {
        body = lines.joinToString("\n").trimEnd()
        TEXT
    }
    if (title == null) {
        // The name of the file, unless the export took that from the first words of the note
        val stem = name.substringAfterLast('/').replace(MARKDOWN, "")
        val start = fileNameOf(body?.lineSequence()?.first()?.replace(NAME_START, "") ?: rows.firstOrNull()?.text.orEmpty())
        title = if (stem == start || stem.replace(NUMBERED, "") == start || UNTITLED.matches(stem)) "" else stem
    }
    return Page(Content(title, body, rows), type, fields["tags"]?.let(::readTags).orEmpty(), images)
}

// Where a path in a note leads, seen from the folder the note is in
fun pathFrom(note: String, path: String): String {
    val plain = try {
        // A + is not a space here
        URLDecoder.decode(path.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        // A % that means itself
        path
    }
    val parts = note.split('/').dropLast(1).toMutableList()
    for (part in plain.split('/')) {
        if (part == "..") parts.removeLastOrNull() else if (part != ".") parts += part
    }
    return parts.joinToString("/")
}

// Not the settings of other apps, nor what a Mac adds to a zip
private fun isNote(path: String) = MARKDOWN.containsMatchIn(path) && path.split('/').none { it.startsWith(".") || it == "__MACOSX" }

class NotesFile(val name: String, val open: () -> InputStream?)

// count: notes that are new. failed: what could not be read.
data class FromFiles(val count: Int, val failed: Int)

private fun ZipInputStream.next(): ZipEntry? = try {
    nextEntry
} catch (error: IllegalArgumentException) {
    throw IOException("A name in the zip can't be read", error)
}

// Reads on another thread and changes the notes on the one it is called on
suspend fun importMarkdown(notes: Notes, files: List<NotesFile>): FromFiles {
    var failed = 0
    var count = 0
    // The notes of each file go above the ones before
    for (file in files.asReversed()) {
        val pages = try {
            withContext(Dispatchers.IO) { readPages(file) }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
        if (pages == null) {
            failed++
            continue
        }
        failed += pages.count { it == null }
        val found = pages.filterNotNull()
        val ids = notes.addNotes(found)
        count += ids.count { it != null }
        val wanted = found.zip(ids).flatMap { (page, id) -> if (id == null) emptyList() else page.images.map { it to id } }.groupBy({ it.first }, { it.second })
        if (wanted.isNotEmpty()) {
            failed += addImages(notes, file, wanted)
        }
    }
    return FromFiles(count, failed)
}

// Null for a note that can't be read. The paths of images are those in the zip.
private fun readPages(file: NotesFile): List<Page?> {
    val input = file.open() ?: throw IOException("The file can't be opened")
    if (MARKDOWN.containsMatchIn(file.name)) {
        return listOf(input.use(::readLimited)?.let { readMarkdown(file.name, it.decodeToString()) })
    }
    val paths = mutableSetOf<String>()
    val texts = mutableListOf<Pair<String, String?>>()
    var size = 0
    ZipInputStream(input.buffered()).use { zip ->
        for (entry in generateSequence { zip.next() }) {
            paths += entry.name
            if (isNote(entry.name)) {
                val bytes = readLimited(zip)
                size += bytes?.size ?: 0
                if (size > LARGEST_TEXTS) {
                    throw IOException("Too much text")
                }
                texts += entry.name to bytes?.decodeToString()
            }
        }
    }
    if (paths.isEmpty()) {
        throw IOException("Not a zip")
    }
    return texts.map { (path, text) ->
        text?.let { readMarkdown(path, it) { image -> pathFrom(path, image) in paths } }?.run { copy(images = images.map { pathFrom(path, it) }) }
    }
}

// One after the other: all of them may not fit into memory. Returns how many could not be read.
private suspend fun addImages(notes: Notes, file: NotesFile, wanted: Map<String, List<String>>): Int {
    val left = wanted.toMutableMap()
    var failed = 0
    try {
        val zip = withContext(Dispatchers.IO) { ZipInputStream(file.open()?.buffered() ?: throw IOException("The file can't be opened")) }
        try {
            while (left.isNotEmpty()) {
                val (path, image) = withContext(Dispatchers.IO) {
                    generateSequence { zip.next() }.firstOrNull { it.name in left }?.let { it.name to readLimited(zip)?.let(::prepareImage) }
                } ?: break
                for (note in left.remove(path).orEmpty()) {
                    if (image == null) {
                        failed++
                        continue
                    }
                    val id = newId()
                    withContext(Dispatchers.IO) { notes.images.save(id, image.bytes) }
                    if (notes.get(note) != null) {
                        notes.addImage(note, id, image)
                    }
                }
            }
        } finally {
            withContext(Dispatchers.IO) { zip.close() }
        }
    } catch (_: IOException) {
        // What is left is counted below
    } catch (_: SecurityException) {
        // The same
    }
    return failed + left.values.sumOf { it.size }
}
