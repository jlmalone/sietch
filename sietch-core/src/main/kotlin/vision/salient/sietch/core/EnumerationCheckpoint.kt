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
import java.util.UUID

/** Private entry-budget progress. Every entry is still revisited and validated before publication. */
internal class EnumerationCheckpoint(
    path: Path, private val completedSpoolLimit: Long = ObservationLimits.DEFAULT_LISTING_SPOOL_BYTES,
) : AutoCloseable {
    private val spoolDirectory = path.toAbsolutePath().parent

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
            it.executeUpdate("CREATE TABLE IF NOT EXISTS large_listings (path TEXT PRIMARY KEY, identity TEXT NOT NULL, bytes INTEGER NOT NULL)")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS large_listing_pages (path TEXT NOT NULL, ordinal INTEGER NOT NULL, page BLOB NOT NULL, PRIMARY KEY(path, ordinal))")
            it.executeUpdate("""
                CREATE TABLE IF NOT EXISTS completed_listing_spool (
                    id INTEGER PRIMARY KEY, path TEXT NOT NULL, identity TEXT NOT NULL,
                    bytes INTEGER NOT NULL, file_identity TEXT NOT NULL
                )
            """.trimIndent())
            it.executeUpdate("""
                CREATE TABLE IF NOT EXISTS completed_listing_spools (
                    path TEXT PRIMARY KEY, identity TEXT NOT NULL, bytes INTEGER NOT NULL,
                    file_identity TEXT NOT NULL, file_name TEXT NOT NULL UNIQUE
                )
            """.trimIndent())
            it.executeUpdate("CREATE TABLE IF NOT EXISTS checkpoint_root (id INTEGER PRIMARY KEY, identity TEXT NOT NULL)")
            it.executeUpdate("CREATE TEMP TABLE used_listings (path TEXT PRIMARY KEY)")
            it.executeUpdate("""
                CREATE TABLE IF NOT EXISTS traversal_directories (
                    path TEXT PRIMARY KEY, fingerprint TEXT NOT NULL, ignore_fingerprint TEXT,
                    listing_offset INTEGER NOT NULL DEFAULT 0, complete INTEGER NOT NULL DEFAULT 0
                )
            """.trimIndent())
            it.executeUpdate("CREATE INDEX IF NOT EXISTS traversal_incomplete ON traversal_directories(path) WHERE complete=0")
            it.executeUpdate("DROP TABLE IF EXISTS traversal_files")
            it.executeUpdate("""
                CREATE TABLE IF NOT EXISTS traversal_native_positions (
                    path TEXT PRIMARY KEY, start INTEGER NOT NULL, next INTEGER NOT NULL, digest TEXT NOT NULL
                )
            """.trimIndent())
            it.executeUpdate("""
                CREATE TABLE IF NOT EXISTS traversal_native_page_progress (
                    path TEXT PRIMARY KEY, start INTEGER NOT NULL, next INTEGER NOT NULL,
                    digest TEXT NOT NULL, completed INTEGER NOT NULL
                )
            """.trimIndent())
            it.executeUpdate("CREATE TABLE IF NOT EXISTS traversal_streaming_listings (path TEXT PRIMARY KEY)")
            it.executeUpdate("""
                CREATE TABLE IF NOT EXISTS traversal_priority_capture (
                    id INTEGER PRIMARY KEY, path TEXT NOT NULL, fingerprint TEXT NOT NULL, native INTEGER NOT NULL
                )
            """.trimIndent())
            it.executeUpdate("""
                CREATE TABLE IF NOT EXISTS traversal_capture_queue (
                    id INTEGER PRIMARY KEY, path TEXT NOT NULL UNIQUE, fingerprint TEXT NOT NULL, native INTEGER NOT NULL
                )
            """.trimIndent())
            it.executeUpdate("CREATE TABLE IF NOT EXISTS traversal_capture_turn (id INTEGER PRIMARY KEY CHECK(id=1))")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS traversal_rejected_native_directories (path TEXT PRIMARY KEY, fingerprint TEXT NOT NULL)")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS traversal_portable_prefixes (path TEXT PRIMARY KEY, entries INTEGER NOT NULL, digest BLOB NOT NULL)")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS traversal_native_stream_prefixes (path TEXT PRIMARY KEY, entries INTEGER NOT NULL, digest BLOB NOT NULL)")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS traversal_stalled_prefixes (path TEXT NOT NULL, native INTEGER NOT NULL, PRIMARY KEY(path, native))")
            it.executeUpdate("""
                CREATE TABLE IF NOT EXISTS traversal_sealed_files (
                    path TEXT PRIMARY KEY, fingerprint TEXT NOT NULL, size INTEGER NOT NULL, mount_scope TEXT NOT NULL
                )
            """.trimIndent())
            it.executeUpdate("""
                CREATE TABLE IF NOT EXISTS traversal_sealed_proofs (
                    path TEXT PRIMARY KEY, fingerprint TEXT NOT NULL, size INTEGER NOT NULL,
                    mount_scope TEXT NOT NULL, epoch TEXT NOT NULL
                )
            """.trimIndent())
            it.executeUpdate("""
                CREATE TABLE IF NOT EXISTS traversal_output (
                    sort_key BLOB PRIMARY KEY, observation TEXT NOT NULL, differs INTEGER NOT NULL
                )
            """.trimIndent())
            it.executeUpdate("CREATE INDEX IF NOT EXISTS traversal_output_differs ON traversal_output(differs)")
            it.executeUpdate("""
                CREATE TABLE IF NOT EXISTS traversal_output_b (
                    sort_key BLOB PRIMARY KEY, observation TEXT NOT NULL, differs INTEGER NOT NULL
                )
            """.trimIndent())
            it.executeUpdate("CREATE INDEX IF NOT EXISTS traversal_output_b_differs ON traversal_output_b(differs)")
            it.executeUpdate("""
                CREATE TABLE IF NOT EXISTS published_output_slot (
                    id INTEGER PRIMARY KEY, slot INTEGER NOT NULL, identity TEXT NOT NULL
                )
            """.trimIndent())
            it.executeUpdate("CREATE TABLE IF NOT EXISTS traversal_epoch (id INTEGER PRIMARY KEY, base TEXT NOT NULL, started TEXT NOT NULL)")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS traversal_repair (id INTEGER PRIMARY KEY, path TEXT NOT NULL)")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS traversal_file_repair (path TEXT PRIMARY KEY)")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS traversal_repair_rewind (id INTEGER PRIMARY KEY, next_path TEXT NOT NULL)")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS published_mount_scope (id INTEGER PRIMARY KEY, scope TEXT NOT NULL)")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS published_scan_cache_cleanup (id INTEGER PRIMARY KEY)")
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
    private val publishedSlot = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT slot, identity FROM published_output_slot WHERE id=1").use { rows ->
            if (!rows.next()) null else {
                val slot = rows.getInt(1)
                if (slot !in 0..1) throw IOException("Invalid published catalog row index")
                slot to rows.getString(2)
            }
        }
    }
    private val workingSlot = if (publishedSlot?.first == 0) 1 else 0
    private val workingTable = outputTable(workingSlot)
    private val publishedLookup = publishedSlot?.let {
        connection.prepareStatement("SELECT observation FROM ${outputTable(it.first)} WHERE sort_key=?")
    }

    private fun outputTable(slot: Int) = if (slot == 0) "traversal_output" else "traversal_output_b"

    fun hasPublishedRows(identity: String?): Boolean = identity != null && identity == publishedSlot?.second

    fun publishedMountMatches(identity: String?, scope: String): Boolean = hasPublishedRows(identity) &&
        connection.prepareStatement("SELECT 1 FROM published_mount_scope WHERE id=1 AND scope=?").use {
            it.setString(1, scope)
            it.executeQuery().use { rows -> rows.next() }
        }

    fun publishedRow(path: String): ObservedFile? = publishedLookup?.let { statement ->
        statement.setBytes(1, path.toByteArray(Charsets.UTF_16BE))
        statement.executeQuery().use { rows ->
            if (rows.next()) Json.decodeFromString<ObservedFile>(rows.getString(1)) else null
        }
    }

    fun bindRoot(rootIdentity: String, check: () -> Unit = {}) {
        if (boundRoot == rootIdentity) return
        val existing = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT identity FROM checkpoint_root WHERE id = 1").use {
                if (it.next()) it.getString(1) else null
            }
        }
        if (existing != rootIdentity) {
            // Invalidate the old binding before committing any partial cleanup.
            // The next cycle must finish cleanup even if the old root returns.
            resetTraversal()
            connection.createStatement().use {
                it.executeUpdate("DELETE FROM checkpoint_root")
                it.executeUpdate("DELETE FROM used_listings")
                it.executeUpdate("DELETE FROM completed_listing_spool")
                it.executeUpdate("DELETE FROM completed_listing_spools")
            }
            connection.commit()
            reapUnreferencedListingSpools(check)
            pending = 0
            boundRoot = null
            listingBytes = null
            for (table in listOf("visited_entries", "observed_files", "native_listings", "large_listing_pages", "large_listings")) {
                clearRowsInBatches(table, check)
            }
            connection.createStatement().use { it.executeUpdate("DELETE FROM published_scan_cache_cleanup") }
            connection.prepareStatement("""
                INSERT INTO checkpoint_root(id, identity) VALUES (1, ?)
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

    data class TraversalDirectory(val evidence: PublicationDirectory, val offset: Long, val complete: Boolean)
    data class TraversalEpoch(val started: String, val resumed: Boolean)

    fun beginTraversal(base: String, started: String, check: () -> Unit): TraversalEpoch {
        val cleanPublishedScan = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT 1 FROM published_scan_cache_cleanup WHERE id=1").use { it.next() }
        }
        if (cleanPublishedScan) {
            for (table in listOf("visited_entries", "observed_files")) clearRowsInBatches(table, check)
            connection.createStatement().use { it.executeUpdate("DELETE FROM published_scan_cache_cleanup") }
            connection.commit()
        }
        val saved = connection.createStatement().use {
            it.executeQuery("SELECT base, started FROM traversal_epoch WHERE id=1").use { rows ->
                if (rows.next()) rows.getString(1) to rows.getString(2) else null
            }
        }
        if (saved != null && saved.first == base) {
            repairSubtrees(check)
            repairQueuedFiles(check)
            return TraversalEpoch(saved.second, resumed = true)
        }
        resetTraversal()
        // Invalidate the old epoch before deleting its rows. A budget stop
        // leaves only disposable rows, and the next cycle resumes clearing them.
        for (table in traversalTables()) {
            clearRowsInBatches(table, check)
        }
        connection.prepareStatement("INSERT INTO traversal_epoch(id, base, started) VALUES (1, ?, ?)").use {
            it.setString(1, base)
            it.setString(2, started)
            it.executeUpdate()
        }
        pending++
        return TraversalEpoch(started, resumed = false)
    }

    private fun clearRowsInBatches(table: String, check: () -> Unit) {
        do {
            check()
            val deleted = connection.createStatement().use {
                it.executeUpdate("DELETE FROM $table WHERE rowid IN (SELECT rowid FROM $table LIMIT 2048)")
            }
            connection.commit()
            pending = 0
        } while (deleted > 0)
    }

    fun enterDirectory(evidence: PublicationDirectory): TraversalDirectory {
        val existing = connection.prepareStatement("""
            SELECT fingerprint, ignore_fingerprint, listing_offset, complete FROM traversal_directories WHERE path=?
        """.trimIndent()).use {
            it.setString(1, evidence.path)
            it.executeQuery().use { rows ->
                if (!rows.next()) null else TraversalDirectory(
                    PublicationDirectory(evidence.path, rows.getString(1), rows.getString(2)), rows.getLong(3), rows.getBoolean(4),
                )
            }
        }
        if (existing != null) {
            if (existing.evidence != evidence) throw DirectoryEvidenceChanged(evidence.path)
            return existing
        }
        connection.prepareStatement("INSERT INTO traversal_directories(path, fingerprint, ignore_fingerprint) VALUES (?, ?, ?)").use {
            it.setString(1, evidence.path)
            it.setString(2, evidence.fingerprint)
            it.setString(3, evidence.ignoreFingerprint)
            it.executeUpdate()
        }
        if (++pending >= 256) flush()
        return TraversalDirectory(evidence, offset = 0, complete = false)
    }

    private val directoryOffset = connection.prepareStatement("UPDATE traversal_directories SET listing_offset=? WHERE path=?")

    fun advanceDirectory(path: String, offset: Long) {
        directoryOffset.setLong(1, offset)
        directoryOffset.setString(2, path)
        if (directoryOffset.executeUpdate() != 1) throw IOException("Directory checkpoint is missing")
        if (++pending >= 256) flush()
    }

    fun nativePosition(path: String): NativeDirectoryCursor? =
        connection.prepareStatement("SELECT start, next, digest FROM traversal_native_positions WHERE path=?").use {
            it.setString(1, path)
            it.executeQuery().use { rows ->
                if (rows.next()) NativeDirectoryCursor(rows.getLong(1), rows.getLong(2), rows.getString(3)) else null
            }
        }

    fun advanceNativePosition(path: String, cursor: NativeDirectoryCursor) {
        connection.prepareStatement("""
            INSERT INTO traversal_native_positions(path, start, next, digest) VALUES (?, ?, ?, ?)
            ON CONFLICT(path) DO UPDATE SET start=excluded.start, next=excluded.next, digest=excluded.digest
        """.trimIndent()).use {
            it.setString(1, path)
            it.setLong(2, cursor.start)
            it.setLong(3, cursor.next)
            it.setString(4, cursor.digest)
            it.executeUpdate()
        }
        deleteListing(path, "traversal_native_page_progress")
        if (++pending >= 256) flush()
    }

    data class NativePageProgress(val cursor: NativeDirectoryCursor, val completed: Int)

    fun nativePageProgress(path: String): NativePageProgress? =
        connection.prepareStatement("SELECT start, next, digest, completed FROM traversal_native_page_progress WHERE path=?").use {
            it.setString(1, path)
            it.executeQuery().use { row ->
                if (row.next()) NativePageProgress(
                    NativeDirectoryCursor(row.getLong(1), row.getLong(2), row.getString(3)), row.getInt(4),
                ) else null
            }
        }

    fun saveNativePageProgress(path: String, cursor: NativeDirectoryCursor, completed: Int) {
        connection.prepareStatement("INSERT OR REPLACE INTO traversal_native_page_progress VALUES (?,?,?,?,?)").use {
            it.setString(1, path)
            it.setLong(2, cursor.start)
            it.setLong(3, cursor.next)
            it.setString(4, cursor.digest)
            it.setInt(5, completed)
            it.executeUpdate()
        }
        if (++pending >= 256) flush()
    }

    fun streamsNativeListing(path: String): Boolean =
        connection.prepareStatement("SELECT 1 FROM traversal_streaming_listings WHERE path=?").use {
            it.setString(1, path)
            it.executeQuery().use { rows -> rows.next() }
        }

    fun rememberStreamingListing(path: String) {
        connection.prepareStatement("INSERT OR IGNORE INTO traversal_streaming_listings(path) VALUES (?)").use {
            it.setString(1, path)
            pending += it.executeUpdate()
        }
    }

    data class PriorityCapture(val path: String, val fingerprint: String, val native: Boolean)

    fun requestPriorityCapture(path: String, fingerprint: String, native: Boolean) {
        connection.prepareStatement("""
            INSERT OR IGNORE INTO traversal_capture_queue(path,fingerprint,native)
            SELECT ?,?,? WHERE (SELECT count(*) FROM traversal_capture_queue) < 32
        """.trimIndent()).use {
            it.setString(1, path)
            it.setString(2, fingerprint)
            it.setInt(3, if (native) 1 else 0)
            pending += it.executeUpdate()
        }
    }

    fun pendingPriorityCapture(): PriorityCapture? =
        connection.createStatement().use {
            it.executeQuery("""
                SELECT path,fingerprint,native,0 AS sequence FROM traversal_priority_capture WHERE id=1
                UNION ALL
                SELECT path,fingerprint,native,id FROM traversal_capture_queue
                ORDER BY sequence LIMIT 1
            """.trimIndent()).use { rows ->
                if (rows.next()) PriorityCapture(rows.getString(1), rows.getString(2), rows.getBoolean(3)) else null
            }
        }

    fun takeTraversalTurn(): Boolean {
        val removed = connection.createStatement().use { it.executeUpdate("DELETE FROM traversal_capture_turn") }
        if (removed == 0) return false
        pending += removed
        flush()
        return true
    }

    fun recordPriorityCaptureStarted() {
        connection.createStatement().use {
            pending += it.executeUpdate("INSERT OR IGNORE INTO traversal_capture_turn VALUES (1)")
        }
        flush()
    }

    fun finishPriorityCapture(path: String, keepTraversalTurn: Boolean = false) {
        for (table in listOf("traversal_priority_capture", "traversal_capture_queue")) {
            connection.prepareStatement("DELETE FROM $table WHERE path=?").use {
                it.setString(1, path)
                pending += it.executeUpdate()
            }
        }
        if (!keepTraversalTurn) connection.createStatement().use {
            pending += it.executeUpdate("DELETE FROM traversal_capture_turn")
        }
        flush()
    }

    fun rejectedDirectoryCursor(path: String, fingerprint: String): Boolean =
        connection.prepareStatement("SELECT 1 FROM traversal_rejected_native_directories WHERE path=? AND fingerprint=?").use {
            it.setString(1, path)
            it.setString(2, fingerprint)
            it.executeQuery().use { rows -> rows.next() }
        }

    fun rejectDirectoryCursor(path: String, fingerprint: String) {
        connection.prepareStatement("INSERT OR REPLACE INTO traversal_rejected_native_directories VALUES (?,?)").use {
            it.setString(1, path)
            it.setString(2, fingerprint)
            it.executeUpdate()
        }
        pending++
    }

    data class ListingPrefix(val entries: Long, val digest: ByteArray)

    private fun prefixTable(native: Boolean) = if (native) "traversal_native_stream_prefixes" else "traversal_portable_prefixes"

    private fun traversalTables() = listOf(
        "traversal_directories", "traversal_native_positions", "traversal_native_page_progress", "traversal_streaming_listings",
        "traversal_rejected_native_directories",
        prefixTable(false), prefixTable(true), "traversal_stalled_prefixes", "traversal_capture_queue",
        "traversal_sealed_files", "traversal_sealed_proofs", workingTable,
    )

    private val sealedInsert = connection.prepareStatement("INSERT OR REPLACE INTO traversal_sealed_proofs VALUES (?,?,?,?,?)")

    data class SealedFileProof(val fingerprint: String, val size: Long)

    fun sealedFileProofs(paths: List<String>, scope: String, epoch: String): Map<String, SealedFileProof> {
        require(paths.size in 1..32)
        val parameters = paths.joinToString(",") { "?" }
        return connection.prepareStatement("""
            SELECT path, fingerprint, size FROM traversal_sealed_proofs
            WHERE mount_scope=? AND epoch=? AND path IN ($parameters)
        """.trimIndent()).use { statement ->
            statement.setString(1, scope)
            statement.setString(2, epoch)
            paths.forEachIndexed { index, path -> statement.setString(index + 3, path) }
            statement.executeQuery().use { rows ->
                buildMap { while (rows.next()) put(rows.getString(1), SealedFileProof(rows.getString(2), rows.getLong(3))) }
            }
        }
    }

    fun recordSealedFileProof(path: String, fingerprint: String, size: Long, scope: String, epoch: String) {
        sealedInsert.setString(1, path)
        sealedInsert.setString(2, fingerprint)
        sealedInsert.setLong(3, size)
        sealedInsert.setString(4, scope)
        sealedInsert.setString(5, epoch)
        sealedInsert.executeUpdate()
        if (++pending >= 256) flush()
    }

    fun stalledListingPrefix(path: String, native: Boolean): Boolean =
        connection.prepareStatement("SELECT 1 FROM traversal_stalled_prefixes WHERE path=? AND native=?").use {
            it.setString(1, path)
            it.setInt(2, if (native) 1 else 0)
            it.executeQuery().use { rows -> rows.next() }
        }

    fun markListingPrefixStalled(path: String, native: Boolean, stalled: Boolean): Boolean {
        val sql = if (stalled) "INSERT OR IGNORE INTO traversal_stalled_prefixes VALUES (?,?)"
            else "DELETE FROM traversal_stalled_prefixes WHERE path=? AND native=?"
        return connection.prepareStatement(sql).use {
            it.setString(1, path)
            it.setInt(2, if (native) 1 else 0)
            val changed = it.executeUpdate()
            pending += changed
            changed != 0
        }
    }

    fun listingPrefix(path: String, native: Boolean): ListingPrefix? =
        connection.prepareStatement("SELECT entries, digest FROM ${prefixTable(native)} WHERE path=?").use {
            it.setString(1, path)
            it.executeQuery().use { rows ->
                if (rows.next()) ListingPrefix(rows.getLong(1), rows.getBytes(2)) else null
            }
        }

    fun saveListingPrefix(path: String, native: Boolean, entries: Long, digest: ByteArray) {
        connection.prepareStatement("""
            INSERT INTO ${prefixTable(native)}(path, entries, digest) VALUES (?, ?, ?)
            ON CONFLICT(path) DO UPDATE SET entries=excluded.entries, digest=excluded.digest
        """.trimIndent()).use {
            it.setString(1, path)
            it.setLong(2, entries)
            it.setBytes(3, digest)
            it.executeUpdate()
        }
        if (++pending >= 256) flush()
    }

    fun finishDirectory(path: String) {
        connection.prepareStatement("UPDATE traversal_directories SET complete=1 WHERE path=?").use {
            it.setString(1, path)
            if (it.executeUpdate() != 1) throw IOException("Directory checkpoint is missing")
        }
        pending++
        discardCompletedSpool(path)
        if (pending >= 256) flush()
    }

    private val stageFile = connection.prepareStatement("""
        INSERT INTO $workingTable(sort_key, observation, differs) VALUES (?, ?, ?)
        ON CONFLICT(sort_key) DO UPDATE SET observation=excluded.observation, differs=excluded.differs
    """.trimIndent())

    fun stage(file: ObservedFile, previous: ObservedFile?) {
        stageFile.setBytes(1, file.relativePath.toByteArray(Charsets.UTF_16BE))
        stageFile.setString(2, Json.encodeToString(ObservedFile.serializer(), file))
        stageFile.setInt(3, when {
            previous == null -> 2
            file != previous -> 1
            else -> 0
        })
        stageFile.executeUpdate()
        if (++pending >= 256) flush()
    }

    private val stagedFileExists = connection.prepareStatement("SELECT 1 FROM $workingTable WHERE sort_key=?")

    fun hasStagedFile(path: String): Boolean {
        stagedFileExists.setBytes(1, path.toByteArray(Charsets.UTF_16BE))
        return stagedFileExists.executeQuery().use { it.next() }
    }

    fun requireCompleteRoot(epoch: String) {
        val matches = connection.prepareStatement("""
            SELECT EXISTS (SELECT 1 FROM traversal_directories WHERE path='' AND complete=1)
               AND NOT EXISTS (SELECT 1 FROM traversal_directories WHERE complete=0)
               AND NOT EXISTS (SELECT 1 FROM traversal_repair)
               AND NOT EXISTS (SELECT 1 FROM traversal_file_repair)
            FROM traversal_epoch WHERE id=1 AND started=?
        """.trimIndent()).use {
            it.setString(1, epoch)
            it.executeQuery().use { rows -> if (rows.next()) rows.getBoolean(1) else null }
        }
        when (matches) {
            null -> throw TraversalChanged("Complete root evidence no longer matches the pending traversal")
            false -> throw IncompleteTraversalEvidence()
            true -> Unit
        }
    }

    fun hasCompleteDirectory(path: String): Boolean =
        connection.prepareStatement("SELECT 1 FROM traversal_directories WHERE path=? AND complete=1").use {
            it.setString(1, path)
            it.executeQuery().use { rows -> rows.next() }
        }

    fun completeDirectoryEvidence(path: String): PublicationDirectory? =
        connection.prepareStatement("SELECT fingerprint, ignore_fingerprint FROM traversal_directories WHERE path=? AND complete=1").use {
            it.setString(1, path)
            it.executeQuery().use { rows ->
                if (rows.next()) PublicationDirectory(path, rows.getString(1), rows.getString(2)) else null
            }
        }

    fun directoryPages(epoch: String, afterPath: String?, pageSize: Int): Sequence<List<PublicationDirectory>> = sequence {
        requireCompleteRoot(epoch)
        var after = afterPath
        while (true) {
            val filter = if (after == null) "" else "WHERE path > ?"
            val page = connection.prepareStatement("""
                SELECT path, fingerprint, ignore_fingerprint, complete
                FROM traversal_directories $filter ORDER BY path LIMIT ?
            """.trimIndent()).use { statement ->
                if (after != null) statement.setString(1, after)
                statement.setInt(if (after == null) 1 else 2, pageSize)
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            if (!rows.getBoolean(4)) throw IOException("Directory traversal is incomplete")
                            add(PublicationDirectory(rows.getString(1), rows.getString(2), rows.getString(3)))
                        }
                    }
                }
            }
            if (after == null && page.firstOrNull()?.path != "") throw TraversalChanged("Root directory evidence is missing")
            if (page.isEmpty()) break
            yield(page)
            after = page.last().path
        }
    }

    fun stagedFileCount(): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT count(*) FROM $workingTable").use { rows ->
                rows.next()
                rows.getLong(1).also { if (it !in 0L..Int.MAX_VALUE.toLong()) throw IOException("Catalog row count exceeds supported range") }.toInt()
            }
        }

    fun stagedFilesDiffer(): Boolean =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT 1 FROM $workingTable WHERE differs>0 LIMIT 1").use { it.next() }
        }

    fun stagedNewFileCount(): Long =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT count(*) FROM $workingTable WHERE differs=2").use { rows ->
                rows.next()
                rows.getLong(1)
            }
        }

    fun visitOmittedPublishedPaths(
        identity: String?, after: String?, includeAfter: Boolean, check: () -> Unit,
        onProgress: (String, Boolean) -> Unit, visit: (String) -> String?,
    ) {
        if (!hasPublishedRows(identity)) return
        val published = outputTable(requireNotNull(publishedSlot).first)
        var lowerBound = after?.toByteArray(Charsets.UTF_16BE)
        var inclusive = includeAfter
        while (true) {
            check()
            val filter = when {
                lowerBound == null -> ""
                inclusive -> "WHERE old.sort_key>=?"
                else -> "WHERE old.sort_key>?"
            }
            val page = connection.prepareStatement("""
                WITH prior_page AS MATERIALIZED (
                    SELECT old.sort_key FROM $published old $filter ORDER BY old.sort_key LIMIT 512
                )
                SELECT old.sort_key, 1 AS omitted FROM prior_page old
                WHERE NOT EXISTS (SELECT 1 FROM $workingTable staged WHERE staged.sort_key=old.sort_key)
                UNION ALL
                SELECT max(sort_key), 0 FROM prior_page HAVING count(*)>0
                ORDER BY sort_key, omitted DESC
            """.trimIndent()).use { statement ->
                lowerBound?.let { statement.setBytes(1, it) }
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) add(rows.getBytes(1) to rows.getBoolean(2))
                    }
                }
            }
            if (page.isEmpty()) break
            var excludedDirectory: String? = null
            for ((key, omitted) in page) {
                if (omitted) {
                    val path = key.toString(Charsets.UTF_16BE)
                    excludedDirectory = visit(path)
                    if (excludedDirectory != null) break
                    onProgress(path, false)
                }
            }
            // The BLOB keys are UTF-16BE. '0' is the immediate successor
            // of '/' and must remain eligible as the next inclusive bound.
            // Otherwise the final row carries the page boundary even when no path was omitted.
            val nextBound = excludedDirectory?.let { "${it}0".toByteArray(Charsets.UTF_16BE) } ?: page.last().first
            lowerBound = nextBound
            inclusive = excludedDirectory != null
            onProgress(nextBound.toString(Charsets.UTF_16BE), inclusive)
        }
    }

    data class StagedFile(val observation: ObservedFile, val newPath: Boolean)

    fun stagedFilePage(after: String?): List<StagedFile> {
        val filter = if (after == null) "" else "WHERE sort_key>?"
        return connection.prepareStatement("SELECT observation, differs=2 FROM $workingTable $filter ORDER BY sort_key LIMIT 128").use { statement ->
            if (after != null) statement.setBytes(1, after.toByteArray(Charsets.UTF_16BE))
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(StagedFile(Json.decodeFromString<ObservedFile>(rows.getString(1)), rows.getBoolean(2)))
                    }
                }
            }
        }
    }

    fun resetTraversal() {
        connection.createStatement().use {
            it.executeUpdate("DELETE FROM traversal_epoch")
            it.executeUpdate("DELETE FROM traversal_repair")
            it.executeUpdate("DELETE FROM traversal_file_repair")
            it.executeUpdate("DELETE FROM traversal_repair_rewind")
            it.executeUpdate("DELETE FROM traversal_priority_capture")
            it.executeUpdate("DELETE FROM traversal_capture_queue")
            it.executeUpdate("DELETE FROM traversal_capture_turn")
        }
        pending++
    }

    fun repairDirectory(path: String) = repairDirectories(listOf(path))

    fun repairDirectories(paths: List<String>) {
        val repairRoots = mutableListOf<String>()
        if ("" in paths) {
            repairRoots += ""
        } else {
            for (path in paths.distinct().sorted()) {
                if (repairRoots.none { path.startsWith("$it/") }) repairRoots += path
            }
        }
        connection.prepareStatement("INSERT INTO traversal_repair(path) VALUES (?)").use { statement ->
            for (path in repairRoots) {
                statement.setString(1, path)
                statement.addBatch()
            }
            statement.executeBatch()
        }
        pending++
    }

    fun repairFile(path: String) = repairFiles(listOf(path))

    fun repairFiles(paths: List<String>) {
        connection.prepareStatement("INSERT OR IGNORE INTO traversal_file_repair(path) VALUES (?)").use { insert ->
            for (path in paths.distinct()) {
                insert.setString(1, path)
                insert.addBatch()
            }
            insert.executeBatch()
        }
        pending++
    }

    private fun repairQueuedFiles(check: () -> Unit) {
        while (true) {
            check()
            val paths = connection.createStatement().use { statement ->
                statement.executeQuery("SELECT path FROM traversal_file_repair ORDER BY path LIMIT 16").use { rows ->
                    buildList { while (rows.next()) add(rows.getString(1)) }
                }
            }
            if (paths.isEmpty()) return
            applyFileRepairs(paths)
            connection.commit()
            pending = 0
        }
    }

    private fun applyFileRepairs(paths: List<String>) {
        transactListing {
            for (path in paths) {
                deleteListing(path, "traversal_sealed_files")
                deleteListing(path, "traversal_sealed_proofs")
            }
            val rewound = mutableSetOf<String>()
            connection.prepareStatement("DELETE FROM $workingTable WHERE sort_key=?").use {
                for (path in paths) {
                    it.setBytes(1, path.toByteArray(Charsets.UTF_16BE))
                    it.executeUpdate()
                    deleteListing(path, "observed_files")
                    rewindAncestors(path.substringBeforeLast('/', ""), rewound = rewound) {}
                    deleteListing(path, "traversal_file_repair")
                }
            }
        }
    }

    private fun repairSubtrees(check: () -> Unit) {
        val listingTables = listOf("native_listings", "large_listings", "large_listing_pages")
        while (true) {
            check()
            val (id, path, savedAncestor) = connection.createStatement().use {
                it.executeQuery("""
                    SELECT repair.id, repair.path, rewind.next_path
                    FROM traversal_repair repair LEFT JOIN traversal_repair_rewind rewind ON rewind.id=repair.id
                    ORDER BY repair.id LIMIT 1
                """.trimIndent()).use { rows ->
                    if (rows.next()) Triple(rows.getLong(1), rows.getString(2), rows.getString(3)) else return
                }
            }
            connection.prepareStatement("INSERT OR REPLACE INTO traversal_repair_rewind VALUES (?,?)").use { save ->
                fun checkpoint(ancestor: String) {
                    save.setLong(1, id)
                    save.setString(2, ancestor)
                    save.executeUpdate()
                    connection.commit()
                    pending = 0
                }
                val firstAncestor = savedAncestor ?: path.substringBeforeLast('/', "").also { ancestor ->
                    repairSubtree(path, listingTables, check)
                    checkpoint(ancestor)
                }
                listingBytes = null
                rewindAncestors(firstAncestor, listingTables, ::checkpoint, check = check)
            }
            connection.prepareStatement("DELETE FROM traversal_repair_rewind WHERE id=?").use {
                it.setLong(1, id)
                it.executeUpdate()
            }
            connection.prepareStatement("DELETE FROM traversal_repair WHERE id=?").use {
                it.setLong(1, id)
                it.executeUpdate()
            }
            pending++
            flush()
        }
    }

    private fun repairSubtree(path: String, listingTables: List<String>, check: () -> Unit) {
        listingBytes = null
        for (spool in completedSpools()) {
            if (path.isEmpty() || spool.path.isEmpty() || spool.path == path ||
                spool.path.startsWith("$path/") || path.startsWith("${spool.path}/")
            ) {
                check()
                discardCompletedSpool(spool.path)
            }
        }
        for (table in traversalTables() + listingTables) {
            // Streaming preference is a retry decision, independent of the
            // listing evidence this repair invalidates.
            if (table == "traversal_streaming_listings" || table == "traversal_rejected_native_directories") continue
            if (path.isEmpty()) {
                clearRowsInBatches(table, check)
                continue
            }
            val staged = table == workingTable
            val column = if (staged) "sort_key" else "path"
            connection.prepareStatement("""
                DELETE FROM $table WHERE rowid IN (
                    SELECT rowid FROM $table WHERE $column=? OR ($column>=? AND $column<?) LIMIT 2048
                )
            """.trimIndent()).use { statement ->
                listOf(path, "$path/", "${path}0").forEachIndexed { index, value ->
                    if (staged) statement.setBytes(index + 1, value.toByteArray(Charsets.UTF_16BE))
                    else statement.setString(index + 1, value)
                }
                do {
                    check()
                    val deleted = statement.executeUpdate()
                    connection.commit()
                    pending = 0
                } while (deleted > 0)
            }
        }
    }

    private fun rewindAncestors(
        firstAncestor: String, listingTables: List<String> = emptyList(),
        checkpoint: (String) -> Unit = {}, rewound: MutableSet<String>? = null, check: () -> Unit,
    ) {
        var ancestor = firstAncestor
        connection.prepareStatement("UPDATE traversal_directories SET complete=0, listing_offset=0 WHERE path=?").use { rewind ->
            do {
                check()
                if (rewound?.add(ancestor) == false) break
                rewind.setString(1, ancestor)
                rewind.executeUpdate()
                deleteListing(ancestor, "traversal_native_positions")
                deleteListing(ancestor, "traversal_native_page_progress")
                deleteListing(ancestor, prefixTable(false))
                deleteListing(ancestor, prefixTable(true))
                deleteListing(ancestor, "traversal_stalled_prefixes")
                for (table in listingTables) deleteListing(ancestor, table)
                if (ancestor.isEmpty()) break
                ancestor = ancestor.substringBeforeLast('/', "")
                checkpoint(ancestor)
            } while (true)
        }
    }

    fun listing(path: String, identity: String): InputStream? {
        val spool = completedSpools(path).firstOrNull { it.identity == identity }
        if (spool != null) {
            val file = listingSpoolPath(spool.fileName)
            if (spool.bytes !in 1..completedSpoolLimit || !Files.isRegularFile(file, NOFOLLOW_LINKS) ||
                Files.size(file) != spool.bytes || stagedIdentity(file) != spool.fileIdentity
            ) {
                discardCompletedSpool(path)
                throw DirectoryEvidenceChanged(path)
            }
            return Files.newInputStream(file, NOFOLLOW_LINKS)
        }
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
        if (bytes !in 1..LISTING_LIMIT) throw DirectoryEvidenceChanged(path, "Invalid cached directory listing size")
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
                        if (!rows.next()) throw DirectoryEvidenceChanged(path, "Cached directory listing page is missing")
                        rows.getBytes(1)
                    }
                }
                if (page.size.toLong() != minOf(PAGE_BYTES.toLong(), bytes - position)) {
                    throw DirectoryEvidenceChanged(path, "Cached directory listing page has an invalid size")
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

            override fun skip(count: Long): Long {
                if (count <= 0) return 0
                val consumed = position - current.available()
                val skipped = minOf(count, bytes - consumed)
                val target = consumed + skipped
                if (target == bytes) {
                    position = bytes
                    current = ByteArray(0).inputStream()
                } else {
                    val within = target % PAGE_BYTES
                    position = target - within
                    current = ByteArray(0).inputStream()
                    if (within != 0L) {
                        if (!nextPage()) throw IOException("Cached directory listing is incomplete")
                        current.skipNBytes(within)
                    }
                }
                return skipped
            }
        }
    }

    fun recordCompletedSpool(path: String, identity: String, size: Long, install: (Path) -> Unit): Boolean {
        if (size !in 1..completedSpoolLimit) return false
        val existing = completedSpools()
        if (existing.filterNot { it.path == path }.sumOf { it.bytes } > completedSpoolLimit - size) return false
        if (existing.any { it.path == path }) discardCompletedSpool(path)
        val file = listingSpoolPath("completed-directory-listing-${UUID.randomUUID()}.spool")
        install(file)
        require(Files.size(file) == size) { "Incomplete directory spool" }
        connection.prepareStatement("INSERT INTO completed_listing_spools VALUES (?,?,?,?,?)").use {
            it.setString(1, path)
            it.setString(2, identity)
            it.setLong(3, size)
            it.setString(4, stagedIdentity(file))
            it.setString(5, file.fileName.toString())
            it.executeUpdate()
        }
        pending++
        flush()
        return true
    }

    private data class CompletedSpool(
        val path: String, val identity: String, val bytes: Long, val fileIdentity: String, val fileName: String,
    )

    private fun completedSpools(path: String? = null): List<CompletedSpool> {
        val filter = if (path != null) "WHERE path=?" else ""
        return connection.prepareStatement("""
            SELECT path,identity,bytes,file_identity,file_name FROM completed_listing_spools $filter
            UNION ALL
            SELECT path,identity,bytes,file_identity,'completed-directory-listing.spool' FROM completed_listing_spool $filter
        """.trimIndent()).use { statement ->
            if (path != null) {
                statement.setString(1, path)
                statement.setString(2, path)
            }
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(CompletedSpool(
                        rows.getString(1), rows.getString(2), rows.getLong(3), rows.getString(4), rows.getString(5),
                    ))
                }
            }
        }
    }

    private fun listingSpoolPath(name: String): Path {
        require(name == "completed-directory-listing.spool" || COMPLETED_SPOOL_NAME.matches(name)) {
            "Invalid completed listing spool name"
        }
        return spoolDirectory.resolve(name)
    }

    fun reapUnreferencedListingSpools(check: () -> Unit) {
        val referenced = completedSpools().map { it.fileName }.toSet()
        Files.newDirectoryStream(spoolDirectory, "completed-directory-listing*.spool").use { files ->
            for (file in files) {
                check()
                val name = file.fileName.toString()
                if ((name == "completed-directory-listing.spool" || COMPLETED_SPOOL_NAME.matches(name)) &&
                    name !in referenced && Files.isRegularFile(file, NOFOLLOW_LINKS)
                ) Files.deleteIfExists(file)
            }
        }
    }

    fun trimCompletedListingSpools(check: () -> Unit) {
        var remaining = completedSpoolLimit
        // Prefer parent listings, whose loss can also rewind nested cursors.
        for (spool in completedSpools().sortedBy { it.path }) {
            check()
            if (spool.bytes in 1..remaining) remaining -= spool.bytes
            else discardCompletedSpool(spool.path)
        }
    }

    private fun discardCompletedSpool(path: String) {
        val owned = completedSpools(path)
        if (owned.isEmpty()) return
        for (table in listOf("completed_listing_spool", "completed_listing_spools")) {
            connection.prepareStatement("DELETE FROM $table WHERE path=?").use {
                it.setString(1, path)
                it.executeUpdate()
            }
        }
        pending++
        flush()
        owned.forEach { Files.deleteIfExists(listingSpoolPath(it.fileName)) }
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

    private fun reserveListing(path: String, size: Long): Long? {
        if (size > LISTING_LIMIT) return null
        var total = listingTotalAfterReplacement(path, size)
        if (total <= LISTING_LIMIT) return total

        // An unfinished directory may still have an active reader or a durable
        // cursor. Completed directories and listings from earlier scans can be
        // discarded without invalidating either.
        val candidates = connection.prepareStatement("""
            SELECT listings.path, listings.bytes
            FROM (
                SELECT path, length(listing) AS bytes FROM native_listings
                UNION ALL
                SELECT path, bytes FROM large_listings
            ) AS listings
            WHERE listings.path <> ? AND NOT EXISTS (
                SELECT 1 FROM traversal_directories
                WHERE path = listings.path AND complete = 0
            )
            LIMIT 128
        """.trimIndent()).use {
            it.setString(1, path)
            it.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(rows.getString(1) to rows.getLong(2))
                }
            }
        }
        var reclaimed = 0L
        transactListing {
            for ((oldPath, bytes) in candidates) {
                deleteListing(oldPath, "native_listings")
                deleteListing(oldPath, "large_listing_pages")
                deleteListing(oldPath, "large_listings")
                reclaimed += bytes
                total -= bytes
                if (total <= LISTING_LIMIT) break
            }
        }
        if (reclaimed > 0) {
            listingBytes = checkNotNull(listingBytes) - reclaimed
            pending++
        }
        return total.takeIf { it <= LISTING_LIMIT }
    }

    fun recordListing(path: String, identity: String, listing: ByteArray): Boolean {
        if (listing.isEmpty()) return false
        val updatedTotal = reserveListing(path, listing.size.toLong()) ?: return false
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
        return true
    }

    fun recordLargeListing(path: String, identity: String, size: Long, input: InputStream, check: () -> Unit): Boolean {
        val updatedTotal = reserveListing(path, size) ?: return false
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
        return true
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

    fun finishScan(publishedIdentity: String, pruneListings: Boolean = true, mountScope: String? = null) {
        // Keep only used, complete listings. Future walks still validate each
        // cached directory identity and visit all listed children.
        connection.createStatement().use {
            // Retire discovery rows within future scan budgets. They must be gone
            // before a new traversal starts, but do not gate publication.
            it.executeUpdate("INSERT OR IGNORE INTO published_scan_cache_cleanup(id) VALUES (1)")
            if (pruneListings) {
                it.executeUpdate("DELETE FROM native_listings WHERE path NOT IN (SELECT path FROM used_listings)")
                it.executeUpdate("DELETE FROM large_listing_pages WHERE path NOT IN (SELECT path FROM used_listings)")
                it.executeUpdate("DELETE FROM large_listings WHERE path NOT IN (SELECT path FROM used_listings)")
            }
            it.executeUpdate("DELETE FROM used_listings")
            it.executeUpdate("DELETE FROM published_mount_scope")
        }
        if (mountScope != null) {
            connection.prepareStatement("INSERT INTO published_mount_scope(id, scope) VALUES (1, ?)").use {
                it.setString(1, mountScope)
                it.executeUpdate()
            }
        }
        connection.prepareStatement("""
            INSERT INTO published_output_slot(id, slot, identity) VALUES (1, ?, ?)
            ON CONFLICT(id) DO UPDATE SET slot=excluded.slot, identity=excluded.identity
        """.trimIndent()).use {
            it.setInt(1, workingSlot)
            it.setString(2, publishedIdentity)
            it.executeUpdate()
        }
        resetTraversal()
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
        val COMPLETED_SPOOL_NAME = Regex("completed-directory-listing-[a-f0-9-]{36}\\.spool")
    }
}
