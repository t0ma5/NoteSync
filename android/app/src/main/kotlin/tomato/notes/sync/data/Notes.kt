package tomato.notes.sync.data

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.serialization.json.JsonPrimitive

const val TEXT = "text"
const val CHECKLIST = "checklist"
const val COUNTER = "counter"

private const val BIN_DAYS = 30L
// The part of a stamp before the device
private const val STAMP_TIME = 13

// seq: the server's number of the version it is built on, 0 = never sent. dirty: has changes to send.
// base: the body both sides last agreed on, for merging texts.
data class Entry(val record: Record, val seq: Long = 0, val dirty: Boolean = true, val base: Field? = null)

// What the server is known by, and how far its changes were read
data class SyncState(val epoch: String? = null, val cursor: Long = 0)

interface Storage {
    // Both in one step: the cursor must never be ahead of what was stored
    fun save(entries: List<Entry>, sync: SyncState? = null)
}

// All notes, in memory. Changes show at once and are written away behind the scenes. Used on the main thread only.
class Notes(stored: List<Entry>, internal val clock: Clock, private val storage: Storage, syncState: SyncState = SyncState()) {
    private var entries by mutableStateOf(stored.associateBy { it.record.id })

    var syncState = syncState
        private set

    // Runs after a change that was made on this device
    var onChange: () -> Unit = {}
    private val rowsByNote by derivedStateOf {
        records("item").sortedWith(byOrder).groupBy { it.text("note") }
    }

    init {
        stored.forEach { clock.observe(it.record) }
        val limit = System.currentTimeMillis() - BIN_DAYS * 24 * 60 * 60 * 1000
        delete(bin().filter { it.number("trashed") < limit }.map { it.id })
        // Rows that were added on one device while their note was deleted for good on another. Nothing shows them.
        update(records("item").filter { entries[it.text("note")]?.record?.isGone == true }.map { it.id }, "gone" to true)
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
            onChange()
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

    // Syncing

    fun unsent(): List<Entry> = entries.values.filter { it.dirty }

    // For another server, or one with a new, empty database: everything here counts as unsent. The base of the texts
    // stays: it still tells which ones were not changed here.
    fun startOver(epoch: String?) {
        syncState = SyncState(epoch)
        entries = entries.mapValues { (_, entry) -> entry.copy(seq = 0, dirty = true) }
        storage.save(entries.values.toList(), syncState)
    }

    // received: records of the server with their numbers. accepted: what was sent and stored there.
    fun applySync(received: List<Pair<Record, Long>>, accepted: List<Pair<Record, Long>>, cursor: Long) {
        val changed = mutableMapOf<String, Entry>()
        for ((remote, seq) in received) {
            clock.observe(remote)
            for (entry in receive(changed[remote.id] ?: entries[remote.id], remote, seq)) {
                changed[entry.record.id] = entry
            }
        }
        for ((sent, seq) in accepted) {
            val entry = changed[sent.id] ?: entries.getValue(sent.id)
            changed[sent.id] = entry.copy(seq = seq, base = sent.f["body"], dirty = entry.record != sent)
        }
        syncState = syncState.copy(cursor = cursor)
        entries = entries + changed
        storage.save(changed.values.toList(), syncState)
    }

    // The new entry, and a second one when a text had to be kept twice
    private fun receive(entry: Entry?, remote: Record, seq: Long): List<Entry> {
        val theirs = remote.f["body"]
        if (entry == null) {
            return listOf(Entry(remote, seq, dirty = false, base = theirs))
        }
        var merged = mergeRecords(entry.record, remote)
        val mine = entry.record.f["body"]
        var second: Record? = null
        if (!merged.isGone && bothChangedText(entry, mine, theirs)) {
            val text = mergeText(entry.base.asText(), mine.asText(), theirs.asText())
            if (text != null) {
                merged = merged.with(mapOf("body" to text), clock)
            } else {
                val loser = if (merged.f["body"] == mine) remote else entry.record
                second = Record(newId(), "note").with(loser.f.mapValues { it.value.value } + ("conflictOf" to remote.id), clock)
            }
        }
        return listOfNotNull(Entry(merged, seq, merged != remote, theirs), second?.let { Entry(it) })
    }

    private fun Field?.asText() = (this?.value as? JsonPrimitive)?.content.orEmpty()

    private fun bothChangedText(entry: Entry, mine: Field?, theirs: Field?) = entry.dirty && mine != null && theirs != null &&
        mine.value != theirs.value && mine.stamp != entry.base?.stamp && theirs.stamp != entry.base?.stamp &&
        // My own earlier version, stored although its answer never arrived
        mine.stamp.drop(STAMP_TIME) != theirs.stamp.drop(STAMP_TIME)

    // Both devices may have imported the same backup before they were connected. Of notes that are exactly the same, the
    // ones in noteIds go when there is another one.
    fun deleteDoubles(noteIds: Set<String>) {
        fun looks(note: Record) = listOf("type", "title", "body").map(note::text) to
            rows(note.id).map { row -> listOf("text", "done", "count").map { row.f[it]?.value } }
        val (mine, others) = list().partition { it.id in noteIds }
        val known = others.mapTo(mutableSetOf(), ::looks)
        delete(mine.filter { looks(it) in known }.map { it.id })
    }
}
