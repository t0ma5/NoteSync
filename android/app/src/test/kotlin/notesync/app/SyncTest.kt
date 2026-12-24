package notesync.app

import java.io.File
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import notesync.app.data.CHECKLIST
import notesync.app.data.Clock
import notesync.app.data.Field
import notesync.app.data.Http
import notesync.app.data.Joined
import notesync.app.data.Keys
import notesync.app.data.LinkStore
import notesync.app.data.Notes
import notesync.app.data.PAIRING
import notesync.app.data.Pairing
import notesync.app.data.Problem
import notesync.app.data.Record
import notesync.app.data.RefusedException
import notesync.app.data.SHARING
import notesync.app.data.Sync
import notesync.app.data.SyncStatus
import notesync.app.data.TEXT
import notesync.app.data.Transport
import notesync.app.data.ImageAnswer
import notesync.app.data.Imported
import notesync.app.data.makeCode
import notesync.app.data.mergeText
import notesync.app.data.newDeviceId
import notesync.app.data.readCode
import notesync.app.data.toHex

fun makeCode(server: String, key: ByteArray = ByteArray(32) { it.toByte() }): String {
    val encoder = Base64.getUrlEncoder().withoutPadding()
    val text = "TN1.${encoder.encodeToString(server.toByteArray())}.${encoder.encodeToString(key)}"
    return "$text.${java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).copyOf(4).toHex()}"
}

// Does what worker/src/ does, in memory
class FakeServer : Transport {
    private class Vault(var epoch: String = "one") {
        val stored = mutableMapOf<String, Pair<Long, String>>()
        val images = mutableMapOf<String, ByteArray>()
        var seq = 0L
    }

    private val vaults = mutableMapOf<String, Vault>()
    val refused = mutableSetOf<String>()
    val people = mutableSetOf<String>()
    var requests = 0
    var failure: IOException? = null
    var loseAnswers = 0
    var beforeAnswer: () -> Unit = {}

    fun reset() = vaults.replaceAll { _, old -> Vault(old.epoch + "+") }

    fun images() = vaults.values.flatMap { it.images.values }

    override suspend fun image(pairing: Pairing, keys: Keys, method: String, id: String, share: Keys?, bytes: ByteArray?): ImageAnswer {
        failure?.let { throw it }
        requests++
        val images = vaults.getOrPut((share ?: keys).vault) { Vault() }.images
        if (method == "PUT") {
            images[id] = bytes!!
            return ImageAnswer(200)
        }
        return images[id]?.let { ImageAnswer(200, it) } ?: ImageAnswer(404)
    }

    override suspend fun send(pairing: Pairing, keys: Keys, body: String): String {
        failure?.let { throw it }
        requests++
        val request = Json.parseToJsonElement(body).jsonObject
        val isAdmin = keys.vault == ADMIN
        request["people"]?.jsonObject?.let { change ->
            if (!isAdmin) throw RefusedException()
            people += change.getValue("add").jsonArray.map { it.jsonObject.getValue("vault").jsonPrimitive.content }
            people -= change.getValue("remove").jsonArray.map { it.jsonPrimitive.content }.toSet()
            return """{"people":true}"""
        }
        val shares = request["shares"]?.jsonArray.orEmpty().map { it.jsonObject }.map { share ->
            val vault = share.getValue("vault").jsonPrimitive.content
            if (vault in refused) JsonObject(mapOf("refused" to JsonPrimitive(true))) else answer(vault, share)
        }
        val answer = JsonObject(answer(keys.vault, request) + mapOf("shares" to JsonArray(shares), "admin" to JsonPrimitive(isAdmin))).toString()
        if (loseAnswers > 0) {
            loseAnswers--
            throw IOException("connection lost")
        }
        beforeAnswer().also { beforeAnswer = {} }
        return answer
    }

    private fun answer(name: String, request: JsonObject): JsonObject {
        fun change(id: String, number: Long, data: String? = null) =
            JsonObject(listOfNotNull("id" to JsonPrimitive(id), "seq" to JsonPrimitive(number), data?.let { "data" to JsonPrimitive(it) }).toMap())

        val vault = vaults.getOrPut(name) { Vault() }
        val stored = vault.stored
        val changed = mutableListOf<JsonObject>()
        val accepted = mutableListOf<JsonObject>()
        val rejected = mutableListOf<JsonPrimitive>()
        val known = request.getValue("epoch").jsonPrimitive.contentOrNull == vault.epoch
        var cursor = 0L
        var more = false
        if (known) {
            val since = request.getValue("since").jsonPrimitive.long
            val news = stored.entries.filter { it.value.first > since }.sortedBy { it.value.first }
            more = news.size > PAGE
            news.take(PAGE).forEach { (id, value) -> changed += change(id, value.first, value.second) }
            for (push in request.getValue("push").jsonArray.map { it.jsonObject }) {
                val id = push.getValue("id").jsonPrimitive.content
                if ((stored[id]?.first ?: 0) != push.getValue("base").jsonPrimitive.long) {
                    rejected += JsonPrimitive(id)
                    continue
                }
                stored[id] = ++vault.seq to push.getValue("data").jsonPrimitive.content
                accepted += change(id, vault.seq)
                if ("drop" in push) vault.images -= id
            }
            cursor = if (more) news[PAGE - 1].value.first else vault.seq
        }
        return JsonObject(
            mapOf(
                "epoch" to JsonPrimitive(vault.epoch), "cursor" to JsonPrimitive(cursor), "more" to JsonPrimitive(more),
                "accepted" to JsonArray(accepted), "rejected" to JsonArray(rejected), "changed" to JsonArray(changed),
            )
        )
    }

    private companion object {
        const val PAGE = 500
        val ADMIN = Keys(ByteArray(32) { it.toByte() }).vault
    }
}

private class Link : LinkStore {
    override var code: String? = null
    override var joined: Set<String>? = null
    override var status = SyncStatus()
    override var imageFailures: String? = null
}

private class Device(transport: Transport, scope: CoroutineScope = CoroutineScope(StandardTestDispatcher())) {
    val memory = Memory()
    val link = Link()
    val notes = Notes(emptyList(), Clock(newDeviceId()), memory)
    val sync = Sync(notes, link, scope, transport)

    fun contents() = notes.allRecords().associate { record -> record.id to record.f.mapValues { it.value.value } }
    fun bodies() = notes.records("note").map { it.text("body") }.sorted()
    fun addText(body: String) = notes.addNote(TEXT, null).also { notes.update(it, "body" to body) }
}

private val CODE = makeCode("https://notes.example.com")
private val FRIEND_CODE = makeCode("https://notes.example.com", ByteArray(32) { 7 })

class SyncTest {
    private val server = FakeServer()
    private val pc = Device(server)
    private val phone = Device(server)

    private suspend fun connect() {
        assertTrue(pc.sync.connect(CODE))
        assertTrue(phone.sync.connect(CODE))
        syncAll()
    }

    private suspend fun syncAll() {
        pc.sync.sync()
        phone.sync.sync()
        pc.sync.sync()
        assertNull(pc.sync.status.problem)
        assertNull(phone.sync.status.problem)
        assertEquals(pc.contents(), phone.contents())
        // What is stored is what is shown, and nothing waits
        for (device in listOf(pc, phone)) {
            assertEquals(device.notes.allRecords().toSet(), device.memory.saved.values.map { it.record }.toSet())
            assertTrue(device.memory.saved.values.none { it.dirty })
            assertEquals(device.notes.syncState, device.memory.sync)
        }
    }

    @Test
    fun `the same keys, code and encryption as the extension`() {
        val vectors = Json.parseToJsonElement(javaClass.getResource("/vectors.json")!!.readText()).jsonObject
        fun value(name: String) = vectors.getValue(name).jsonPrimitive.content
        fun bytes(name: String) = value(name).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        val pairing = readCode(PAIRING, " ${value("pairingCode")}\n")!!
        assertEquals("https://notes.example.com", pairing.server)
        assertArrayEquals(bytes("vaultKeyHex"), pairing.vaultKey)
        assertArrayEquals(bytes("vaultKeyHex"), readCode(SHARING, value("sharingCode"))!!.vaultKey)
        assertEquals(value("sharingCode"), makeCode(SHARING, pairing.server, pairing.vaultKey))
        assertNull(readCode(SHARING, value("pairingCode")))
        val keys = Keys(pairing.vaultKey)
        assertEquals(value("token") to value("vault"), keys.token to keys.vault)
        val record = Record.fromJson(Json.parseToJsonElement(value("recordJson")))
        assertEquals(value("data"), keys.encrypt(record, bytes("ivHex")))
        assertEquals(record, keys.decrypt(record.id, value("data")))
        assertThrows(Exception::class.java) { keys.decrypt("0123456789abcdefghik", value("data")) }
        assertThrows(Exception::class.java) { Keys(ByteArray(32)).decrypt(record.id, value("data")) }
        // Never the same twice
        assertFalse(keys.encrypt(record) == keys.encrypt(record))
    }

    @Test
    fun `wrong pairing codes are refused`() {
        val wrong = listOf("", "TN1", CODE.dropLast(1), CODE.replace("TN1", "TN2"), CODE.replaceFirst("AAEC", "AAED"), makeCode("http://notes.example.com"), makeCode("notes"), makeCode("https://a.fi", ByteArray(31)))
        for (code in wrong) {
            assertNull(code, readCode(PAIRING, code))
        }
        assertEquals("http://localhost:8080", readCode(PAIRING, makeCode("http://localhost:8080"))?.server)
        assertFalse(runBlocking { phone.sync.connect("TN1.x") })
        assertFalse(phone.sync.isLinked)
    }

    @Test
    fun `texts are merged line by line`() {
        assertEquals("A\nb\nC", mergeText("a\nb\nc", "A\nb\nc", "a\nb\nC"))
        assertEquals("0\na\nb\nc", mergeText("a\nb", "0\na\nb", "a\nb\nc"))
        assertEquals("b", mergeText("a\nb\nc", "b\nc", "a\nb"))
        assertEquals("same", mergeText("a", "same", "same"))
        assertEquals("b", mergeText("a", "a", "b"))
        assertNull(mergeText("a", "b", "c"))
        val long = List(5_000) { "line $it" }
        assertEquals((listOf("x") + long + "y").joinToString("\n"), mergeText(long.joinToString("\n"), (listOf("x") + long).joinToString("\n"), (long + "y").joinToString("\n")))
    }

    @Test
    fun `changes on both sides come together`() = runBlocking {
        connect()
        val list = pc.notes.addNote(CHECKLIST, "home")
        pc.notes.addRows(list, "Milk 🥛\nBread")
        val text = pc.addText("one\ntwo\nthree")
        syncAll()
        val row = phone.notes.rows(list).first().id
        phone.notes.update(row, "done" to true)
        phone.notes.update(text, "body" to "one\ntwo\nthree\nfour")
        pc.notes.update(row, "text" to "Oat milk")
        pc.notes.update(text, "body" to "ONE\ntwo\nthree")
        syncAll()
        assertEquals("Oat milk" to true, pc.notes.get(row)!!.run { text("text") to flag("done") })
        assertEquals(listOf("", "ONE\ntwo\nthree\nfour"), phone.bodies())
        // The same line: both texts stay
        phone.notes.update(text, "body" to "from the phone")
        pc.notes.update(text, "body" to "from the PC")
        syncAll()
        assertEquals(listOf("", "from the PC", "from the phone"), phone.bodies())
        assertEquals(text, phone.notes.records("note").single { it.text("conflictOf").isNotEmpty() }.text("conflictOf"))
        // Deleting for good wins over an edit
        pc.notes.delete(listOf(list))
        phone.notes.update(row, "text" to "edited")
        syncAll()
        assertTrue(phone.notes.get(list) == null && phone.notes.get(row) == null)
    }

    @Test
    fun `lost answers and edits during a sync lose nothing`() = runBlocking {
        connect()
        val id = pc.addText("first")
        syncAll()
        pc.notes.update(id, "body" to "second")
        server.loseAnswers = 1
        pc.sync.sync()
        assertEquals(Problem.OFFLINE, pc.sync.status.problem)
        pc.notes.update(id, "body" to "third")
        server.beforeAnswer = { pc.notes.update(id, "body" to "fourth") }
        syncAll()
        assertEquals(listOf("fourth"), phone.bodies())
    }

    @Test
    fun `what is changed offline waits, and a refused code is told`() = runBlocking {
        connect()
        val time = phone.sync.status.time
        server.failure = IOException("offline")
        phone.addText("written offline")
        phone.sync.sync()
        assertEquals(SyncStatus(time, Problem.OFFLINE, admin = true), phone.sync.status)
        assertEquals(phone.sync.status, phone.link.status)
        server.failure = RefusedException()
        phone.sync.sync()
        assertEquals(Problem.REFUSED, phone.sync.status.problem)
        server.failure = null
        syncAll()
        assertEquals(listOf("written offline"), pc.bodies())
    }

    @Test
    fun `an answer that is not from the server counts as offline`() = runBlocking {
        for (answer in listOf("", "<html>Sign in</html>", "[]", "{}", """{"epoch":null}""", """{"epoch":"one","changed":7}""", """{"epoch":"one","cursor":1,"more":false,"changed":[],"accepted":[{"id":"x","seq":1}]}""")) {
            val device = Device({ _, _, _ -> answer })
            device.addText("kept")
            device.notes.startOver("one")
            device.sync.connect(CODE)
            device.notes.startOver("one")
            device.sync.sync()
            assertEquals(answer, Problem.OFFLINE, device.sync.status.problem)
            assertEquals(listOf("kept"), device.bodies())
        }
    }

    @Test
    fun `a new server database gets everything back`() = runBlocking {
        connect()
        val id = pc.addText("old")
        syncAll()
        pc.notes.update(id, "body" to "new")
        server.reset()
        syncAll()
        assertEquals(listOf("new"), phone.bodies())
    }

    @Test
    fun `the same backup on both devices gives each note once`() = runBlocking {
        importBackup(pc.notes, TOMATO_BACKUP)
        importBackup(phone.notes, TOMATO_BACKUP)
        val cups = phone.notes.list().single { it.text("title") == "Cups" }
        phone.notes.update(cups.id, "title" to "My cups")
        connect()
        assertEquals(listOf("Broken", "Cups", "My cups", "Second", "Shopping"), pc.notes.list().map { it.text("title") }.sorted())
        assertNull(phone.link.joined)
        // Disconnecting keeps the notes, connecting again gives none twice
        phone.sync.disconnect()
        assertFalse(phone.sync.isLinked)
        val requests = server.requests
        phone.sync.sync()
        assertEquals(requests, server.requests)
        assertEquals(5, phone.notes.list().size)
        connect()
        assertEquals(5, pc.notes.list().size)
    }

    @Test
    fun `many rows arrive complete, and nothing new is one request`() = runBlocking {
        connect()
        val id = pc.notes.addNote(CHECKLIST, null)
        pc.notes.addRows(id, List(1200) { "row $it" }.joinToString("\n"))
        syncAll()
        assertEquals(List(1200) { "row $it" }, phone.notes.rows(id).map { it.text("text") })
        val requests = server.requests
        phone.sync.sync()
        assertEquals(1, server.requests - requests)
    }

    @Test
    fun `a note that is too long stays here and holds nothing up`() = runBlocking {
        connect()
        val id = pc.addText("x".repeat(1_200_000))
        pc.addText("short")
        pc.sync.sync()
        phone.sync.sync()
        assertEquals(Problem.TOO_LONG, pc.sync.status.problem)
        assertEquals(listOf("short"), phone.bodies())
        pc.notes.update(id, "body" to "shorter")
        syncAll()
        assertEquals(listOf("short", "shorter"), phone.bodies())
    }

    @Test
    fun `rows added to a note that was deleted for good go too`() = runBlocking {
        connect()
        val id = pc.notes.addNote(CHECKLIST, null)
        pc.notes.update(id, "title" to "a")
        syncAll()
        pc.notes.delete(listOf(id))
        phone.notes.addRows(id, "late")
        syncAll()
        val restarted = Notes(phone.memory.saved.values.toList(), Clock(newDeviceId()), phone.memory)
        assertTrue(restarted.records("item").isEmpty())
    }

    @Test
    fun `quick changes go out together after a pause`() = runTest {
        val device = Device(server, backgroundScope)
        device.sync.connect(CODE)
        val requests = server.requests
        val id = device.addText("a")
        delay(1_000)
        device.notes.update(id, "body" to "ab")
        delay(1_500)
        assertEquals(requests, server.requests)
        while (device.notes.unsent().isNotEmpty()) {
            delay(100)
        }
        assertEquals(1, server.requests - requests)
    }

    private val friend = Device(server)

    // Shares a list of the PC with a friend, who has a vault of their own. Returns its id.
    private suspend fun share(): String {
        connect()
        friend.sync.connect(FRIEND_CODE)
        val list = pc.notes.addNote(CHECKLIST, "home")
        pc.notes.update(list, "title" to "Shopping", "pinned" to true)
        pc.notes.addRows(list, "Milk")
        pc.addText("private")
        syncAll()
        val id = pc.notes.shareNote(list)
        assertNull(pc.notes.get(list))
        syncAll()
        assertEquals(Joined.ADDED, friend.sync.join(pc.sync.shareCode(id)!!))
        return id
    }

    private suspend fun syncGroup() {
        syncAll()
        friend.sync.sync()
        syncAll()
        friend.sync.sync()
        assertNull(friend.sync.status.problem)
    }

    @Test
    fun `a friend sees the shared note and nothing else`() = runBlocking {
        val id = share()
        assertEquals(listOf("Shopping"), friend.notes.list().map { it.text("title") })
        assertFalse(friend.memory.saved.values.toString().let { "private" in it || "home" in it })
        friend.notes.update(friend.notes.rows(id).single().id, "done" to true)
        friend.notes.addRows(id, "Eggs")
        friend.notes.update(id, "tags" to listOf("theirs"), "title" to "Groceries")
        syncGroup()
        for (device in listOf(pc, phone, friend)) {
            assertEquals(listOf("Milk" to true, "Eggs" to false), device.notes.rows(id).map { it.text("text") to it.flag("done") })
            assertEquals("Groceries", device.notes.get(id)!!.text("title"))
            assertTrue(device.notes.isShared(id))
        }
        assertEquals(listOf("home") to true, phone.notes.get(id)!!.run { list("tags") to flag("pinned") })
        assertEquals(listOf("theirs") to false, friend.notes.get(id)!!.run { list("tags") to flag("pinned") })
        // A row that is deleted and brought back stays in the shared note
        val bringBack = friend.notes.deleteRow(friend.notes.rows(id).last().id)
        bringBack()
        syncGroup()
        assertEquals(listOf("Milk", "Eggs"), phone.notes.rows(id).map { it.text("text") })
        // Everything is there after a restart
        val restarted = Notes(friend.memory.saved.values.toList(), Clock(newDeviceId()), Memory(), friend.memory.sync!!)
        assertEquals(friend.notes.list(), restarted.list())
    }

    @Test
    fun `deleting a shared note only leaves it, and the code brings it back`() = runBlocking {
        val id = share()
        val code = pc.sync.shareCode(id)!!
        pc.notes.update(id, "trashed" to 5)
        pc.notes.delete(listOf(id))
        syncGroup()
        assertTrue(pc.notes.get(id) == null && phone.notes.get(id) == null)
        assertFalse("Shopping" in phone.memory.saved.values.toString())
        assertEquals(listOf("Shopping"), friend.notes.list().map { it.text("title") })
        assertEquals(Joined.ADDED, phone.sync.join(code))
        syncGroup()
        assertEquals(listOf("Milk"), pc.notes.rows(id).map { it.text("text") })
    }

    @Test
    fun `only the admin adds and removes people`() = runBlocking {
        share()
        assertTrue(pc.sync.status.admin && !friend.sync.status.admin)
        val anna = phone.sync.addPerson("Anna")!!
        syncGroup()
        assertEquals(listOf("Anna"), pc.notes.people().map { it.text("name") })
        val code = readCode(PAIRING, pc.sync.personCode(anna)!!)!!
        assertEquals(setOf(Keys(code.vaultKey).vault), server.people)
        assertFalse("Anna" in makeBackup(pc.notes))
        assertNull(friend.sync.addPerson("Eve"))
        assertTrue(friend.notes.people().isEmpty())
        server.failure = IOException("offline")
        assertFalse(pc.sync.removePerson(anna))
        assertEquals(1, pc.notes.people().size)
        server.failure = null
        assertTrue(pc.sync.removePerson(anna))
        assertTrue(server.people.isEmpty() && pc.notes.people().isEmpty())
    }

    @Test
    fun `what points to a note follows it when it is shared`() = runBlocking {
        connect()
        val id = pc.addText("a")
        syncAll()
        val shared = pc.notes.shareNote(id)
        syncAll()
        assertEquals(shared, phone.notes.current(id))
        assertEquals(shared, phone.notes.current(shared))
        phone.notes.delete(listOf(shared))
        assertNull(phone.notes.current(id))
    }

    @Test
    fun `wrong codes and refused shares hold nothing up`() = runBlocking {
        val id = share()
        assertEquals(Joined.PAIRING_CODE, friend.sync.join(CODE))
        assertEquals(Joined.INCOMPLETE, friend.sync.join("TNS1.x"))
        assertEquals(Joined.OTHER_SERVER, friend.sync.join(makeCode(SHARING, "https://other.example.com", ByteArray(32))))
        assertEquals(Joined.NOT_YET, friend.sync.join(makeCode(SHARING, "https://notes.example.com", ByteArray(32))))
        server.refused += Keys(pc.notes.shareKey(id)!!).vault
        pc.notes.update(id, "title" to "waits")
        pc.addText("goes out")
        pc.sync.sync()
        assertEquals(Problem.SHARE_REFUSED, pc.sync.status.problem)
        phone.sync.sync()
        assertTrue("goes out" in phone.bodies())
    }

    @Test
    fun `many shared notes are one request, and the server can lose everything`() = runBlocking {
        share()
        repeat(45) { pc.notes.shareNote(pc.addText("n$it")) }
        syncGroup()
        assertEquals(47, phone.notes.list().size)
        server.reset()
        syncGroup()
        assertEquals(47 to 1, phone.notes.list().size to friend.notes.list().size)
        val requests = server.requests
        friend.sync.sync()
        assertEquals(1, server.requests - requests)
        // A backup keeps them shared
        val fresh = Device(server)
        assertEquals(47, importBackup(fresh.notes, makeBackup(pc.notes)))
        assertEquals(0, importBackup(pc.notes, makeBackup(pc.notes)))
        fresh.sync.connect(CODE)
        assertEquals(47, fresh.notes.list().size)
    }

    @Test
    fun `images reach every device and those they are shared with`() = runBlocking {
        val note = share()
        val image = addImage(pc.notes, note, 1, 2, 3)
        val own = pc.addText("mine")
        val second = addImage(pc.notes, own, 4)
        syncGroup()
        syncGroup()
        for (device in listOf(phone, friend)) {
            assertEquals(listOf<Byte>(1, 2, 3), device.notes.images.read(image)!!.toList())
        }
        assertTrue(phone.notes.images.has(second) && !friend.notes.images.has(second))
        assertTrue(pc.notes.images.unsent().isEmpty() && server.images().none { 1.toByte() == it[0] && it.size == 3 })

        // Sharing moves them
        val moved = pc.notes.shareNote(own, pc.notes.copyImages(own)!!)
        syncGroup()
        syncGroup()
        val new = pc.notes.imagesOf(moved).single().id
        assertTrue(new != second && phone.notes.images.has(new))
        assertEquals(2, server.images().size)

        // A new server gets them again
        server.reset()
        syncGroup()
        assertEquals(2, server.images().size)
        pc.notes.update(image, "gone" to true)
        syncGroup()
        assertTrue(server.images().size == 1 && friend.notes.imagesOf(note).isEmpty())
    }

    @Test
    fun `what was written into a note that another device shared meanwhile stays`() = runBlocking {
        connect()
        val text = pc.addText("old")
        val list = pc.notes.addNote(CHECKLIST, null)
        pc.notes.update(list, "title" to "Shopping")
        pc.notes.addRows(list, "Milk")
        val deleted = pc.addText("x")
        syncAll()
        phone.notes.update(text, "body" to "written on the train")
        phone.notes.addRows(list, "Bread")
        phone.notes.update(deleted, "body" to "y")
        pc.notes.shareNote(text)
        pc.notes.shareNote(list)
        pc.notes.delete(listOf(deleted))
        syncAll()
        syncAll()
        for (device in listOf(pc, phone)) {
            val seen = device.notes.records("note").map { note -> Triple(note.text("body"), device.notes.isShared(note.id), device.notes.rows(note.id).map { it.text("text") }.sorted()) }
            val expected = setOf(
                Triple("old", true, emptyList()), Triple("written on the train", false, emptyList()),
                Triple("", true, listOf("Milk")), Triple("", false, listOf("Bread", "Milk")),
            )
            assertEquals(expected to 4, seen.toSet() to seen.size)
        }
    }

    @Test
    fun `an image that is missing on the server is not asked for all the time`() = runBlocking {
        connect()
        val id = pc.addText("a")
        val image = addImage(pc.notes, id, 1)
        pc.notes.images.markSent(image)
        syncAll()
        val requests = server.requests
        phone.sync.sync()
        assertEquals(1, server.requests - requests)
        assertNull(phone.sync.status.problem)
        // Also not after a restart of the app
        val restarted = Sync(phone.notes, phone.link, CoroutineScope(StandardTestDispatcher()), server)
        restarted.sync()
        assertEquals(2, server.requests - requests)
        // Another server may have it: after connecting it is asked for again, and missing again
        assertTrue(phone.link.imageFailures!!.startsWith(image))
        restarted.disconnect()
        assertNull(phone.link.imageFailures)
        restarted.connect(CODE)
        assertTrue(phone.link.imageFailures!!.startsWith(image))
    }

    @Test
    fun `a new note with nothing in it is not sent, and one the server has goes to the bin when it is left empty`() = runBlocking {
        connect()
        val empty = pc.notes.addNote(TEXT, "home")
        val list = pc.notes.addNote(CHECKLIST, null)
        assertTrue(pc.notes.unsent().isEmpty())
        val requests = server.requests
        pc.sync.sync()
        phone.sync.sync()
        assertEquals(2, server.requests - requests)
        assertTrue(phone.notes.list().isEmpty())
        // Closed like that, it is gone for good. One row is enough to be sent.
        pc.notes.deleteIfEmpty(empty)
        assertNull(pc.notes.get(empty))
        pc.notes.addRows(list, "Milk")
        pc.notes.deleteIfEmpty(list)
        syncAll()
        assertEquals(listOf(list), phone.notes.list().map { it.id })

        // Emptied again after it was sent, and written into on the phone before the PC hears of it
        val id = pc.addText("x")
        syncAll()
        pc.notes.update(id, "body" to "")
        syncAll()
        phone.notes.update(id, "body" to "written on the phone")
        phone.sync.sync()
        val now = System.currentTimeMillis()
        pc.notes.deleteIfEmpty(id, now)
        pc.notes.deleteIfEmpty(id, now + 1)
        syncAll()
        for (device in listOf(pc, phone)) {
            assertEquals("written on the phone" to now, device.notes.get(id)!!.run { text("body") to number("trashed") })
        }
        // Not a shared one
        val shared = pc.notes.shareNote(pc.addText("a"))
        pc.notes.update(shared, "body" to "")
        pc.notes.deleteIfEmpty(shared)
        assertEquals(0L, pc.notes.get(shared)!!.number("trashed"))
    }

    @Test
    fun `the share goes out before the old note is deleted, so unsent rows survive a restart in between`() = runBlocking {
        connect()
        val list = pc.notes.addNote(CHECKLIST, null)
        pc.notes.addRows(list, List(120) { "row $it" }.joinToString("\n"))
        syncAll()
        phone.notes.addRows(list, "written on the phone")
        pc.notes.shareNote(list)
        // Too much for one request, and only the first one gets through
        server.beforeAnswer = { server.failure = IOException("connection lost") }
        pc.sync.sync()
        assertEquals(Problem.OFFLINE, pc.sync.status.problem)
        server.failure = null
        phone.sync.sync()
        // Android stops the app
        val notes = Notes(phone.memory.saved.values.toList(), Clock(newDeviceId()), phone.memory, phone.memory.sync!!)
        val restarted = Sync(notes, phone.link, CoroutineScope(StandardTestDispatcher()), server)
        pc.sync.sync()
        restarted.sync()
        assertNull(restarted.status.problem)
        assertTrue(notes.records("item").any { it.text("text") == "written on the phone" && notes.get(it.text("note")) != null })
    }

    // Puts a record on the server as a changed app could. base: the number of the version it replaces.
    private suspend fun push(record: Record, base: Long) {
        val pairing = readCode(PAIRING, CODE)!!
        val keys = Keys(pairing.vaultKey)
        val change = JsonObject(mapOf("id" to JsonPrimitive(record.id), "base" to JsonPrimitive(base), "data" to JsonPrimitive(keys.encrypt(record))))
        server.send(pairing, keys, JsonObject(mapOf("epoch" to JsonPrimitive("one"), "since" to JsonPrimitive(0), "push" to JsonArray(listOf(change)))).toString())
    }

    @Test
    fun `a stamp from too far ahead is not taken, and a version that can not be read is replaced`() = runBlocking {
        connect()
        val id = pc.addText("a")
        syncAll()
        // The highest stamp there is: after that one no device could make a higher one
        push(Record(id, "note", mapOf("title" to Field(JsonPrimitive("frozen"), "z".repeat(21)))), pc.memory.saved.getValue(id).seq)
        phone.sync.sync()
        assertEquals(Problem.UNREADABLE, phone.sync.status.problem)
        assertEquals("a", phone.notes.get(id)!!.text("body"))
        phone.notes.update(id, "body" to "b")
        assertTrue(phone.notes.get(id)!!.f.getValue("body").stamp < "2")
        // Built on the version nobody can read, so it is taken and not rejected without end
        val requests = server.requests
        phone.sync.sync()
        assertEquals(1, server.requests - requests)
        syncAll()
        assertEquals("b" to "", pc.notes.get(id)!!.run { text("body") to text("title") })
    }

    // Run by tools/cross-check.mjs, which plays the PC with the code of the extension and starts the real Worker
    @Test
    fun `the phone and the PC through the real server`() = runBlocking {
        val code = System.getenv("PAIRING_CODE").orEmpty()
        assumeTrue(code.isNotEmpty())
        val device = Device(Http)
        val wrong = Device(Http)
        wrong.sync.connect(makeCode(readCode(PAIRING, code)!!.server))
        assertEquals(Problem.REFUSED, wrong.sync.status.problem)

        assertTrue(device.sync.connect(code))
        assertNull(device.sync.status.problem)
        val list = device.notes.list().single { it.text("title") == "Shopping" }
        assertEquals(List(700) { "row $it 🍅" }, device.notes.rows(list.id).map { it.text("text") })
        val plan = device.notes.list().single { it.text("title") == "Plan" }
        assertEquals("one\ntwo\nthree", plan.text("body"))
        device.notes.update(plan.id, "body" to "one\ntwo\nthree, from the phone")
        device.notes.update(device.notes.rows(list.id).first().id, "done" to true)
        device.notes.addRows(list.id, "Added on the phone ğüşı")
        device.addText("New on the phone")
        device.sync.sync()
        assertNull(device.sync.status.problem)
        assertTrue(device.notes.unsent().isEmpty())
        val party = device.notes.list().single { it.text("title") == "Party" }
        assertTrue(device.notes.isShared(party.id) && party.list("tags") == listOf("mine"))

        // An image from the PC, one to the PC, and a backup of each for the other
        val folder = File(System.getenv("EXCHANGE_FOLDER")!!)
        assertEquals(List(2000) { (it * 7).toByte() }, device.notes.images.read(device.notes.imagesOf(plan.id).single().id)!!.toList())
        addImage(device.notes, plan.id, 9, 8, 7)
        device.sync.sync()
        assertTrue(device.notes.images.unsent().isEmpty())
        val fresh = Device(Http)
        val keys = Keys(readCode(PAIRING, code)!!.vaultKey)
        assertEquals(Imported.Count(3), readBackup(fresh.notes, File(folder, "pc.notesync").readText(), keys))
        assertTrue(fresh.notes.images.has(fresh.notes.imagesOf(plan.id).single().id))
        File(folder, "phone.notesync").writeText(makeBackup(device.notes, keys))

        // Someone else, who only got the code of that note
        val other = Device(Http)
        other.sync.connect(System.getenv("FRIEND_CODE"))
        assertEquals(Joined.ADDED, other.sync.join(System.getenv("SHARING_CODE")))
        assertEquals(listOf("Party"), other.notes.list().map { it.text("title") })
        assertEquals(listOf("Cake"), other.notes.rows(party.id).map { it.text("text") })
        other.notes.addRows(party.id, "From the friend")
        other.notes.update(other.notes.rows(party.id).first().id, "done" to true)
        other.sync.sync()
        assertNull(other.sync.status.problem)
        device.sync.sync()
        assertEquals(listOf("Cake", "From the friend"), device.notes.rows(party.id).map { it.text("text") })
    }
}
