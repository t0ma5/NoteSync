package tomato.notes.sync.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

private const val MAX_PUSH = 100
private const val MAX_PUSH_CHARS = 1_500_000
// The server takes no bigger record. One like that waits here and must not hold up the others.
private const val MAX_RECORD_CHARS = 1_500_000
private const val MAX_ROUNDS = 200
private const val MAX_SHARES = 40
private const val WAIT_AFTER_CHANGE = 2_000L
private const val TIMEOUT = 30_000

enum class Problem { OFFLINE, REFUSED, UNREADABLE, TOO_LONG, SHARE_REFUSED }

enum class Joined { ADDED, NOT_YET, INCOMPLETE, PAIRING_CODE, OTHER_SERVER }

// admin: may add and remove people, as the server says
data class SyncStatus(val time: Long? = null, val problem: Problem? = null, val admin: Boolean = false)

class RefusedException : IOException("The server refused the code")

// Sends a request to the server and returns its answer, or throws
fun interface Transport {
    suspend fun send(pairing: Pairing, keys: Keys, body: String): String
}

val Http = Transport { pairing, keys, body ->
    withContext(Dispatchers.IO) {
        val connection = URL("${pairing.server}/v1/${keys.vault}/sync").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = TIMEOUT
            connection.readTimeout = TIMEOUT
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer ${keys.token}")
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toByteArray()) }
            when (val status = connection.responseCode) {
                200 -> connection.inputStream.use { it.readBytes().decodeToString() }
                401, 403, 404 -> throw RefusedException()
                else -> throw IOException("Status $status")
            }
        } finally {
            connection.disconnect()
        }
    }
}

// What is remembered between starts: the pairing code, and the notes that were here before, until the first sync is through
interface LinkStore {
    var code: String?
    var joined: Set<String>?
    var status: SyncStatus
}

// Talks to the server. Everything works without it; sync() catches up. Notes are only touched on the main thread.
class Sync(private val notes: Notes, private val store: LinkStore, private val scope: CoroutineScope, private val transport: Transport = Http) {
    var isLinked by mutableStateOf(store.code != null)
        private set
    var status by mutableStateOf(store.status)
        private set

    private val turn = Mutex()
    private var waiting: Job? = null

    init {
        notes.onChange = {
            waiting?.cancel()
            waiting = scope.launch {
                delay(WAIT_AFTER_CHANGE)
                // Not to be cancelled by the next change once it runs
                scope.launch { sync() }
            }
        }
    }

    // Returns false when the code can't be read. The notes stay when another server is chosen.
    suspend fun connect(code: String): Boolean {
        if (readCode(PAIRING, code) == null) {
            return false
        }
        turn.withLock {
            notes.startOver(null)
            store.joined = notes.records("note").mapTo(mutableSetOf()) { it.id }
            store.code = code.trim()
            show(SyncStatus())
            isLinked = true
        }
        sync()
        return true
    }

    private fun pairing() = store.code?.let { readCode(PAIRING, it) }

    // What to give to someone else for a shared note
    fun shareCode(noteId: String): String? = notes.shareKey(noteId)?.let { key -> pairing()?.let { makeCode(SHARING, it.server, key) } }

    suspend fun join(code: String): Joined {
        val shared = readCode(SHARING, code) ?: return if (readCode(PAIRING, code) != null) Joined.PAIRING_CODE else Joined.INCOMPLETE
        if (shared.server != pairing()?.server) {
            return Joined.OTHER_SERVER
        }
        val share = notes.joinShare(shared.vaultKey)
        sync()
        return if (notes.sharedNotes(share).isEmpty()) Joined.NOT_YET else Joined.ADDED
    }

    // People. The server refuses this from everyone but the admin.

    fun personCode(id: String): String? = notes.personKey(id)?.let { key -> pairing()?.let { makeCode(PAIRING, it.server, key) } }

    // Returns the id of the new person, or null when the server could not be reached
    suspend fun addPerson(name: String): String? {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val keys = Keys(key)
        val tokenHash = MessageDigest.getInstance("SHA-256").digest(keys.token.toByteArray()).toHex()
        val person = JsonObject(mapOf("vault" to JsonPrimitive(keys.vault), "tokenHash" to JsonPrimitive(tokenHash)))
        return if (changePeople(add = listOf(person))) notes.addPerson(name, key) else null
    }

    suspend fun removePerson(id: String): Boolean {
        val vault = Keys(notes.personKey(id) ?: return false).vault
        return changePeople(remove = listOf(JsonPrimitive(vault))).also { if (it) notes.update(id, "gone" to true) }
    }

    private suspend fun changePeople(add: List<JsonObject> = emptyList(), remove: List<JsonPrimitive> = emptyList()): Boolean = turn.withLock {
        val pairing = pairing() ?: return@withLock false
        val people = JsonObject(mapOf("add" to JsonArray(add), "remove" to JsonArray(remove)))
        try {
            val answer = transport.send(pairing, Keys(pairing.vaultKey), JsonObject(mapOf("people" to people)).toString())
            Json.parseToJsonElement(answer).jsonObject["people"]?.jsonPrimitive?.booleanOrNull == true
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    suspend fun disconnect() = turn.withLock {
        store.code = null
        store.joined = null
        show(SyncStatus())
        isLinked = false
    }

    suspend fun sync() = turn.withLock {
        val pairing = pairing() ?: return@withLock
        val result = Result()
        val problem = try {
            val keys = Keys(pairing.vaultKey)
            exchange(pairing, keys, result)
            store.joined?.let { joined ->
                notes.deleteDoubles(joined)
                exchange(pairing, keys, result)
                store.joined = null
            }
            when {
                result.unreadable > 0 -> Problem.UNREADABLE
                result.tooLong.isNotEmpty() -> Problem.TOO_LONG
                result.refused > 0 -> Problem.SHARE_REFUSED
                else -> null
            }
        } catch (_: RefusedException) {
            Problem.REFUSED
        } catch (_: IOException) {
            Problem.OFFLINE
        } catch (_: IllegalArgumentException) {
            // An answer that isn't one of our server, for example the login page of a hotel
            Problem.OFFLINE
        } catch (_: NoSuchElementException) {
            Problem.OFFLINE
        }
        val failed = problem == Problem.OFFLINE || problem == Problem.REFUSED
        show(if (failed) status.copy(problem = problem) else SyncStatus(System.currentTimeMillis(), problem, result.admin))
    }

    private fun show(new: SyncStatus) {
        status = new
        store.status = new
    }

    private class Change(val record: Record, val base: Long, val data: String)

    private class Result {
        var unreadable = 0
        var refused = 0
        var admin = false
        // Record id -> the version of it that is too long to be sent
        val tooLong = mutableMapOf<String, Record>()
    }

    // One vault in a request: the person's own (space = null) or that of a shared note
    private class Part(val space: String?, val keys: Keys, val state: SyncState, val unsent: List<Entry>) {
        val pushed = mutableListOf<Change>()

        fun toJson(): JsonObject {
            val access = if (space == null) emptyMap() else mapOf("vault" to JsonPrimitive(keys.vault), "token" to JsonPrimitive(keys.token))
            val push = pushed.map {
                JsonObject(mapOf("id" to JsonPrimitive(it.record.id), "base" to JsonPrimitive(it.base), "data" to JsonPrimitive(it.data)))
            }
            return JsonObject(access + mapOf("epoch" to (state.epoch?.let(::JsonPrimitive) ?: JsonNull), "since" to JsonPrimitive(state.cursor), "push" to JsonArray(push)))
        }
    }

    // The limits are for the whole request
    private fun encryptChanges(parts: List<Part>, tooLong: MutableMap<String, Record>) {
        var count = 0
        var chars = 0
        for (part in parts) {
            for (entry in part.unsent) {
                val record = entry.record
                if (tooLong[record.id] == record) {
                    continue
                }
                if (count == MAX_PUSH) {
                    return
                }
                val data = part.keys.encrypt(record)
                if (data.length > MAX_RECORD_CHARS) {
                    tooLong[record.id] = record
                    continue
                }
                tooLong -= record.id
                if (count > 0 && chars + data.length > MAX_PUSH_CHARS) {
                    return
                }
                part.pushed += Change(record, entry.seq, data)
                count++
                chars += data.length
            }
        }
    }

    // The own vault and all shared ones go into the same request, so many shared notes don't mean many requests
    private suspend fun exchange(pairing: Pairing, keys: Keys, result: Result) {
        val settled = mutableSetOf<String?>()
        val broken = mutableSetOf<String>()
        fun hasUnsent(space: String?) = notes.unsent(space).any { result.tooLong[it.record.id] != it.record }
        fun openShares() = notes.shares().filterKeys { it !in broken && (it !in settled || hasUnsent(it)) }
        notes.forgetLeft()

        repeat(MAX_ROUNDS) {
            val parts = mutableListOf(Part(null, keys, notes.stateOf(null), notes.unsent(null)))
            for ((space, key) in openShares().entries.take(MAX_SHARES)) {
                val shareKey = try {
                    Base64.getUrlDecoder().decode(key).takeIf { it.size == 32 }
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (shareKey == null) {
                    broken += space
                    result.unreadable++
                } else {
                    parts += Part(space, Keys(shareKey), notes.stateOf(space), notes.unsent(space))
                }
            }
            withContext(Dispatchers.Default) { encryptChanges(parts, result.tooLong) }
            val shares = if (parts.size > 1) mapOf("shares" to JsonArray(parts.drop(1).map { it.toJson() })) else emptyMap()
            val body = JsonObject(parts.first().toJson() + shares).toString()
            val answer = Json.parseToJsonElement(transport.send(pairing, keys, body)).jsonObject
            val answers = listOf(answer) + if (parts.size > 1) answer.getValue("shares").jsonArray.map { it.jsonObject } else emptyList()
            result.admin = answer["admin"]?.jsonPrimitive?.booleanOrNull == true
            require(answers.size == parts.size) { "Not one answer for each part" }

            for ((part, partAnswer) in parts.zip(answers)) {
                if (part.space != null && partAnswer["refused"]?.jsonPrimitive?.booleanOrNull == true) {
                    broken += part.space
                    result.refused++
                } else {
                    apply(part, partAnswer, settled, result)
                }
            }
            if (null in settled && !hasUnsent(null) && openShares().isEmpty()) {
                // Left on another device, as this sync just told
                notes.forgetLeft()
                return
            }
        }
        throw IOException("Sync did not settle")
    }

    private suspend fun apply(part: Part, answer: JsonObject, settled: MutableSet<String?>, result: Result) {
        fun field(name: String) = requireNotNull(answer[name]) { "No $name in the answer" }

        val epoch = field("epoch").jsonPrimitive
        require(epoch.isString) { "No epoch in the answer" }
        if (epoch.content != part.state.epoch) {
            notes.startOver(epoch.content, part.space)
            settled -= part.space
            return
        }
        val received = withContext(Dispatchers.Default) {
            field("changed").jsonArray.map { it.jsonObject }.mapNotNull { change ->
                val id = change.getValue("id").jsonPrimitive.content
                try {
                    part.keys.decrypt(id, change.getValue("data").jsonPrimitive.content) to change.getValue("seq").jsonPrimitive.long
                } catch (_: GeneralSecurityException) {
                    null
                } catch (_: RuntimeException) {
                    null
                }
            }
        }
        result.unreadable += field("changed").jsonArray.size - received.size
        val sent = part.pushed.associate { it.record.id to it.record }
        val accepted = field("accepted").jsonArray.map { it.jsonObject }
            .map { sent.getValue(it.getValue("id").jsonPrimitive.content) to it.getValue("seq").jsonPrimitive.long }
        notes.applySync(received, accepted, field("cursor").jsonPrimitive.long, part.space)
        if (field("more").jsonPrimitive.boolean) settled -= part.space else settled += part.space
    }
}
