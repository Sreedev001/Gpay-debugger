package com.personal.gpayledger

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Locale

class LedgerDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "gpay_ledger.db"
        private const val DB_VERSION = 1
        private const val TABLE = "transactions"
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                signature TEXT UNIQUE NOT NULL,
                payee TEXT NOT NULL,
                amount REAL NOT NULL,
                type TEXT NOT NULL,
                remark TEXT NOT NULL,
                category TEXT NOT NULL,
                date_display TEXT NOT NULL,
                upi_ref TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Future migrations go here
    }

    /**
     * Inserts a new entry or updates an existing entry if the remark/upiRef was missing before.
     * Returns true if a new row was inserted or an existing row was enriched.
     */
    fun upsertCaptured(entry: LedgerEntry): Boolean {
        val db = writableDatabase
        val existingCursor = db.query(
            TABLE,
            arrayOf("id", "remark", "upi_ref"),
            "signature = ?",
            arrayOf(entry.signature),
            null, null, null
        )

        existingCursor.use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                val existingRemark = c.getString(1)
                val existingRef = c.getString(2)
                val needsUpdate = (existingRemark.isBlank() && entry.remark.isNotBlank()) ||
                    (existingRef.isBlank() && entry.upiRef.isNotBlank())
                if (needsUpdate) {
                    val values = ContentValues().apply {
                        if (existingRemark.isBlank() && entry.remark.isNotBlank()) {
                            put("remark", entry.remark)
                            put("category", CategoryGuesser.guess(entry.remark, entry.payee))
                        }
                        if (existingRef.isBlank() && entry.upiRef.isNotBlank()) {
                            put("upi_ref", entry.upiRef)
                        }
                    }
                    db.update(TABLE, values, "id = ?", arrayOf(id.toString()))
                    return true
                }
                return false
            }
        }

        val values = ContentValues().apply {
            put("signature", entry.signature)
            put("payee", entry.payee)
            put("amount", entry.amount)
            put("type", entry.type)
            put("remark", entry.remark)
            put("category", entry.category)
            put("date_display", entry.dateDisplay)
            put("upi_ref", entry.upiRef)
            put("created_at", entry.createdAt)
        }
        val rowId = db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_IGNORE)
        return rowId != -1L
    }

    fun updateEntry(entry: LedgerEntry) {
        val values = ContentValues().apply {
            put("payee", entry.payee)
            put("amount", entry.amount)
            put("type", entry.type)
            put("remark", entry.remark)
            put("category", entry.category)
            put("date_display", entry.dateDisplay)
        }
        writableDatabase.update(TABLE, values, "id = ?", arrayOf(entry.id.toString()))
    }

    fun deleteEntry(id: Long) {
        writableDatabase.delete(TABLE, "id = ?", arrayOf(id.toString()))
    }

    fun getAllEntries(): List<LedgerEntry> {
        val list = mutableListOf<LedgerEntry>()
        val cursor = readableDatabase.query(
            TABLE,
            null,
            null,
            null,
            null,
            null,
            "created_at DESC, id DESC"
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                list.add(
                    LedgerEntry(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        signature = c.getString(c.getColumnIndexOrThrow("signature")),
                        payee = c.getString(c.getColumnIndexOrThrow("payee")),
                        amount = c.getDouble(c.getColumnIndexOrThrow("amount")),
                        type = c.getString(c.getColumnIndexOrThrow("type")),
                        remark = c.getString(c.getColumnIndexOrThrow("remark")),
                        category = c.getString(c.getColumnIndexOrThrow("category")),
                        dateDisplay = c.getString(c.getColumnIndexOrThrow("date_display")),
                        upiRef = c.getString(c.getColumnIndexOrThrow("upi_ref")),
                        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at"))
                    )
                )
            }
        }
        return list
    }

    fun exportToCsv(): String {
        val sb = StringBuilder()
        sb.appendLine("Date,Type,Payee,Amount,Remark,Category,UPI_Ref")
        for (e in getAllEntries()) {
            sb.appendLine(
                listOf(
                    csvEscape(e.dateDisplay),
                    csvEscape(e.type),
                    csvEscape(e.payee),
                    String.format(Locale.US, "%.2f", e.amount),
                    csvEscape(e.remark),
                    csvEscape(e.category),
                    csvEscape(e.upiRef)
                ).joinToString(",")
            )
        }
        return sb.toString()
    }

    private fun csvEscape(value: String): String {
        val escaped = value.replace("\"", "\"\"")
        return "\"$escaped\""
    }
}
