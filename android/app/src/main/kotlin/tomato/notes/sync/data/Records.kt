// Records, stamps, order keys and merging. The same rules as extension/shared/records.js, see docs/FORMAT.md.
package tomato.notes.sync.data

import java.security.SecureRandom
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
    fun flag(name: String): Boolean = (f[name]?.value as? JsonPrimitive)?.booleanOrNull == true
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

fun json(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is List<*> -> JsonArray(value.map(::json))
    else -> error("Not a value for a field: $value")
}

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
