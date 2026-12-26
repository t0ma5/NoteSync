// Whether a newer version is out. The extension has the same in src/version.js. Nothing is asked before the button is pressed.
package notesync.app.data

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

const val PROJECT = "https://github.com/t0ma5/NoteSync"
private const val NEWEST = "https://api.github.com/repos/t0ma5/NoteSync/releases/latest"
private const val WAIT = 15_000
private val TAG_NAME = Regex("""v(\d+(?:\.\d+)+)""")

fun isNewer(version: String, than: String): Boolean {
    val (a, b) = listOf(version, than).map { text -> text.split('.').map { it.toIntOrNull() ?: 0 } }
    val i = a.indices.firstOrNull { a[it] != b.getOrElse(it) { 0 } } ?: return false
    return a[i] > b.getOrElse(i) { 0 }
}

// The version of the app in the newest release, or null when that can't be told
fun versionIn(release: String): String? = try {
    val name = ((Json.parseToJsonElement(release) as? JsonObject)?.get("tag_name") as? JsonPrimitive)?.content
    name?.let(TAG_NAME::matchEntire)?.groupValues?.get(1)
} catch (_: IllegalArgumentException) {
    null
}

suspend fun newestVersion(): String? = withContext(Dispatchers.IO) {
    try {
        val connection = URL(NEWEST).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = WAIT
            connection.readTimeout = WAIT
            connection.useCaches = false
            // Otherwise it would name the phone
            connection.setRequestProperty("User-Agent", "NoteSync")
            if (connection.responseCode == 200) versionIn(connection.inputStream.use { it.readBytes() }.decodeToString()) else null
        } finally {
            connection.disconnect()
        }
    } catch (_: IOException) {
        null
    }
}
