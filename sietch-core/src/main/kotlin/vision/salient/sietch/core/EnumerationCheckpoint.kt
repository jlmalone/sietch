package vision.salient.sietch.core

import kotlinx.serialization.json.Json
import java.io.IOException
import java.io.InputStream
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
            it.executeUpdate("CREATE TABLE IF NOT EXISTS large_listings (path TEXT PRIMARY KEY, identity TEXT NOT NULL, bytes INTEGER NOT NULL)")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS large_listing_pages (path TEXT NOT NULL, ordinal INTEGER NOT NULL, page BLOB NOT NULL, PRIMARY KEY(path, ordinal))")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS checkpoint_root (id INTEGER PRIMARY KEY, identity TEXT NOT NULL)")
            it.executeUpdate("CREATE TEMP TABLE used_listings (path TEXT PRIMARY KEY)")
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
    private var boundRoot: String? = null

    fun bindRoot(rootIdentity: String) {
        if (boundRoot == rootIdentity) return
        val existing = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT identity FROM checkpoint_root WHERE id = 1").use {
                if (it.next()) it.getString(1) else null
            }
        }
        if (existing != rootIdentity) {
            connection.createStatement().use {
                it.executeUpdate("DELETE FROM visited_entries")
                it.executeUpdate("DELETE FROM observed_files")
                it.executeUpdate("DELETE FROM native_listings")
                it.executeUpdate("DELETE FROM large_listing_pages")
                it.executeUpdate("DELETE FROM large_listings")
                it.executeUpdate("DELETE FROM used_listings")
            }
            connection.prepareStatement("""
                INSERT INTO checkpoint_root(id, identity) VALUES (1, ?)
                ON CONFLICT(id) DO UPDATE SET identity = excluded.identity
            """.trimIndent()).use {
                it.setString(1, rootIdentity)
                it.executeUpdate()
            }
            connection.commit()
            pending = 0
            listingBytes = 0
        }
        boundRoot = rootIdentity
    }

    private val markListingUsed = connection.prepareStatement("INSERT OR IGNORE INTO used_listings(path) VALUES (?)")

    private fun noteListing(path: String) {
        markListingUsed.setString(1, path)
        markListingUsed.executeUpdate()
    }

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

    fun listing(path: String, identity: String): InputStream? {
        val small = connection.prepareStatement("SELECT listing FROM native_listings WHERE path = ? AND identity = ?").use {
            it.setString(1, path)
            it.setString(2, identity)
            it.executeQuery().use { rows -> if (rows.next()) rows.getBytes(1) else null }
        }
        if (small != null) {
            noteListing(path)
            return small.inputStream()
        }
        val bytes = connection.prepareStatement("SELECT bytes FROM large_listings WHERE path = ? AND identity = ?").use {
            it.setString(1, path)
            it.setString(2, identity)
            it.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else return null }
        }
        if (bytes !in 1..LISTING_LIMIT) throw IOException("Invalid cached directory listing size")
        noteListing(path)
        return object : InputStream() {
            private var position = 0L
            private var current = ByteArray(0).inputStream()

            private fun nextPage(): Boolean {
                if (position >= bytes) return false
                val page = connection.prepareStatement("SELECT page FROM large_listing_pages WHERE path = ? AND ordinal = ?").use {
                    it.setString(1, path)
                    it.setLong(2, position / PAGE_BYTES)
                    it.executeQuery().use { rows ->
                        if (!rows.next()) throw IOException("Cached directory listing page is missing")
                        rows.getBytes(1)
                    }
                }
                if (page.size.toLong() != minOf(PAGE_BYTES.toLong(), bytes - position)) {
                    throw IOException("Cached directory listing page has an invalid size")
                }
                position += page.size
                current = page.inputStream()
                return true
            }

            override fun read(): Int {
                if (current.available() == 0 && !nextPage()) return -1
                return current.read()
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                java.util.Objects.checkFromIndexSize(offset, length, buffer.size)
                if (length == 0) return 0
                if (current.available() == 0 && !nextPage()) return -1
                return current.read(buffer, offset, length)
            }
        }
    }

    private fun listingTotalAfterReplacement(path: String, size: Long): Long {
        val total = listingBytes ?: connection.createStatement().use { statement ->
            statement.executeQuery("""
                SELECT (SELECT coalesce(sum(length(listing)), 0) FROM native_listings) +
                       (SELECT coalesce(sum(bytes), 0) FROM large_listings)
            """.trimIndent()).use {
                it.next()
                it.getLong(1)
            }
        }
        listingBytes = total
        val previous = connection.prepareStatement("""
            SELECT coalesce((SELECT length(listing) FROM native_listings WHERE path = ?), 0) +
                   coalesce((SELECT bytes FROM large_listings WHERE path = ?), 0)
        """.trimIndent()).use {
            it.setString(1, path)
            it.setString(2, path)
            it.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else 0L }
        }
        return total - previous + size
    }

    private fun deleteListing(path: String, table: String) {
        connection.prepareStatement("DELETE FROM $table WHERE path = ?").use {
            it.setString(1, path)
            it.executeUpdate()
        }
    }

    fun recordListing(path: String, identity: String, listing: ByteArray) {
        if (listing.isEmpty()) return
        val updatedTotal = listingTotalAfterReplacement(path, listing.size.toLong())
        if (updatedTotal > LISTING_LIMIT) return
        deleteListing(path, "large_listing_pages")
        deleteListing(path, "large_listings")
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
        noteListing(path)
        if (++pending >= 32) flush()
    }

    fun recordLargeListing(path: String, identity: String, size: Long, input: InputStream, check: () -> Unit) {
        val updatedTotal = listingTotalAfterReplacement(path, size)
        if (updatedTotal > LISTING_LIMIT) return
        transactListing {
            deleteListing(path, "native_listings")
            deleteListing(path, "large_listing_pages")
            deleteListing(path, "large_listings")
            connection.prepareStatement("INSERT INTO large_listing_pages(path, ordinal, page) VALUES (?, ?, ?)").use {
                var offset = 0L
                while (offset < size) {
                    check()
                    val expected = minOf(PAGE_BYTES.toLong(), size - offset).toInt()
                    val page = input.readNBytes(expected)
                    if (page.size != expected || (offset + expected == size && page.last() != 0.toByte())) {
                        throw IOException("Incomplete directory listing spool")
                    }
                    it.setString(1, path)
                    it.setLong(2, offset / PAGE_BYTES)
                    it.setBytes(3, page)
                    it.executeUpdate()
                    offset += expected
                }
            }
            connection.prepareStatement("INSERT INTO large_listings(path, identity, bytes) VALUES (?, ?, ?)").use {
                it.setString(1, path)
                it.setString(2, identity)
                it.setLong(3, size)
                it.executeUpdate()
            }
        }
        listingBytes = updatedTotal
        noteListing(path)
        pending++
        flush()
    }

    private inline fun transactListing(write: () -> Unit) {
        val savepoint = connection.setSavepoint()
        try {
            write()
            connection.releaseSavepoint(savepoint)
        } catch (error: Exception) {
            connection.rollback(savepoint)
            connection.releaseSavepoint(savepoint)
            throw error
        }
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

    fun finishScan(pruneListings: Boolean = true) {
        // Keep only used, complete listings. Future walks still validate each
        // cached directory identity and visit all listed children.
        connection.createStatement().use {
            it.executeUpdate("DELETE FROM visited_entries")
            it.executeUpdate("DELETE FROM observed_files")
            it.executeUpdate("DELETE FROM traversal_resume")
            if (pruneListings) {
                it.executeUpdate("DELETE FROM native_listings WHERE path NOT IN (SELECT path FROM used_listings)")
                it.executeUpdate("DELETE FROM large_listing_pages WHERE path NOT IN (SELECT path FROM used_listings)")
                it.executeUpdate("DELETE FROM large_listings WHERE path NOT IN (SELECT path FROM used_listings)")
            }
            it.executeUpdate("DELETE FROM used_listings")
        }
        connection.commit()
        pending = 0
        listingBytes = null
    }

    override fun close() {
        connection.close()
    }

    private companion object {
        const val PAGE_BYTES = 64 * 1024
        const val LISTING_LIMIT = 64L * 1024 * 1024
    }
}
