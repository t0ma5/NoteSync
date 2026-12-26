// Whether a newer version is out. The extension has the same in src/version.js. Nothing is asked before the button is pressed.
package notesync.app.data

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

const val PROJECT = "https://github.com/t0ma5/Notes"
private const val NEWEST = "https://api.github.com/repos/t0ma5/Notes/releases/latest"
private const val WAIT = 15_000
// The app was called NoteSync up to 0.1.65
private val FILE_NAME = Regex("""(?:Notes|NoteSync)_(\d+(?:\.\d+)+)\.apk""")

fun isNewer(version: String, than: String): Boolean {
    val (a, b) = listOf(version, than).map { text -> text.split('.').map { it.toIntOrNull() ?: 0 } }
    val i = a.indices.firstOrNull { a[it] != b.getOrElse(it) { 0 } } ?: return false
    return a[i] > b.getOrElse(i) { 0 }
}

// The version of the app in the newest release. Empty: there is no file for Android in it. Null: that can't be told.
// Not from the tag: the extension in the same release has a number of its own.
fun versionIn(release: String): String? = try {
    val files = (Json.parseToJsonElement(release) as? JsonObject)?.get("assets") as? JsonArray
    files?.let { list ->
        list.firstNotNullOfOrNull { file ->
            val name = ((file as? JsonObject)?.get("name") as? JsonPrimitive)?.content
            name?.let(FILE_NAME::matchEntire)?.groupValues?.get(1)
        }.orEmpty()
    }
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
            connection.setRequestProperty("User-Agent", "Notes")
            if (connection.responseCode == 200) versionIn(connection.inputStream.use { it.readBytes() }.decodeToString()) else null
        } finally {
            connection.disconnect()
        }
    } catch (_: IOException) {
        null
    }
}
