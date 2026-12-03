package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import io.hydrion.hub.timeline.query
import java.io.ByteArrayOutputStream
import java.io.File
import org.json.JSONObject

internal fun openDb(file: File, readOnly: Boolean = true): SQLiteDatabase =
    SQLiteDatabase.openDatabase(file.path, null, if (readOnly) SQLiteDatabase.OPEN_READONLY else SQLiteDatabase.OPEN_READWRITE) {
        throw SQLiteDatabaseCorruptException("Invalid thread database")
    }.apply { if (!readOnly) setForeignKeyConstraintsEnabled(true) }

// Message bodies and draft text may exceed an Android CursorWindow. Read and write bounded rows.
// Content ownership is by source, including when two revisions have byte-identical text.
internal fun SQLiteDatabase.installParts() = execSQL("""CREATE TABLE IF NOT EXISTS saved_part(owner TEXT NOT NULL,
    part INTEGER NOT NULL, bytes BLOB NOT NULL, PRIMARY KEY(owner,part))""")

internal fun SQLiteDatabase.writeJson(owner: String, data: JSONObject) {
    val bytes = data.toString().toByteArray(Charsets.UTF_8)
    for (start in bytes.indices step 65536) {
        val end = minOf(start.toLong() + 65536, bytes.size.toLong()).toInt()
        execSQL("INSERT INTO saved_part VALUES(?,?,?)", arrayOf(owner, start / 65536, bytes.copyOfRange(start, end)))
    }
}

internal fun SQLiteDatabase.readOptionalJson(owner: String): JSONObject? =
    query("SELECT part,bytes FROM saved_part WHERE owner=? ORDER BY part", owner).use { rows ->
        if (!rows.moveToFirst()) return@use null
        val output = ByteArrayOutputStream()
        var expected = 0
        do {
            check(rows.getInt(0) == expected++)
            output.write(rows.getBlob(1))
        } while (rows.moveToNext())
        JSONObject(output.toString(Charsets.UTF_8.name()))
    }

internal fun SQLiteDatabase.readJson(owner: String) = requireNotNull(readOptionalJson(owner)) { "Missing stored record" }
