// Records, stamps, order keys and merging. The same rules as extension/shared/records.js, see docs/FORMAT.md.
package notesync.app.data

import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
private const val ID_CHARS = "0123456789abcdefghijklmnopqrstuvwxyz"
private const val COUNTERS = 36 * 36 * 36 * 36

private val random = SecureRandom()
private fun randomText(length: Int) = String(CharArray(length) { ID_CHARS[random.nextInt(ID_CHARS.length)] })

fun newId() = randomText(20)
fun newDeviceId() = randomText(8)

data class Field(val value: JsonElement, val stamp: String)

data class Record(val id: String, val kind: String, val f: Map<String, Field> = emptyMap()) {
    val isGone get() = flag("gone")

    fun text(name: String): String = (f[name]?.value as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
    // "true" as a text is not true: the extension reads it the same way
    fun flag(name: String): Boolean = (f[name]?.value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true
    fun number(name: String): Long = (f[name]?.value as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.toLong() ?: 0
    fun list(name: String): List<String> = (f[name]?.value as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }

    fun toJson() = JsonObject(
        mapOf(
            "id" to JsonPrimitive(id),
            "kind" to JsonPrimitive(kind),
            "f" to JsonObject(f.mapValues { (_, field) -> JsonArray(listOf(field.value, JsonPrimitive(field.stamp))) }),
        )
    )

    companion object {
        // Throws when it isn't a record
        fun fromJson(json: JsonElement): Record {
            val fields = json.jsonObject.getValue("f").jsonObject.mapValues { (_, field) ->
                Field(field.jsonArray[0], field.jsonArray[1].jsonPrimitive.content)
            }
            return Record(json.jsonObject.getValue("id").jsonPrimitive.content, json.jsonObject.getValue("kind").jsonPrimitive.content, fields)
        }
    }
}

private const val MAX_AHEAD = 50L * 365 * 24 * 60 * 60 * 1000
private val STAMP = Regex("[0-9a-z]{21}")

// A stamp that can be taken from outside. One from far ahead would pull the stamps of this device up to it, and after the
// highest one there is no next. A clock that is wrong by days or years is still fine.
fun isStamp(stamp: String, now: Long) = STAMP.matches(stamp) && stamp.substring(0, 9).toLong(36) <= now + MAX_AHEAD

private fun isText(value: JsonElement) = value is JsonPrimitive && value.isString
private fun isNumber(value: JsonElement) = value is JsonPrimitive && !value.isString && value.doubleOrNull?.isFinite() == true
private fun isFlag(value: JsonElement) = value == JsonPrimitive(true) || value == JsonPrimitive(false)
private fun isTexts(value: JsonElement) = value is JsonArray && value.all(::isText)

// What the known fields hold. Someone in a shared note could send anything. The same table as in records.js.
private val CHECKS: Map<String, (JsonElement) -> Boolean> = buildMap {
    fun hold(check: (JsonElement) -> Boolean, vararg names: String) = names.forEach { put(it, check) }
    hold(::isText, "type", "title", "body", "text", "note", "order", "repeat", "conflictOf", "key", "name", "was")
    hold(::isNumber, "created", "trashed", "remind", "count", "width", "height", "size")
    hold(::isFlag, "pinned", "readOnly", "done", "gone")
    hold(::isTexts, "tags")
}

// A record that came from outside, without fields that hold something they can't. Throws an IllegalArgumentException or
// a NoSuchElementException when it isn't one at all.
fun checkRecord(json: JsonElement, now: Long): Record {
    val whole = json.jsonObject
    val fields = whole.getValue("f").jsonObject
    require(listOf("id", "kind").all { (whole[it] as? JsonPrimitive)?.isString == true }) { "Not a record" }
    for (field in fields.values) {
        val stamp = (field as? JsonArray)?.takeIf { it.size == 2 }?.get(1) as? JsonPrimitive
        require(stamp != null && stamp.isString && isStamp(stamp.content, now)) { "Not a record" }
    }
    val record = Record.fromJson(json)
    return record.copy(f = record.f.filter { (name, field) -> CHECKS[name]?.invoke(field.value) ?: true })
}

fun json(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is List<*> -> JsonArray(value.map(::json))
    else -> error("Not a value for a field: $value")
}

// When a reminder comes back after `time`, later than now, in local time. 0 = never.
// repeat: day, week, year or month:<day>. It keeps the day, so one on the 31st is there again after a short month.
fun nextTime(time: Long, repeat: String, now: Long): Long {
    val zone = ZoneId.systemDefault()
    val start = Instant.ofEpochMilli(time).atZone(zone).toLocalDateTime()
    val day = REPEAT_MONTH.find(repeat)?.groupValues?.get(1)?.toInt() ?: 0
    for (i in 1L..40_000L) {
        val next = when {
            repeat == "day" -> start.plusDays(i)
            repeat == "week" -> start.plusWeeks(i)
            repeat == "year" -> start.plusYears(i)
            day > 0 -> start.withDayOfMonth(1).plusMonths(i).let { it.withDayOfMonth(minOf(day, it.toLocalDate().lengthOfMonth())) }
            else -> return 0
        }.atZone(zone).toInstant().toEpochMilli()
        if (next > now) {
            return next
        }
    }
    return 0
}

private val REPEAT_MONTH = Regex("""^month:(\d{1,2})$""")

// Links between notes are written [[Title]]. This is a title as it is written there.
fun linkName(title: String) = title.replace(BRACKETS, " ").trim()

private val BRACKETS = Regex("""[\[\]\s]+""")

// Makes stamps that only go up, also when the device's clock is set back or runs behind another device
class Clock(private val device: String, private var last: String = "", private val time: () -> Long = System::currentTimeMillis) {
    fun now(): String {
        val lastMs = if (last.isEmpty()) 0 else last.substring(0, 9).toLong(36)
        val lastCounter = if (last.isEmpty()) 0 else last.substring(9, 13).toInt(36)
        var ms = time()
        var counter = 0
        if (ms <= lastMs) {
            ms = lastMs
            counter = lastCounter + 1
            if (counter >= COUNTERS) {
                ms++
                counter = 0
            }
        }
        last = ms.toString(36).padStart(9, '0') + counter.toString(36).padStart(4, '0') + device
        return last
    }

    fun observe(record: Record) {
        for (field in record.f.values) {
            if (field.stamp > last) {
                last = field.stamp
            }
        }
    }
}

// Fields that already have the value keep their stamp; without any change the same record comes back
fun Record.with(values: Map<String, Any?>, clock: Clock): Record {
    val changes = values.mapValues { json(it.value) }.filter { (name, value) -> f[name]?.value != value }
    if (changes.isEmpty()) {
        return this
    }
    val stamp = clock.now()
    val changed = copy(f = f + changes.mapValues { Field(it.value, stamp) })
    // Nothing else is kept of a deleted record
    return if (changed.isGone) changed.copy(f = mapOf("gone" to changed.f.getValue("gone"))) else changed
}

// Equal stamps can only differ through a broken app; the comparison of the values still makes all devices agree
private fun laterField(a: Field?, b: Field?): Field = when {
    a == null -> b!!
    b == null -> a
    a.stamp != b.stamp -> if (a.stamp > b.stamp) a else b
    else -> if (a.value.toString() >= b.value.toString()) a else b
}

fun mergeRecords(a: Record, b: Record): Record {
    if (a.isGone != b.isGone) {
        return if (a.isGone) a else b
    }
    return a.copy(f = (a.f.keys + b.f.keys).sorted().associateWith { laterField(a.f[it], b.f[it]) })
}

val byOrder: Comparator<Record> = compareBy<Record> { it.text("order") }.thenBy { it.id }

// A key between two others; "" = before everything, null = after everything
fun orderBetween(before: String, after: String?): String {
    require(after == null || before < after) { "The keys are not in order" }
    if (before.isEmpty() && after == null) {
        return "V"
    }
    if (after != null) {
        var same = 0
        while (before.getOrElse(same) { '0' } == after[same]) {
            same++
        }
        if (same > 0) {
            return after.take(same) + orderBetween(before.drop(same), after.drop(same))
        }
    }
    val low = if (before.isEmpty()) 0 else DIGITS.indexOf(before[0])
    val high = if (after == null) DIGITS.length else DIGITS.indexOf(after[0])
    if (high - low > 1) {
        // One step at the ends keeps keys short when rows are always added at the top or the bottom
        return when {
            after == null -> DIGITS[low + 1]
            before.isEmpty() -> DIGITS[high - 1]
            else -> DIGITS[(low + high) / 2]
        }.toString()
    }
    return if (after != null && after.length > 1) after.take(1) else DIGITS[low] + orderBetween(before.drop(1), null)
}

// For each line of base its line in other, or -1 (longest common subsequence). Null when that would take too long.
private fun matchLines(base: List<String>, other: List<String>): IntArray? {
    val matches = IntArray(base.size) { -1 }
    var start = 0
    while (start < base.size && start < other.size && base[start] == other[start]) {
        matches[start] = start
        start++
    }
    var baseEnd = base.size
    var otherEnd = other.size
    while (baseEnd > start && otherEnd > start && base[baseEnd - 1] == other[otherEnd - 1]) {
        matches[--baseEnd] = --otherEnd
    }
    val rows = baseEnd - start
    val columns = otherEnd - start
    if (rows.toLong() * columns > 4_000_000) {
        return null
    }
    val width = columns + 1
    val lengths = IntArray((rows + 1) * width)
    for (i in rows - 1 downTo 0) {
        for (j in columns - 1 downTo 0) {
            lengths[i * width + j] = if (base[start + i] == other[start + j]) {
                lengths[(i + 1) * width + j + 1] + 1
            } else {
                maxOf(lengths[(i + 1) * width + j], lengths[i * width + j + 1])
            }
        }
    }
    var i = 0
    var j = 0
    while (i < rows && j < columns) {
        when {
            base[start + i] == other[start + j] -> matches[start + i++] = start + j++
            lengths[(i + 1) * width + j] >= lengths[i * width + j + 1] -> i++
            else -> j++
        }
    }
    return matches
}

// Both changes to a text put together, or null when they touch the same lines
fun mergeText(baseText: String, textA: String, textB: String): String? {
    val (base, a, b) = listOf(baseText, textA, textB).map { it.split('\n') }
    val inA = matchLines(base, a) ?: return null
    val inB = matchLines(base, b) ?: return null
    val result = mutableListOf<String>()
    var i = 0
    var ia = 0
    var ib = 0
    while (i < base.size || ia < a.size || ib < b.size) {
        if (i < base.size && inA[i] == ia && inB[i] == ib) {
            result += base[i]
            i++
            ia++
            ib++
            continue
        }
        var next = i
        while (next < base.size && (inA[next] == -1 || inB[next] == -1)) {
            next++
        }
        val endA = if (next < base.size) inA[next] else a.size
        val endB = if (next < base.size) inB[next] else b.size
        val partBase = base.subList(i, next)
        val partA = a.subList(ia, endA)
        val partB = b.subList(ib, endB)
        result += when {
            partA == partBase || partA == partB -> partB
            partB == partBase -> partA
            else -> return null
        }
        i = next
        ia = endA
        ib = endB
    }
    return result.joinToString("\n")
}

// The tags written in a text, as in "call Mika #work". Quotes and code don't count, they are mostly not one's own words,
// and neither do colors like #a1b2c3.
fun tagsIn(text: String): List<String> {
    if ('#' !in text) {
        return emptyList()
    }
    val own = text.replace(FENCED, "").lines().filter { !it.trimStart().startsWith(">") }.joinToString("\n")
    return HASHTAG.findAll(own).map { it.groupValues[1] }.filter { !COLOR.matches(it) }.toList()
}

private val FENCED = Regex("""```[\s\S]*?(?:```|$)""")
private val HASHTAG = Regex("""(?<![^\s(])#(\p{L}[\p{L}\p{N}_-]*)""")
private val COLOR = Regex("""(?=.*\d)[0-9a-f]{6}|([a-f])\1{2}(?:\1{3})?""", RegexOption.IGNORE_CASE)

// The rows in a text with one on each line, and whether each is done. Several lines are a list from somewhere else: its
// marks are not part of the rows, and what is ticked there stays ticked. isNote: a whole text note, also with a single
// line; its headings become rows.
fun rowsIn(text: String, isNote: Boolean = false): List<Pair<String, Boolean>> {
    val lines = text.split(LINE_END).map { it.trim() }.filter { it.isNotEmpty() && !(isNote && ONLY_MARKS.matches(it)) }
    return lines.map { line ->
        val match = if (isNote) ROW.find(line.replaceFirst(HEADING_MARK, "")) else if (lines.size > 1) ROW.find(line) else null
        if (match == null) line to false else match.groupValues[2] to (match.groupValues[1].isNotBlank())
    }
}

// A line across the page, the start or end of code, or an empty row
private val ONLY_MARKS = Regex("""-{3,}|\*{3,}|_{3,}|```.*|[-*+](?:\s+\[[ xX]\])?""")
private val HEADING_MARK = Regex("""^#{1,6}\s+""")
private val LINE_END = Regex("""\r\n|[\r\n\u0085\u2028\u2029]""")
private val ROW = Regex("""^(?:(?:[-*+•]|\d{1,3}[.)])\s+)?(?:\[([ xX])\]\s+)?(.*)$""")
