package vision.salient.sietch.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Instant
import java.time.format.DateTimeParseException

@Serializable
enum class ObservationSourceKind { APFS_SNAPSHOT, BTRFS_SNAPSHOT, ZFS_SNAPSHOT, NILFS2_SNAPSHOT }

data class PublishedObservationValidation(
    val validatedAt: Instant, val snapshotKind: ObservationSourceKind?, val verityFiles: Boolean = false,
)

@Serializable
private data class FreshnessReceipt(
    val format: Int, val identity: String, val summary: ObservationSummary, val validatedAt: String,
    val snapshotKind: ObservationSourceKind? = null,
    val verityFiles: Boolean = false,
)

private const val FRESHNESS_RECEIPT = "published-observation-freshness.json"
private const val MAX_FRESHNESS_RECEIPT_BYTES = 4096

internal fun savePublishedObservationFreshness(
    state: Path, identity: String, summary: ObservationSummary, validatedAt: String,
    snapshotKind: ObservationSourceKind? = null,
    verityFiles: Boolean = false,
) {
    val receipt = FreshnessReceipt(1, identity, summary, validatedAt, snapshotKind, verityFiles)
    replaceObservation(state.resolve(FRESHNESS_RECEIPT), Json.encodeToString(FreshnessReceipt.serializer(), receipt))
}

/** Time of the last successful validation of this exact installed observation, when recorded. */
fun readPublishedObservationFreshness(observation: Path, expected: ObservationSummary): Instant? =
    readPublishedObservationValidation(observation, expected)?.validatedAt

/** A recent validation can describe an older snapshot. Missing snapshot evidence is unknown. */
fun readPublishedObservationValidation(observation: Path, expected: ObservationSummary): PublishedObservationValidation? {
    val receiptPath = observation.toAbsolutePath().resolveSibling(FRESHNESS_RECEIPT)
    if (!Files.isRegularFile(receiptPath, NOFOLLOW_LINKS)) return null
    return try {
        val identity = stagedIdentity(observation)
        val receipt = Files.newInputStream(receiptPath, NOFOLLOW_LINKS).use { input ->
            val bytes = input.readNBytes(MAX_FRESHNESS_RECEIPT_BYTES + 1)
            if (bytes.size > MAX_FRESHNESS_RECEIPT_BYTES) return null
            Json.decodeFromString<FreshnessReceipt>(bytes.decodeToString(throwOnInvalidSequence = true))
        }
        if (receipt.format != 1 || receipt.summary != expected || receipt.identity != identity ||
            stagedIdentity(observation) != identity
        ) return null
        val validatedAt = Instant.parse(receipt.validatedAt).takeUnless { it.isAfter(Instant.now()) } ?: return null
        PublishedObservationValidation(validatedAt, receipt.snapshotKind, receipt.verityFiles)
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: DateTimeParseException) {
        null
    }
}
