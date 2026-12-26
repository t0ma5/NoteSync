package notesync.app.data

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive

const val TEXT = "text"
const val CHECKLIST = "checklist"
const val COUNTER = "counter"

private const val BIN_DAYS = 30L
// The part of a stamp before the device
private const val STAMP_TIME = 13

// seq: the server's number of the version it is built on, 0 = never sent. dirty: has changes to send.
// base: the body both sides last agreed on, for merging texts.
// space: only for a shared note and its rows, which lie in a vault of their own: the id of the `share` record that holds
// its key. That record is one of the person's own, so all their devices get it. It also holds what each person decides
// for themselves about the note, such as the pin.
data class Entry(val record: Record, val seq: Long = 0, val dirty: Boolean = true, val base: Field? = null, val space: String? = null)

private val LINK = Regex("""\[\[([^\[\]\n]+)\]\]""")
private val LINE_BREAK = Regex("""\s*\n\s*""")
// The tag of what was saved from the web, in the extension too
private const val SAVED = "saved"
private val ADDRESS = Regex("""https?://\S""", RegexOption.IGNORE_CASE)
private val OWN_FIELDS = setOf("pinned", "order", "tags", "trashed", "readOnly", "remind", "repeat")

// The same key gives the same id on every device, so joining twice is joining once
private fun shareIdOf(key: ByteArray) = Keys(key).vault.take(20)

// What the server is known by, and how far its changes were read. restarted: it turned out to be new there, and doesn't have
// its images yet; for the own vault also not its people.
data class SyncState(val epoch: String? = null, val cursor: Long = 0, val shares: Map<String, SyncState> = emptyMap(), val restarted: Boolean = false)

// What was written here in a note that another device shared meanwhile
private class Unsent(val note: Record, val content: List<Record>)

interface Storage {
    val images: ImageFiles

    // Both in one step: the cursor must never be ahead of what was stored
    fun save(entries: List<Entry>, sync: SyncState? = null, removed: List<String> = emptyList())

    // Older versions of a note, see Versions.kt
    fun readVersions(note: String): String? = null
    fun writeVersions(note: String, value: String?) = Unit
}

// All notes, in memory. Changes show at once and are written away behind the scenes. Used on the main thread only.
class Notes(stored: List<Entry>, internal val clock: Clock, private val storage: Storage, syncState: SyncState = SyncState()) {
    private var entries by mutableStateOf(stored.associateBy { it.record.id })

    var syncState = syncState
        private set

    val images get() = storage.images

    // Goes up when files of images arrive, so they are shown
    var arrived by mutableIntStateOf(0)
        private set

    fun imagesArrived() {
        arrived++
    }

    // Runs after a change that was made on this device
    var onChange: () -> Unit = {}

    // Runs after any change, also one that came from the server
    var onSaved: () -> Unit = {}
    // Read when they are needed first
    private val versions = mutableMapOf<String, Versions>()
    private val rowsByNote by derivedStateOf {
        records("item").sortedWith(byOrder).groupBy { it.text("note") }
    }
    private val imagesByNote by derivedStateOf {
        records("image").filter { isId(it.id) }.sortedWith(byOrder).groupBy { it.text("note") }
    }

    init {
        stored.forEach { clock.observe(it.record) }
        // Rows that were added on one device while their note was deleted for good on another. Nothing shows them.
        update((records("item") + records("image")).filter { entries[it.text("note")]?.record?.isGone == true }.map { it.id }, "gone" to true)
    }

    // With a server only right after a sync: the note may have been taken out of the bin on another device
    fun emptyOldBin() {
        val limit = System.currentTimeMillis() - BIN_DAYS * 24 * 60 * 60 * 1000
        delete(bin().filter { it.number("trashed") < limit }.map { it.id })
    }

    // Reading

    // An empty key = left. Not `gone`, because the same code can be used again later.
    private fun isActive(entry: Entry?) = entry != null && entry.space == null && entry.record.kind == "share" && entry.record.text("key").isNotEmpty()

    // What an entry looks like to its user, or null when it belongs to a shared note they have left
    private fun view(entry: Entry): Record? {
        val space = entry.space ?: return entry.record
        val share = entries[space]?.takeIf(::isActive) ?: return null
        val record = entry.record
        return when (record.kind) {
            "item", "image" -> record
            "note" -> if (record.isGone) record else record.copy(f = record.f.filterKeys { it !in OWN_FIELDS } + share.record.f.filterKeys { it in OWN_FIELDS })
            else -> null
        }
    }

    fun records(kind: String) = entries.values.filter { it.record.kind == kind }.mapNotNull(::view).filter { !it.isGone }
    fun allEntries(): Collection<Entry> = entries.values
    fun allRecords() = entries.values.map { it.record }
    fun get(id: String): Record? = entries[id]?.let(::view)?.takeIf { !it.isGone }
    fun isShared(id: String) = entries[id]?.space != null
    fun rows(noteId: String): List<Record> = rowsByNote[noteId].orEmpty()

    fun imagesOf(noteId: String): List<Record> = imagesByNote[noteId].orEmpty()
    fun allImages(): List<Record> = imagesByNote.values.flatten()

    // The keys of the shared note an image belongs to, or null for one in the own vault
    fun imageKeys(id: String): Keys? = entries[entries[id]?.space]?.let { Keys(Base64.getUrlDecoder().decode(it.record.text("key"))) }
    fun spaceOf(id: String): String? = entries[id]?.space

    fun list(): List<Record> = records("note").filter { it.number("trashed") == 0L }
        .sortedWith(compareByDescending<Record> { it.flag("pinned") }.then(byOrder))

    fun bin(): List<Record> = records("note").filter { it.number("trashed") != 0L }.sortedByDescending { it.number("trashed") }

    // Those of its own field, and those that are written in it as #word
    private fun tagsOf(note: Record): List<String> =
        note.list("tags") + (listOf(note.text("title"), note.text("body")) + rows(note.id).map { it.text("text") }).flatMap(::tagsIn)

    fun hasTag(note: Record, tag: String) = tagsOf(note).any { it.equals(tag, ignoreCase = true) }
    fun tags(): List<String> = list().flatMap(::tagsOf).distinctBy { it.lowercase() }.sortedWith(String.CASE_INSENSITIVE_ORDER)

    // words: see searchWords
    fun matches(note: Record, words: List<String>): Boolean = words.isEmpty() ||
        hasWords(listOf(note.text("title"), note.text("body")) + note.list("tags").map { "#$it" } + rows(note.id).map { it.text("text") }, words)

    // Writing

    private fun save(changed: List<Entry>, sync: SyncState? = null, removed: List<String> = emptyList()) {
        storage.save(changed, sync, removed)
        onSaved()
    }

    private fun put(changed: List<Entry>) {
        if (changed.isNotEmpty()) {
            keepingVersions(changed) { entries = entries + changed.associateBy { it.record.id } }
            save(changed)
            onChange()
        }
    }

    private fun create(kind: String, values: Map<String, Any?>, space: String? = null): Record {
        val record = Record(newId(), kind).with(values, clock)
        put(listOf(Entry(record, space = space)))
        return record
    }

    fun update(ids: List<String>, vararg values: Pair<String, Any?>) = updateEach(ids.map { it to values.toMap() })

    // Several records, saved in one go
    private fun updateEach(list: List<Pair<String, Map<String, Any?>>>) {
        put(list.flatMap { (id, values) ->
            val entry = entries[id]
            if (entry?.space != null && entry.record.kind == "note") {
                val (own, shared) = values.toList().partition { it.first in OWN_FIELDS }
                listOfNotNull(changed(entry.space, own.toMap()), changed(id, shared.toMap()))
            } else {
                listOfNotNull(changed(id, values))
            }
        })
    }

    private fun changed(id: String, values: Map<String, Any?>): Entry? {
        val entry = entries[id]?.takeIf { !it.record.isGone } ?: return null
        return entry.record.with(values, clock).takeIf { it !== entry.record }?.let { entry.copy(record = it, dirty = true) }
    }

    fun update(id: String, vararg values: Pair<String, Any?>) = update(listOf(id), *values)

    // For good, with the rows of the notes. The bin is the `trashed` field instead.
    // A shared note is only left: the others keep it.
    fun delete(noteIds: List<String>) {
        val (shared, own) = noteIds.partition(::isShared)
        update(shared.mapNotNull { entries[it]?.space }, "key" to "")
        update(own.flatMap { id -> (rows(id) + imagesOf(id)).map { it.id } } + own, "gone" to true)
    }

    // Records from a backup: new ones are added, known ones merged. Returns the ids of those that changed something.
    // spaces: record id -> the space it goes into
    fun adopt(records: List<Record>, spaces: Map<String, String> = emptyMap()): Set<String> {
        val changed = records.mapNotNull { record ->
            clock.observe(record)
            val entry = entries[record.id]
            val merged = if (entry == null) record else mergeRecords(entry.record, record)
            if (merged == entry?.record) null else (entry ?: Entry(record, space = spaces[record.id])).copy(record = merged, dirty = true)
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

    // Notes from files, above all others and in the same order. Returns the new ids. One that is here already, with the
    // same title and content and as many images, is left out: null.
    fun addNotes(pages: List<Page>): List<String?> {
        fun keyOf(content: Content, images: Int) = listOf(content.title, content.body?.trim(), content.rows.map { it.text.trim() to it.state }, images)
        val known = records("note").filter { it.number("trashed") == 0L }.mapNotNull { note -> contentOf(note.id)?.let { keyOf(it, imagesOf(note.id).size) } }.toMutableSet()
        // Without a word only the images tell notes apart. The export names them by their id.
        fun isOwn(path: String) = get(path.substringAfterLast('/').substringBefore('.')) != null
        var first = records("note").map { it.text("order") }.filter { it.isNotEmpty() }.minOrNull()
        val created = System.currentTimeMillis()
        val new = mutableListOf<Entry>()
        val ids = pages.asReversed().map { page ->
            val (title, body, rows) = page.content
            val key = keyOf(page.content, page.images.size)
            val hasWords = title.isNotEmpty() || !body.isNullOrBlank() || rows.isNotEmpty()
            if (key in known && (page.images.isEmpty() || hasWords || page.images.all(::isOwn))) {
                return@map null
            }
            if (page.images.isEmpty()) {
                known += key
            }
            first = orderBetween("", first)
            val values = mapOf(
                "type" to page.type, "title" to title, "tags" to page.tags, "pinned" to false, "order" to first, "created" to created, "trashed" to 0,
            )
            val note = Record(newId(), "note").with(if (body == null) values else values + ("body" to body), clock)
            new += Entry(note)
            var order = ""
            for (row in rows) {
                order = orderBetween(order, null)
                val state = if (page.type == COUNTER) "count" else "done"
                new += Entry(Record(newId(), "item").with(mapOf("note" to note.id, "text" to row.text, state to row.state, "order" to order, "created" to created), clock))
            }
            note.id
        }
        put(new)
        return ids.reversed()
    }

    // One row for each line
    fun addRows(noteId: String, text: String) {
        val note = get(noteId)
        if (note?.text("type") == TEXT) {
            // It was a list when this was typed
            if (text.isNotBlank()) {
                update(noteId, "body" to listOf(note.text("body"), text.trim()).filter { it.isNotEmpty() }.joinToString("\n"))
            }
            return
        }
        val isCounter = get(noteId)?.text("type") == COUNTER
        var last = rows(noteId).lastOrNull()?.text("order").orEmpty()
        put(rowsIn(text).map { (row, done) ->
            last = orderBetween(last, null)
            val value = if (isCounter) "count" to 0 else "done" to done
            val values = mapOf("note" to noteId, "text" to row, value, "order" to last, "created" to System.currentTimeMillis())
            Entry(Record(newId(), "item").with(values, clock), space = entries[noteId]?.space)
        })
    }

    // Its file has to be saved already
    fun addImage(noteId: String, id: String, image: Prepared) {
        val values = mapOf(
            "note" to noteId, "type" to image.type, "width" to image.width, "height" to image.height, "size" to image.bytes.size,
            "order" to orderBetween(imagesOf(noteId).lastOrNull()?.text("order").orEmpty(), null), "created" to System.currentTimeMillis(),
        )
        put(listOf(Entry(Record(id, "image").with(values, clock), space = entries[noteId]?.space)))
    }

    // Adds tags to several notes. Those that are read only stay as they are.
    fun addTags(ids: List<String>, tags: List<String>) = updateEach(
        ids.mapNotNull(::get).filter { !it.flag("readOnly") }.map { note ->
            // The first way it is written counts
            note.id to mapOf("tags" to (note.list("tags") + tags).distinctBy { it.lowercase() })
        }
    )

    // Moves rows to another note of the same type. rows: their ids, each with its order there; null = at the end. Returns
    // the same for the way back, without those that could not be moved: a list may be changed, in the bin or gone by now.
    fun moveRows(rows: List<Pair<String, String?>>, noteId: String): List<Pair<String, String?>> {
        val target = get(noteId)
        if (target == null || target.number("trashed") != 0L || target.flag("readOnly") || target.text("type") == TEXT) {
            return emptyList()
        }
        val space = entries[noteId]?.space
        var last = rows(noteId).lastOrNull()?.text("order").orEmpty()
        val moved = mutableListOf<Entry>()
        val back = mutableListOf<Pair<String, String?>>()
        for ((id, order) in rows) {
            val entry = entries[id]?.takeIf { !it.record.isGone } ?: continue
            if (get(entry.record.text("note"))?.flag("readOnly") == true) {
                continue
            }
            if (order == null) {
                last = orderBetween(last, null)
            }
            val place = mapOf("note" to noteId, "order" to (order ?: last))
            val before = entry.record.text("order")
            if (entry.space == space) {
                moved += listOfNotNull(changed(id, place))
                back += id to before
            } else {
                // A shared note lies in another vault, so there it is a new row
                val copy = Record(newId(), "item").with(entry.record.f.mapValues { it.value.value } + place, clock)
                moved += Entry(copy, space = space)
                moved += listOfNotNull(changed(id, mapOf("gone" to true)))
                back += copy.id to before
            }
        }
        put(moved)
        return back
    }

    // Returns what brings the row back
    fun deleteRow(id: String): () -> Unit {
        val values = get(id)?.f.orEmpty().mapValues { it.value.value }
        val space = entries[id]?.space
        update(id, "gone" to true)
        return { create("item", values, space) }
    }

    fun isEmpty(id: String): Boolean {
        val note = get(id) ?: return true
        return note.text("title").isEmpty() && note.text("body").isEmpty() && rows(id).isEmpty() && imagesOf(id).isEmpty()
    }

    // A note that was left empty is not worth keeping. One that was never sent goes for good. One that the server has may
    // have been written into on another device by now, so it goes to the bin, where that would still be found.
    fun deleteIfEmpty(id: String, now: Long = System.currentTimeMillis()) {
        val entry = entries[id] ?: return
        val note = get(id) ?: return
        if (entry.space != null || note.kind != "note" || !isEmpty(id)) {
            return
        }
        if (entry.seq == 0L) {
            delete(listOf(id))
        } else if (note.number("trashed") == 0L) {
            update(id, "trashed" to now)
        }
    }

    // A reminder is done. One that repeats comes back, and a checklist starts anew with it. Returns when it is back, or 0.
    fun finishReminder(id: String, now: Long = System.currentTimeMillis()): Long {
        val note = get(id) ?: return 0
        val next = nextTime(note.number("remind"), note.text("repeat"), now)
        update(id, "remind" to next)
        if (next > 0 && !note.flag("readOnly")) {
            update(rows(id).filter { it.flag("done") }.map { it.id }, "done" to false)
        }
        return next
    }

    // Rows that another device added to a list before it heard that the list had become a text. A text doesn't show them,
    // so they become tasks in it. Only after a sync: in the middle of one the text can be there before its old rows are gone.
    fun showHiddenRows() {
        for ((id, hidden) in records("item").sortedWith(byOrder).groupBy { it.text("note") }) {
            val note = get(id)?.takeIf { it.text("type") == TEXT } ?: continue
            val body = note.text("body")
            val there = rowsIn(body, isNote = true).map { it.first }.toSet()
            val missing = hidden.filter { it.text("text").isNotBlank() && it.text("text").trim() !in there }
                .map { "- [${if (it.flag("done")) "x" else " "}] ${it.text("text").trim()}" }
            val shown = listOfNotNull(changed(id, mapOf("body" to (listOf(body) + missing).filter { it.isNotEmpty() }.joinToString("\n"))))
            put(shown + hidden.mapNotNull { changed(it.id, mapOf("gone" to true)) })
        }
    }

    // The note that [[name]] links to
    fun findByTitle(name: String): Record? {
        val wanted = linkName(name).lowercase()
        return records("note").filter { it.number("trashed") == 0L && linkName(it.text("title")).lowercase() == wanted }.minWithOrNull(byOrder)
    }

    // The notes with a link to this one. name: its title, as the links have it.
    fun linksTo(id: String, name: String): List<Record> {
        val wanted = linkName(name).lowercase()
        // Of several notes with one title, links open the first
        if (wanted.isEmpty() || (findByTitle(name)?.id ?: id) != id) {
            return emptyList()
        }
        return records("note").filter { note ->
            note.id != id && note.number("trashed") == 0L && note.text("type") == TEXT &&
                "[[" in note.text("body") && LINK.findAll(note.text("body")).any { linkName(it.groupValues[1]).lowercase() == wanted }
        }.sortedWith(byOrder)
    }

    // Links follow a note that got a new title. Not in shared notes: there they may mean a note of someone else.
    fun renameLinks(oldTitle: String, newTitle: String) {
        val from = linkName(oldTitle)
        val to = linkName(newTitle)
        if (from.isEmpty() || to.isEmpty() || from == to || findByTitle(from) != null) {
            return
        }
        for (note in records("note").filter { !isShared(it.id) }) {
            val body = note.text("body")
            val changed = LINK.replace(body) { if (linkName(it.groupValues[1]).lowercase() == from.lowercase()) "[[$to]]" else it.value }
            if (changed != body) {
                update(note.id, "body" to changed)
            }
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

    // For the squares of a text: ticks the task on that line
    fun ticker(note: Record): (Int, Boolean) -> Unit = { line, done -> update(note.id, "body" to setTask(get(note.id)?.text("body").orEmpty(), line, done)) }

    // Text that was marked in another app
    fun saveText(text: String) = addNote(TEXT, SAVED).also { update(it, "body" to text.trim()) }

    // Text from another app, into a note or a new one. Returns the id of the note.
    fun addText(noteId: String?, title: String, text: String): String {
        val note = noteId?.let(::get)
        if (note == null) {
            return addNote(TEXT, SAVED.takeIf { ADDRESS.containsMatchIn(text) }).also { update(it, "title" to title.replace('\n', ' ').trim(), "body" to text.trim()) }
        }
        if (note.text("type") == TEXT) {
            update(note.id, "body" to listOf(note.text("body").trimEnd(), text.trim()).filter { it.isNotEmpty() }.joinToString("\n\n"))
        } else {
            addRows(note.id, text)
        }
        return note.id
    }

    // Older versions

    private fun contentOf(id: String): Content? {
        val note = get(id)?.takeIf { it.kind == "note" } ?: return null
        if (note.text("type") == TEXT) {
            return Content(note.text("title"), note.text("body"))
        }
        val state = if (note.text("type") == COUNTER) "count" else "done"
        return Content(note.text("title"), null, rows(id).map { Content.Row(it.text("text"), it.f[state]?.value ?: json(if (state == "count") 0 else false)) })
    }

    private fun versionsOf(id: String) = versions.getOrPut(id) { storage.readVersions(id)?.let(Versions::fromJson) ?: Versions() }

    fun versions(id: String): List<Version> = versionsOf(id).list

    private fun forgetVersions(id: String) {
        versions.remove(id)
        storage.writeVersions(id, null)
    }

    // Runs the change, and keeps what the notes in it were before
    private fun keepingVersions(changed: Collection<Entry>, change: () -> Unit) {
        val ids = changed.flatMap { listOfNotNull(entries[it.record.id]?.record, it.record) }.map { if (it.kind == "item") it.text("note") else it.id }.toSet()
        val before = ids.mapNotNull { id -> contentOf(id)?.let { id to it } }
        change()
        for ((id, old) in before) {
            val new = contentOf(id)
            if (new == null) {
                forgetVersions(id)
            } else if (!new.sameWords(old)) {
                val kept = versionsOf(id)
                val now = kept.keep(old, new, System.currentTimeMillis())
                versions[id] = now
                if (now.list !== kept.list) {
                    storage.writeVersions(id, now.toJson())
                }
            }
        }
    }

    // A text becomes a checklist with a row for each line, and a checklist a text with a task for each row. Everything else
    // about the note stays. Returns what it was, for restore().
    fun convert(id: String): Content {
        val note = get(id)!!
        val before = contentOf(id)!!
        val body = note.text("body")
        val rows = rows(id)
        if (note.text("type") == TEXT) {
            // Rows in a text: another device added them before it heard that this is no list anymore
            val all = rows.map { it.text("text") to it.flag("done") } + rowsIn(body, isNote = true)
            restore(id, Content(before.title, null, all.map { (text, done) -> Content.Row(text, json(done)) }))
        } else {
            val tasks = rows.map { "- [${if (it.flag("done")) "x" else " "}] ${it.text("text").replace(LINE_BREAK, " ")}" }
            restore(id, Content(before.title, (listOf(body) + tasks).filter { it.isNotEmpty() }.joinToString("\n")))
        }
        return before
    }

    // What is there now becomes a version as well, so this can be undone the same way. The old one may be from when a list
    // was a text.
    fun restore(id: String, old: Content) {
        val before = get(id) ?: return
        versions[id] = versionsOf(id).copy(edited = 0)
        val wasText = before.text("type") == TEXT
        val type = when {
            old.body != null -> TEXT
            old.rows.isNotEmpty() -> if (old.rows.first().state.jsonPrimitive.booleanOrNull == null) COUNTER else CHECKLIST
            else -> if (wasText) CHECKLIST else before.text("type")
        }
        val body = if (old.body == null && before.text("body").isEmpty()) emptyMap<String, String>() else mapOf("body" to old.body.orEmpty())
        val values = mapOf("title" to old.title, "type" to type) + body
        if (old.body != null) {
            put(listOfNotNull(changed(id, values)) + if (wasText) emptyList() else rows(id).mapNotNull { changed(it.id, mapOf("gone" to true)) })
            return
        }
        val note = changed(id, values)
        val state = if (type == COUNTER) "count" else "done"
        var order = ""
        val rows = old.rows.map { row ->
            order = orderBetween(order, null)
            val values = mapOf("note" to id, "text" to row.text, state to row.state, "order" to order, "created" to System.currentTimeMillis())
            Entry(Record(newId(), "item").with(values, clock), space = entries[id]?.space)
        }
        put(listOfNotNull(note) + rows(id).mapNotNull { changed(it.id, mapOf("gone" to true)) } + rows)
    }

    // Sharing. Whoever has the key of a shared note can read and change it.

    fun shareKey(id: String): ByteArray? = entries[entries[id]?.space]?.takeIf(::isActive)?.let { Base64.getUrlDecoder().decode(it.record.text("key")) }

    private fun keyText(key: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(key)

    // Sharing gives images new ids, so their files are copied first. Returns old -> new, or null while some are still loading.
    suspend fun copyImages(noteId: String): Map<String, String>? {
        val newIds = imagesOf(noteId).associate { it.id to newId() }
        return withContext(Dispatchers.IO) {
            newIds.takeIf { ids -> ids.keys.all(images::has) }?.onEach { (old, new) -> images.save(new, images.read(old)!!) }
        }
    }

    // Moves a note, its rows and images into a new space. They get new ids there. Returns the new id of the note.
    fun shareNote(id: String, newIds: Map<String, String> = emptyMap()): String {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val share = shareIdOf(key)
        val values = get(id)!!.f.mapValues { it.value.value } - "conflictOf"
        val note = Record(newId(), "note").with(values.filterKeys { it !in OWN_FIELDS }, clock)
        val content = rows(id) + imagesOf(id)
        val copies = content.map { row -> Record(newIds[row.id] ?: newId(), row.kind).with(row.f.mapValues { it.value.value } + ("note" to note.id), clock) }
        val old = (content.map { it.id } + id).mapNotNull { changed(it, mapOf("gone" to true)) }
        val own = Record(share, "share").with(values.filterKeys { it in OWN_FIELDS } + mapOf("key" to keyText(key), "was" to id), clock)
        put(listOf(Entry(own)) + (listOf(note) + copies).map { Entry(it, space = share) } + old)
        return note.id
    }

    // The note itself arrives with the next sync. Returns the id of its share.
    fun joinShare(key: ByteArray): String {
        val id = shareIdOf(key)
        val known = entries[id]
        if (isActive(known)) {
            update(id, "trashed" to 0)
            return id
        }
        val first = records("note").map { it.text("order") }.filter { it.isNotEmpty() }.minOrNull()
        val values = mapOf("key" to keyText(key), "pinned" to false, "tags" to emptyList<String>(), "trashed" to 0, "readOnly" to false, "order" to orderBetween("", first))
        put(listOf((known ?: Entry(Record(id, "share"))).let { it.copy(record = it.record.with(values, clock), dirty = true) }))
        return id
    }

    // Follows a note that got a new id by being shared, for what points to it from outside. Null when it is gone.
    fun current(id: String): String? = if (get(id) != null) id else {
        entries.values.firstOrNull { isActive(it) && it.record.text("was") == id }?.let { sharedNotes(it.record.id).firstOrNull()?.id }
    }

    // People this server lets in, for the admin only. Their keys are here, so a code can be shown again.
    fun people(): List<Record> = records("person").sortedBy { it.number("created") }

    fun addPerson(name: String, key: ByteArray): String =
        create("person", mapOf("name" to name, "key" to keyText(key), "created" to System.currentTimeMillis())).id

    fun personKey(id: String): ByteArray? = get(id)?.let { Base64.getUrlDecoder().decode(it.text("key")) }

    // The notes of a share that have arrived
    fun sharedNotes(share: String) = records("note").filter { entries[it.id]?.space == share }

    // The shares to sync: id -> key
    fun shares(): Map<String, String> = entries.values.filter(::isActive).associate { it.record.id to it.record.text("key") }

    // Removes what belongs to shared notes that were left, from this device only
    fun forgetLeft() {
        fun isLeft(space: String?) = space != null && entries[space] != null && !isActive(entries[space])
        val removed = entries.filterValues { isLeft(it.space) }.keys
        val shares = syncState.shares.filterKeys { !isLeft(it) }
        if (removed.isNotEmpty() || shares.size < syncState.shares.size) {
            entries = entries - removed
            syncState = syncState.copy(shares = shares)
            save(emptyList(), syncState, removed.toList())
            removed.forEach(::forgetVersions)
        }
    }

    // Syncing. space: null = the person's own vault.

    fun stateOf(space: String?): SyncState = if (space == null) syncState else syncState.shares[space] ?: SyncState()

    private fun setState(space: String?, new: SyncState) {
        syncState = if (space == null) new.copy(shares = syncState.shares) else syncState.copy(shares = syncState.shares + (space to new))
    }

    // The `share` records first, so the server gives them lower numbers than the old records of the notes they are about,
    // which are `gone` now. A device that learns of those then knows the share too, see unsentIn.
    fun unsent(space: String?): List<Entry> = unsent().filter { it.space == space }.sortedByDescending { it.record.kind == "share" }

    // Without new notes that have nothing in them yet. They are not sent: one that is closed like that is deleted, and the
    // other devices never need to hear of it.
    fun unsent(): List<Entry> = entries.values.filter { it.dirty && !isBlank(it) }

    private fun isBlank(entry: Entry) =
        entry.seq == 0L && entry.space == null && entry.record.kind == "note" && !entry.record.isGone && isEmpty(entry.record.id)

    // For another server, or one with a new, empty database: everything here counts as unsent. The base of the texts
    // stays: it still tells which ones were not changed here.
    fun startOver(epoch: String?, space: String? = null) {
        setState(space, SyncState(epoch, restarted = true))
        entries = entries.mapValues { (_, entry) -> if (entry.space == space) entry.copy(seq = 0, dirty = true) else entry }
        save(entries.values.toList(), syncState)
    }

    // Its images are marked to be sent again, and its people were told
    fun restartDone() {
        syncState = syncState.copy(restarted = false, shares = syncState.shares.mapValues { it.value.copy(restarted = false) })
        save(emptyList(), syncState)
    }

    // Until their share is here
    private var waitingUnsent = emptyList<Unsent>()

    // Sharing gives a note a new id and deletes the old one. What was written into the old one here and not sent yet would
    // go with it.
    private fun unsentIn(received: List<Pair<Record, Long>>): List<Unsent> = received.filter { (remote) -> remote.isGone }.mapNotNull { (remote) ->
        val entry = entries[remote.id]?.takeIf { it.space == null && it.record.kind == "note" && !it.record.isGone } ?: return@mapNotNull null
        val content = rows(remote.id) + imagesOf(remote.id)
        val body = entry.record.f["body"]
        val isUnsent = entry.dirty && body != null && body.stamp != entry.base?.stamp || content.any { entries[it.id]?.dirty == true }
        if (isUnsent) Unsent(entry.record, content) else null
    }

    // Keeps it as a note of its own once it is clear that the note was shared. One that was deleted stays deleted.
    private fun keepUnsent(changed: MutableMap<String, Entry>) {
        val shared = (entries + changed).values.filter(::isActive).mapTo(mutableSetOf()) { it.record.text("was") }
        val (now, later) = waitingUnsent.partition { it.note.id in shared }
        for (unsent in now) {
            val second = Record(newId(), "note").with(unsent.note.f.mapValues { it.value.value } + ("conflictOf" to unsent.note.id), clock)
            changed[second.id] = Entry(second)
            for (record in unsent.content) {
                val entry = changed[record.id] ?: entries.getValue(record.id)
                if (!entry.record.isGone) {
                    // New here, so the other device has not moved it
                    changed[record.id] = entry.copy(record = entry.record.with(mapOf("note" to second.id), clock), dirty = true)
                } else if (record.kind == "item") {
                    val row = Record(newId(), "item").with(record.f.mapValues { it.value.value } + ("note" to second.id), clock)
                    changed[row.id] = Entry(row)
                }
            }
        }
        waitingUnsent = later
    }

    // received: records of the server with their numbers. accepted: what was sent and stored there.
    // unreadable: ids and numbers of what the server has but nobody can read.
    fun applySync(
        received: List<Pair<Record, Long>>, accepted: List<Pair<Record, Long>>, cursor: Long, space: String? = null,
        unreadable: List<Pair<String, Long>> = emptyList(),
    ) {
        val changed = mutableMapOf<String, Entry>()
        if (space == null) {
            waitingUnsent = waitingUnsent + unsentIn(received)
        }
        // A version that can't be read can't be merged either. The record here counts as built on it from now on, so a
        // change to it replaces that version on the server, instead of being rejected in every round without end.
        for ((id, seq) in unreadable) {
            val entry = entries[id]
            if (entry != null && entry.space == space && entry.seq < seq) {
                changed[id] = entry.copy(seq = seq)
            }
        }
        for ((remote, seq) in received) {
            val known = changed[remote.id] ?: entries[remote.id]
            // Someone in a shared note can't reach the others
            if (known != null && known.space != space) {
                continue
            }
            clock.observe(remote)
            for (entry in receive(known, remote, seq, space)) {
                changed[entry.record.id] = entry
            }
        }
        for ((sent, seq) in accepted) {
            val entry = changed[sent.id] ?: entries.getValue(sent.id)
            changed[sent.id] = entry.copy(seq = seq, base = sent.f["body"], dirty = entry.record != sent)
        }
        keepUnsent(changed)
        setState(space, stateOf(space).copy(cursor = cursor))
        keepingVersions(changed.values) { entries = entries + changed }
        save(changed.values.toList(), syncState)
    }

    // The new entry, and a second one when a text had to be kept twice. That is a note of the person's own, also when the
    // text was a shared one.
    private fun receive(entry: Entry?, remote: Record, seq: Long, space: String?): List<Entry> {
        val theirs = remote.f["body"]
        if (entry == null) {
            return listOf(Entry(remote, seq, dirty = false, base = theirs, space = space))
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
                var values: Map<String, Any?> = loser.f.mapValues { it.value.value } + ("conflictOf" to remote.id)
                val kept = merged.text("body")
                // A list has no text to show, so when one side made a list of the note, the text of the other goes into the second one
                if (merged.text("type") in listOf(CHECKLIST, COUNTER) && kept.isNotEmpty()) {
                    values = values + mapOf("type" to TEXT, "body" to listOf(loser.text("body"), kept).filter { it.isNotEmpty() }.joinToString("\n\n"))
                    merged = merged.with(mapOf("body" to ""), clock)
                }
                second = Record(newId(), "note").with(values, clock)
            }
        }
        return listOfNotNull(Entry(merged, seq, merged != remote, theirs, space), second?.let { Entry(it) })
    }

    private fun Field?.asText() = (this?.value as? JsonPrimitive)?.content.orEmpty()

    private fun bothChangedText(entry: Entry, mine: Field?, theirs: Field?) = entry.dirty && mine != null && theirs != null &&
        mine.value != theirs.value && mine.stamp != entry.base?.stamp && theirs.stamp != entry.base?.stamp &&
        // My own earlier version, stored although its answer never arrived
        mine.stamp.drop(STAMP_TIME) != theirs.stamp.drop(STAMP_TIME)

    // Both devices may have imported the same backup before they were connected. Of notes that are exactly the same, the
    // ones in noteIds go when there is another one.
    fun deleteDoubles(noteIds: Set<String>) {
        fun looks(note: Record) = (listOf("type", "title", "body").map(note::text) + imagesOf(note.id).map { it.id }) to
            rows(note.id).map { row -> listOf("text", "done", "count").map { row.f[it]?.value } }
        val (mine, others) = list().filter { !isShared(it.id) }.partition { it.id in noteIds }
        val known = others.mapTo(mutableSetOf(), ::looks)
        delete(mine.filter { looks(it) in known }.map { it.id })
    }
}
