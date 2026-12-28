package com.najeemfasil.expense.data.db

import java.io.File

/**
 * Backup files are plain copies of the database. [exportDatabase] writes a consistent snapshot
 * (including anything still in the WAL), [restoreDatabase] replaces every row with the rows of
 * a backup, upgrading an older backup first.
 */
class BackupException(message: String) : Exception(message)

data class RestoreResult(val transactions: Int, val people: Int, val debts: Int, val setupOnly: Boolean = false)

private const val BACKUP_KIND = "backupKind"
private const val SETUP_ONLY = "setup"

/** After restoring a setup-only backup, the next inbox scan reads back this far to bring SMS transactions back. */
const val SETUP_RESTORE_RESCAN_MS = 365L * 24 * 60 * 60 * 1000

/** Writes a snapshot of the whole database to [dest] (overwritten). */
fun exportDatabase(db: Conn, dest: File) {
    dest.parentFile?.mkdirs()
    dest.delete()
    db.run("VACUUM INTO ?", dest.path)
}

/**
 * Writes only what can't be rebuilt from the SMS inbox: debts, SMS setup and formats, cards,
 * categories, learned merchants, bills and EMIs, and transactions added by hand. Transactions
 * imported from SMS and unread SMS are left out; they come back from the inbox after a restore.
 */
fun exportSetup(db: Conn, dest: File) {
    exportDatabase(db, dest)
    Db.openConnection(dest.path).use { out ->
        out.run("PRAGMA foreign_keys = ON")
        out.transaction {
            out.run("DELETE FROM transactions WHERE source = 'sms'")
            out.run("DELETE FROM unread_sms")
            out.run("DELETE FROM settings WHERE key IN (?, ?)", SettingKey.LAST_SMS_SCAN_AT.key, SettingKey.LAST_SMS_SCAN_RUN_AT.key)
            out.run("INSERT OR REPLACE INTO settings (key, value) VALUES (?, ?)", BACKUP_KIND, SETUP_ONLY)
        }
        out.run("VACUUM")
    }
}

private fun tables(db: Conn, schema: String): List<String> = db.query("SELECT name FROM $schema.sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'") {
    it.text(0)
}

private fun columns(db: Conn, schema: String, table: String): List<String> = db.query("PRAGMA $schema.table_info(\"$table\")") { it.text(1) }

/** True when the app holds anything the user entered or imported. */
fun hasUserData(db: Conn): Boolean = listOf("transactions", "accounts", "debt_people", "sms_rules", "bills").any { t ->
    (db.first("SELECT EXISTS (SELECT 1 FROM $t)") { it.int(0) } ?: 0) == 1
}

/**
 * Replaces all data with the backup at [source]. The file is checked and upgraded to the
 * current schema first (on a private copy), so a bad file changes nothing.
 */
fun restoreDatabase(db: Conn, source: File, workDir: File): RestoreResult {
    workDir.mkdirs()
    val copy = File(workDir, "restore-check.db")
    listOf("", "-wal", "-shm", "-journal").forEach { File(copy.path + it).delete() }
    source.copyTo(copy, overwrite = true)
    try {
        try {
            Db.openConnection(copy.path).use { src ->
                val ok = src.first("PRAGMA quick_check") { it.text(0) }
                if (ok != "ok") throw BackupException("The file is damaged.")
                val names = tables(src, "main")
                if ("transactions" !in names || "categories" !in names) {
                    throw BackupException("This isn’t a Zeropense backup.")
                }
                if (userVersion(src) > LATEST_VERSION) {
                    throw BackupException("This backup is from a newer version of the app. Update the app first.")
                }
                migrate(src)
                // Leave a single self-contained file for ATTACH.
                src.query("PRAGMA wal_checkpoint(TRUNCATE)") { }
                src.query("PRAGMA journal_mode = DELETE") { }
            }
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            throw BackupException("This file can’t be read as a backup.")
        }

        db.run("PRAGMA foreign_keys = OFF")
        db.run("ATTACH DATABASE ? AS src", copy.path)
        try {
            db.transaction {
                val srcTables = tables(db, "src").toSet()
                for (t in tables(db, "main")) {
                    db.run("DELETE FROM main.\"$t\"")
                    if (t !in srcTables) continue
                    val srcCols = columns(db, "src", t).toSet()
                    val cols = columns(db, "main", t).filter { it in srcCols }.joinToString(", ") { "\"$it\"" }
                    if (cols.isNotEmpty()) db.run("INSERT INTO main.\"$t\" ($cols) SELECT $cols FROM src.\"$t\"")
                }
            }
        } finally {
            db.run("DETACH DATABASE src")
            db.run("PRAGMA foreign_keys = ON")
        }
        val setupOnly = db.first("SELECT value FROM settings WHERE key = ?", BACKUP_KIND) { it.text(0) } == SETUP_ONLY
        if (setupOnly) {
            db.run("DELETE FROM settings WHERE key = ?", BACKUP_KIND)
            // SMS transactions weren't in the file: let the next scan read the last year of the inbox again.
            setSetting(db, SettingKey.LAST_SMS_SCAN_AT, (System.currentTimeMillis() - SETUP_RESTORE_RESCAN_MS).toString())
        }
        fun count(t: String) = db.first("SELECT COUNT(*) FROM $t") { it.int(0) } ?: 0
        return RestoreResult(count("transactions"), count("debt_people"), count("debts"), setupOnly)
    } finally {
        listOf("", "-wal", "-shm", "-journal").forEach { File(copy.path + it).delete() }
    }
}
