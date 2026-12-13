package vision.salient.sietch.core

import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

/** A read transaction over the row index belonging to one installed observation. */
class PublishedObservationRows private constructor(
    private val connection: Connection,
    private val table: String,
    val summary: ObservationSummary,
) : AutoCloseable {
    fun files(): Sequence<ObservedFile> = filesAfter(null, 0)

    /** Resume a sorted read with the completed row count from the same observation. */
    fun filesAfter(path: String?, completedRows: Int): Sequence<ObservedFile> = sequence {
        require(completedRows in 0..summary.fileCount && (completedRows == 0) == (path == null))
        var after = path?.toByteArray(Charsets.UTF_16BE) ?: ByteArray(0)
        var seen = completedRows
        while (true) {
            val page = connection.prepareStatement("""
                SELECT sort_key, observation FROM $table WHERE sort_key > ? ORDER BY sort_key LIMIT 128
            """.trimIndent()).use { statement ->
                statement.setBytes(1, after)
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            after = rows.getBytes(1)
                            val file = Json.decodeFromString<ObservedFile>(rows.getString(2))
                            if (!after.contentEquals(file.relativePath.toByteArray(Charsets.UTF_16BE))) {
                                throw IOException("Published observation row has an invalid sort key")
                            }
                            add(file)
                        }
                    }
                }
            }
            if (page.isEmpty()) break
            seen = Math.addExact(seen, page.size)
            if (seen > summary.fileCount) throw IOException("Published row index exceeds its recorded file count")
            yieldAll(page)
        }
        if (seen != summary.fileCount) throw IOException("Published row index is missing files")
    }

    override fun close() = connection.close()

    companion object {
        /** Returns null when the index is unavailable or belongs to another observation. */
        fun open(observation: Path): PublishedObservationRows? {
            val directory = observation.toAbsolutePath().parent
            val marker = directory.resolve("published-observation-summary.json")
            val database = directory.resolve("enumeration-progress.db")
            if (!Files.isRegularFile(observation, NOFOLLOW_LINKS) || !Files.isRegularFile(marker, NOFOLLOW_LINKS) ||
                !Files.isRegularFile(database, NOFOLLOW_LINKS)
            ) return null
            val baseline = try {
                Files.newInputStream(marker, NOFOLLOW_LINKS).use { input ->
                    val data = input.readNBytes(4097)
                    if (data.size > 4096) return null
                    Json.decodeFromString<PublicationBaseline>(data.decodeToString(throwOnInvalidSequence = true))
                }
            } catch (_: IOException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (baseline.summary.fileCount < 0 || baseline.identity != stagedIdentity(observation)) return null
            val connection = try {
                DriverManager.getConnection("jdbc:sqlite:${database.toUri().toASCIIString()}?mode=ro")
            } catch (_: SQLException) {
                return null
            }
            var keep = false
            try {
                connection.createStatement().use { it.execute("PRAGMA busy_timeout=0") }
                connection.autoCommit = false
                val table = connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT slot, identity FROM published_output_slot WHERE id=1").use { rows ->
                        if (!rows.next() || rows.getString(2) != baseline.identity) return null
                        when (rows.getInt(1)) {
                            0 -> "traversal_output"
                            1 -> "traversal_output_b"
                            else -> return null
                        }
                    }
                }
                if (baseline.identity != stagedIdentity(observation)) return null
                val countMatches = connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT count(*) FROM $table").use { rows ->
                        rows.next() && rows.getLong(1) == baseline.summary.fileCount.toLong()
                    }
                }
                if (!countMatches) return null
                keep = true
                return PublishedObservationRows(connection, table, baseline.summary)
            } catch (_: SQLException) {
                return null
            } finally {
                if (!keep) connection.close()
            }
        }
    }
}
