package vision.salient.sietch.core

import kotlinx.serialization.json.Json
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.DriverManager

/** Private entry-budget progress. Every entry is still revisited and validated before publication. */
internal class EnumerationCheckpoint(path: Path) : AutoCloseable {
    init {
        val ownerOnly = PosixFilePermissions.fromString("rw-------")
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(ownerOnly))
        } catch (_: FileAlreadyExistsException) {
            require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Invalid enumeration checkpoint path" }
            Files.setPosixFilePermissions(path, ownerOnly)
        }
    }

    private val connection: Connection = DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}")
    private val lookup = try {
        connection.createStatement().use {
            it.executeUpdate("CREATE TABLE IF NOT EXISTS visited_entries (path TEXT PRIMARY KEY, identity TEXT NOT NULL)")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS observed_files (path TEXT PRIMARY KEY, observation TEXT NOT NULL)")
        }
        connection.autoCommit = false
        connection.prepareStatement("SELECT identity FROM visited_entries WHERE path = ?")
    } catch (error: Exception) {
        connection.close()
        throw error
    }
    private val write = connection.prepareStatement(
        "INSERT INTO visited_entries(path, identity) VALUES (?, ?) ON CONFLICT(path) DO UPDATE SET identity = excluded.identity"
    )
    private var pending = 0

    fun observed(path: String): ObservedFile? =
        connection.prepareStatement("SELECT observation FROM observed_files WHERE path = ?").use { statement ->
            statement.setString(1, path)
            statement.executeQuery().use {
                if (it.next()) Json.decodeFromString<ObservedFile>(it.getString(1)) else null
            }
        }

    fun record(file: ObservedFile) {
        connection.prepareStatement(
            "INSERT INTO observed_files(path, observation) VALUES (?, ?) ON CONFLICT(path) DO UPDATE SET observation = excluded.observation"
        ).use {
            it.setString(1, file.relativePath)
            it.setString(2, Json.encodeToString(ObservedFile.serializer(), file))
            it.executeUpdate()
        }
        if (++pending >= 256) flush()
    }

    fun visit(path: String, attributes: BasicFileAttributes, charge: (Boolean) -> Unit) {
        val key = attributes.fileKey()
        val identity = listOf(key, attributes.lastModifiedTime(), attributes.size(), attributes.isDirectory).joinToString(":")
        lookup.setString(1, path)
        val unchanged = lookup.executeQuery().use { it.next() && it.getString(1) == identity }
        charge(!unchanged)
        if (unchanged) return
        write.setString(1, path)
        write.setString(2, identity)
        write.executeUpdate()
        if (++pending >= 256) flush()
    }

    fun flush() {
        if (pending == 0) return
        connection.commit()
        pending = 0
    }

    fun clear() {
        connection.createStatement().use {
            it.executeUpdate("DELETE FROM visited_entries")
            it.executeUpdate("DELETE FROM observed_files")
        }
        connection.commit()
        pending = 0
    }

    override fun close() {
        connection.close()
    }
}
