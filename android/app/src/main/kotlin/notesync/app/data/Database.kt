package notesync.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.util.concurrent.Executors
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

// Characters, of up to 4 bytes each
private const val PART = 400_000

// One row per record, as JSON. Everything is read once at the start, so there is nothing to query.
class Database(context: Context) : SQLiteOpenHelper(context, "notes.db", null, 1), Storage {
    override val images = ImageFiles(File(context.filesDir, "images"))

    // One thread, so changes are written in the order they were made
    private val writer = Executors.newSingleThreadExecutor()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE entries (id TEXT PRIMARY KEY NOT NULL, data TEXT NOT NULL)")
        db.execSQL("CREATE TABLE meta (name TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    // In parts, because Android can't read a row of more than 2 MB at once
    fun load(): List<Entry> = readableDatabase.rawQuery("SELECT id, length(data), substr(data, 1, $PART) FROM entries", null).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val length = cursor.getInt(1)
                val data = StringBuilder(cursor.getString(2))
                for (start in PART + 1..length step PART) {
                    data.append(readPart(cursor.getString(0), start))
                }
                add(decode(data.toString()))
            }
        }
    }

    private fun readPart(id: String, start: Int): String =
        readableDatabase.rawQuery("SELECT substr(data, $start, $PART) FROM entries WHERE id = ?", arrayOf(id)).use {
            it.moveToFirst()
            it.getString(0)
        }

    private fun getMeta(name: String): String? =
        readableDatabase.rawQuery("SELECT value FROM meta WHERE name = ?", arrayOf(name)).use { if (it.moveToFirst()) it.getString(0) else null }

    private fun setMeta(db: SQLiteDatabase, name: String, value: String) {
        val values = ContentValues().apply {
            put("name", name)
            put("value", value)
        }
        db.insertWithOnConflict("meta", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // Tells this device's changes from those of the others
    fun device(): String = getMeta("device") ?: newDeviceId().also { setMeta(writableDatabase, "device", it) }

    fun syncState() = SyncState(
        getMeta("epoch")?.ifEmpty { null },
        getMeta("cursor")?.toLong() ?: 0,
        Json.parseToJsonElement(getMeta("shares") ?: "{}").jsonObject.mapValues { (_, state) ->
            // The third is not there in 0.1.42 and before
            SyncState(state.jsonArray[0].jsonPrimitive.contentOrNull, state.jsonArray[1].jsonPrimitive.long, restarted = state.jsonArray.getOrNull(2)?.jsonPrimitive?.boolean == true)
        },
        getMeta("restarted") == "true",
    )

    override fun save(entries: List<Entry>, sync: SyncState?, removed: List<String>) = writer.execute {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (entry in entries) {
                val values = ContentValues().apply {
                    put("id", entry.record.id)
                    put("data", encode(entry))
                }
                db.insertWithOnConflict("entries", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            for (id in removed) {
                db.delete("entries", "id = ?", arrayOf(id))
            }
            if (sync != null) {
                val shares = sync.shares.mapValues { (_, state) -> JsonArray(listOf(JsonPrimitive(state.epoch), JsonPrimitive(state.cursor), JsonPrimitive(state.restarted))) }
                setMeta(db, "shares", JsonObject(shares).toString())
                setMeta(db, "epoch", sync.epoch.orEmpty())
                setMeta(db, "cursor", sync.cursor.toString())
                setMeta(db, "restarted", sync.restarted.toString())
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun readVersions(note: String): String? = getMeta("versions-$note")

    override fun writeVersions(note: String, value: String?) = writer.execute {
        if (value == null) {
            writableDatabase.delete("meta", "name = ?", arrayOf("versions-$note"))
        } else {
            setMeta(writableDatabase, "versions-$note", value)
        }
    }

    private fun encode(entry: Entry) = JsonObject(
        mapOf(
            "record" to entry.record.toJson(),
            "seq" to JsonPrimitive(entry.seq),
            "dirty" to JsonPrimitive(entry.dirty),
            "space" to JsonPrimitive(entry.space),
            "base" to (entry.base?.let { JsonArray(listOf(it.value, JsonPrimitive(it.stamp))) } ?: JsonNull),
        )
    ).toString()

    private fun decode(text: String): Entry {
        val json = Json.parseToJsonElement(text).jsonObject
        val base = (json["base"] as? JsonArray)?.let { Field(it[0], it[1].jsonPrimitive.content) }
        return Entry(
            Record.fromJson(json.getValue("record")), json.getValue("seq").jsonPrimitive.long, json.getValue("dirty").jsonPrimitive.boolean, base,
            // Not there in 0.1.18 and before
            json["space"]?.jsonPrimitive?.contentOrNull,
        )
    }
}
