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
            it.executeUpdate("""
                CREATE TABLE IF NOT EXISTS native_listings (
                    path TEXT PRIMARY KEY, identity TEXT NOT NULL, listing BLOB NOT NULL
                )
            """.trimIndent())
            it.executeUpdate("CREATE TABLE IF NOT EXISTS native_backend (id INTEGER PRIMARY KEY, identity TEXT NOT NULL)")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS traversal_resume (id INTEGER PRIMARY KEY, root_identity TEXT NOT NULL, path TEXT NOT NULL)")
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
    private var listingBytes: Long? = null

    fun resumeAt(rootIdentity: String): Path? =
        connection.prepareStatement("SELECT path FROM traversal_resume WHERE id = 1 AND root_identity = ?").use {
            it.setString(1, rootIdentity)
            it.executeQuery().use { rows ->
                if (!rows.next()) return null
                val path = Path.of(rows.getString(1))
                path.takeIf { !it.isAbsolute && it.normalize() == it && it.none { part -> part.toString() == ".." } }
            }
        }

    fun rememberResume(rootIdentity: String, path: Path) {
        connection.prepareStatement("""
            INSERT INTO traversal_resume(id, root_identity, path) VALUES (1, ?, ?)
            ON CONFLICT(id) DO UPDATE SET root_identity = excluded.root_identity, path = excluded.path
        """.trimIndent()).use {
            it.setString(1, rootIdentity)
            it.setString(2, path.toString())
            it.executeUpdate()
        }
        pending++
    }

    fun listing(path: String, identity: String): ByteArray? =
        connection.prepareStatement("SELECT listing FROM native_listings WHERE path = ? AND identity = ?").use {
            it.setString(1, path)
            it.setString(2, identity)
            it.executeQuery().use { rows -> if (rows.next()) rows.getBytes(1) else null }
        }

    fun recordListing(path: String, identity: String, listing: ByteArray) {
        val total = listingBytes ?: connection.createStatement().use { statement ->
            statement.executeQuery("SELECT coalesce(sum(length(listing)), 0) FROM native_listings").use {
                it.next()
                it.getLong(1)
            }
        }
        listingBytes = total
        val previous = connection.prepareStatement("SELECT length(listing) FROM native_listings WHERE path = ?").use {
            it.setString(1, path)
            it.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else 0L }
        }
        val updatedTotal = total - previous + listing.size
        if (updatedTotal > 64L * 1024 * 1024) return
        connection.prepareStatement("""
            INSERT INTO native_listings(path, identity, listing) VALUES (?, ?, ?)
            ON CONFLICT(path) DO UPDATE SET identity = excluded.identity, listing = excluded.listing
        """.trimIndent()).use {
            it.setString(1, path)
            it.setString(2, identity)
            it.setBytes(3, listing)
            it.executeUpdate()
        }
        listingBytes = updatedTotal
        if (++pending >= 32) flush()
    }

    fun prefersNative(rootIdentity: String): Boolean =
        connection.prepareStatement("SELECT 1 FROM native_backend WHERE id = 1 AND identity = ?").use {
            it.setString(1, rootIdentity)
            it.executeQuery().use { rows -> rows.next() }
        }

    fun rememberNative(rootIdentity: String) {
        connection.prepareStatement("""
            INSERT INTO native_backend(id, identity) VALUES (1, ?)
            ON CONFLICT(id) DO UPDATE SET identity = excluded.identity
        """.trimIndent()).use {
            it.setString(1, rootIdentity)
            it.executeUpdate()
        }
        pending++
        flush()
    }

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
            it.executeUpdate("DELETE FROM native_listings")
            it.executeUpdate("DELETE FROM native_backend")
            it.executeUpdate("DELETE FROM traversal_resume")
        }
        connection.commit()
        pending = 0
        listingBytes = 0
    }

    override fun close() {
        connection.close()
    }
}
