package tomato.notes.sync.data

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

const val TEXT = "text"
const val CHECKLIST = "checklist"
const val COUNTER = "counter"

private const val BIN_DAYS = 30L

// seq: the server's number of the version it is built on, 0 = never sent. dirty: has changes to send.
// base: the body both sides last agreed on, for merging texts.
data class Entry(val record: Record, val seq: Long = 0, val dirty: Boolean = true, val base: Field? = null)

interface Storage {
    fun save(entries: List<Entry>)
}

// All notes, in memory. Changes show at once and are written away behind the scenes. Used on the main thread only.
class Notes(stored: List<Entry>, internal val clock: Clock, private val storage: Storage) {
    private var entries by mutableStateOf(stored.associateBy { it.record.id })
    private val rowsByNote by derivedStateOf {
        records("item").sortedWith(byOrder).groupBy { it.text("note") }
    }

    init {
        stored.forEach { clock.observe(it.record) }
        val limit = System.currentTimeMillis() - BIN_DAYS * 24 * 60 * 60 * 1000
        delete(bin().filter { it.number("trashed") < limit }.map { it.id })
    }

    // Reading

    fun records(kind: String) = entries.values.map { it.record }.filter { it.kind == kind && !it.isGone }
    fun allRecords() = entries.values.map { it.record }
    fun get(id: String): Record? = entries[id]?.record?.takeIf { !it.isGone }
    fun rows(noteId: String): List<Record> = rowsByNote[noteId].orEmpty()

    fun list(): List<Record> = records("note").filter { it.number("trashed") == 0L }
        .sortedWith(compareByDescending<Record> { it.flag("pinned") }.then(byOrder))

    fun bin(): List<Record> = records("note").filter { it.number("trashed") != 0L }.sortedByDescending { it.number("trashed") }

    fun tags(): List<String> = list().flatMap { it.list("tags") }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)

    fun matches(note: Record, words: String): Boolean = words.isBlank() ||
        (listOf(note.text("title"), note.text("body")) + note.list("tags") + rows(note.id).map { it.text("text") })
            .any { it.contains(words.trim(), ignoreCase = true) }

    // Writing

    private fun put(changed: List<Entry>) {
        if (changed.isNotEmpty()) {
            entries = entries + changed.associateBy { it.record.id }
            storage.save(changed)
        }
    }

    private fun create(kind: String, values: Map<String, Any?>): Record {
        val record = Record(newId(), kind).with(values, clock)
        put(listOf(Entry(record)))
        return record
    }

    fun update(ids: List<String>, vararg values: Pair<String, Any?>) {
        put(ids.mapNotNull { entries[it] }.filter { !it.record.isGone }.mapNotNull { entry ->
            entry.record.with(values.toMap(), clock).takeIf { it !== entry.record }?.let { entry.copy(record = it, dirty = true) }
        })
    }

    fun update(id: String, vararg values: Pair<String, Any?>) = update(listOf(id), *values)

    // For good, with the rows of the notes. The bin is the `trashed` field instead.
    fun delete(noteIds: List<String>) = update(noteIds.flatMap { id -> rows(id).map { it.id } } + noteIds, "gone" to true)

    // Records from a backup: new ones are added, known ones merged. Returns the ids of those that changed something.
    fun adopt(records: List<Record>): Set<String> {
        val changed = records.mapNotNull { record ->
            clock.observe(record)
            val entry = entries[record.id]
            val merged = if (entry == null) record else mergeRecords(entry.record, record)
            if (merged == entry?.record) null else (entry ?: Entry(record)).copy(record = merged, dirty = true)
        }
        put(changed)
        return changed.mapTo(mutableSetOf()) { it.record.id }
    }

    // Returns the id of the new note
    fun addNote(type: String, tag: String?): String {
        val first = records("note").map { it.text("order") }.filter { it.isNotEmpty() }.minOrNull()
        val body = if (type == TEXT) mapOf("body" to "") else emptyMap()
        return create(
            "note",
            mapOf(
                "type" to type, "title" to "", "tags" to listOfNotNull(tag), "pinned" to false,
                "order" to orderBetween("", first), "created" to System.currentTimeMillis(), "trashed" to 0,
            ) + body,
        ).id
    }

    // One row for each line
    fun addRows(noteId: String, text: String) {
        val value = if (get(noteId)?.text("type") == COUNTER) "count" to 0 else "done" to false
        var last = rows(noteId).lastOrNull()?.text("order").orEmpty()
        put(text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
            last = orderBetween(last, null)
            val values = mapOf("note" to noteId, "text" to line, value, "order" to last, "created" to System.currentTimeMillis())
            Entry(Record(newId(), "item").with(values, clock))
        })
    }

    // Returns what brings the row back
    fun deleteRow(id: String): () -> Unit {
        val values = get(id)?.f.orEmpty().mapValues { it.value.value }
        update(id, "gone" to true)
        return { create("item", values) }
    }

    // A note that was left empty is not worth keeping
    fun deleteIfEmpty(id: String) {
        val note = get(id) ?: return
        if (note.text("title").isEmpty() && note.text("body").isEmpty() && rows(id).isEmpty()) {
            delete(listOf(id))
        }
    }

    // Gives a record its place in a list that already has the new order
    fun moveTo(id: String, newOrder: List<String>) {
        val index = newOrder.indexOf(id)
        val before = newOrder.getOrNull(index - 1)?.let(::get)?.text("order").orEmpty()
        val after = newOrder.getOrNull(index + 1)?.let(::get)?.text("order")
        if (after == null || before < after) {
            update(id, "order" to orderBetween(before, after))
            return
        }
        // Two devices can give the same key; then the whole list gets new ones
        var last = ""
        for (other in newOrder) {
            last = orderBetween(last, null)
            update(other, "order" to last)
        }
    }

    fun plainText(id: String): String {
        val note = get(id) ?: return ""
        val content = when (note.text("type")) {
            CHECKLIST -> rows(id).joinToString("\n") { "${if (it.flag("done")) "[x]" else "[ ]"} ${it.text("text")}" }
            COUNTER -> rows(id).joinToString("\n") { "${it.text("text")}: ${it.number("count")}" }
            else -> note.text("body")
        }
        return listOf(note.text("title"), content).filter { it.isNotEmpty() }.joinToString("\n\n")
    }
}
