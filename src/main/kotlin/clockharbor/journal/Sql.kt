package clockharbor.journal

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import kotlin.io.path.absolute

internal class Sqlite(private val file: Path, private val applicationId: Int, private val schema: List<String>) {
    fun initialize() {
        Files.createDirectories(file.absolute().parent)
        connect().use { db ->
            db.query("PRAGMA journal_mode=WAL") { getString(1) }.single().let {
                check(it == "wal") { "unable to enable WAL for ${file.fileName}" }
            }
            transaction(db, true) {
                val version = db.query("PRAGMA user_version") { getInt(1) }.single()
                val application = db.query("PRAGMA application_id") { getInt(1) }.single()
                when {
                    version == 1 && application == applicationId -> Unit
                    version == 0 && application == 0 -> {
                        val existing = db.query("SELECT name FROM sqlite_schema WHERE type='table' AND name NOT LIKE 'sqlite_%'") {
                            getString(1)
                        }
                        check(existing.isEmpty()) { "database has unrecognized tables: ${file.fileName}" }
                        for (definition in schema) {
                            db.execRaw(definition)
                        }
                        db.execRaw("PRAGMA application_id=$applicationId")
                        db.execRaw("PRAGMA user_version=1")
                    }
                    else -> error("unsupported database identity $application, version $version at ${file.fileName}")
                }
            }
        }
    }

    fun <T> read(block: (Connection) -> T): T = connect().use { transaction(it, false, block) }
    fun <T> write(block: (Connection) -> T): T = connect().use { transaction(it, true, block) }

    private fun connect(): Connection {
        val db = DriverManager.getConnection("jdbc:sqlite:${file.absolute().toUri().toASCIIString()}")
        try {
            db.execRaw("PRAGMA busy_timeout=5000")
            db.execRaw("PRAGMA foreign_keys=ON")
            db.execRaw("PRAGMA synchronous=FULL")
            return db
        } catch (error: Exception) {
            db.close()
            throw error
        }
    }

    private fun <T> transaction(db: Connection, writer: Boolean, block: (Connection) -> T): T {
        db.execRaw(if (writer) "BEGIN IMMEDIATE" else "BEGIN")
        try {
            val result = block(db)
            db.execRaw("COMMIT")
            return result
        } catch (error: Throwable) {
            try {
                db.execRaw("ROLLBACK")
            } catch (rollback: SQLException) {
                error.addSuppressed(rollback)
            }
            throw error
        }
    }
}

internal fun Connection.execRaw(sql: String) {
    createStatement().use { it.execute(sql) }
}

internal fun Connection.update(sql: String, vararg args: Any?): Int {
    return prepareStatement(sql).use { statement ->
        statement.bind(args)
        statement.executeUpdate()
    }
}

internal fun <T> Connection.query(sql: String, vararg args: Any?, read: ResultSet.() -> T): List<T> {
    return prepareStatement(sql).use { statement ->
        statement.bind(args)
        statement.executeQuery().use { result ->
            buildList {
                while (result.next()) {
                    add(result.read())
                }
            }
        }
    }
}

internal fun <T> Connection.one(sql: String, vararg args: Any?, read: ResultSet.() -> T): T? {
    return prepareStatement(sql).use { statement ->
        statement.bind(args)
        statement.executeQuery().use { result ->
            if (!result.next()) {
                null
            } else {
                val first = result.read()
                check(!result.next()) { "expected a unique SQL result" }
                first
            }
        }
    }
}

internal fun PreparedStatement.bind(args: Array<out Any?>) {
    for ((i, argument) in args.withIndex()) {
        when (argument) {
            null -> setObject(i + 1, null)
            is String -> setString(i + 1, argument)
            is Int -> setInt(i + 1, argument)
            is Long -> setLong(i + 1, argument)
            is Boolean -> setInt(i + 1, if (argument) 1 else 0)
            else -> throw IllegalArgumentException("unsupported SQL binding type: ${argument::class.simpleName}")
        }
    }
}

internal fun ResultSet.optionalLong(name: String): Long? = getLong(name).let { if (wasNull()) null else it }
internal fun ResultSet.optionalInt(name: String): Int? = getInt(name).let { if (wasNull()) null else it }

internal fun Connection.checkIntegrity() {
    check(query("PRAGMA foreign_key_check") { getString(1) }.isEmpty()) { "foreign-key check failed" }
    check(query("PRAGMA integrity_check(1)") { getString(1) } == listOf("ok")) { "SQLite integrity check failed" }
}
