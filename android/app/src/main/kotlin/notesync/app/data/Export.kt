// All notes as Markdown files in a zip, to be read without this app. The same rules as in extension/src/export.js.
package notesync.app.data

import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private val NOT_IN_NAMES = Regex("""[\\/:*?"<>|\p{Cc}]+""")
private val SPACES = Regex("""\s+""")
private val RESERVED = Regex("""(con|prn|aux|nul|com\d|lpt\d)""", RegexOption.IGNORE_CASE)
internal val NAME_START = Regex("""^[#>\-*\s]+""")
private val TITLE_LIKE = Regex("""^\s*#\s""")

// A line that is only a task
internal val TASK_LINE = Regex("""[-*+]\s+\[([ xX])\](?:\s+(.*))?""")

// A name that every system accepts
internal fun fileNameOf(text: String): String {
    val name = text.replace(NOT_IN_NAMES, " ").replace(SPACES, " ").trimStart('.', ' ').take(80).dropLastWhile { it.isHighSurrogate() }.trimEnd('.', ' ')
    return if (RESERVED.matches(name)) "${name}_" else name.ifEmpty { "Untitled" }
}

// Made on the main thread, written on another
class MarkdownExport(notes: Notes) {
    private class Page(val name: String, val before: List<String>, val images: List<Pair<String, String>>, val content: String)

    private val files = notes.images
    private val used = mutableSetOf<String>()
    private val pages = notes.records("note").filter { it.number("trashed") == 0L }.sortedWith(byOrder).map { note ->
        val title = note.text("title")
        val body = note.text("body")
        val rows = notes.rows(note.id)
        val tags = note.list("tags")
        val content = when (note.text("type")) {
            TEXT -> body
            COUNTER -> rows.joinToString("\n") { "- ${it.text("text")}: ${it.number("count")}" }
            else -> rows.joinToString("\n") { "- [${if (it.flag("done")) "x" else " "}] ${it.text("text")}" }
        }
        // What the import could not tell from the rest of the file
        val type = note.text("type")
        val lines = body.lines().filter { it.isNotBlank() }
        val fields = listOfNotNull(
            "tags: ${json(tags)}".takeIf { tags.isNotEmpty() },
            "type: counter".takeIf { type == COUNTER },
            "type: checklist".takeIf { type == CHECKLIST && rows.isEmpty() },
            "type: text".takeIf { type == TEXT && (lines.isNotEmpty() && lines.all(TASK_LINE::matches) || body.trimStart().startsWith("---")) },
            "title: \"\"".takeIf { title.isEmpty() && type == TEXT && TITLE_LIKE.containsMatchIn(body) },
        )
        val before = listOf(if (fields.isEmpty()) "" else "---\n${fields.joinToString("\n")}\n---", if (title.isEmpty()) "" else "# $title")
        val images = notes.imagesOf(note.id).map { it.id to "images/${it.id}.${imageEnding(it.text("type"))}" }
        val first = title.ifEmpty { body.trim().lineSequence().first().replace(NAME_START, "") }.ifEmpty { rows.firstOrNull()?.text("text").orEmpty() }
        Page(free(fileNameOf(first)), before, images, content)
    }

    private fun free(wanted: String): String =
        (sequenceOf(wanted) + generateSequence(2) { it + 1 }.map { "$wanted $it" }).first { used.add(it.lowercase()) }

    fun write(out: OutputStream) {
        val zip = ZipOutputStream(out)
        fun add(name: String, bytes: ByteArray) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }
        for (page in pages) {
            // One that has not arrived yet is left out
            val images = page.images.filter { (id, name) -> files.read(id)?.let { add(name, it) } != null }
            val parts = page.before + images.joinToString("\n") { (_, name) -> "![]($name)" } + page.content
            add("${page.name}.md", (parts.filter { it.isNotEmpty() }.joinToString("\n\n") + "\n").toByteArray())
        }
        zip.finish()
        zip.flush()
    }
}
