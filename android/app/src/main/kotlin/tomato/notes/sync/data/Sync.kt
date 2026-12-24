package tomato.notes.sync.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.GeneralSecurityException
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

private const val MAX_PUSH = 100
private const val MAX_PUSH_CHARS = 1_500_000
// The server takes no bigger record. One like that waits here and must not hold up the others.
private const val MAX_RECORD_CHARS = 1_500_000
private const val MAX_ROUNDS = 200
private const val WAIT_AFTER_CHANGE = 2_000L
private const val TIMEOUT = 30_000

enum class Problem { OFFLINE, REFUSED, UNREADABLE, TOO_LONG }

data class SyncStatus(val time: Long? = null, val problem: Problem? = null)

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
        if (readPairingCode(code) == null) {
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

    suspend fun disconnect() = turn.withLock {
        store.code = null
        store.joined = null
        show(SyncStatus())
        isLinked = false
    }

    suspend fun sync() = turn.withLock {
        val pairing = store.code?.let(::readPairingCode) ?: return@withLock
        val problem = try {
            val keys = Keys(pairing.vaultKey)
            var unreadable = exchange(pairing, keys)
            store.joined?.let { joined ->
                notes.deleteDoubles(joined)
                unreadable += exchange(pairing, keys)
                store.joined = null
            }
            when {
                unreadable > 0 -> Problem.UNREADABLE
                // Only what is too long can be left; anything typed just now follows by itself
                notes.unsent().any { keys.encrypt(it.record).length > MAX_RECORD_CHARS } -> Problem.TOO_LONG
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
        show(SyncStatus(if (failed) status.time else System.currentTimeMillis(), problem))
    }

    private fun show(new: SyncStatus) {
        status = new
        store.status = new
    }

    private class Change(val record: Record, val base: Long, val data: String)

    // Those that are too long go into tooLong
    private fun encryptChanges(unsent: List<Entry>, keys: Keys, tooLong: MutableSet<Record>): List<Change> {
        val changes = mutableListOf<Change>()
        var chars = 0
        for (entry in unsent) {
            val data = keys.encrypt(entry.record)
            if (data.length > MAX_RECORD_CHARS) {
                tooLong += entry.record
                continue
            }
            if (changes.size == MAX_PUSH || (changes.isNotEmpty() && chars + data.length > MAX_PUSH_CHARS)) {
                break
            }
            changes += Change(entry.record, entry.seq, data)
            chars += data.length
        }
        return changes
    }

    // Returns how many records could not be read
    private suspend fun exchange(pairing: Pairing, keys: Keys): Int {
        var unreadable = 0
        repeat(MAX_ROUNDS) {
            val before = notes.syncState
            val unsent = notes.unsent()
            val tooLong = mutableSetOf<Record>()
            val pushed = withContext(Dispatchers.Default) { encryptChanges(unsent, keys, tooLong) }
            val request = JsonObject(
                mapOf(
                    "epoch" to (before.epoch?.let(::JsonPrimitive) ?: JsonNull),
                    "since" to JsonPrimitive(before.cursor),
                    "push" to JsonArray(pushed.map {
                        JsonObject(mapOf("id" to JsonPrimitive(it.record.id), "base" to JsonPrimitive(it.base), "data" to JsonPrimitive(it.data)))
                    }),
                )
            )
            val answer = Json.parseToJsonElement(transport.send(pairing, keys, request.toString())).jsonObject
            fun field(name: String) = requireNotNull(answer[name]) { "No $name in the answer" }

            val epoch = field("epoch").jsonPrimitive.content
            if (epoch != before.epoch) {
                notes.startOver(epoch)
                return@repeat
            }
            val received = withContext(Dispatchers.Default) {
                field("changed").jsonArray.map { it.jsonObject }.mapNotNull { change ->
                    val id = change.getValue("id").jsonPrimitive.content
                    try {
                        keys.decrypt(id, change.getValue("data").jsonPrimitive.content) to change.getValue("seq").jsonPrimitive.long
                    } catch (_: GeneralSecurityException) {
                        null
                    } catch (_: RuntimeException) {
                        null
                    }
                }
            }
            unreadable += field("changed").jsonArray.size - received.size
            val sent = pushed.associate { it.record.id to it.record }
            val accepted = field("accepted").jsonArray.map { it.jsonObject }
                .map { sent.getValue(it.getValue("id").jsonPrimitive.content) to it.getValue("seq").jsonPrimitive.long }
            notes.applySync(received, accepted, field("cursor").jsonPrimitive.long)
            if (!field("more").jsonPrimitive.boolean && notes.unsent().all { it.record in tooLong }) {
                return unreadable
            }
        }
        throw IOException("Sync did not settle")
    }
}
