// Older versions of notes, to bring back what was overwritten. Each device keeps its own and never sends them.
// The same rules as extension/shared/versions.js.
package tomato.notes.sync.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

// After a pause this long, the next change is a new round of editing, and what was there before it is kept
const val PAUSE = 10 * 60_000L
// So is what one single change takes away, if it is this many characters
private const val BIG_LOSS = 100
private const val MAX_VERSIONS = 20
private const val MAX_CHARS = 400_000

// The words of a note. body: null = it has rows.
data class Content(val title: String, val body: String?, val rows: List<Row> = emptyList()) {
    // state: `done` or `count`
    data class Row(val text: String, val state: JsonElement)

    private val words get() = listOf(title, body.orEmpty()) + rows.map { it.text }
    val length get() = words.sumOf { it.length }

    // Ticking a row is no new version
    fun sameWords(other: Content) = words == other.words

    val text: String
        get() = body ?: rows.joinToString("\n") { (text, state) ->
            val value = state.jsonPrimitive.content
            when (value) {
                "true" -> "[x] $text"
                "false" -> "[ ] $text"
                else -> "$text: $value"
            }
        }
}

// until: when it was replaced
data class Version(val until: Long, val content: Content)

// edited: time of the last change. list: newest first.
data class Versions(val edited: Long = 0, val list: List<Version> = emptyList()) {
    fun keep(before: Content, after: Content, now: Long): Versions {
        val isNew = now - edited > PAUSE || before.length - after.length >= BIG_LOSS
        if (!isNew || before.length == 0 || list.firstOrNull()?.content?.sameWords(before) == true) {
            return copy(edited = now)
        }
        var chars = 0
        return Versions(now, (listOf(Version(now, before)) + list).take(MAX_VERSIONS).filter {
            chars += it.content.length
            chars <= MAX_CHARS
        })
    }

    fun toJson(): String = JsonArray(
        list.map { (until, content) ->
            val rows = content.rows.map { JsonArray(listOf(JsonPrimitive(it.text), it.state)) }
            JsonObject(mapOf("until" to JsonPrimitive(until), "title" to JsonPrimitive(content.title), "body" to (content.body?.let(::JsonPrimitive) ?: JsonNull), "rows" to JsonArray(rows)))
        }
    ).toString()

    companion object {
        fun fromJson(text: String) = Versions(
            list = Json.parseToJsonElement(text).jsonArray.map { it.jsonObject }.map { json ->
                val rows = json.getValue("rows").jsonArray.map { Content.Row(it.jsonArray[0].jsonPrimitive.content, it.jsonArray[1]) }
                Version(json.getValue("until").jsonPrimitive.long, Content(json.getValue("title").jsonPrimitive.content, json.getValue("body").jsonPrimitive.contentOrNull, rows))
            },
        )
    }
}
