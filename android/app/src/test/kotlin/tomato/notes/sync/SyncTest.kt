package tomato.notes.sync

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
import tomato.notes.sync.data.CHECKLIST
import tomato.notes.sync.data.Clock
import tomato.notes.sync.data.Http
import tomato.notes.sync.data.Keys
import tomato.notes.sync.data.LinkStore
import tomato.notes.sync.data.Notes
import tomato.notes.sync.data.Pairing
import tomato.notes.sync.data.Problem
import tomato.notes.sync.data.Record
import tomato.notes.sync.data.RefusedException
import tomato.notes.sync.data.Sync
import tomato.notes.sync.data.SyncStatus
import tomato.notes.sync.data.TEXT
import tomato.notes.sync.data.Transport
import tomato.notes.sync.data.importBackup
import tomato.notes.sync.data.mergeText
import tomato.notes.sync.data.newDeviceId
import tomato.notes.sync.data.readPairingCode
import tomato.notes.sync.data.toHex

fun makeCode(server: String, key: ByteArray = ByteArray(32) { it.toByte() }): String {
    val encoder = Base64.getUrlEncoder().withoutPadding()
    val text = "TN1.${encoder.encodeToString(server.toByteArray())}.${encoder.encodeToString(key)}"
    return "$text.${java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).copyOf(4).toHex()}"
}

// Does what worker/src/store.js does, in memory
private class FakeServer : Transport {
    var epoch = "one"
    var requests = 0
    var failure: IOException? = null
    var loseAnswers = 0
    var beforeAnswer: () -> Unit = {}
    private val stored = mutableMapOf<String, Pair<Long, String>>()
    private var seq = 0L

    fun reset() {
        epoch += "+"
        stored.clear()
        seq = 0
    }

    override suspend fun send(pairing: Pairing, keys: Keys, body: String): String {
        failure?.let { throw it }
        requests++
        val answer = answer(Json.parseToJsonElement(body).jsonObject)
        if (loseAnswers > 0) {
            loseAnswers--
            throw IOException("connection lost")
        }
        beforeAnswer().also { beforeAnswer = {} }
        return answer
    }

    private fun answer(request: JsonObject): String {
        fun change(id: String, number: Long, data: String? = null) =
            JsonObject(listOfNotNull("id" to JsonPrimitive(id), "seq" to JsonPrimitive(number), data?.let { "data" to JsonPrimitive(it) }).toMap())

        val changed = mutableListOf<JsonObject>()
        val accepted = mutableListOf<JsonObject>()
        val rejected = mutableListOf<JsonPrimitive>()
        val known = request.getValue("epoch").jsonPrimitive.contentOrNull == epoch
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
                stored[id] = ++seq to push.getValue("data").jsonPrimitive.content
                accepted += change(id, seq)
            }
            cursor = if (more) news[PAGE - 1].value.first else seq
        }
        return JsonObject(
            mapOf(
                "epoch" to JsonPrimitive(epoch), "cursor" to JsonPrimitive(cursor), "more" to JsonPrimitive(more),
                "accepted" to JsonArray(accepted), "rejected" to JsonArray(rejected), "changed" to JsonArray(changed),
            )
        ).toString()
    }

    private companion object {
        const val PAGE = 500
    }
}

private class Link : LinkStore {
    override var code: String? = null
    override var joined: Set<String>? = null
    override var status = SyncStatus()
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

        val pairing = readPairingCode(" ${value("pairingCode")}\n")!!
        assertEquals("https://notes.example.com", pairing.server)
        assertArrayEquals(bytes("vaultKeyHex"), pairing.vaultKey)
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
            assertNull(code, readPairingCode(code))
        }
        assertEquals("http://localhost:8080", readPairingCode(makeCode("http://localhost:8080"))?.server)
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
        assertEquals(SyncStatus(time, Problem.OFFLINE), phone.sync.status)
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

    // Run by tools/cross-check.mjs, which plays the PC with the code of the extension and starts the real Worker
    @Test
    fun `the phone and the PC through the real server`() = runBlocking {
        val code = System.getenv("PAIRING_CODE").orEmpty()
        assumeTrue(code.isNotEmpty())
        val device = Device(Http)
        val wrong = Device(Http)
        wrong.sync.connect(makeCode(readPairingCode(code)!!.server))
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
    }
}
