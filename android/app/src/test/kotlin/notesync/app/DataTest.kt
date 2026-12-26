package notesync.app

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Base64
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import notesync.app.data.Backup
import notesync.app.data.Block
import notesync.app.data.CHECKLIST
import notesync.app.data.COUNTER
import notesync.app.data.Clock
import notesync.app.data.Content
import notesync.app.data.Entry
import notesync.app.data.Field
import notesync.app.data.FromFiles
import notesync.app.data.ImageFiles
import notesync.app.data.Imported
import notesync.app.data.Inline
import notesync.app.data.Item
import notesync.app.data.Keys
import notesync.app.data.MarkdownExport
import notesync.app.data.Notes
import notesync.app.data.NotesFile
import notesync.app.data.PAUSE
import notesync.app.data.Page
import notesync.app.data.Prepared
import notesync.app.data.Record
import notesync.app.data.Storage
import notesync.app.data.SyncState
import notesync.app.data.TEXT
import notesync.app.data.Version
import notesync.app.data.Versions
import notesync.app.data.checkRecord
import notesync.app.data.hasWords
import notesync.app.data.importMarkdown
import notesync.app.data.isNewer
import notesync.app.data.linesWith
import notesync.app.data.marksIn
import notesync.app.data.mergeRecords
import notesync.app.data.needsPassword
import notesync.app.data.newDeviceId
import notesync.app.data.newId
import notesync.app.data.nextTime
import notesync.app.data.openTomatoBackup
import notesync.app.data.orderBetween
import notesync.app.data.parseMarkdown
import notesync.app.data.pathFrom
import notesync.app.data.readMarkdown
import notesync.app.data.rowsIn
import notesync.app.data.searchWords
import notesync.app.data.setTask
import notesync.app.data.tagsIn
import notesync.app.data.versionIn
import notesync.app.data.with
import notesync.app.ui.readQrCode
import notesync.app.ui.savedAs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

const val TOMATO_BACKUP = """{"notes":[
{"id":5,"title":"Second","value":"# Hi\nthere","type":"TYPE_TEXT","path":"","protectionType":-1,"protectionHash":"","sortOrder":2,"tags":"home, work"},
{"id":4,"title":"Shopping","type":"TYPE_CHECKLIST","path":"","protectionType":-1,"protectionHash":"","sortOrder":1,"pinned":1,
"value":"[{\"id\":0,\"dateCreated\":10,\"title\":\"Milk\",\"isDone\":true},{\"id\":1,\"dateCreated\":20,\"title\":\"Bread\",\"isDone\":false}]"},
{"id":6,"title":"Cups","value":"[{\"id\":0,\"title\":\"Coffee\",\"count\":3}]","type":"TYPE_COUNTER","path":"","protectionType":-1,"protectionHash":"","sortOrder":3},
{"id":7,"title":"Broken","value":"[{oops","type":"TYPE_CHECKLIST","path":"","protectionType":-1,"protectionHash":"","sortOrder":4}
],"checklistSorting":[null,0,null,null]}"""

// The notes in the pictures of the README
val DEMO get() = DataTest::class.java.getResource("/demo.notesync")!!.readText()

fun makeBackup(notes: Notes, keys: Keys? = null) = ByteArrayOutputStream().also { Backup(notes).write(it, keys) }.toString("UTF-8")

fun readBackup(notes: Notes, text: String, keys: Keys? = null) = runBlocking { notesync.app.data.importBackup(notes, text.reader().buffered(), keys) }

// Null when it is not a backup
fun importBackup(notes: Notes, text: String): Int? = (readBackup(notes, text) as? Imported.Count)?.notes

fun addImage(notes: Notes, note: String, vararg bytes: Byte): String {
    val id = newId()
    notes.images.save(id, bytes)
    notes.addImage(note, id, Prepared(bytes, "image/png", 4, 3))
    return id
}

class Memory : Storage {
    override val images = ImageFiles(Files.createTempDirectory("images").toFile())
    val saved = mutableMapOf<String, Entry>()
    var sync: SyncState? = null
    val versions = mutableMapOf<String, String>()
    override fun readVersions(note: String) = versions[note]
    override fun writeVersions(note: String, value: String?) {
        if (value == null) versions.remove(note) else versions[note] = value
    }
    override fun save(entries: List<Entry>, sync: SyncState?, removed: List<String>) {
        removed.forEach(saved::remove)
        entries.forEach { saved[it.record.id] = it }
        this.sync = sync ?: this.sync
    }
}

class DataTest {
    private val memory = Memory()
    private val notes = Notes(emptyList(), Clock(newDeviceId()), memory)
    private fun texts(id: String) = notes.rows(id).map { it.text("text") }

    @Test
    fun `the same values as the extension`() {
        val vectors = Json.parseToJsonElement(javaClass.getResource("/vectors.json")!!.readText()).jsonObject
        for (order in vectors.getValue("orders").jsonArray.map { it.jsonArray }) {
            assertEquals(order[2].jsonPrimitive.content, orderBetween(order[0].jsonPrimitive.content, order[1].jsonPrimitive.contentOrNull))
        }
        for ((text, tags) in vectors.getValue("tags").jsonArray.map { it.jsonArray }) {
            assertEquals(tags.jsonArray.map { it.jsonPrimitive.content }, tagsIn(text.jsonPrimitive.content))
        }
        for ((text, rows) in vectors.getValue("rows").jsonArray.map { it.jsonArray }) {
            assertEquals(rows.jsonArray.map { it.jsonArray[0].jsonPrimitive.content to it.jsonArray[1].jsonPrimitive.boolean }, rowsIn(text.jsonPrimitive.content))
        }
        for ((text, rows) in vectors.getValue("noteRows").jsonArray.map { it.jsonArray }) {
            assertEquals(rows.jsonArray.map { it.jsonArray[0].jsonPrimitive.content to it.jsonArray[1].jsonPrimitive.boolean }, rowsIn(text.jsonPrimitive.content, isNote = true))
        }
        fun strings(list: JsonElement) = list.jsonArray.map { it.jsonPrimitive.content }
        for ((texts, typed, isFound, marks) in vectors.getValue("search").jsonArray.map { it.jsonArray }) {
            val words = searchWords(typed.jsonPrimitive.content)
            assertEquals(words.toString(), isFound.jsonPrimitive.boolean, hasWords(strings(texts), words))
            assertEquals(marks.jsonArray.map { it.jsonArray[0].jsonPrimitive.int to it.jsonArray[1].jsonPrimitive.int }, marksIn(strings(texts).first(), words))
        }
        for ((lines, typed, shown) in vectors.getValue("lines").jsonArray.map { it.jsonArray }) {
            assertEquals(strings(shown), linesWith(strings(lines), searchWords(typed.jsonPrimitive.content)))
        }
        for ((name, text, images, note) in vectors.getValue("files").jsonArray.map { it.jsonArray }) {
            val page = readMarkdown(name.jsonPrimitive.content, text.jsonPrimitive.content) { it in strings(images) }
            val expected = note.jsonObject
            val rows = expected["rows"]?.jsonArray?.map { it.jsonArray[0].jsonPrimitive.content to it.jsonArray[1] }.orEmpty()
            assertEquals(expected.getValue("title").jsonPrimitive.content to expected["body"]?.jsonPrimitive?.content, page.content.title to page.content.body)
            assertEquals(rows, page.content.rows.map { it.text to it.state })
            assertEquals(expected.getValue("type").jsonPrimitive.content, page.type)
            assertEquals(strings(expected.getValue("tags")) to strings(expected.getValue("images")), page.tags to page.images)
        }
        for ((version, than, expected) in vectors.getValue("newer").jsonArray.map { it.jsonArray }) {
            assertEquals("$version $than", expected.jsonPrimitive.boolean, isNewer(version.jsonPrimitive.content, than.jsonPrimitive.content))
        }
        val json = vectors.getValue("recordJson").jsonPrimitive.content
        assertEquals(json, Record.fromJson(Json.parseToJsonElement(json)).toJson().toString())
        // Records from outside: which are refused, and which fields are dropped. A stamp counts as too far ahead from 50
        // years after `now`.
        val records = vectors.getValue("records").jsonObject
        val now = records.getValue("now").jsonPrimitive.long
        for ((f, kept) in records.getValue("cases").jsonArray.map { it.jsonArray }) {
            val record = JsonObject(mapOf("id" to JsonPrimitive("0123456789abcdefghij"), "kind" to JsonPrimitive("note"), "f" to f))
            val names = try {
                checkRecord(record, now).f.keys.sorted()
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: NoSuchElementException) {
                null
            }
            assertEquals(f.toString(), (kept as? JsonArray)?.map { it.jsonPrimitive.content }, names)
        }
    }

    @Test
    fun `what comes from others is read with care`() {
        val stamp = "0mk0000000000devicea1"
        // "true" as a text deletes nothing, also not in a record that is stored already
        assertFalse(Record("0123456789abcdefghij", "note", mapOf("gone" to Field(JsonPrimitive("true"), stamp))).isGone)
        // An image is saved under an ending this app knows, whatever its record says
        fun image(type: String) = Record("abcdefghij0123456789", "image", mapOf("type" to Field(JsonPrimitive(type), stamp)))
        assertEquals("notes-abcdef.png" to "image/png", savedAs(image("image/png")))
        assertEquals("notes-abcdef.bin" to "application/octet-stream", savedAs(image("application/vnd.android.package-archive")))
        // A backup is checked like what the server sends
        fun backup(f: String) = """{"format":"notesync","version":1,"encrypted":false}""" + "\n" +
            Base64.getEncoder().encodeToString("""[{"id":"0123456789abcdefghij","kind":"note","f":$f}]""".toByteArray()) + "\n"
        assertEquals(Imported.NotABackup, readBackup(notes, backup("""{"title":["a","zzzzzzzzzzzzzzzzzzzzz"]}""")))
        assertTrue(notes.clock.now() < "2")
        assertEquals(Imported.Count(1), readBackup(notes, backup("""{"title":["a","$stamp"],"body":[5,"$stamp"],"gone":["true","$stamp"]}""")))
        assertEquals(setOf("title"), notes.allRecords().single().f.keys)
    }

    @Test
    fun `older versions, one for each round of editing and before a big loss`() {
        fun text(body: String) = Content("t", body)
        val start = 10 * PAUSE
        var kept = Versions().keep(text("one"), text("one t"), start).keep(text("one t"), text("one two"), start + 1000)
        assertEquals(Versions(start + 1000, listOf(Version(start, text("one")))), kept)
        val long = "x".repeat(200)
        kept = kept.keep(text(long), text(""), start + 2000)
        assertEquals(listOf(long, "one"), kept.list.map { it.content.body })
        assertEquals(kept.list, kept.keep(Content("", ""), text("a"), start + 5 * PAUSE).list)
        assertEquals(kept.list, kept.keep(text(long), text("a"), start + 5 * PAUSE).list)
        for (i in 1..50) {
            kept = kept.keep(text("$i"), text("${i + 1}"), start + 5 * i * PAUSE)
        }
        assertEquals(20, kept.list.size)
        assertEquals(kept.list, Versions.fromJson(kept.toJson()).list)
    }

    @Test
    fun `an overwritten text and deleted rows are brought back`() {
        val text = notes.addText(null, "Title", " first \n")
        notes.update(text, "body" to "y".repeat(300))
        notes.update(text, "body" to "oops")
        assertEquals("y".repeat(300), notes.versions(text).first().content.text)
        notes.restore(text, notes.versions(text).first().content)
        assertEquals("y".repeat(300), notes.get(text)!!.text("body"))
        assertEquals("oops", notes.versions(text).first().content.text)
        // The same after a restart
        assertEquals(notes.versions(text), Notes(memory.saved.values.toList(), Clock(newDeviceId()), memory).versions(text))

        val list = notes.addNote(CHECKLIST, null)
        notes.addText(list, "", "Milk\n${"Bread ".repeat(30)}")
        notes.update(notes.rows(list).first().id, "done" to true)
        val shared = notes.shareNote(list)
        val before = texts(shared)
        notes.update(notes.rows(shared).map { it.id }, "gone" to true)
        notes.restore(shared, notes.versions(shared).first().content)
        assertEquals(before, texts(shared))
        assertEquals(listOf(true, false), notes.rows(shared).map { it.flag("done") })
        notes.delete(listOf(text))
        assertNull(memory.versions[text])
    }

    @Test
    fun `text from another app goes into a note`() {
        val new = notes.addText(null, "A page", "https://a.fi\n")
        assertEquals("A page" to "https://a.fi", notes.get(new)!!.let { it.text("title") to it.text("body") })
        notes.addText(new, "ignored", "more")
        assertEquals("https://a.fi\n\nmore", notes.get(new)!!.text("body"))
        val list = notes.addNote(CHECKLIST, null)
        notes.addText(list, "", "a\n\nb")
        assertEquals(listOf("a", "b"), texts(list))
    }

    @Test
    fun `order keys stay sorted and short`() {
        val keys = mutableListOf<String>()
        repeat(300) { keys.add(orderBetween(keys.lastOrNull().orEmpty(), null)) }
        repeat(300) { keys.add(0, orderBetween("", keys.first())) }
        repeat(2000) { i ->
            val at = i * 7919 % (keys.size - 1)
            keys.add(at + 1, orderBetween(keys[at], keys[at + 1]))
        }
        assertEquals(keys.toSortedSet().toList(), keys)
        assertTrue(keys.maxOf { it.length } <= 20)
    }

    @Test
    fun `stamps go up when the clock goes back`() {
        val times = mutableListOf(1000L, 1000L, 500L, 2000L)
        val clock = Clock("device01") { times.removeAt(0) }
        val stamps = List(4) { clock.now() }
        assertEquals(stamps.toSortedSet().toList(), stamps)
        assertTrue(stamps.all { it.length == 21 })
    }

    @Test
    fun `merging keeps the later change of each field, and deleting wins`() {
        val clock = Clock("device01")
        val start = Record("0123456789abcdefghij", "item").with(mapOf("text" to "a", "done" to false), clock)
        val one = start.with(mapOf("text" to "b"), clock)
        val two = start.with(mapOf("done" to true), clock)
        val merged = mergeRecords(one, two)
        assertEquals(merged.f, mergeRecords(two, one).f)
        assertEquals("b" to true, merged.text("text") to merged.flag("done"))
        val gone = start.with(mapOf("gone" to true), clock)
        assertEquals(setOf("gone"), gone.f.keys)
        assertEquals(gone, mergeRecords(one, gone))
        assertEquals(gone, mergeRecords(gone, two))
        assertTrue(start.with(mapOf("text" to "a"), clock) === start)
    }

    @Test
    fun `rows are added, moved, deleted and brought back`() {
        val id = notes.addNote(CHECKLIST, "home")
        notes.addRows(id, "a\n\n b \nc")
        assertEquals(listOf("a", "b", "c"), texts(id))
        val (a, b, c) = notes.rows(id).map { it.id }
        notes.moveTo(c, listOf(c, a, b))
        assertEquals(listOf("c", "a", "b"), texts(id))
        val bringBack = notes.deleteRow(a)
        assertEquals(listOf("c", "b"), texts(id))
        bringBack()
        assertEquals(listOf("c", "a", "b"), texts(id))
        // The same key twice, as two devices can make it
        notes.update(notes.rows(id).map { it.id }, "order" to "V")
        val ids = notes.rows(id).map { it.id }
        notes.moveTo(ids[2], listOf(ids[0], ids[2], ids[1]))
        assertEquals(listOf(ids[0], ids[2], ids[1]), notes.rows(id).map { it.id })
        assertEquals("[ ] c", notes.plainText(id).lines().single { it.endsWith("c") })
        assertEquals(notes.allRecords().toSet(), memory.saved.values.map { it.record }.toSet())
    }

    @Test
    fun `the bin, empty notes and deleting for good`() {
        val id = notes.addNote(CHECKLIST, null)
        notes.addRows(id, "a")
        val row = notes.rows(id).single().id
        notes.deleteIfEmpty(id)
        notes.update(id, "trashed" to System.currentTimeMillis())
        assertEquals(0 to 1, notes.list().size to notes.bin().size)
        // Read again now, and again after 31 days
        assertEquals(1, Notes(memory.saved.values.toList(), Clock("device02"), Memory()).bin().size)
        notes.update(id, "trashed" to System.currentTimeMillis() - 31L * 24 * 60 * 60 * 1000)
        val later = Notes(memory.saved.values.toList(), Clock("device02"), Memory())
        assertEquals(1, later.bin().size)
        later.emptyOldBin()
        assertTrue(later.bin().isEmpty() && later.records("item").isEmpty())
        notes.delete(listOf(id))
        notes.update(row, "text" to "changed later")
        assertNull(notes.get(id))
        assertNull(notes.get(row))
        val empty = notes.addNote(TEXT, null)
        notes.deleteIfEmpty(empty)
        assertTrue(notes.list().isEmpty())
    }

    @Test
    fun `a Tomato Notes backup is imported once`() {
        assertEquals(4, importBackup(notes, TOMATO_BACKUP))
        val list = notes.list()
        assertEquals(listOf("Shopping" to CHECKLIST, "Second" to TEXT, "Cups" to COUNTER, "Broken" to TEXT), list.map { it.text("title") to it.text("type") })
        assertTrue(list[0].flag("pinned") && !list[1].flag("pinned"))
        assertEquals(listOf("home", "work"), notes.tags())
        assertEquals("[{oops", list[3].text("body"))
        assertEquals(listOf("Milk" to true, "Bread" to false), notes.rows(list[0].id).map { it.text("text") to it.flag("done") })
        assertEquals(3L, notes.rows(list[2].id).single().number("count"))
        assertTrue(notes.matches(list[0], searchWords("bREAD")) && !notes.matches(list[1], searchWords("bread")))
        assertEquals(0, importBackup(notes, TOMATO_BACKUP))
    }

    @Test
    fun `an encrypted Tomato Notes backup opens with its password`() {
        val salt = ByteArray(16) { it.toByte() }
        val iv = ByteArray(12) { it.toByte() }
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec("päss".toCharArray(), salt, 310_000, 256)).encoded
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }
        val file = "ENC3:" + Base64.getEncoder().encodeToString(salt + iv + cipher.doFinal(TOMATO_BACKUP.toByteArray()))
        assertTrue(needsPassword(file) && !needsPassword(TOMATO_BACKUP))
        assertEquals(TOMATO_BACKUP, openTomatoBackup(file, "päss"))
        for ((text, password) in listOf(file to "wrong", file to "", "ENC3:abc" to "x", "ENC3:%%" to "x")) {
            assertNull(openTomatoBackup(text, password))
        }
    }

    @Test
    fun `a backup of this app comes back complete`() {
        importBackup(notes, TOMATO_BACKUP)
        val backup = makeBackup(notes)
        val other = Notes(emptyList(), Clock("device02"), Memory())
        assertEquals(4, importBackup(other, backup))
        assertEquals(notes.allRecords().toSet(), other.allRecords().toSet())
        assertEquals(0, importBackup(other, backup))
        for (wrong in listOf("", "hello", "{}", "[1]", """{"format":"notesync"}""", "{\"format\":\"notesync\",\"encrypted\":false}\nW10x")) {
            assertNull(wrong, importBackup(other, wrong))
        }
    }

    @Test
    fun `a backup is encrypted with the pairing code, and brings images back`() {
        val note = notes.addNote(TEXT, null)
        notes.update(note, "title" to "Secret")
        val image = addImage(notes, note, 1, 2, 3)
        val keys = Keys(ByteArray(32) { 5 })
        val backup = makeBackup(notes, keys)
        assertFalse("Secret" in backup || "Secret" in String(Base64.getDecoder().decode(backup.lines()[1])))
        val memory = Memory()
        val other = Notes(emptyList(), Clock("device02"), memory)
        assertEquals(Imported.Locked, readBackup(other, backup))
        assertEquals(Imported.Locked, readBackup(other, backup, Keys(ByteArray(32))))
        assertTrue(other.list().isEmpty())
        assertEquals(Imported.Count(1), readBackup(other, backup, keys))
        assertEquals(notes.allRecords().toSet(), other.allRecords().toSet())
        assertEquals(listOf<Byte>(1, 2, 3), other.images.read(image)!!.toList())
        assertEquals(listOf(image), other.images.unsent())
        // Cut off in the middle of the image: the notes are still there
        val third = Notes(emptyList(), Clock("device03"), Memory())
        assertEquals(Imported.Count(1), readBackup(third, backup.dropLast(10), keys))
        assertFalse(third.images.has(image))
    }

    @Test
    fun `images go with their note, and their files after that`() {
        val note = notes.addNote(TEXT, null)
        val image = addImage(notes, note, 1)
        notes.deleteIfEmpty(note)
        assertEquals(listOf(image), notes.imagesOf(note).map { it.id })
        notes.images.keepOnly(setOf(image))
        assertTrue(notes.images.has(image))
        notes.delete(listOf(note))
        assertNull(notes.get(image))
        notes.images.keepOnly(emptySet())
        assertTrue(!notes.images.has(image) && notes.images.unsent().isEmpty())
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { notes.images.file("../../notes.db") }
    }

    @Test
    fun `a reminder that repeats comes back`() {
        fun at(month: Int, day: Int, hour: Int = 9, year: Int = 2026) = LocalDateTime.of(year, month, day, hour, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val start = at(1, 31)
        assertEquals(at(2, 1), nextTime(start, "day", start))
        assertEquals(at(2, 14), nextTime(start, "week", at(2, 8)))
        assertEquals(at(2, 28), nextTime(start, "month:31", start))
        assertEquals(at(3, 31), nextTime(at(2, 28), "month:31", at(2, 28, 10)))
        assertEquals(at(2, 28, year = 2029), nextTime(at(2, 29, year = 2028), "year", at(2, 29, year = 2028)))
        assertEquals(listOf(0L, 0L, 0L, 0L), listOf("", "month:0", "hour", "month").map { nextTime(start, it, start) })

        val id = notes.addNote(CHECKLIST, null)
        notes.addRows(id, "Kitchen")
        notes.update(notes.rows(id).single().id, "done" to true)
        notes.update(id, "remind" to start, "repeat" to "week")
        assertEquals(at(2, 7), notes.finishReminder(id, start + 1))
        assertFalse(notes.rows(id).single().flag("done"))
        notes.update(id, "repeat" to "")
        assertEquals(0L, notes.finishReminder(id))
        assertEquals(0L, notes.get(id)!!.number("remind"))
    }

    @Test
    fun `links between notes find them by title and follow a new one`() {
        assertEquals(Block.Paragraph(listOf(Inline.Text("see "), Inline.NoteLink("Plan B"), Inline.Text("."))), parseMarkdown("see [[Plan B]].").first())
        val plan = notes.addNote(TEXT, null)
        notes.update(plan, "title" to "Plan [B]")
        val other = notes.addNote(TEXT, null)
        notes.update(other, "title" to "Other", "body" to "a [[plan b]] b [[Else]] `x`")
        assertEquals(plan, notes.findByTitle("PLAN B")?.id)
        assertNull(notes.findByTitle("Plan"))
        notes.update(plan, "title" to "Final")
        notes.renameLinks("Plan [B]", "Final")
        assertEquals("a [[Final]] b [[Else]] `x`", notes.get(other)!!.text("body"))
        // Still another one with the old title: the links stay with that
        notes.update(notes.addNote(TEXT, null), "title" to "Final")
        notes.update(plan, "title" to "New")
        notes.renameLinks("Final", "New")
        assertEquals("a [[Final]] b [[Else]] `x`", notes.get(other)!!.text("body"))
    }

    @Test
    fun `the scanner reads a pairing code from a camera picture`() {
        val code = makeCode("https://notes.example.com")
        val (stride, width, height) = listOf(1344, 1280, 720)
        val qr = QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 400, 400)
        fun picture(isTurned: Boolean) = ByteArray(stride * height) { i ->
            val x = i % stride - 500
            val y = i / stride - 150
            val isDark = x in 0..<400 && y in 0..<400 && if (isTurned) qr[y, 399 - x] else qr[x, y]
            (if (isDark) 40 else 200).toByte()
        }
        assertEquals(code, readQrCode(picture(false), stride, width, height))
        // The sensor lies on its side in most phones
        assertEquals(code, readQrCode(picture(true), stride, width, height))
        assertNull(readQrCode(ByteArray(stride * height) { 90 }, stride, width, height))
    }

    @Test
    fun markdown() {
        fun one(text: String) = parseMarkdown(text).first()
        fun text(text: String) = Inline.Text(text)
        assertEquals(Block.Heading(2, listOf(text("Title"))), one("## Title ##"))
        assertEquals(
            Block.Paragraph(
                listOf(
                    text("a "), Inline.Bold(listOf(text("b"))), text(" "), Inline.Italic(listOf(text("c"))), text(" "),
                    Inline.Struck(listOf(text("d"))), text(" "), Inline.Code("e*"),
                )
            ),
            one("a **b** *c* ~~d~~ `e*`"),
        )
        assertEquals(Block.Paragraph(listOf(text("one"), text("\n"), text("two"))), one("one\ntwo"))
        assertEquals(
            Block.Items(null, listOf(Item(listOf(text("a")), nested = listOf(Block.Items(null, listOf(Item(listOf(text("b"))))))), Item(listOf(text("c")), true, line = 2))),
            one("- a\n  - b\n- [x] c"),
        )
        assertEquals(Block.Items(3, listOf(Item(listOf(text("x"))), Item(listOf(text("y"))))), one("3. x\n4. y"))
        assertEquals(Block.Code("<b>"), one("```\n<b>\n```"))
        assertEquals(Block.Quote(listOf(Block.Paragraph(listOf(text("q"))))), one("> q"))
        assertEquals(Block.Rule, one("---"))
        val link = "https://a.fi/x_y_z"
        assertEquals(Block.Paragraph(listOf(text("see "), Inline.Link(link, listOf(text(link))), text("."))), one("see $link."))
        assertEquals(Block.Paragraph(listOf(text("[x](javascript:alert)"))), one("[x](javascript:alert)"))
        assertEquals(Block.Paragraph(listOf(text("snake_case_name"))), one("snake_case_name"))
    }

    @Test
    fun `ticking a task in a text`() {
        val text = "# Plan\n```\n- [ ] code\n```\n- [ ] one\n  - [x] two\n\n> text\n> 1. [ ] three\n- [ ]\n"
        fun linesOf(blocks: List<Block>): List<Int> = blocks.flatMap { block ->
            when (block) {
                is Block.Items -> block.items.flatMap { listOfNotNull(it.line) + linesOf(it.nested) }
                is Block.Quote -> linesOf(block.content)
                else -> emptyList()
            }
        }
        assertEquals(listOf(4, 5, 8), linesOf(parseMarkdown(text)))
        assertEquals(text.replace("[ ] one", "[x] one"), setTask(text, 4, true))
        assertEquals(text.replace("[x] two", "[ ] two"), setTask(text, 5, false))
        assertEquals(text.replace("[ ] three", "[x] three"), setTask(text, 8, true))
        assertEquals(text, setTask(text, 0, true))
        assertEquals(text, setTask(text, 99, true))
    }

    @Test
    fun `all notes as Markdown files`() {
        notes.update(notes.addNote(TEXT, null), "title" to "gone", "trashed" to 1)
        notes.addNote(TEXT, null)
        val cups = notes.addNote(COUNTER, null)
        notes.update(cups, "title" to "CON")
        notes.addRows(cups, "Cups")
        notes.update(notes.rows(cups).single().id, "count" to 3)
        val list = notes.addNote(CHECKLIST, null)
        notes.update(list, "title" to "a/b: \"c\"?")
        notes.addRows(list, "[x] Milk\n[ ] Bread")
        notes.update(notes.addNote(TEXT, null), "body" to "# Trip\nmore")
        notes.update(notes.addNote(TEXT, null), "title" to "trip", "body" to "text", "tags" to listOf("a", "b\"c"))
        val out = ByteArrayOutputStream()
        MarkdownExport(notes).write(out)
        val files = mutableListOf<Pair<String, String>>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            generateSequence { zip.nextEntry }.forEach { files += it.name to zip.readBytes().decodeToString() }
        }
        assertEquals(
            listOf(
                "trip.md" to "---\ntags: [\"a\",\"b\\\"c\"]\n---\n\n# trip\n\ntext\n",
                "Trip 2.md" to "---\ntitle: \"\"\n---\n\n# Trip\nmore\n",
                "a b c.md" to "# a/b: \"c\"?\n\n- [x] Milk\n- [ ] Bread\n",
                "CON_.md" to "---\ntype: counter\n---\n\n# CON\n\n- Cups: 3\n",
                "Untitled.md" to "\n",
            ),
            files,
        )
    }

    @Test
    fun `the export comes back complete, once`() {
        notes.update(notes.addNote(TEXT, null), "body" to "# Trip\nmore")
        notes.update(notes.addNote(TEXT, null), "title" to "Tasks", "body" to "- [ ] a\n- [x] b")
        val cups = notes.addNote(COUNTER, "x")
        notes.update(cups, "title" to "Cups")
        notes.addRows(cups, "Tea: green")
        notes.update(notes.rows(cups).single().id, "count" to 3)
        notes.addRows(notes.addNote(CHECKLIST, null), "[x] Milk\n[ ] Bread")
        val out = ByteArrayOutputStream()
        MarkdownExport(notes).write(out)
        val file = NotesFile("notes.zip") { ByteArrayInputStream(out.toByteArray()) }
        val other = Notes(emptyList(), Clock(newDeviceId()), Memory())
        fun shown(notes: Notes) = notes.list().map { note ->
            listOf(note.text("title"), note.text("type"), note.text("body"), note.list("tags")) to notes.rows(note.id).map { Triple(it.text("text"), it.flag("done"), it.number("count")) }
        }
        runBlocking {
            assertEquals(FromFiles(4, 0), importMarkdown(other, listOf(file)))
            assertEquals(shown(notes), shown(other))
            assertEquals(FromFiles(0, 0), importMarkdown(other, listOf(file)))
            assertEquals(FromFiles(0, 0), importMarkdown(notes, listOf(file)))
            // Without a word only the images tell notes apart
            val page = Page(Content("", ""), TEXT, emptyList(), listOf("images/1.png"))
            assertEquals(2, other.addNotes(listOf(page, page)).filterNotNull().size)
            val own = addImage(other, other.addNote(TEXT, null), 1)
            assertEquals(listOf(null), other.addNotes(listOf(page.copy(images = listOf("images/$own.png")))))
            val broken = NotesFile("x.zip") { ByteArrayInputStream(ByteArray(50)) }
            val single = NotesFile("Hi.md") { ByteArrayInputStream("hello".toByteArray()) }
            assertEquals(FromFiles(1, 2), importMarkdown(other, listOf(broken, single, NotesFile("gone.md") { null })))
        }
        assertEquals("hello", other.findByTitle("Hi")!!.text("body"))
        assertEquals("img/my cat+.png", pathFrom("a/b.md", "../img/my%20cat+.png"))
    }

    @Test
    fun `a text becomes a checklist and back`() {
        val id = notes.addNote(TEXT, "home")
        notes.update(id, "title" to "Shopping", "body" to "# Food\n- [x] Milk\nBread", "pinned" to true)
        val before = notes.convert(id)
        assertEquals(Content("Shopping", "# Food\n- [x] Milk\nBread"), before)
        assertEquals(listOf("Food" to false, "Milk" to true, "Bread" to false), notes.rows(id).map { it.text("text") to it.flag("done") })
        assertEquals(listOf(CHECKLIST, "", true, listOf("home")), notes.get(id)!!.run { listOf(text("type"), text("body"), flag("pinned"), list("tags")) })
        assertEquals(before, notes.versions(id).first().content)
        val list = notes.convert(id)
        assertEquals("- [ ] Food\n- [x] Milk\n- [ ] Bread", notes.get(id)!!.text("body"))
        assertTrue(notes.rows(id).isEmpty())
        // Typed when it was still a list
        notes.addRows(id, "Tea ")
        assertEquals("- [ ] Food\n- [x] Milk\n- [ ] Bread\nTea", notes.get(id)!!.text("body"))
        notes.showHiddenRows()
        assertEquals("- [ ] Food\n- [x] Milk\n- [ ] Bread\nTea", notes.get(id)!!.text("body"))
        // From a device that still had the list
        notes.adopt(listOf("Eggs", "Milk").map { Record(newId(), "item").with(mapOf("note" to id, "text" to it, "done" to false, "order" to it), Clock(newDeviceId())) })
        notes.showHiddenRows()
        assertEquals("- [ ] Food\n- [x] Milk\n- [ ] Bread\nTea\n- [ ] Eggs", notes.get(id)!!.text("body"))
        assertTrue(notes.rows(id).isEmpty())
        notes.restore(id, list)
        assertEquals(CHECKLIST to listOf("Food", "Milk", "Bread"), notes.get(id)!!.text("type") to texts(id))
        notes.restore(id, before)
        assertEquals(TEXT to before.body, notes.get(id)!!.let { it.text("type") to it.text("body") })
        assertTrue(notes.rows(id).isEmpty())
    }

    @Test
    fun `rows move to another list and back, also to a shared one`() {
        fun add(title: String, rows: String) = notes.addNote(CHECKLIST, null).also { notes.update(it, "title" to title); notes.addRows(it, rows) }
        val week = add("Week", "[x] a\n[ ] b\n[ ] c")
        val later = add("Later", "x")
        val shared = notes.shareNote(add("Shared", "y"))
        for (target in listOf(later, shared)) {
            val before = texts(target)
            val back = notes.moveRows(notes.rows(week).take(2).map { it.id to null } + ("gone" to null), target)
            assertEquals(listOf("c") to before + listOf("a", "b"), texts(week) to texts(target))
            assertTrue(notes.rows(target).single { it.text("text") == "a" }.flag("done"))
            // In the vault of its note, and only there
            assertTrue(notes.rows(target).all { notes.spaceOf(it.id) == notes.spaceOf(target) })
            assertEquals(5, notes.records("item").count { it.text("text") in listOf("a", "b", "c", "x", "y") })
            notes.moveRows(back, week)
            assertEquals(listOf("a", "b", "c") to before, texts(week) to texts(target))
        }
        // Lists that can't take or give rows by now
        val row = listOf(notes.rows(week).first().id to null)
        for ((id, change) in listOf(later to ("trashed" to 1), shared to ("readOnly" to true), week to ("readOnly" to true))) {
            notes.update(id, change)
            assertTrue(notes.moveRows(row, if (id == week) add("New", "z") else id).isEmpty())
        }
        assertTrue(notes.moveRows(row, "gone").isEmpty())
        assertEquals(listOf("a", "b", "c"), texts(week))
    }

    @Test
    fun `tags for several notes, and the version in a release`() {
        val (open, locked) = List(2) { notes.addNote(TEXT, "Home") }
        notes.update(locked, "readOnly" to true)
        notes.addTags(listOf(open, locked, "gone"), listOf("home", "new", "New"))
        assertEquals(listOf("Home", "new") to listOf("Home"), notes.get(open)!!.list("tags") to notes.get(locked)!!.list("tags"))
        // The number of the file counts, not the one of the tag
        assertEquals("0.1.60", versionIn("""{"tag_name":"v9.9","assets":[{"name":"Notes-extension_0.10.0.zip"},{"name":"Notes_0.1.60.apk"}]}"""))
        // From before the app got its new name
        assertEquals("0.1.60", versionIn("""{"assets":[{"name":"NoteSync-extension_0.10.0.zip"},{"name":"NoteSync_0.1.60.apk"}]}"""))
        assertEquals("", versionIn("""{"tag_name":"v9.9","assets":[{"name":"Notes-extension_0.10.0.zip"}]}"""))
        assertEquals(listOf(null, null, null), listOf("""{"message":"no"}""", "oops{", """{"tag_name":"v0.1.60"}""").map(::versionIn))
    }

    @Test
    fun `the notes that link to one`() {
        fun add(title: String, body: String) = notes.addNote(TEXT, null).also { notes.update(it, "title" to title, "body" to body) }
        val plan = add("The [plan]", "")
        val from = add("A", "see [[the  plan]] and [[The plan]]")
        add("B", "The plan")
        notes.update(add("C", "[[The plan]]"), "trashed" to 1)
        assertEquals(listOf(from), notes.linksTo(plan, "The [plan]").map { it.id })
        assertTrue(notes.linksTo(from, "A").isEmpty() && notes.linksTo(from, "").isEmpty())
        // Links open the first of two with the same title
        val twin = add("The plan", "")
        assertEquals(0 to 1, notes.linksTo(plan, "The [plan]").size to notes.linksTo(twin, "The plan").size)
    }

    @Test(timeout = 20_000)
    fun `Markdown reads odd and long texts`() {
        listOf("*".repeat(20_000), "**a".repeat(5_000), "[".repeat(20_000), "- ".repeat(5_000), "> ".repeat(300) + "x", "-".repeat(20_000), "word ".repeat(40_000), "- a\n".repeat(5_000))
            .forEach(::parseMarkdown)
        assertFalse(parseMarkdown("x").isEmpty())
    }
}
