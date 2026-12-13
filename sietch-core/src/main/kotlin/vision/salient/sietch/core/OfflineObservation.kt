package vision.salient.sietch.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import org.bouncycastle.crypto.digests.SHA256Digest
import java.io.IOException
import java.io.EOFException
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterOutputStream
import java.io.FilterInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.Channels
import java.nio.file.FileVisitResult
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.HexFormat
import java.util.Timer
import java.util.TimerTask
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

@Serializable
data class ObservedFile(
    val relativePath: String,
    val sha256: String,
    val size: Long,
    val fingerprint: String,
    val verifiedAt: String,
)

@Serializable
data class RootObservation(
    val originId: String,
    val rootId: String,
    val revision: Long,
    val observedAt: String,
    val files: List<ObservedFile>,
)

@Serializable
data class ObservationSummary(
    val originId: String, val rootId: String, val revision: Long, val observedAt: String, val fileCount: Int,
)

private fun RootObservation.summary(fileCount: Int = files.size) =
    ObservationSummary(originId, rootId, revision, observedAt, fileCount)

data class ObservationLimits(
    val seconds: Long, val entries: Long, val bytesHashed: Long, val requireVerityFiles: Boolean = false,
    val maxListingSpoolBytes: Long = DEFAULT_LISTING_SPOOL_BYTES,
    val resumeSealedFiles: Boolean = false,
) {
    init {
        require(seconds in 1..3600 && entries > 0 && bytesHashed >= 0)
        require(!requireVerityFiles || !resumeSealedFiles)
        require(maxListingSpoolBytes in DEFAULT_LISTING_SPOOL_BYTES..512L * 1024 * 1024) {
            "Directory listing spool allowance must be between 64 MiB and 512 MiB"
        }
    }

    companion object {
        const val DEFAULT_LISTING_SPOOL_BYTES = 64L * 1024 * 1024
    }
}

class ObservationDeferred internal constructor(cause: IOException) : IOException(cause.message, cause) {
    val timeLimited: Boolean = (cause as? ObservationBudgetReached)?.timeLimited == true
}

data class ObservationMetrics(val directories: Long, val entries: Long, val bytesHashed: Long, val elapsedMillis: Long)

@Serializable
private data class PartialFileHash(
    val format: String,
    val relativePath: String,
    val fingerprint: String,
    val size: Long,
    val offset: Long,
    val digestState: ByteArray,
)

private class ObservationCheckpoint(private val path: Path) {
    private val partialPath = path.resolveSibling("partial-sha256.json")
    private var pending = 0

    private val files by lazy {
        val loaded = linkedMapOf<String, ObservedFile>()
        if (Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) <= MAX_BYTES) {
            val saved = runCatching { Json.decodeFromString<List<ObservedFile>>(Files.readString(path)) }.getOrNull()
            saved?.takeLast(MAX_ENTRIES)?.forEach { loaded[it.relativePath] = it }
        }
        loaded
    }

    fun find(path: String): ObservedFile? = files[path]

    private val partials by lazy {
        val loaded = linkedMapOf<String, PartialFileHash>()
        if (Files.isRegularFile(partialPath, NOFOLLOW_LINKS) && Files.size(partialPath) <= MAX_PARTIAL_BYTES) {
            val text = runCatching { Files.readString(partialPath) }.getOrNull() ?: return@lazy loaded
            val saved = runCatching { Json.decodeFromString<List<PartialFileHash>>(text) }.getOrElse {
                listOfNotNull(runCatching { Json.decodeFromString<PartialFileHash>(text) }.getOrNull())
            }
            for (entry in saved.takeLast(MAX_PARTIAL_FILES)) loaded[entry.relativePath] = entry
        }
        loaded
    }

    fun partial(relativePath: String, fingerprint: String, size: Long): PartialFileHash? {
        return partials[relativePath]?.takeIf {
            it.format == PARTIAL_FORMAT &&
                it.fingerprint == fingerprint && it.size == size && it.offset in 1..size &&
                it.digestState.size in 16..256 &&
                // The versioned provider encodes the consumed byte count at offset 8.
                ByteBuffer.wrap(it.digestState).getLong(8) == it.offset
        }
    }

    fun savePartial(relativePath: String, fingerprint: String, size: Long, offset: Long, digest: SHA256Digest) {
        val partial = PartialFileHash(PARTIAL_FORMAT, relativePath, fingerprint, size, offset, digest.encodedState)
        partials.remove(relativePath)
        if (partials.size >= MAX_PARTIAL_FILES) partials.remove(partials.keys.first())
        partials[relativePath] = partial
        val serializer = ListSerializer(PartialFileHash.serializer())
        while (true) {
            val contents = Json.encodeToString(serializer, partials.values.toList())
            if (contents.encodeToByteArray().size <= MAX_PARTIAL_BYTES) {
                replaceObservation(partialPath, contents)
                return
            }
            if (partials.size == 1) throw IOException("Hash checkpoint exceeds the byte limit")
            partials.remove(partials.keys.first())
        }
    }

    fun discardPartial() { Files.deleteIfExists(partialPath) }

    fun record(file: ObservedFile) {
        files.remove(file.relativePath)
        if (files.size >= MAX_ENTRIES) files.remove(files.keys.first())
        files[file.relativePath] = file
        pending++
        if (pending >= maxOf(32, files.size / 4)) flush()
    }

    fun flush() {
        if (pending == 0) return
        val contents = Json.encodeToString(ListSerializer(ObservedFile.serializer()), files.values.toList())
        if (contents.toByteArray().size <= MAX_BYTES) replaceObservation(path, contents)
        pending = 0
    }

    private companion object {
        const val MAX_BYTES = 8 * 1024 * 1024
        const val MAX_ENTRIES = 20_000
        const val MAX_PARTIAL_BYTES = 262_144
        const val MAX_PARTIAL_FILES = 16
        const val PARTIAL_FORMAT = "sha256-bcprov-1.87"
    }
}

private class ObservationBudgetReached(
    message: String, cause: IOException? = null,
    val timeLimited: Boolean = (cause as? ObservationBudgetReached)?.timeLimited == true,
) : IOException(message, cause)
private class StagedFilesChanged : IOException("Staged catalog files changed before publication")
private class StagedCatalogRebuild : IOException("The completed traversal is saved for catalog assembly in the next cycle")
private class SealedValidationScopeUnavailable(message: String) : IOException(message)

private class ObservationWork(private val limits: ObservationLimits?, val state: Path) {
    val requireVerityFiles: Boolean get() = limits?.requireVerityFiles == true
    val resumeSealedFiles: Boolean get() = limits?.resumeSealedFiles == true
    private val started = System.nanoTime()
    private var directories = 0L
    private var entries = 0L
    private var newEntries = 0L
    private var bytesHashed = 0L
    private var listingSpoolBytes = 0L
    private var nativeListings = 0
    private var priorityCaptureConsidered = false

    fun considerPriorityCapture(): Boolean {
        if (priorityCaptureConsidered) return false
        priorityCaptureConsidered = true
        return true
    }

    fun canStartNativeListing(): Boolean = nativeListings < 8

    fun <T> nativeListing(action: () -> T): T {
        if (!canStartNativeListing()) throw ObservationBudgetReached("Nested native listing budget exhausted")
        nativeListings++
        try {
            return action()
        } finally {
            nativeListings--
        }
    }

    fun reserveListingSpool(bytes: Int): Boolean {
        if (bytes > listingSpoolRemaining()) return false
        listingSpoolBytes += bytes
        return true
    }

    fun listingSpoolRemaining(): Long =
        (limits?.maxListingSpoolBytes ?: ObservationLimits.DEFAULT_LISTING_SPOOL_BYTES) - listingSpoolBytes

    fun releaseListingSpool(bytes: Long) { listingSpoolBytes -= bytes }

    fun check() {
        if (Thread.currentThread().isInterrupted) throw IOException("Scan interrupted")
        if (limits != null && System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(limits.seconds)) {
            throw ObservationBudgetReached("Scan time budget exhausted", timeLimited = true)
        }
    }

    fun nativeListingMillis(): Long {
        check()
        if (limits == null) return 20_000
        return TimeUnit.NANOSECONDS.toMillis(remainingScanNanos()).coerceAtLeast(1)
    }

    fun remainingScanNanos(): Long {
        check()
        val budget = limits ?: return Long.MAX_VALUE
        return (TimeUnit.SECONDS.toNanos(budget.seconds) - (System.nanoTime() - started)).coerceAtLeast(1)
    }

    fun entry(directory: Boolean, charge: Boolean = true) {
        check()
        if (charge) {
            if (limits != null && newEntries >= limits.entries) throw ObservationBudgetReached("Scan entry budget exhausted")
            newEntries++
        }
        entries++
        if (directory) directories++
    }

    fun entryAllowance(maximum: Int): Int =
        minOf(maximum.toLong(), (limits?.entries ?: Long.MAX_VALUE) - newEntries).toInt()

    fun hashAllowance(bufferSize: Int): Int =
        minOf(bufferSize.toLong(), (limits?.bytesHashed ?: Long.MAX_VALUE) - bytesHashed).toInt()

    fun hashed(count: Int) { bytesHashed = Math.addExact(bytesHashed, count.toLong()) }

    fun metrics() = ObservationMetrics(directories, entries, bytesHashed, (System.nanoTime() - started) / 1_000_000)
}

@Serializable
internal data class PublicationDirectory(val path: String, val fingerprint: String, val ignoreFingerprint: String?)

internal open class TraversalChanged(message: String) : IOException(message)

internal class IncompleteTraversalEvidence : TraversalChanged("Directory traversal still has incomplete evidence or pending repairs")

internal class DirectoryEvidenceChanged(
    val relativeDirectory: String, message: String = "Directory membership or ignore evidence changed",
) : TraversalChanged(message)

private class UnsupportedObservationEntry : IOException("Unsupported file type")
private class InvalidDirectoryListing(message: String, cause: Exception? = null) : IOException(message, cause)

private class DirectoryBatchEvidenceChanged(val relativeDirectories: List<String>) :
    TraversalChanged("Directory membership or ignore evidence changed")

private class FileEvidenceChanged(val relativeFile: String) : TraversalChanged("Staged file evidence changed")

private class FileBatchEvidenceChanged(val relativeFiles: List<String>) : TraversalChanged("Staged file evidence changed")

private fun validateBatch(
    workers: ExecutorService, parallelism: Int, count: Int, work: ObservationWork, validate: (Int) -> Unit,
) {
    val completed = ExecutorCompletionService<Unit>(workers)
    val workerCount = minOf(parallelism, count)
    repeat(workerCount) { worker ->
        completed.submit(Callable {
            withLinuxStatxBatch {
                for (index in worker until count step workerCount) validate(index)
            }
        })
    }
    repeat(workerCount) {
        val result = completed.poll()
            ?: completed.poll(work.remainingScanNanos(), TimeUnit.NANOSECONDS)
            ?: throw TimeoutException()
        result.get()
    }
}

private fun EnumerationCheckpoint.invalidateEvidence(failure: Exception): Boolean {
    when (failure) {
        is DirectoryEvidenceChanged -> repairDirectory(failure.relativeDirectory)
        is DirectoryBatchEvidenceChanged -> repairDirectories(failure.relativeDirectories)
        is FileEvidenceChanged -> repairFile(failure.relativeFile)
        is FileBatchEvidenceChanged -> repairFiles(failure.relativeFiles)
        is IncompleteTraversalEvidence -> Unit
        else -> {
            resetTraversal()
            return false
        }
    }
    return true
}

@Serializable
private data class PublicationEvidence(
    val rootPath: String, val device: String, val rootFileKey: String,
    val directories: List<PublicationDirectory> = emptyList(),
    val directoryEpoch: String? = null,
    val apfsSnapshot: String? = null,
    val btrfsSnapshot: String? = null,
    val mountScope: String? = null,
    val zfsSnapshot: String? = null,
    val requiresReadOnlyMount: Boolean = false,
    val darwinNtfsMountIdentity: String? = null,
    val darwinFatMountIdentity: String? = null,
    val fileBoundaryChecked: Boolean = false,
    val darwinHfsMountIdentity: String? = null,
    val requireVerityFiles: Boolean = false,
    val countsNewExtPaths: Boolean = false,
    val sealedDescriptorChecked: Boolean = false,
    val nilfsSnapshot: String? = null,
    val scopedDescriptorChecked: Boolean = false,
) {
    fun hasCurrentFileBoundary(work: ObservationWork): Boolean =
        fileBoundaryChecked && requireVerityFiles == work.requireVerityFiles &&
            (!requireVerityFiles || sealedDescriptorChecked) &&
            (requireVerityFiles || mountScope == null || !linuxDescriptorHashingAvailable() || scopedDescriptorChecked)

    val snapshotIdentity: String? get() = apfsSnapshot ?: btrfsSnapshot ?: zfsSnapshot ?: nilfsSnapshot
    val snapshotKind: ObservationSourceKind? get() = when {
        apfsSnapshot != null -> ObservationSourceKind.APFS_SNAPSHOT
        btrfsSnapshot != null -> ObservationSourceKind.BTRFS_SNAPSHOT
        zfsSnapshot != null -> ObservationSourceKind.ZFS_SNAPSHOT
        nilfsSnapshot != null -> ObservationSourceKind.NILFS2_SNAPSHOT
        else -> null
    }
    val hashCacheScope: String? get() = mountScope?.let { scopedHashIdentity(it, requireVerityFiles) }
        ?: darwinNtfsMountIdentity?.let { "darwin-ntfs/$it" }
        ?: darwinFatMountIdentity?.let { "darwin-msdos/$it" }
        ?: darwinHfsMountIdentity?.let { "darwin-hfs/$it" }

    fun requireSnapshot(path: Path, work: ObservationWork) {
        if (apfsSnapshot != null && mountedApfsSnapshot(path, work) != apfsSnapshot ||
            btrfsSnapshot != null && (mountScope == null || mountedBtrfsSnapshot(path, mountScope, work)?.identity != btrfsSnapshot) ||
            zfsSnapshot != null && (mountScope == null || mountedZfsSnapshot(path, mountScope, work) != zfsSnapshot) ||
            nilfsSnapshot != null && (mountScope == null || mountedNilfsSnapshot(path, mountScope, work) != nilfsSnapshot)
        ) throw TraversalChanged("Snapshot identity or generation changed")
    }

    private fun requireApfsAttachment(path: Path) {
        val expected = apfsSnapshot?.substringAfter('/', "") ?: return
        val mount = darwinSnapshotMount(path)
        if (mount == null || apfsAttachmentIdentity(mount) != expected) {
            throw TraversalChanged("APFS snapshot attachment changed during validation")
        }
    }

    fun requireTraversal(checkpoint: EnumerationCheckpoint?) {
        val epoch = directoryEpoch ?: return
        (checkpoint ?: throw TraversalChanged("Pending directory evidence is unavailable")).requireCompleteRoot(epoch)
    }

    fun checkedRoot(resolveRoot: () -> Path): Path {
        val root = resolveRoot()
        if (root.toString() != rootPath ||
            Files.readAttributes(root, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()?.toString() != rootFileKey ||
            Files.getAttribute(root, "unix:dev", NOFOLLOW_LINKS).toString() != device
        ) throw TraversalChanged("Root identity changed during scan")
        if (mountScope != null && linuxMountScope(root) != mountScope) {
            throw TraversalChanged("Removable filesystem was remounted during scan")
        }
        if (requiresReadOnlyMount && !Files.getFileStore(root).isReadOnly) {
            throw TraversalChanged("Enrolled filesystem is no longer mounted read-only")
        }
        if (darwinNtfsMountIdentity != null && darwinReadOnlyMountIdentity(root, "ntfs") != darwinNtfsMountIdentity ||
            darwinFatMountIdentity != null && darwinReadOnlyMountIdentity(root, "msdos") != darwinFatMountIdentity ||
            darwinHfsMountIdentity != null && darwinReadOnlyMountIdentity(root, "hfs") != darwinHfsMountIdentity
        ) {
            throw TraversalChanged("The read-only mount identity changed during the scan")
        }
        return root
    }

    fun validateFile(root: Path, file: PublicationFile, work: ObservationWork): Boolean {
        work.check()
        val path = publicationPath(root, file.path)
        requireApfsAttachment(path)
        val parent = file.path.substringBeforeLast('/', "")
        if (requireVerityFiles && mountScope == null) throw TraversalChanged("Sealed file mount evidence is missing")
        if (mountScope != null) {
            val scoped = try {
                if (requireVerityFiles) checkedVerityFile(path, device, mountScope)
                else linuxScopedMetadata(path, reportPathErrors = true) ?: throw DirectoryEvidenceChanged(parent)
            } catch (_: NoSuchFileException) {
                throw DirectoryEvidenceChanged(parent)
            }
            if (scoped.mountId.toString() != mountScope.substringAfterLast('/') || scoped.device.toString() != device) {
                throw DirectoryEvidenceChanged(parent)
            }
            if (scoped.fingerprint != file.fingerprint || scoped.size != file.size) throw FileEvidenceChanged(file.path)
            return scoped.verity
        }
        val indicators = try {
            changeIndicators(path)
        } catch (_: NoSuchFileException) {
            throw DirectoryEvidenceChanged(parent)
        } catch (_: UnsupportedObservationEntry) {
            throw DirectoryEvidenceChanged(parent)
        }
        if (indicators.device.toString() != device) throw DirectoryEvidenceChanged(parent)
        if (indicators.fingerprint != file.fingerprint || indicators.size != file.size) {
            throw FileEvidenceChanged(file.path)
        }
        return false
    }

    fun validateDirectories(
        resolveRoot: () -> Path, work: ObservationWork, checkpoint: EnumerationCheckpoint? = null,
        progress: Path? = null,
    ) {
        val root = checkedRoot(resolveRoot)
        val epoch = directoryEpoch
        val snapshot = snapshotIdentity
        val saved = if (progress != null && snapshot != null && epoch != null) {
            if (Files.isRegularFile(progress, NOFOLLOW_LINKS) && Files.size(progress) <= 16_384) {
                readValidationProgress(progress, DirectoryValidationProgress.serializer(), work)
                    ?.takeIf {
                        it.epoch == epoch && it.snapshot == snapshot &&
                            (it.lastPath == null || checkpoint?.hasCompleteDirectory(it.lastPath) == true)
                    }
            } else null
        } else null
        val pageSize = saved?.pageSize?.coerceIn(1, DIRECTORY_VALIDATION_PAGE_SIZE) ?: DIRECTORY_VALIDATION_PAGE_SIZE
        val pages = if (epoch == null) {
            if (directories.none { it.path.isEmpty() }) throw TraversalChanged("Root directory evidence is missing")
            directories.asSequence().chunked(pageSize)
        } else {
            checkpoint?.directoryPages(epoch, saved?.lastPath, pageSize)
                ?: throw TraversalChanged("Pending directory evidence is unavailable")
        }
        fun validateDirectory(directory: PublicationDirectory) {
            work.check()
            val path = publicationPath(root, directory.path)
            try {
                requireApfsAttachment(path)
                if (btrfsSnapshot != null) requireNoBtrfsSnapshotStub(path)
                val matched = if (mountScope != null) {
                    val scoped = linuxScopedMetadata(path, directory = true, reportPathErrors = true)
                        ?: throw DirectoryEvidenceChanged(directory.path)
                    scoped.mountId.toString() == mountScope.substringAfterLast('/') &&
                        scoped.device.toString() == device && scoped.fingerprint == directory.fingerprint
                } else {
                    changeIndicators(path, directory = true).fingerprint == directory.fingerprint
                }
                if (!matched) {
                    throw DirectoryEvidenceChanged(directory.path)
                }
                val ignoreFile = path.resolve(".sietchignore")
                val actualIgnore = ignoreIndicators(ignoreFile, mountScope, directory.path)
                val savedMetadata = directory.ignoreFingerprint?.substringBefore(IGNORE_DIGEST_SEPARATOR)
                if (actualIgnore?.ignoreMetadata() != savedMetadata ||
                    actualIgnore != null && actualIgnore.device.toString() != device
                ) throw DirectoryEvidenceChanged(directory.path)
                if (actualIgnore != null) {
                    requireApfsAttachment(ignoreFile)
                    val rules = readIgnoreRuleBytes(ignoreFile, actualIgnore, mountScope, directory.path, work)
                    if (ignoreEvidence(actualIgnore, rules) != directory.ignoreFingerprint) {
                        throw DirectoryEvidenceChanged(directory.path)
                    }
                }
            } catch (_: NoSuchFileException) {
                throw DirectoryEvidenceChanged(directory.path)
            } catch (_: UnsupportedObservationEntry) {
                throw DirectoryEvidenceChanged(directory.path)
            }
        }
        val workers by lazy {
            Executors.newFixedThreadPool(4) { task ->
                Thread(task, "sietch-directory-validation").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }
        }
        var lastConfirmedPath = saved?.lastPath
        var activePageSize = 0
        var checkedDirectories = 0L
        val changedDirectories = ConcurrentLinkedQueue<String>()
        fun saveProgress(path: String?, nextPageSize: Int) {
            if (progress == null || epoch == null || snapshot == null) return
            replaceObservation(progress, Json.encodeToString(
                DirectoryValidationProgress.serializer(), DirectoryValidationProgress(epoch, snapshot, path, nextPageSize),
            ))
        }
        fun deferValidation(failure: ObservationBudgetReached): Nothing {
            val changed = changedDirectories.toList()
            if (changed.isNotEmpty()) throw DirectoryBatchEvidenceChanged(changed).apply { addSuppressed(failure) }
            if (activePageSize > 1) {
                try {
                    // Shrink the next attempt without claiming any additional checks.
                    saveProgress(lastConfirmedPath, activePageSize / 2)
                } catch (error: IOException) {
                    failure.addSuppressed(error)
                }
            }
            throw ObservationBudgetReached(
                "${failure.message}. Fully checked $checkedDirectories directories during this cycle",
                failure,
            )
        }
        var workersStarted = false
        try {
            for (page in pages) {
                work.check()
                activePageSize = page.size
                if (page.size < 4) {
                    page.forEach(::validateDirectory)
                } else {
                    workersStarted = true
                    validateBatch(workers, 4, page.size, work) { index ->
                        try {
                            validateDirectory(page[index])
                        } catch (changed: DirectoryEvidenceChanged) {
                            changedDirectories.add(changed.relativeDirectory)
                        }
                    }
                    val changed = changedDirectories.toList()
                    if (changed.isNotEmpty()) throw DirectoryBatchEvidenceChanged(changed)
                }
                if (progress != null && epoch != null && snapshot != null) {
                    if (apfsSnapshot == null) {
                        requireSnapshot(checkedRoot(resolveRoot), work)
                    } else {
                        // File validation and publication establish the full UUID.
                        // Check the attachment before saving each directory page.
                        requireApfsAttachment(checkedRoot { root })
                    }
                    saveProgress(page.last().path, pageSize)
                    lastConfirmedPath = page.last().path
                }
                checkedDirectories += page.size
                activePageSize = 0
            }
        } catch (_: TimeoutException) {
            deferValidation(ObservationBudgetReached("Directory validation time budget exhausted", timeLimited = true))
        } catch (failure: ExecutionException) {
            val cause = failure.cause ?: failure
            if (cause is ObservationBudgetReached) deferValidation(cause)
            throw cause
        } catch (failure: ObservationBudgetReached) {
            deferValidation(failure)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Directory validation interrupted", failure)
        } finally {
            if (workersStarted) workers.shutdownNow()
        }
    }
}

@Serializable
private data class PendingPublication(
    val baseRevision: Long?, val baseObservedAt: String?, val baseIdentity: String?, val stagedIdentity: String,
    val evidence: PublicationEvidence, val fileIndexIdentity: String, val summary: ObservationSummary, val unchanged: Boolean,
    val newPaths: Int? = null,
)

@Serializable
private data class AssemblySeed(
    val baseRevision: Long?, val baseObservedAt: String?, val baseIdentity: String?, val header: RootObservation,
    val fileCount: Int, val unchanged: Boolean, val evidence: PublicationEvidence,
)

@Serializable
internal data class PublicationBaseline(val identity: String, val summary: ObservationSummary)

@Serializable
private data class PublicationCommit(
    val fileIdentity: String, val summary: ObservationSummary, val directoryEpoch: String?, val mountScope: String?,
    val validatedAt: String,
    val snapshotKind: ObservationSourceKind? = null,
    val verityFiles: Boolean = false,
)

private data class PublicationResult<T>(
    val summary: ObservationSummary, val value: T, val mountScope: String? = null,
    val snapshotKind: ObservationSourceKind? = null,
    val verityFiles: Boolean = false,
)

@Serializable
private data class AssemblyCursor(
    val observationKey: String, val indexKey: String,
    val rows: Int, val lastPath: String?, val observationBytes: Long, val indexBytes: Long,
    val newPaths: Int? = null,
)

@Serializable
private data class PublicationProgress(
    val fileIndexIdentity: String, val offset: Long, val checkedFiles: Int, val nextBatchSize: Int = 32,
    val mutableIndexIdentity: String? = null, val mutableFiles: Int = 0,
)

@Serializable
private data class DirectoryValidationProgress(
    val epoch: String, val snapshot: String, val lastPath: String?, val pageSize: Int = DIRECTORY_VALIDATION_PAGE_SIZE,
)

@Serializable
private data class OmissionValidationProgress(
    val stagedIdentity: String, val baseIdentity: String, val epoch: String, val mountScope: String,
    val path: String, val inclusive: Boolean,
)

private const val DIRECTORY_VALIDATION_PAGE_SIZE = 512

@Serializable
private data class PublicationFile(val path: String, val size: Long, val fingerprint: String)

private data class FileValidationRecord(val file: PublicationFile, val offset: Long)

private class PublicationFiles(state: Path) {
    val observation: Path = state.resolve("pending-observation.json")
    val marker: Path = state.resolve("pending-publication.json")
    val fileIndex: Path = state.resolve("pending-file-evidence.bin")
    val progress: Path = state.resolve("pending-file-validation.json")
    val mutableIndex: Path = state.resolve("pending-mutable-file-offsets.bin")
    val directoryProgress: Path = state.resolve("pending-directory-validation.json")
    val omissionProgress: Path = state.resolve("pending-omission-validation.json")
    val commit: Path = state.resolve("pending-publication-commit.json")
    val assembly: Path = state.resolve("pending-catalog-assembly.json")
    val assemblyCursor: Path = state.resolve("pending-catalog-cursor.json")

    fun discard() {
        Files.deleteIfExists(marker)
        Files.deleteIfExists(progress)
        Files.deleteIfExists(mutableIndex)
        Files.deleteIfExists(directoryProgress)
        Files.deleteIfExists(omissionProgress)
        Files.deleteIfExists(assembly)
        Files.deleteIfExists(assemblyCursor)
        Files.deleteIfExists(fileIndex)
        Files.deleteIfExists(observation)
        Files.deleteIfExists(commit)
    }

    fun discardStagedOutput() {
        Files.deleteIfExists(assemblyCursor)
        Files.deleteIfExists(progress)
        Files.deleteIfExists(mutableIndex)
        Files.deleteIfExists(directoryProgress)
        Files.deleteIfExists(omissionProgress)
        Files.deleteIfExists(fileIndex)
        Files.deleteIfExists(observation)
        Files.deleteIfExists(commit)
        Files.deleteIfExists(marker)
    }
}

private const val MAX_PUBLICATION_FILE_RECORD = 1024 * 1024
private const val BINARY_FILE_RECORD_HEADER = Long.SIZE_BYTES + Int.SIZE_BYTES

private fun DataOutputStream.writePublicationFileRecord(file: ObservedFile) {
    val path = file.relativePath.encodeToByteArray()
    val fingerprint = file.fingerprint.encodeToByteArray()
    val bytes = BINARY_FILE_RECORD_HEADER.toLong() + path.size + fingerprint.size
    if (bytes > MAX_PUBLICATION_FILE_RECORD || path.isEmpty() || fingerprint.isEmpty() || file.size < 0) {
        throw TraversalChanged("Invalid staged catalog assembly row")
    }
    // Positive lengths identify legacy JSON records. A resumed assembly can
    // append binary records without rewriting its existing index prefix.
    writeInt(-bytes.toInt())
    writeLong(file.size)
    writeInt(path.size)
    write(path)
    write(fingerprint)
}

private fun decodePublicationFileRecord(bytes: ByteArray, binary: Boolean): PublicationFile {
    if (!binary) {
        return Json.decodeFromString(PublicationFile.serializer(), bytes.decodeToString(throwOnInvalidSequence = true))
    }
    if (bytes.size <= BINARY_FILE_RECORD_HEADER) throw IOException("Invalid binary file evidence record")
    val record = ByteBuffer.wrap(bytes)
    val size = record.long
    val pathLength = record.int
    if (size < 0 || pathLength <= 0 || pathLength >= record.remaining()) {
        throw IOException("Invalid binary file evidence record")
    }
    val fingerprintStart = BINARY_FILE_RECORD_HEADER + pathLength
    return PublicationFile(
        bytes.decodeToString(BINARY_FILE_RECORD_HEADER, fingerprintStart, throwOnInvalidSequence = true),
        size,
        bytes.decodeToString(fingerprintStart, bytes.size, throwOnInvalidSequence = true),
    )
}
private const val CATALOG_ASSEMBLY_CHECKPOINT_ROWS = 4096

private fun assemblyFileKey(path: Path): String {
    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    if (!attrs.isRegularFile || attrs.fileKey() == null) throw IOException("Invalid catalog assembly file")
    return attrs.fileKey().toString()
}

private fun assembleCatalog(files: PublicationFiles, seed: AssemblySeed, checkpoint: EnumerationCheckpoint, work: ObservationWork) {
    seed.evidence.requireTraversal(checkpoint)
    val saved = if (Files.isRegularFile(files.assemblyCursor, NOFOLLOW_LINKS) && Files.size(files.assemblyCursor) <= 16_384) {
        try {
            readPublicationFile(files.assemblyCursor, AssemblyCursor.serializer(), work)
        } catch (_: SerializationException) {
            null
        } catch (_: NoSuchFileException) {
            null
        }
    } else null
    val reusable = saved?.takeIf {
        it.rows in 0..seed.fileCount && (it.lastPath == null) == (it.rows == 0) &&
            (it.newPaths == null || it.newPaths in 0..it.rows) &&
            it.observationBytes > 0 && it.indexBytes >= 0 && (it.indexBytes == 0L) == (it.rows == 0) &&
            Files.isRegularFile(files.observation, NOFOLLOW_LINKS) && Files.isRegularFile(files.fileIndex, NOFOLLOW_LINKS) &&
            it.observationKey == assemblyFileKey(files.observation) && it.indexKey == assemblyFileKey(files.fileIndex) &&
            it.observationBytes <= Files.size(files.observation) && it.indexBytes <= Files.size(files.fileIndex)
    }
    val start = reusable ?: run {
        val header = Json.encodeToString(RootObservation.serializer(), seed.header)
        if (!header.endsWith("\"files\":[]}") || seed.fileCount < 0) throw TraversalChanged("Invalid catalog assembly header")
        // The seed and completed traversal are still authoritative. Only the
        // spool and its cursor need rebuilding when those files are damaged.
        Files.deleteIfExists(files.assemblyCursor)
        val prefix = header.removeSuffix("[]}") + "["
        replaceObservation(files.observation, prefix)
        replaceObservation(files.fileIndex, "")
        AssemblyCursor(assemblyFileKey(files.observation), assemblyFileKey(files.fileIndex), 0, null,
            Files.size(files.observation), 0, newPaths = 0)
            .also { replaceObservation(files.assemblyCursor, Json.encodeToString(AssemblyCursor.serializer(), it)) }
    }
    var cursor = start
    FileChannel.open(files.observation, WRITE, NOFOLLOW_LINKS).use { observation ->
        FileChannel.open(files.fileIndex, WRITE, NOFOLLOW_LINKS).use { index ->
            if (observation.size() < start.observationBytes || index.size() < start.indexBytes) {
                throw TraversalChanged("Catalog assembly output is truncated")
            }
            observation.truncate(start.observationBytes).position(start.observationBytes)
            index.truncate(start.indexBytes).position(start.indexBytes)
            val output = Channels.newOutputStream(observation).buffered(64 * 1024)
            val records = DataOutputStream(Channels.newOutputStream(index).buffered(64 * 1024))
            var persistedRows = start.rows
            fun persist() {
                output.flush()
                records.flush()
                observation.force(true)
                index.force(true)
                cursor = cursor.copy(observationBytes = observation.position(), indexBytes = index.position())
                replaceObservation(files.assemblyCursor, Json.encodeToString(AssemblyCursor.serializer(), cursor))
                persistedRows = cursor.rows
            }
            try {
                while (cursor.rows < seed.fileCount) {
                    work.check()
                    val page = checkpoint.stagedFilePage(cursor.lastPath)
                    if (page.isEmpty()) throw TraversalChanged("Catalog assembly is missing staged rows")
                    for ((file, newPath) in page) {
                        work.check()
                        if (cursor.rows >= seed.fileCount) {
                            throw TraversalChanged("Invalid staged catalog assembly row")
                        }
                        if (!seed.unchanged) {
                            if (cursor.rows > 0) output.write(','.code)
                            output.write(Json.encodeToString(ObservedFile.serializer(), file).encodeToByteArray())
                        }
                        records.writePublicationFileRecord(file)
                        cursor = cursor.copy(rows = cursor.rows + 1, lastPath = file.relativePath,
                            newPaths = cursor.newPaths?.let { if (newPath) it + 1 else it })
                    }
                    if (cursor.rows - persistedRows >= CATALOG_ASSEMBLY_CHECKPOINT_ROWS) persist()
                }
            } catch (failure: ObservationBudgetReached) {
                if (cursor.rows != persistedRows) {
                    try { persist() } catch (error: IOException) { failure.addSuppressed(error) }
                }
                throw failure
            }
            if (cursor.rows != persistedRows) persist()
            output.write(byteArrayOf(']'.code.toByte(), '}'.code.toByte()))
            output.flush()
            observation.force(true)
        }
    }
    replaceObservationFile(files.marker) { file ->
        val pending = PendingPublication(
            seed.baseRevision, seed.baseObservedAt, seed.baseIdentity, stagedIdentity(files.observation),
            seed.evidence, stagedIdentity(files.fileIndex), seed.header.summary(seed.fileCount), seed.unchanged,
            cursor.newPaths,
        )
        writePublicationFile(file, PendingPublication.serializer(), pending, work)
    }
}

private fun DataInputStream.readPublicationFileRecord(remaining: Long): Pair<PublicationFile, Int> {
    if (remaining < Int.SIZE_BYTES) throw IOException("Invalid pending observation file record")
    val encodedLength = readInt()
    if (encodedLength == 0 || encodedLength !in -MAX_PUBLICATION_FILE_RECORD..MAX_PUBLICATION_FILE_RECORD) {
        throw IOException("Invalid pending observation file record")
    }
    val length = kotlin.math.abs(encodedLength)
    if (remaining < Int.SIZE_BYTES + length) throw IOException("Invalid pending observation file record")
    return decodePublicationFileRecord(ByteArray(length).also { readFully(it) }, binary = encodedLength < 0) to
        (Int.SIZE_BYTES + length)
}

private fun validatePendingFiles(
    pending: PendingPublication, files: PublicationFiles, root: Path, work: ObservationWork,
    checkpoint: EnumerationCheckpoint?,
) {
    val fileCount = pending.summary.fileCount
    if (fileCount < 0 || pending.fileIndexIdentity != stagedIdentity(files.fileIndex)) {
        throw IOException("Pending observation file index changed")
    }
    val mixed = work.resumeSealedFiles && pending.evidence.snapshotIdentity == null
    if (mixed || (pending.evidence.requireVerityFiles && pending.evidence.snapshotIdentity == null)) {
        requireSealedValidationScope(root, pending.evidence.mountScope, work)
    }
    val resumable = mixed || pending.evidence.snapshotIdentity != null || pending.evidence.requireVerityFiles
    val start = if (resumable && Files.isRegularFile(files.progress, NOFOLLOW_LINKS) && Files.size(files.progress) <= 4096) {
        readValidationProgress(files.progress, PublicationProgress.serializer(), work)
            ?.takeIf {
                it.fileIndexIdentity == pending.fileIndexIdentity &&
                    (if (mixed) it.mutableIndexIdentity != null && it.mutableFiles in 0..it.checkedFiles &&
                        Files.isRegularFile(files.mutableIndex, NOFOLLOW_LINKS) &&
                        stagedIdentity(files.mutableIndex) == it.mutableIndexIdentity &&
                        Files.size(files.mutableIndex) == it.mutableFiles.toLong() * Long.SIZE_BYTES
                    else it.mutableIndexIdentity == null)
            }
    } else null
    if (mixed && start == null) replaceObservation(files.mutableIndex, "")
    val beginning = PublicationProgress(pending.fileIndexIdentity, 0, 0,
        mutableIndexIdentity = if (mixed) stagedIdentity(files.mutableIndex) else null)
    var cursor = start ?: beginning
    var persisted = start
    val offsets = if (mixed) FileChannel.open(files.mutableIndex, READ, WRITE, NOFOLLOW_LINKS) else null
    offsets.use {
        fun persist() {
            if (!resumable) return
            if (offsets != null) {
                offsets.force(true)
                cursor = cursor.copy(mutableIndexIdentity = stagedIdentity(files.mutableIndex))
            }
            replaceObservation(files.progress, Json.encodeToString(PublicationProgress.serializer(), cursor))
            persisted = cursor
        }
        val workerCount = 4
        val batchSize = 128
        val workers = if (fileCount >= batchSize) Executors.newFixedThreadPool(workerCount) { task ->
            Thread(task, "sietch-file-validation").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        } else null
        var activeBatch = 0
        val changedFiles = ConcurrentLinkedQueue<String>()
        val sealScope = pending.evidence.mountScope?.takeIf { mixed }
        val sealEpoch = pending.evidence.directoryEpoch
        fun validate(records: List<PublicationFile>, sealed: BooleanArray = BooleanArray(records.size), saveSeals: Boolean = false) {
            val remaining = records.indices.filterNot { sealed[it] }
            if (workers == null || remaining.size <= 1) {
                withLinuxStatxBatch {
                    for (index in remaining) sealed[index] = pending.evidence.validateFile(root, records[index], work)
                }
            } else {
                validateBatch(workers, workerCount, remaining.size, work) { position ->
                    val index = remaining[position]
                    try {
                        sealed[index] = pending.evidence.validateFile(root, records[index], work)
                    } catch (changed: FileEvidenceChanged) {
                        changedFiles.add(changed.relativeFile)
                    }
                }
                val changed = changedFiles.toList()
                if (changed.isNotEmpty()) throw FileBatchEvidenceChanged(changed)
            }
            if (saveSeals && sealScope != null && sealEpoch != null && checkpoint != null) {
                for (index in remaining) {
                    if (sealed[index]) {
                        val file = records[index]
                        checkpoint.recordSealedFileProof(file.path, file.fingerprint, file.size, sealScope, sealEpoch)
                    }
                }
            }
        }
        fun defer(failure: ObservationBudgetReached): Nothing {
            val changed = changedFiles.toList()
            if (changed.isNotEmpty()) throw FileBatchEvidenceChanged(changed).apply { addSuppressed(failure) }
            if (resumable && activeBatch > 1) cursor = cursor.copy(nextBatchSize = activeBatch / 2)
            if (cursor != persisted) {
                try { persist() } catch (error: IOException) { failure.addSuppressed(error) }
            }
            throw ObservationBudgetReached(
                "${failure.message}. Fully checked ${cursor.checkedFiles} of $fileCount files",
                failure,
            )
        }
        try {
            FileChannel.open(files.fileIndex, READ, NOFOLLOW_LINKS).use { channel ->
                val size = channel.size()
                if ((size == 0L) != (fileCount == 0)) throw IOException("Pending observation file index size does not match its summary")
                if (cursor.offset !in 0..size || cursor.checkedFiles !in 0..fileCount ||
                    (cursor.offset == 0L) != (cursor.checkedFiles == 0) ||
                    (cursor.offset == size) != (cursor.checkedFiles == fileCount)
                ) cursor = beginning
                if (offsets != null) {
                    offsets.truncate(cursor.mutableFiles.toLong() * Long.SIZE_BYTES)
                    offsets.position(offsets.size())
                }
                channel.position(cursor.offset)
                DataInputStream(Channels.newInputStream(channel).buffered(64 * 1024)).use { input ->
                    while (cursor.checkedFiles < fileCount) {
                        val maximum = if (workers == null) 1 else if (resumable) cursor.nextBatchSize.coerceIn(1, 32) else batchSize
                        val pageSize = minOf(maximum, fileCount - cursor.checkedFiles)
                        val available = if (resumable && sealScope == null) work.entryAllowance(pageSize) else pageSize
                        if (available == 0) throw ObservationBudgetReached("Scan entry budget exhausted")
                        activeBatch = available
                        var offset = cursor.offset
                        val records = List(available) {
                            work.check()
                            val (record, length) = input.readPublicationFileRecord(size - offset)
                            FileValidationRecord(record, offset).also { offset += length }
                        }
                        val proofs = if (sealScope != null && sealEpoch != null && checkpoint != null) {
                            checkpoint.sealedFileProofs(records.map { it.file.path }, sealScope, sealEpoch)
                        } else emptyMap()
                        val reused = BooleanArray(records.size)
                        var admitted = 0
                        for ((index, row) in records.withIndex()) {
                            val proof = proofs[row.file.path]
                            reused[index] = proof != null && proof.fingerprint == row.file.fingerprint && proof.size == row.file.size
                            val charge = resumable && !reused[index]
                            if (charge && work.entryAllowance(1) == 0) break
                            work.entry(directory = false, charge = charge)
                            admitted++
                        }
                        if (admitted == 0) throw ObservationBudgetReached("Scan entry budget exhausted")
                        val batch = records.subList(0, admitted)
                        activeBatch = admitted
                        val sealed = if (admitted == records.size) reused else reused.copyOf(admitted)
                        validate(batch.map { it.file }, sealed, saveSeals = true)
                        if (offsets != null) {
                            val unsealed = ByteBuffer.allocate(batch.size * Long.SIZE_BYTES)
                            for (index in batch.indices) if (!sealed[index]) unsealed.putLong(batch[index].offset)
                            val mutableFiles = unsealed.position() / Long.SIZE_BYTES
                            unsealed.flip()
                            while (unsealed.hasRemaining()) offsets.write(unsealed)
                            cursor = cursor.copy(mutableFiles = cursor.mutableFiles + mutableFiles)
                        }
                        val nextOffset = if (admitted == records.size) offset else records[admitted].offset
                        cursor = cursor.copy(offset = nextOffset, checkedFiles = cursor.checkedFiles + admitted)
                        activeBatch = 0
                        if (resumable && cursor.checkedFiles - (persisted?.checkedFiles ?: 0) >= 256) persist()
                        if (batch.size < available) throw ObservationBudgetReached("Scan entry budget exhausted")
                    }
                    if (cursor.offset != size) throw IOException("Pending observation file index has trailing records")
                }
            }
            if (cursor != persisted) persist()
            if (offsets != null) {
                if (cursor.mutableIndexIdentity != stagedIdentity(files.mutableIndex)) throw StagedFilesChanged()
                revalidateMutableFiles(files.fileIndex, work, offsets, cursor.mutableFiles, batchSize) { validate(it) }
                if (cursor.mutableIndexIdentity != stagedIdentity(files.mutableIndex)) throw StagedFilesChanged()
            }
        } catch (_: TimeoutException) {
            defer(ObservationBudgetReached("File validation time budget exhausted", timeLimited = true))
        } catch (failure: ExecutionException) {
            val cause = failure.cause ?: failure
            if (cause is ObservationBudgetReached) defer(cause)
            throw cause
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("File validation interrupted", failure)
        } catch (failure: ObservationBudgetReached) {
            defer(failure)
        } finally {
            workers?.shutdownNow()
        }
    }
}

private fun revalidateMutableFiles(
    fileIndex: Path, work: ObservationWork, offsets: FileChannel, mutableFiles: Int, batchSize: Int,
    validate: (List<PublicationFile>) -> Unit,
) {
    if (mutableFiles == 0) return
    offsets.position(0)
    val positions = DataInputStream(Channels.newInputStream(offsets).buffered(64 * 1024))
    FileChannel.open(fileIndex, READ, NOFOLLOW_LINKS).use { channel ->
        val size = channel.size()
        DataInputStream(Channels.newInputStream(channel)).use { records ->
            var previous = -1L
            var remaining = mutableFiles
            while (remaining > 0) {
                val batch = List(minOf(remaining, batchSize)) {
                    work.check()
                    val position = positions.readLong()
                    if (position <= previous || position >= size) throw IOException("Invalid mutable file checkpoint")
                    channel.position(position)
                    val (record) = records.readPublicationFileRecord(size - position)
                    previous = position
                    record
                }
                validate(batch)
                remaining -= batch.size
            }
        }
    }
}

private fun publicationPath(root: Path, relative: String): Path {
    val suffix = Path.of(relative)
    if (suffix.isAbsolute || suffix.normalize() != suffix || suffix.any { it.toString() == ".." }) {
        throw IOException("Invalid pending observation path")
    }
    return root.resolve(suffix)
}

private fun requireKnownFilesAccountedFor(
    root: Path, pending: PendingPublication, checkpoint: EnumerationCheckpoint, work: ObservationWork, progress: Path,
) {
    val mountScope = pending.evidence.mountScope
    val epoch = pending.evidence.directoryEpoch
    val baseIdentity = pending.baseIdentity
    val resumable = mountScope != null && epoch != null && baseIdentity != null && linuxDescriptorHashingAvailable()
    val saved = if (resumable && Files.isRegularFile(progress, NOFOLLOW_LINKS) && Files.size(progress) <= 32_768) {
        readValidationProgress(progress, OmissionValidationProgress.serializer(), work)?.takeIf {
            it.stagedIdentity == pending.stagedIdentity && it.baseIdentity == baseIdentity &&
                it.epoch == epoch && it.mountScope == mountScope && it.path.isNotEmpty()
        }
    } else null
    var cursor = saved
    // Saved absences are backed by held parents that final validation checks again.
    var liveOnly = false
    // Reuse only evidence that the final directory pass will verify again.
    val verifiedRules = LinkedHashMap<Path, SietchIgnore?>()
    fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }
    fun confirmAbsent(path: Path, parentRelative: String) {
        if (!resumable) return
        val parent = requireNotNull(path.parent)
        val expected = checkpoint.completeDirectoryEvidence(parentRelative)
            ?: throw DirectoryEvidenceChanged(parentRelative)
        val held = linuxScopedMetadata(parent, directory = true, reportPathErrors = true)
            ?: throw DirectoryEvidenceChanged(parentRelative)
        if (held.fingerprint != expected.fingerprint || held.device.toString() != pending.evidence.device ||
            held.mountId.toString() != mountScope?.substringAfterLast('/')
        ) throw DirectoryEvidenceChanged(parentRelative)
        try {
            if (!linuxCatalogChildAbsent(parent, held, path.fileName)) throw DirectoryEvidenceChanged(parentRelative)
        } catch (failure: LinuxCatalogFileChanged) {
            throw DirectoryEvidenceChanged(parentRelative).apply { initCause(failure) }
        }
    }
    fun rejectOmission(directory: String, reason: String): Nothing {
        checkpoint.completeDirectoryEvidence(directory)?.let { evidence ->
            checkpoint.rejectDirectoryCursor(directory, evidence.fingerprint)
            checkpoint.rememberStreamingListing(directory)
        }
        throw DirectoryEvidenceChanged(directory, reason)
    }
    fun visitOmission(relative: String): String? {
        work.check()
        val path = publicationPath(root, relative)
        if (path == root) throw IOException("Invalid omitted file path")
        val parent = requireNotNull(path.parent)
        val rules = SietchIgnoreChain.create()
        var directory = root
        var lastVerifiedDirectory: String? = null
        while (true) {
            val relativeDirectory = root.relativize(directory).toString()
            val localRules = if (verifiedRules.containsKey(directory)) {
                verifiedRules[directory]
            } else {
                val directoryAttributes = attributes(directory)
                if (directoryAttributes?.isDirectory != true) {
                    if (lastVerifiedDirectory != null) {
                        if (directoryAttributes != null) liveOnly = true
                        else confirmAbsent(directory, lastVerifiedDirectory)
                        return relativeDirectory
                    }
                    throw TraversalChanged("Enrolled root is unavailable during omission verification")
                }
                val expected = checkpoint.completeDirectoryEvidence(relativeDirectory)
                    ?: rejectOmission(
                        lastVerifiedDirectory ?: "", "Listing omitted an existing directory needed to verify prior files",
                    )
                val metadata = try {
                    changeIndicators(directory, directory = true)
                } catch (_: UnsupportedObservationEntry) {
                    throw DirectoryEvidenceChanged(relativeDirectory)
                }
                if (!matchesScopedMount(directory, mountScope) || metadata.device.toString() != pending.evidence.device) {
                    throw TraversalChanged("Nested mount prevents verification of an omitted file")
                }
                val ignoreFile = directory.resolve(".sietchignore")
                val indicators = ignoreIndicators(ignoreFile, mountScope, relativeDirectory)
                val bytes = indicators?.let {
                    if (it.device.toString() != pending.evidence.device) throw TraversalChanged("Nested ignore-rule mount")
                    readIgnoreRuleBytes(ignoreFile, it, mountScope, relativeDirectory, work)
                }
                val parsed = bytes?.let { SietchIgnore.parse(it.inputStream().bufferedReader().use { reader -> reader.readLines() }) }
                val digest = if (indicators != null && bytes != null) ignoreEvidence(indicators, bytes) else null
                if (expected.fingerprint != metadata.fingerprint || expected.ignoreFingerprint != digest) {
                    throw DirectoryEvidenceChanged(relativeDirectory)
                }
                if (bytes == null || bytes.size <= 16 * 1024) {
                    if (verifiedRules.size == 32) verifiedRules.remove(verifiedRules.keys.first())
                    verifiedRules[directory] = parsed
                }
                parsed
            }
            lastVerifiedDirectory = relativeDirectory
            localRules?.let(rules::push)
            if (directory == parent) {
                if (!rules.isIgnored(root.relativize(path))) {
                    val actual = attributes(path)
                    if (actual != null && !matchesScopedMount(path, mountScope)) {
                        throw TraversalChanged("Nested mount prevents verification of an omitted file")
                    }
                    if (actual?.isRegularFile == true) {
                        rejectOmission(relativeDirectory, "Listing omitted a previously cataloged file that still exists")
                    }
                    // A present entry can be overmounted without changing its parent.
                    if (actual != null) liveOnly = true
                    else confirmAbsent(path, relativeDirectory)
                }
                break
            }
            val next = directory.resolve(directory.relativize(parent).getName(0))
            if (rules.isIgnored(root.relativize(next), isDirectory = true)) {
                return root.relativize(next).toString()
            }
            directory = next
            work.check()
        }
        return null
    }
    fun persist() {
        val confirmed = cursor ?: return
        if (confirmed != saved) replaceObservation(progress, Json.encodeToString(OmissionValidationProgress.serializer(), confirmed))
    }
    try {
        checkpoint.visitOmittedPublishedPaths(baseIdentity, saved?.path, saved?.inclusive == true, work::check,
            onProgress = { path, inclusive ->
                if (resumable && !liveOnly && mountScope != null && epoch != null && baseIdentity != null) {
                    cursor = OmissionValidationProgress(pending.stagedIdentity, baseIdentity, epoch, mountScope, path, inclusive)
                }
            }, visit = ::visitOmission,
        )
    } catch (failure: ObservationBudgetReached) {
        try { persist() } catch (error: IOException) { failure.addSuppressed(error) }
        throw failure
    }
    persist()
}

private fun <T> readValidationProgress(path: Path, serializer: KSerializer<T>, work: ObservationWork): T? =
    try {
        readPublicationFile(path, serializer, work)
    } catch (_: SerializationException) {
        // A damaged progress hint can be rebuilt from the staged evidence.
        null
    }

private fun ignoreIndicators(path: Path, scope: String?, directory: String): ChangeIndicators? {
    val indicators = try {
        if (scope == null) {
            changeIndicators(path)
        } else {
            val scoped = linuxScopedMetadata(path, reportPathErrors = true) ?: throw DirectoryEvidenceChanged(directory)
            if (scoped.mountId.toString() != scope.substringAfterLast('/')) throw DirectoryEvidenceChanged(directory)
            ChangeIndicators(scoped.fingerprint, scoped.size, scoped.device)
        }
    } catch (_: NoSuchFileException) {
        return null
    }
    if (indicators.size > MAX_IGNORE_FILE_BYTES) throw IOException("Ignore rules exceed the read limit")
    return indicators
}

private const val IGNORE_DIGEST_SEPARATOR = "#sha256="

private fun ChangeIndicators.ignoreMetadata() = "$fingerprint:$size"

private fun ignoreEvidence(indicators: ChangeIndicators, bytes: ByteArray): String {
    val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
    return indicators.ignoreMetadata() + IGNORE_DIGEST_SEPARATOR + HexFormat.of().formatHex(hash)
}

private fun readIgnoreRuleBytes(
    path: Path, before: ChangeIndicators, scope: String?, directory: String, work: ObservationWork,
): ByteArray {
    val bytes = if (scope != null && linuxDescriptorHashingAvailable()) {
        val mountId = scope.substringAfterLast('/').toLong()
        try {
            withLinuxCatalogFile(path, mountId, before.fingerprint, before.size, requireVerity = false) { input, verify ->
                val contents = Channels.newInputStream(input).readNBytes(MAX_IGNORE_FILE_BYTES + 1)
                verify()
                contents
            }
        } catch (failure: LinuxCatalogFileChanged) {
            throw DirectoryEvidenceChanged(directory).apply { initCause(failure) }
        }
    } else {
        Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(MAX_IGNORE_FILE_BYTES + 1) }
    }
    work.check()
    if (bytes.size > MAX_IGNORE_FILE_BYTES || bytes.size.toLong() != before.size ||
        before != ignoreIndicators(path, scope, directory)
    ) throw DirectoryEvidenceChanged(directory)
    return bytes
}

internal fun stagedIdentity(path: Path): String =
    changeIndicators(path).let { "${it.fingerprint}:${it.size}" }

private fun renameIdentity(path: Path): String {
    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    if (!attrs.isRegularFile || attrs.fileKey() == null) throw IOException("Invalid publication file identity")
    return "${attrs.fileKey()}:${attrs.size()}:${attrs.lastModifiedTime()}"
}

private fun recoverPublicationCommit(
    originId: String, rootId: String, current: Path, currentIdentity: String, baseline: Path,
    files: PublicationFiles, checkpoint: EnumerationCheckpoint, work: ObservationWork,
): ObservationSummary? {
    if (!Files.isRegularFile(files.commit, NOFOLLOW_LINKS) || Files.size(files.commit) > 16_384 ||
        !Files.notExists(files.observation, NOFOLLOW_LINKS)
    ) return null
    val receipt = readPublicationFile(files.commit, PublicationCommit.serializer(), work)
    if (receipt.summary.originId != originId || receipt.summary.rootId != rootId ||
        receipt.summary.fileCount < 0 || receipt.fileIdentity != renameIdentity(current) ||
        runCatching { Instant.parse(receipt.validatedAt) }.isFailure
    ) throw TraversalChanged("Publication receipt no longer matches the installed observation")
    savePublicationBaseline(baseline, currentIdentity, receipt.summary)
    if (!checkpoint.hasPublishedRows(currentIdentity) && receipt.directoryEpoch != null) {
        val indexAvailable = try {
            checkpoint.requireCompleteRoot(receipt.directoryEpoch)
            true
        } catch (_: TraversalChanged) {
            false
        }
        if (indexAvailable) checkpoint.finishScan(currentIdentity, pruneListings = false, mountScope = receipt.mountScope)
    }
    savePublishedObservationFreshness(work.state, currentIdentity, receipt.summary, receipt.validatedAt,
        receipt.snapshotKind, receipt.verityFiles)
    replaceObservation(work.state.resolve("scan-succeeded"), receipt.validatedAt)
    files.discard()
    return receipt.summary
}

private fun savePublicationBaseline(path: Path, identity: String, summary: ObservationSummary) {
    replaceObservation(path, Json.encodeToString(PublicationBaseline.serializer(), PublicationBaseline(identity, summary)))
}

@OptIn(ExperimentalSerializationApi::class)
private fun <T> readPublicationFile(path: Path, serializer: KSerializer<T>, work: ObservationWork): T =
    Files.newInputStream(path, NOFOLLOW_LINKS).use { file ->
        val checked = object : FilterInputStream(file) {
            override fun read(): Int {
                work.check()
                return file.read()
            }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                work.check()
                return file.read(bytes, offset, length)
            }
        }
        checked.buffered(64 * 1024).use { Json.decodeFromStream(serializer, it) }
    }

@OptIn(ExperimentalSerializationApi::class)
private fun <T> writePublicationFile(
    path: Path, serializer: KSerializer<T>, value: T, work: ObservationWork,
) {
    val file = Files.newOutputStream(path)
    val checked = object : FilterOutputStream(file) {
        override fun write(value: Int) {
            work.check()
            out.write(value)
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            work.check()
            out.write(bytes, offset, length)
        }
    }
    checked.buffered(64 * 1024).use { Json.encodeToStream(serializer, value, it) }
}

/**
 * [resolveRoot] must independently resolve and validate the enrolled volume/root on every call.
 * [state] is an operator-private directory outside the observed tree.
 */
fun observeRoot(originId: String, rootId: String, state: Path, resolveRoot: () -> Path): RootObservation =
    observeRoot(originId, rootId, state, null, {}, resolveRoot)

fun observeRoot(
    originId: String,
    rootId: String,
    state: Path,
    limits: ObservationLimits?,
    onMetrics: (ObservationMetrics) -> Unit,
    resolveRoot: () -> Path,
): RootObservation = observeRootResult(originId, rootId, state, limits, onMetrics, resolveRoot) { _, load -> load() }

/** Publish through the same locked workflow without decoding the result's file rows. */
fun observeRootSummary(
    originId: String,
    rootId: String,
    state: Path,
    limits: ObservationLimits,
    onMetrics: (ObservationMetrics) -> Unit,
    resolveRoot: () -> Path,
): ObservationSummary = observeRootResult(originId, rootId, state, limits, onMetrics, resolveRoot) { summary, _ -> summary }

private fun <T : Any> observeRootResult(
    originId: String,
    rootId: String,
    state: Path,
    limits: ObservationLimits?,
    onMetrics: (ObservationMetrics) -> Unit,
    resolveRoot: () -> Path,
    resultOf: (ObservationSummary, () -> RootObservation) -> T,
): T {
    val work = ObservationWork(limits, state)
    Files.createDirectories(state)
    return FileChannel.open(state.resolve("scan.lock"), CREATE, WRITE).use { channel ->
        val lock = channel.tryLock() ?: throw IOException("A scan is already running")
        lock.use {
            val current = state.resolve("observation.json")
            val baselinePath = state.resolve("published-observation-summary.json")
            val pendingFiles = PublicationFiles(state)
            val checkpointPath = state.resolve("verified-checkpoint.json")
            val checkpoint = ObservationCheckpoint(checkpointPath)
            val enumeration = limits?.let {
                EnumerationCheckpoint(state.resolve("enumeration-progress.db"), it.maxListingSpoolBytes)
            }
            enumeration.use checkpointUse@ {
                try {
                    enumeration?.trimCompletedListingSpools(work::check)
                    enumeration?.reapUnreferencedListingSpools(work::check)
                    Files.newDirectoryStream(state, "directory-listing-*.tmp").use { abandoned ->
                        for (path in abandoned) {
                            work.check()
                            if (Files.isRegularFile(path, NOFOLLOW_LINKS)) Files.deleteIfExists(path)
                        }
                    }
                    val currentIdentity = if (Files.notExists(current, NOFOLLOW_LINKS)) null else stagedIdentity(current)
                    if (currentIdentity != null && enumeration != null) {
                        val recovered = recoverPublicationCommit(
                            originId, rootId, current, currentIdentity, baselinePath, pendingFiles, enumeration, work,
                        )
                        if (recovered != null) return@checkpointUse resultOf(recovered) {
                            readPublicationFile(current, RootObservation.serializer(), work).also {
                                if (it.summary() != recovered) throw IOException("Published observation does not match its receipt")
                            }
                        }
                    }
                    val previous by lazy {
                        currentIdentity?.let { readPublicationFile(current, RootObservation.serializer(), work) }
                    }
                    val base = if (currentIdentity == null) null else {
                        val saved = if (Files.isRegularFile(baselinePath, NOFOLLOW_LINKS) && Files.size(baselinePath) <= 4096) {
                            runCatching { readPublicationFile(baselinePath, PublicationBaseline.serializer(), work) }
                                .getOrNull()?.takeIf { it.identity == currentIdentity }
                        } else null
                        saved?.summary ?: requireNotNull(previous).summary().also { summary ->
                            runCatching { savePublicationBaseline(baselinePath, currentIdentity, summary) }
                        }
                    }
                    work.check()
                    require(base == null || base.originId == originId && base.rootId == rootId)
                    if (enumeration != null && Files.notExists(pendingFiles.marker, NOFOLLOW_LINKS) &&
                        Files.isRegularFile(pendingFiles.assembly, NOFOLLOW_LINKS)
                    ) {
                        val seed = readPublicationFile(pendingFiles.assembly, AssemblySeed.serializer(), work)
                        if (seed.baseRevision != base?.revision || seed.baseObservedAt != base?.observedAt ||
                            seed.baseIdentity != currentIdentity ||
                            seed.header.originId != originId || seed.header.rootId != rootId
                        ) throw TraversalChanged("Catalog assembly no longer matches the enrolled root or base revision")
                        if (!seed.evidence.hasCurrentFileBoundary(work)) {
                            throw TraversalChanged("Recollect catalog filesystem evidence")
                        }
                        seed.evidence.requireSnapshot(seed.evidence.checkedRoot(resolveRoot), work)
                        assembleCatalog(pendingFiles, seed, enumeration, work)
                    }
                    val resumed = if (limits == null) null else resumePublication(
                        originId, rootId, base, currentIdentity, current, pendingFiles, work, resolveRoot, enumeration,
                        resultOf = resultOf,
                    )
                    var freshTraversal = false
                    val observation = resumed ?: collectObservation(
                        originId, rootId, base, currentIdentity, { previous }, resolveRoot, work, checkpoint, enumeration,
                    ).let { result ->
                        freshTraversal = !result.resumedTraversal
                        fun validateUnboundedResult() {
                            val root = result.evidence.checkedRoot(resolveRoot)
                            for (file in result.observation.files) {
                                result.evidence.validateFile(root, PublicationFile(file.relativePath, file.size, file.fingerprint), work)
                            }
                            result.evidence.validateDirectories(resolveRoot, work)
                            result.evidence.requireSnapshot(result.evidence.checkedRoot(resolveRoot), work)
                            work.check()
                        }
                        when {
                            result.unchanged && enumeration == null -> {
                                validateUnboundedResult()
                                val summary = requireNotNull(base)
                                PublicationResult(summary, resultOf(summary) { requireNotNull(previous) }, result.evidence.mountScope)
                            }
                            enumeration == null -> {
                                replaceObservationFile(current, beforePublish = {
                                    validateUnboundedResult()
                                }) { file -> writePublicationFile(file, RootObservation.serializer(), result.observation, work) }
                                val summary = result.observation.summary()
                                PublicationResult(summary, resultOf(summary) { result.observation })
                            }
                            else -> {
                                enumeration.flush()
                                pendingFiles.discard()
                                val seed = AssemblySeed(
                                    base?.revision, base?.observedAt, currentIdentity, result.observation.copy(files = emptyList()),
                                    result.fileCount, result.unchanged, result.evidence,
                                )
                                replaceObservationFile(pendingFiles.assembly) { file ->
                                    writePublicationFile(file, AssemblySeed.serializer(), seed, work)
                                }
                                assembleCatalog(pendingFiles, seed, enumeration, work)
                                resumePublication(
                                    originId, rootId, base, currentIdentity, current, pendingFiles, work, resolveRoot, enumeration,
                                    resultOf = resultOf,
                                ) ?: throw IncompleteTraversalEvidence()
                            }
                        }
                    }
                    val publishedIdentity = stagedIdentity(current)
                    savePublicationBaseline(baselinePath, publishedIdentity, observation.summary)
                    enumeration?.finishScan(publishedIdentity, pruneListings = freshTraversal, mountScope = observation.mountScope)
                    val validatedAt = Instant.now().toString()
                    savePublishedObservationFreshness(state, publishedIdentity, observation.summary, validatedAt,
                        observation.snapshotKind, observation.verityFiles)
                    replaceObservation(state.resolve("scan-succeeded"), validatedAt)
                    pendingFiles.discard()
                    runCatching { Files.deleteIfExists(checkpointPath) }
                    runCatching { checkpoint.discardPartial() }
                    observation.value
                } catch (failure: Exception) {
                    var deferred = limits != null && (failure is ObservationBudgetReached || failure is StagedCatalogRebuild)
                    try {
                        if (failure is TraversalChanged || failure is NoSuchFileException || failure is SerializationException) {
                            pendingFiles.discard()
                            if (enumeration?.invalidateEvidence(failure) == true) deferred = true
                        }
                        checkpoint.flush()
                        enumeration?.flush()
                        replaceObservation(state.resolve(if (deferred) "scan-deferred" else "scan-failed"), Instant.now().toString())
                    } catch (recordFailure: Exception) {
                        failure.addSuppressed(recordFailure)
                        throw failure
                    }
                    if (deferred && failure is IOException) throw ObservationDeferred(failure)
                    throw failure
                } finally {
                    onMetrics(work.metrics())
                }
            }
        }
    }
}

private data class CollectedObservation(
    val observation: RootObservation,
    val evidence: PublicationEvidence,
    val resumedTraversal: Boolean,
    val fileCount: Int,
    val unchanged: Boolean,
)

private fun <T : Any> resumePublication(
    originId: String, rootId: String, base: ObservationSummary?, baseIdentity: String?, current: Path, files: PublicationFiles,
    work: ObservationWork, resolveRoot: () -> Path, enumeration: EnumerationCheckpoint?,
    resultOf: (ObservationSummary, () -> RootObservation) -> T,
): PublicationResult<T>? {
    if (Files.notExists(files.marker, NOFOLLOW_LINKS)) return null
    fun checkStagedFiles(pending: PendingPublication) {
        try {
            if (pending.stagedIdentity != stagedIdentity(files.observation) ||
                pending.fileIndexIdentity != stagedIdentity(files.fileIndex)
            ) throw StagedFilesChanged()
        } catch (_: NoSuchFileException) {
            throw StagedFilesChanged()
        }
    }
    val candidate = try {
        if (!Files.isRegularFile(files.marker, NOFOLLOW_LINKS)) throw IOException("Invalid pending publication marker")
        val pending = readPublicationFile(files.marker, PendingPublication.serializer(), work)
        if (!pending.evidence.hasCurrentFileBoundary(work)) {
            throw TraversalChanged("Recollect catalog filesystem evidence")
        }
        if (pending.baseRevision != base?.revision || pending.baseObservedAt != base?.observedAt ||
            pending.baseIdentity != baseIdentity
        ) throw IOException("Pending observation no longer matches its base")
        val summary = pending.summary
        val expectedRevision = if (pending.unchanged) base?.revision else Math.addExact(base?.revision ?: 0L, 1L)
        if (summary.originId != originId || summary.rootId != rootId || summary.revision != expectedRevision ||
            summary.fileCount < 0 || (pending.unchanged && summary != base)
        ) throw IOException("Pending observation no longer matches its enrolled root")
        pending.evidence.requireTraversal(enumeration)
        checkStagedFiles(pending)
        val value = resultOf(summary) {
            val catalog = if (pending.unchanged) current else files.observation
            readPublicationFile(catalog, RootObservation.serializer(), work).also {
                if (it.summary() != summary) throw IOException("Pending observation does not match its summary")
            }
        }
        val mutable = pending.evidence.snapshotIdentity == null
        var validationPhase = "file metadata validation"
        try {
            // Full-result callers can spend time decoding the candidate.
            // Establish root and snapshot identity immediately before file checks.
            val root = pending.evidence.checkedRoot(resolveRoot)
            pending.evidence.requireSnapshot(root, work)
            if (!pending.unchanged && enumeration != null && Files.getFileStore(root).type() in setOf("ext2", "ext4")) {
                validationPhase = "known file omission verification"
                if (enumeration.hasPublishedRows(baseIdentity)) {
                    val allPriorPathsPresent = if (pending.evidence.countsNewExtPaths) {
                        val newPaths = pending.newPaths?.takeIf { it in 0..summary.fileCount }?.toLong()
                            ?: enumeration.stagedNewFileCount()
                        summary.fileCount.toLong() - newPaths == base?.fileCount?.toLong()
                    } else false
                    if (!allPriorPathsPresent) requireKnownFilesAccountedFor(root, pending, enumeration, work, files.omissionProgress)
                }
            }
            validationPhase = "file metadata validation"
            validatePendingFiles(pending, files, root, work, enumeration)
            validationPhase = "directory and ignore-rule validation"
            pending.evidence.validateDirectories(resolveRoot, work, enumeration, files.directoryProgress)
        } catch (failure: ObservationBudgetReached) {
            val recovery = when {
                pending.evidence.requireVerityFiles -> "Sealed file checks are preserved and live directory checks restart next cycle"
                work.resumeSealedFiles && mutable -> "Sealed file checks are preserved and live checks restart next cycle"
                mutable -> "The staged catalog is preserved and the live checks restart next cycle"
                else -> "The staged catalog and last confirmed snapshot checks are preserved"
            }
            throw ObservationBudgetReached("Final $validationPhase deferred. ${failure.message}. $recovery", failure)
        }
        work.check()
        val verityFiles = pending.evidence.requireVerityFiles && summary.fileCount > 0
        if (!pending.unchanged) {
            checkStagedFiles(pending)
            val receipt = PublicationCommit(
                renameIdentity(files.observation), summary, pending.evidence.directoryEpoch, pending.evidence.hashCacheScope,
                Instant.now().toString(), pending.evidence.snapshotKind, verityFiles,
            )
            replaceObservation(files.commit, Json.encodeToString(PublicationCommit.serializer(), receipt))
        }
        // The receipt can block on storage while the enrolled root is remounted.
        val activationRoot = pending.evidence.checkedRoot(resolveRoot)
        pending.evidence.requireSnapshot(activationRoot, work)
        if ((work.resumeSealedFiles || pending.evidence.requireVerityFiles) && pending.evidence.snapshotIdentity == null) {
            requireSealedValidationScope(activationRoot, pending.evidence.mountScope, work)
        }
        val liveBaseIdentity = if (Files.notExists(current, NOFOLLOW_LINKS)) null else stagedIdentity(current)
        if (baseIdentity != liveBaseIdentity) throw IOException("Published base observation was replaced")
        checkStagedFiles(pending)
        pending.unchanged to PublicationResult(
            summary, value, pending.evidence.hashCacheScope, pending.evidence.snapshotKind, verityFiles,
        )
    } catch (failure: ObservationBudgetReached) {
        throw failure
    } catch (failure: SealedValidationScopeUnavailable) {
        throw failure
    } catch (failure: Exception) {
        if (Thread.currentThread().isInterrupted) throw failure
        if (failure is StagedFilesChanged && Files.isRegularFile(files.assembly, NOFOLLOW_LINKS)) {
            files.discardStagedOutput()
            throw StagedCatalogRebuild()
        }
        if (failure is FileSystemException && (failure is AccessDeniedException ||
                failure.reason in setOf("Permission denied", "Operation not permitted"))) throw failure
        // An invalid candidate is disposable. The previous published root
        // remains authoritative and the next traversal can still reuse hashes.
        enumeration?.invalidateEvidence(failure)
        enumeration?.flush()
        files.discard()
        return null
    }
    // The receipt write can block on storage. Keep a staged candidate for
    // revalidation if that write uses the remaining live validation window.
    work.check()
    if (!candidate.first) Files.move(files.observation, current, ATOMIC_MOVE, REPLACE_EXISTING)
    return candidate.second
}

private fun collectObservation(
    originId: String,
    rootId: String,
    previous: ObservationSummary?,
    previousIdentity: String?,
    readPrevious: () -> RootObservation?,
    resolveRoot: () -> Path,
    work: ObservationWork,
    checkpoint: ObservationCheckpoint,
    enumeration: EnumerationCheckpoint?,
    nativeWalk: Boolean = false,
): CollectedObservation {
    val started = Instant.now()
    val root = resolveRoot()
    val rootAttributes = Files.readAttributes(root, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    require(rootAttributes.isDirectory && rootAttributes.fileKey() != null)
    val device = Files.getAttribute(root, "unix:dev", NOFOLLOW_LINKS)
    val os = System.getProperty("os.name")
    val store = if (enumeration == null) null else runCatching { Files.getFileStore(root) }.getOrNull()
    val filesystem = store?.type().orEmpty()
    val countsNewExtPaths = filesystem in setOf("ext2", "ext4")
    val readOnlyLinuxPaging = os == "Linux" &&
        filesystem in setOf("ext2", "hfs", "hfsplus", "vfat", "msdos", "ntfs3", "iso9660", "erofs", "squashfs", "cramfs", "qnx4", "nilfs2")
    val readOnlyDarwinPaging = os.startsWith("Mac") && filesystem in setOf("ntfs", "msdos", "hfs")
    val darwinMount = if (readOnlyDarwinPaging && store?.isReadOnly == true) darwinReadOnlyMountIdentity(root, filesystem) else null
    if ((work.requireVerityFiles || work.resumeSealedFiles) && (os != "Linux" || filesystem !in setOf("ext4", "f2fs", "btrfs"))) {
        throw IOException("Sealed file validation requires a supported Linux fs-verity filesystem")
    }
    val requiresMountScope = work.requireVerityFiles || os == "Linux" && filesystem in setOf("exfat", "f2fs", "tmpfs", "xfs") ||
        readOnlyLinuxPaging && store?.isReadOnly == true
    val optionalMountScope = os == "Linux" && filesystem in setOf("ext4", "btrfs")
    val detectedScope = if (requiresMountScope || optionalMountScope || os == "Linux" && filesystem == "zfs") {
        linuxMountScope(root)
    } else null
    val zfsSnapshot = if (filesystem == "zfs" && detectedScope != null) mountedZfsSnapshot(root, detectedScope, work) else null
    val nilfsSnapshot = if (filesystem == "nilfs2" && detectedScope != null) {
        mountedNilfsSnapshot(root, detectedScope, work)
    } else null
    val btrfsSnapshot = if (filesystem == "btrfs" && detectedScope != null && store?.isReadOnly == true) {
        mountedBtrfsSnapshot(root, detectedScope, work)?.identity
    } else null
    val mountScope = detectedScope.takeIf { requiresMountScope || optionalMountScope || zfsSnapshot != null }
    if ((work.requireVerityFiles || work.resumeSealedFiles) && mountScope == null) {
        throw IOException("Sealed file validation requires a unique Linux mount ID")
    }
    val hashCacheScope = mountScope?.let { scopedHashIdentity(it, work.requireVerityFiles) }
        ?: darwinMount?.let { "darwin-$filesystem/$it" }
    val rootIdentity = "$root/$device/${rootAttributes.fileKey()}" + (mountScope?.let { "/$it" } ?: "") +
        (darwinMount?.let { "/darwin-$filesystem/$it" } ?: "") +
        (when {
            work.requireVerityFiles -> "/verity-descriptor-v1"
            mountScope != null && linuxDescriptorHashingAvailable() -> "/linux-descriptor-v1"
            else -> ""
        })
    val snapshot = if (enumeration == null) null else mountedApfsSnapshot(root, work)
    enumeration?.bindRoot(rootIdentity, work::check)
    val pageBackend = if (enumeration == null ||
        (requiresMountScope && mountScope == null) ||
        (readOnlyLinuxPaging && store?.isReadOnly != true) ||
        (readOnlyDarwinPaging && darwinMount == null) ||
        (filesystem == "zfs" && zfsSnapshot == null)
    ) null else {
        DirectoryPageBackend.forFilesystem(os, filesystem, System.getProperty("os.arch"))
    }
    val base = "v4/$originId/$rootId/${previous?.revision}/${previous?.observedAt}/$previousIdentity" +
        (if (work.requireVerityFiles) "/verity-files" else "") +
        (if (countsNewExtPaths) "/ext-add-count-v1" else "") +
        (snapshot?.let { "/apfs-$it" } ?: "") +
        (btrfsSnapshot?.let { "/btrfs-$it" } ?: "") +
        (zfsSnapshot?.let { "/zfs-$it" } ?: "") +
        (nilfsSnapshot?.let { "/nilfs2-$it" } ?: "") +
        (if (mountScope != null && pageBackend != null) "/scoped-directory-fd-v1" else "") +
        when (pageBackend) {
            DirectoryPageBackend.DARWIN_APFS -> "/darwin-pages"
            DirectoryPageBackend.DARWIN_NTFS_READ_ONLY -> "/darwin-ntfs-read-only"
            null -> ""
            else -> "/${pageBackend.name}"
        }
    val epoch = enumeration?.beginTraversal(base, started.toString(), work::check)
    if (enumeration != null) captureListingFirst(root, mountScope, enumeration, work)
    val useNative = nativeWalk || enumeration?.prefersNative(rootIdentity) == true ||
        (os.startsWith("Mac") && filesystem == "ntfs")
    val previousFiles by lazy { readPrevious()?.files.orEmpty().associateBy(ObservedFile::relativePath) }
    val indexed = enumeration?.hasPublishedRows(previousIdentity) == true
    val reusePublished = if (hashCacheScope == null) !readOnlyDarwinPaging
        else enumeration?.publishedMountMatches(previousIdentity, hashCacheScope) == true
    val files = mutableListOf<ObservedFile>()
    val rules = SietchIgnoreChain.create()
    val directoryRules = mutableMapOf<Path, SietchIgnore>()
    val directories = mutableMapOf<Path, EnumerationCheckpoint.TraversalDirectory>()

    fun visit(path: Path, attributes: BasicFileAttributes, directory: Boolean) {
        val relative = root.relativize(path)
        if (relative != Path.of(relative.toString())) {
            throw IOException("Enrolled path cannot be represented in the catalog")
        }
        if (enumeration == null) work.entry(directory)
        else enumeration.visit(relative.toString(), attributes) { charge -> work.entry(directory, charge) }
    }

    fun sourceIndicators(path: Path, directory: Boolean = false): ChangeIndicators {
        val scoped = mountScope?.let { scope ->
            val metadata = if (work.requireVerityFiles && !directory) checkedVerityFile(path, device.toString(), scope)
            else linuxScopedMetadata(path, directory, reportPathErrors = true)
                ?: throw DirectoryEvidenceChanged(root.relativize(if (directory) path else path.parent).toString())
            if (metadata.mountId.toString() != scope.substringAfterLast('/')) {
                throw IOException("Nested mount prevents complete enumeration")
            }
            metadata
        }
        val indicators = scoped?.let { ChangeIndicators(it.fingerprint, it.size, it.device) }
            ?: changeIndicators(path, directory)
        if (indicators.device != device) throw IOException("Nested mount prevents complete enumeration")
        return indicators
    }

    val visitor = object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            visit(dir, attrs, directory = true)
            if (dir != root && rules.isIgnored(root.relativize(dir), true)) return FileVisitResult.SKIP_SUBTREE
            if (btrfsSnapshot != null) requireNoBtrfsSnapshotStub(dir)
            val indicators = sourceIndicators(dir, directory = true)

            val ignoreFile = dir.resolve(".sietchignore")
            val relativeDirectory = root.relativize(dir).toString()
            val before = ignoreIndicators(ignoreFile, mountScope, relativeDirectory)
            if (before != null && before.device.toString() != device.toString()) {
                throw IOException("Nested mount prevents reading enrolled ignore rules")
            }
            val bytes = before?.let { readIgnoreRuleBytes(ignoreFile, it, mountScope, relativeDirectory, work) }
            val evidence = PublicationDirectory(relativeDirectory, indicators.fingerprint,
                if (before != null && bytes != null) ignoreEvidence(before, bytes) else null)
            directories[dir] = enumeration?.enterDirectory(evidence)
                ?: EnumerationCheckpoint.TraversalDirectory(evidence, offset = 0, complete = false)
            if (bytes != null) {
                val parsed = SietchIgnore.parse(bytes.inputStream().bufferedReader().use { it.readLines() })
                directoryRules[dir] = parsed
                rules.push(parsed)
            }
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
            if (exc != null) throw exc
            directoryRules.remove(dir)?.let(rules::pop)
            if (enumeration != null) directories.remove(dir)
            return FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            visit(file, attrs, directory = false)
            val relative = root.relativize(file)
            if (!attrs.isRegularFile || file.fileName.toString() == ".sietchignore" ||
                rules.isIgnored(relative)
            ) return FileVisitResult.CONTINUE

            val path = relative.toString()
            val expected = sourceIndicators(file)
            val (fingerprint, size) = expected
            val previousFile = if (indexed) enumeration?.publishedRow(path) else previousFiles[path]
            val cached = previousFile?.takeIf { reusePublished && it.fingerprint == fingerprint && it.size == size }
                ?: (if (hashCacheScope == null && !readOnlyDarwinPaging) checkpoint.find(path) else null)
                    ?.takeIf { it.fingerprint == fingerprint && it.size == size }
                ?: enumeration?.observed(path)?.takeIf { it.fingerprint == fingerprint && it.size == size }
            val observed = cached ?: ObservedFile(
                path, hashObservedFile(file, path, expected, work, checkpoint, hashCacheScope),
                size, fingerprint, Instant.now().toString(),
            )
            if (cached == null) {
                if (enumeration == null) checkpoint.record(observed)
                else enumeration.record(observed)
            }
            if (enumeration == null) files += observed else enumeration.stage(observed, previousFile)
            return FileVisitResult.CONTINUE
        }
    }
    try {
        if (useNative || enumeration != null) {
            withLinuxStatxBatch {
                walkListed(root, root, visitor, work, enumeration, directories, useNative, epoch?.resumed == true, pageBackend, mountScope)
            }
        } else Files.walkFileTree(root, visitor)
    } catch (failure: FileSystemException) {
        if (useNative || !System.getProperty("os.name").startsWith("Mac") || failure.reason != "Invalid argument")
            throw failure
        // macOS NTFS can reject Java's directory stream while native find can enumerate it.
        enumeration?.rememberNative(rootIdentity)
        return collectObservation(
            originId, rootId, previous, previousIdentity, readPrevious, resolveRoot,
            work, checkpoint, enumeration, nativeWalk = true,
        )
    }

    val evidence = PublicationEvidence(
        root.toString(), device.toString(), rootAttributes.fileKey().toString(),
        directories = if (epoch == null) directories.values.map { it.evidence } else emptyList(),
        directoryEpoch = epoch?.started,
        apfsSnapshot = snapshot,
        btrfsSnapshot = btrfsSnapshot,
        mountScope = mountScope,
        zfsSnapshot = zfsSnapshot,
        requiresReadOnlyMount = (readOnlyLinuxPaging || readOnlyDarwinPaging) && pageBackend != null,
        darwinNtfsMountIdentity = darwinMount.takeIf { filesystem == "ntfs" },
        darwinFatMountIdentity = darwinMount.takeIf { filesystem == "msdos" },
        darwinHfsMountIdentity = darwinMount.takeIf { filesystem == "hfs" },
        fileBoundaryChecked = true,
        requireVerityFiles = work.requireVerityFiles,
        countsNewExtPaths = countsNewExtPaths,
        sealedDescriptorChecked = work.requireVerityFiles,
        nilfsSnapshot = nilfsSnapshot,
        scopedDescriptorChecked = mountScope != null && linuxDescriptorHashingAvailable(),
    )

    work.check()
    val orderedFiles = if (enumeration == null) files.sortedBy(ObservedFile::relativePath) else emptyList()
    val fileCount = enumeration?.stagedFileCount() ?: orderedFiles.size
    val unchanged = previous != null && if (enumeration == null) readPrevious()?.files == orderedFiles
        else previous.fileCount == fileCount && !enumeration.stagedFilesDiffer()
    // observedAt belongs to the immutable revision exchanged by CHOAM.
    // A successful unchanged scan advances the separate local freshness marker.
    val observation = RootObservation(
        originId, rootId, if (unchanged) requireNotNull(previous).revision else Math.addExact(previous?.revision ?: 0L, 1L),
        if (unchanged) requireNotNull(previous).observedAt else epoch?.started ?: started.toString(),
        orderedFiles,
    )
    return CollectedObservation(
        observation, evidence, resumedTraversal = epoch?.resumed == true, fileCount = fileCount, unchanged = unchanged,
    )
}

private const val MAX_IGNORE_FILE_BYTES = 1024 * 1024
private const val MAX_DIRECTORY_LISTING_BYTES = 8 * 1024 * 1024

private fun scopedHashIdentity(mountScope: String, requireVerityFiles: Boolean) = when {
    requireVerityFiles -> "verity-descriptor-v1/$mountScope"
    linuxDescriptorHashingAvailable() -> "linux-descriptor-v1/$mountScope"
    else -> mountScope
}

private fun checkedVerityFile(path: Path, device: String, scope: String): LinuxScopedMetadata {
    val metadata = linuxScopedMetadata(path, reportPathErrors = true)
        ?: throw IOException("Sealed file validation could not read scoped kernel metadata")
    if (metadata.mountId.toString() != scope.substringAfterLast('/') || metadata.device.toString() != device) {
        throw TraversalChanged("Sealed file is outside the enrolled mount")
    }
    if (!metadata.verity) throw IOException("Sealed file validation requires fs-verity on every included file")
    return metadata
}

private fun matchesScopedMount(path: Path, scope: String?): Boolean =
    scope == null || uniqueLinuxMountId(path)?.toString() == scope.substringAfterLast('/')

private fun requireNoBtrfsSnapshotStub(path: Path) {
    // Btrfs snapshots omit nested subvolume contents and expose inode 2 in
    // their place. That stub cannot establish that previously indexed files disappeared.
    val inode = Files.getAttribute(path, "unix:ino", NOFOLLOW_LINKS) as Number
    if (inode.toLong() == 2L) throw TraversalChanged("Btrfs snapshot omits an enrolled nested subvolume")
}

private fun requireSealedValidationScope(root: Path, scope: String?, work: ObservationWork) {
    work.check()
    if (scope == null || !linuxDescriptorHashingAvailable() || linuxMountScope(root) != scope ||
        Files.getFileStore(root).type() !in setOf("ext4", "f2fs", "btrfs")
    ) throw SealedValidationScopeUnavailable("Sealed-file validation requires a supported Linux mount")
    // A nested bind mount can replace a file without modifying its parent directory.
    val bytes = Files.newInputStream(Path.of("/proc/self/mountinfo")).use { it.readNBytes(512 * 1024 + 1) }
    if (bytes.isEmpty() || bytes.size > 512 * 1024) throw SealedValidationScopeUnavailable("Cannot establish the mount topology")
    val mountPath = root.toRealPath().toString()
        .replace("\\", "\\134").replace(" ", "\\040").replace("\t", "\\011").replace("\n", "\\012")
    val descendants = mountPath.trimEnd('/') + "/"
    val nested = bytes.decodeToString(throwOnInvalidSequence = true).lineSequence().filter(String::isNotEmpty).any { line ->
        val mount = line.split(' ', limit = 6).getOrNull(4) ?: throw SealedValidationScopeUnavailable("Invalid Linux mount topology")
        mount != mountPath && mount.startsWith(descendants)
    }
    if (nested || linuxMountScope(root) != scope) throw SealedValidationScopeUnavailable("Nested or replaced mount prevents sealed-file validation")
    work.check()
}

private fun linuxMountScope(path: Path): String? {
    if (System.getProperty("os.name") != "Linux") return null
    val mount = uniqueLinuxMountId(path) ?: return null
    return try {
        val boot = Files.readString(Path.of("/proc/sys/kernel/random/boot_id")).trim()
        "${UUID.fromString(boot)}/$mount"
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** Resolve the mounted Btrfs snapshot and verify its enrolled UUID. */
fun mountedLinuxBtrfsSnapshotIdentity(path: Path, expectedUuid: UUID): String? {
    val scope = linuxMountScope(path) ?: return null
    val work = ObservationWork(ObservationLimits(seconds = 5, entries = 1, bytesHashed = 0), path)
    val selected = mountedBtrfsSnapshot(path, scope, work) ?: return null
    return selected.identity.takeIf { selected.record.uuid == expectedUuid.toString().replace("-", "") }
}

data class BtrfsSeriesSnapshot(val identity: String, val uuid: String, val creationTransaction: ULong)

/** Accept only locally created snapshots of the enrolled source subvolume. */
fun mountedLinuxBtrfsSeriesSnapshot(path: Path, sourceUuid: UUID): BtrfsSeriesSnapshot? {
    val scope = linuxMountScope(path) ?: return null
    val work = ObservationWork(ObservationLimits(seconds = 5, entries = 1, bytesHashed = 0), path)
    val selected = mountedBtrfsSnapshot(path, scope, work) ?: return null
    val record = selected.record
    if (record.received || record.creationTransaction == 0uL ||
        record.parentUuid != sourceUuid.toString().replace("-", "")
    ) return null
    return BtrfsSeriesSnapshot(selected.identity, record.uuid, record.creationTransaction)
}

private data class MountedBtrfsSnapshot(val record: BtrfsSnapshotRecord, val identity: String)

private fun mountedBtrfsSnapshot(path: Path, mountScope: String, work: ObservationWork): MountedBtrfsSnapshot? {
    if (System.getProperty("os.name") != "Linux") return null
    work.check()
    val identity = try {
        val store = Files.getFileStore(path)
        if (store.type() != "btrfs" || !store.isReadOnly) return null
        if (linuxMountScope(path) != mountScope) return null
        val backend = DirectoryPageBackend.forFilesystem("Linux", "btrfs", System.getProperty("os.arch")) ?: return null
        val mountTableLimit = 512 * 1024
        val mounts = Files.newInputStream(Path.of("/proc/self/mountinfo")).use { it.readNBytes(mountTableLimit + 1) }
        if (mounts.size > mountTableLimit) return null
        val root = path.toRealPath().toString()
            .replace("\\", "\\134").replace(" ", "\\040").replace("\t", "\\011").replace("\n", "\\012")
        val descendants = root.trimEnd('/') + "/"
        val mountPoints = mounts.decodeToString(throwOnInvalidSequence = true).lineSequence()
            .filter { it.isNotEmpty() }.map { it.split(' ', limit = 6).getOrNull(4) ?: throw IOException("Invalid mount table") }
        if (mountPoints.any { it != root && it.startsWith(descendants) }) return null
        val snapshot = NativeDirectoryPages.open(path, backend)?.use { it.btrfsSnapshotIdentity() } ?: return null
        if (linuxMountScope(path) != mountScope) return null
        val currentStore = Files.getFileStore(path)
        if (currentStore.type() != "btrfs" || !currentStore.isReadOnly) return null
        val snapshotIdentity = "${snapshot.uuid}/${snapshot.parentUuid}/${snapshot.treeId}/${snapshot.generation}/${snapshot.creationTransaction}"
        MountedBtrfsSnapshot(snapshot, "$snapshotIdentity/$mountScope/stub-check-v1")
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
    work.check()
    return identity
}

private fun mountedZfsSnapshot(path: Path, scope: String, work: ObservationWork): String? =
    linuxReadOnlySnapshotSource(path, scope, work, "zfs") { source, _ ->
        source.takeIf { it.matches(Regex("[^@]+@[^@]+")) }
    }?.let { "visible-v1/$scope/$it" }

private fun mountedNilfsSnapshot(path: Path, scope: String, work: ObservationWork): String? =
    linuxReadOnlySnapshotSource(path, scope, work, "nilfs2") { _, options ->
        options.split(',').filter { it.startsWith("cp=") }.singleOrNull()
            ?.removePrefix("cp=")?.toULongOrNull()?.takeIf { it != 0uL }?.toString()
    }?.let { "nilfs2-v1/$scope/$it" }

private fun linuxReadOnlySnapshotSource(
    path: Path, scope: String, work: ObservationWork, filesystemType: String,
    snapshotSource: (source: String, options: String) -> String?,
): String? {
    work.check()
    val maximum = 512 * 1024
    val source = try {
        if (linuxMountScope(path) != scope) return null
        val mountInfoId = linuxMountInfoId(path)?.toString() ?: return null
        val bytes = Files.newInputStream(Path.of("/proc/self/mountinfo")).use { it.readNBytes(maximum + 1) }
        if (bytes.size > maximum) return null
        val root = path.toRealPath().toString()
            .replace("\\", "\\134").replace(" ", "\\040").replace("\t", "\\011").replace("\n", "\\012")
        val descendants = root.trimEnd('/') + "/"
        var snapshot: String? = null
        for (line in bytes.decodeToString(throwOnInvalidSequence = true).lineSequence().filter(String::isNotEmpty)) {
            val halves = line.split(" - ", limit = 2)
            val fields = halves.first().split(' ', limit = 7)
            val mount = fields.getOrNull(4) ?: return null
            if (mount.startsWith(descendants)) return null
            if (fields[0] != mountInfoId) continue
            if (mount != root) return null
            val filesystem = halves.getOrNull(1)?.split(' ', limit = 3) ?: return null
            val name = filesystem.getOrNull(1) ?: return null
            val options = filesystem.getOrNull(2) ?: return null
            if (snapshot != null || fields[3] != "/" || fields.getOrNull(5)?.split(',')?.contains("ro") != true ||
                filesystem[0] != filesystemType
            ) return null
            snapshot = snapshotSource(name, options) ?: return null
        }
        snapshot?.takeIf { linuxMountInfoId(path)?.toString() == mountInfoId && linuxMountScope(path) == scope }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
    work.check()
    return source
}

fun mountedLinuxNilfsSnapshotIdentity(path: Path, checkpoint: ULong): String? {
    val scope = linuxMountScope(path) ?: return null
    val work = ObservationWork(ObservationLimits(seconds = 5, entries = 1, bytesHashed = 0), path)
    return mountedNilfsSnapshot(path, scope, work)?.takeIf { it == "nilfs2-v1/$scope/$checkpoint" }
}

/** Identify the particular mounted instance of an enrolled ZFS snapshot without mounting it. */
fun mountedLinuxZfsSnapshotIdentity(path: Path, source: String): String? {
    val scope = linuxMountScope(path) ?: return null
    val identity = mountedZfsSnapshot(path, scope, ObservationWork(null, path))
    return identity?.takeIf { it == "visible-v1/$scope/$source" }
}

/** Verify an explicitly enrolled APFS snapshot on its existing mount. */
fun matchesMountedApfsSnapshot(path: Path, expectedUuid: String): Boolean {
    val work = ObservationWork(ObservationLimits(seconds = 5, entries = 1, bytesHashed = 0), path)
    return mountedApfsSnapshot(path, work)?.substringBefore('/')?.equals(expectedUuid, ignoreCase = true) == true
}

/** Resolve an already mounted APFS snapshot by its enrolled UUID. */
fun findMountedApfsSnapshot(expectedUuid: UUID): Path? {
    if (!System.getProperty("os.name").startsWith("Mac")) return null
    val work = ObservationWork(ObservationLimits(seconds = 5, entries = 1, bytesHashed = 0), Path.of("/"))
    val inventory = readDiskutilProperties(work, "apfs", "list", "-plist")?.plistFields() ?: return null
    val selected = mountedApfsSnapshotRecords(inventory).filter { record ->
        record["SnapshotUUID"]?.textContent.equals(expectedUuid.toString(), ignoreCase = true)
    }.singleOrNull() ?: return null
    val path = selected["SnapshotMountPoint"]?.textContent?.let { Path.of(it) } ?: return null
    if (!path.isAbsolute || path.normalize() != path || !Files.isDirectory(path, NOFOLLOW_LINKS) || path.toRealPath() != path) {
        return null
    }
    return path.takeIf { darwinSnapshotMount(it)?.mountPoint == it }
}

/** Read ordering evidence for an already mounted, explicitly selected APFS snapshot. */
fun mountedApfsSnapshotTransaction(path: Path, expectedUuid: String): ULong? {
    val work = ObservationWork(ObservationLimits(seconds = 5, entries = 1, bytesHashed = 0), path)
    val identity = mountedApfsSnapshot(path, work) ?: return null
    if (!identity.substringBefore('/').equals(expectedUuid, ignoreCase = true)) return null
    val mount = darwinSnapshotMount(path) ?: return null
    if (apfsAttachmentIdentity(mount) != identity.substringAfter('/')) return null
    val inventory = readDiskutilProperties(work, "apfs", "listSnapshots", "-plist", mount.mountPoint.toString())
        ?.plistFields() ?: return null
    val selected = inventory["Snapshots"]?.plistChildren("dict")?.map { it.plistFields() }?.singleOrNull {
        it["SnapshotUUID"]?.textContent.equals(expectedUuid, ignoreCase = true)
    } ?: return null
    val transaction = selected["SnapshotXID"]?.takeIf { it.tagName == "integer" }
        ?.textContent?.toULongOrNull()?.takeIf { it > 0uL }
    return transaction.takeIf { darwinSnapshotMount(path) == mount }
}

private fun mountedApfsSnapshot(path: Path, work: ObservationWork): String? {
    if (!System.getProperty("os.name").startsWith("Mac")) return null
    work.check()
    val snapshot = try {
        val store = Files.getFileStore(path)
        if (!store.isReadOnly || store.type() != "apfs") return null
        val mount = darwinSnapshotMount(path) ?: return null
        val info = readDiskutilProperties(work, "info", "-plist", mount.mountPoint.toString())?.plistFields()
        val mountPoint = mount.mountPoint.toString()
        val direct = info?.takeIf {
            it["APFSSnapshot"]?.tagName == "true" && it["MountPoint"]?.textContent == mountPoint
        }?.get("APFSSnapshotUUID")?.textContent
        val uuid = direct ?: mountedSnapshotUuid(work, mount) ?: return null
        if (darwinSnapshotMount(path) != mount || !darwinHasNoNestedMounts(path.toRealPath())) return null
        // Bind retained validation to the observed snapshot attachment as
        // well as its UUID. Older UUID-only candidates must be rebuilt.
        "${UUID.fromString(uuid)}/${apfsAttachmentIdentity(mount)}"
    } catch (failure: ObservationBudgetReached) {
        throw failure
    } catch (failure: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IOException("Snapshot inspection interrupted", failure)
    } catch (_: Exception) {
        null
    }
    work.check()
    return snapshot
}

private fun apfsAttachmentIdentity(mount: DarwinSnapshotMount): String =
    "${mount.filesystemId}/${mount.source}/${mount.mountPoint}"

private fun mountedSnapshotUuid(work: ObservationWork, mount: DarwinSnapshotMount): String? {
    val parent = Regex("/dev/(disk[0-9]+s[0-9]+)").matchEntire(mount.source.substringAfterLast('@'))?.groupValues?.get(1)
        ?: return null
    val name = mount.source.substringBeforeLast('@', "")
    if (name.isEmpty()) return null
    val inventory = readDiskutilProperties(work, "apfs", "list", "-plist")?.plistFields() ?: return null
    return mountedApfsSnapshotRecords(inventory, parent).filter {
        it["SnapshotMountPoint"]?.textContent == mount.mountPoint.toString() && it["SnapshotName"]?.textContent == name
    }.singleOrNull()?.get("SnapshotUUID")?.textContent
}

private fun mountedApfsSnapshotRecords(inventory: Map<String, Element>, device: String? = null) =
    inventory["Containers"]?.plistChildren("dict").orEmpty().asSequence().flatMap { container ->
        container.plistFields()["Volumes"]?.plistChildren("dict").orEmpty()
    }.map { it.plistFields() }.filter { device == null || it["DeviceIdentifier"]?.textContent == device }.flatMap { volume ->
        volume["MountedSnapshots"]?.plistChildren("dict").orEmpty()
    }.map { it.plistFields() }

private fun Element.plistChildren(tag: String? = null): List<Element> =
    (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
        .filter { tag == null || it.tagName == tag }

private fun Element.plistFields(): Map<String, Element> =
    plistChildren().chunked(2).associate { (key, value) ->
        if (key.tagName != "key") throw IOException("Invalid snapshot property list")
        key.textContent to value
    }

private fun readDiskutilProperties(work: ObservationWork, vararg arguments: String): Element? {
    work.check()
    val process = ProcessBuilder(listOf("/usr/sbin/diskutil") + arguments)
        .redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val timer = Timer(true)
    try {
        timer.schedule(object : TimerTask() {
            override fun run() { process.destroyForcibly() }
        }, TimeUnit.NANOSECONDS.toMillis(work.remainingScanNanos()).coerceIn(1, 2_000))
        val maximum = 256 * 1024
        val bytes = process.inputStream.use { it.readNBytes(maximum + 1) }
        work.check()
        val waitMillis = TimeUnit.NANOSECONDS.toMillis(work.remainingScanNanos()).coerceIn(1, 100)
        val completed = bytes.size <= maximum && process.waitFor(waitMillis, TimeUnit.MILLISECONDS)
        work.check()
        if (!completed || process.exitValue() != 0) return null
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        }
        val document = factory.newDocumentBuilder().parse(bytes.inputStream())
        work.check()
        return document.documentElement.plistChildren("dict").singleOrNull()
    } catch (failure: IOException) {
        if (failure is ObservationBudgetReached) throw failure
        // A timer closing the process stream at the cycle deadline must not
        // look like a snapshot replacement and discard validated progress.
        work.check()
        throw failure
    } finally {
        timer.cancel()
        if (process.isAlive) process.destroyForcibly()
    }
}

private fun walkListed(
    root: Path, path: Path, visitor: SimpleFileVisitor<Path>, work: ObservationWork,
    enumeration: EnumerationCheckpoint?,
    directories: Map<Path, EnumerationCheckpoint.TraversalDirectory>,
    native: Boolean,
    resumed: Boolean,
    pageBackend: DirectoryPageBackend?,
    mountScope: String?,
) {
    work.check()
    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    if (!attrs.isDirectory) {
        visitor.visitFile(path, attrs)
        return
    }
    if (visitor.preVisitDirectory(path, attrs) == FileVisitResult.SKIP_SUBTREE) return
    val checkpoint = directories.getValue(path)
    val identity = checkpoint.evidence.fingerprint
    val relative = root.relativize(path).toString()
    if (checkpoint.complete) {
        visitor.postVisitDirectory(path, null)
        return
    }
    fun walkChild(child: Path, reuseStaged: Boolean = true) {
        work.check()
        // Final publication validates every staged regular file. A newly
        // cached listing can also contain names staged during streaming.
        if (resumed && reuseStaged && enumeration?.hasStagedFile(root.relativize(child).toString()) == true) {
            work.entry(directory = false, charge = false)
            return
        }
        walkListed(root, child, visitor, work, enumeration, directories, native, resumed, pageBackend, mountScope)
    }
    fun checkDirectory() {
        try {
            if (changeIndicators(path, directory = true).fingerprint != identity) throw DirectoryEvidenceChanged(relative)
        } catch (_: NoSuchFileException) {
            throw DirectoryEvidenceChanged(relative)
        } catch (_: UnsupportedObservationEntry) {
            throw DirectoryEvidenceChanged(relative)
        }
    }
    fun visitListing(input: InputStream, persisted: Boolean, offset: Long = 0) {
        val reuseStaged = !persisted || (resumed && enumeration?.streamsNativeListing(relative) == true)
        try {
            visitListingRecords(input, work, offset) { record, start, end, nextOffset ->
                val child = decodeListedChild(path, record, start, end)
                walkChild(child, reuseStaged)
                if (persisted) enumeration?.advanceDirectory(relative, nextOffset)
            }
        } catch (invalid: InvalidDirectoryListing) {
            if (!persisted) throw invalid
            throw DirectoryEvidenceChanged(relative, "Invalid cached directory listing").apply { initCause(invalid) }
        }
    }
    fun visitStreamedListing(
        state: EnumerationCheckpoint, nativeNames: Boolean,
        read: ((ByteArray, Int, Int, () -> Path) -> Unit) -> Unit,
    ) {
        val saved = state.listingPrefix(relative, nativeNames)
        val replayEntries = saved?.entries ?: 0L
        if (saved != null && (replayEntries <= 0 || saved.digest.size != 32)) throw DirectoryEvidenceChanged(relative)
        val digest = SHA256Digest()
        var entries = 0L
        var savedEntries = replayEntries
        fun digestPrefix(): ByteArray = ByteArray(digest.digestSize).also { SHA256Digest(digest).doFinal(it, 0) }
        fun persistPrefix() {
            checkDirectory()
            state.saveListingPrefix(relative, nativeNames, entries, digestPrefix())
            savedEntries = entries
        }
        try {
            checkDirectory()
            read { record, nameStart, nameEnd, child ->
                work.check()
                if (entries >= replayEntries) walkChild(child())
                digest.update(record, nameStart, nameEnd - nameStart)
                digest.update(0.toByte())
                entries++
                if (entries == replayEntries) {
                    if (!digestPrefix().contentEquals(requireNotNull(saved).digest)) throw DirectoryEvidenceChanged(relative)
                    state.markListingPrefixStalled(relative, nativeNames, stalled = false)
                }
                if (entries - savedEntries >= 128) persistPrefix()
            }
            if (entries < replayEntries) throw DirectoryEvidenceChanged(relative)
        } catch (failure: DirectoryIteratorException) {
            throw failure.cause ?: failure
        } catch (failure: ObservationBudgetReached) {
            if (entries < replayEntries) {
                if (state.markListingPrefixStalled(relative, nativeNames, stalled = true)) {
                    // Try a standalone capture once before repeating traversal from this stalled prefix.
                    state.requestPriorityCapture(relative, identity, nativeNames)
                }
                throw ObservationBudgetReached(
                    "Directory replay reached the scan deadline after $entries of $replayEntries saved entries. " +
                        "The saved prefix and published catalog are retained.",
                    failure,
                )
            }
            if (entries > savedEntries) persistPrefix()
            throw failure
        }
    }
    fun walkNativePages(state: EnumerationCheckpoint, backend: DirectoryPageBackend): Boolean {
        val mountId = mountScope?.substringAfterLast('/')?.toLong()
        var cursor = state.nativePosition(relative)
        var partial = state.nativePageProgress(relative)
        while (true) {
            work.check()
            checkDirectory()
            backend.readOnlyDarwinFilesystem?.let { filesystem ->
                val directoryMount = darwinReadOnlyMountIdentity(path, filesystem)
                if (directoryMount == null || directoryMount != darwinReadOnlyMountIdentity(root, filesystem)) {
                    throw NativeCursorUnavailable("Directory is outside the enrolled read-only mount")
                }
            }
            val reader = NativeDirectoryPages.open(path, backend)
            if (reader == null) {
                if (backend.requiresDirectorySizeAtEnd || backend.isNilfs2) {
                    throw IOException("Required native directory reader is unavailable")
                }
                if (cursor != null || partial != null) throw NativeCursorUnavailable("Native directory cursor is no longer supported")
                return false
            }
            val pages = reader.use {
                if (mountId != null && !it.matchesLinuxDirectory(mountId, identity)) {
                    throw DirectoryEvidenceChanged(relative, "Opened directory no longer matches the enrolled mount")
                }
                val previousPage = cursor
                if (previousPage != null && it.read(previousPage.start)?.first != previousPage) {
                    throw NativeCursorUnavailable("Native directory continuation no longer matches its preceding page")
                }
                // Close the descriptor before descending into children. Read
                // ahead only while there is time left to process the pages.
                val prefetchStarted = System.nanoTime()
                val prefetchNanos = work.remainingScanNanos() / 8
                val prefetched = buildList {
                    var next = cursor?.next ?: 0L
                    for (index in 0 until 8) {
                        if (index > 0 && System.nanoTime() - prefetchStarted >= prefetchNanos) break
                        work.check()
                        if (backend.usesTerminalCursor && next == Long.MAX_VALUE) break
                        val page = reader.read(next) ?: break
                        add(page)
                        next = page.first.next
                    }
                }
                if (mountId != null && !it.matchesLinuxDirectory(mountId, identity)) {
                    throw DirectoryEvidenceChanged(relative, "Opened directory changed during page reads")
                }
                prefetched
            }
            if (pages.isEmpty()) {
                if (partial != null) throw NativeCursorUnavailable("Partial native directory page is missing")
                return true
            }
            for ((position, names) in pages) {
                work.check()
                val savedPartial = partial
                if (savedPartial != null &&
                    (savedPartial.cursor != position || savedPartial.completed !in 1..names.size)
                ) throw NativeCursorUnavailable("Partial native directory page no longer matches its checkpoint")
                var completed = savedPartial?.completed ?: 0
                var checkpointed = completed
                fun savePageProgress() {
                    checkDirectory()
                    state.saveNativePageProgress(relative, position, completed)
                    checkpointed = completed
                }
                try {
                    while (completed < names.size) {
                        walkChild(path.resolve(names[completed]))
                        completed++
                        if (completed - checkpointed >= 32 && completed < names.size) savePageProgress()
                    }
                } catch (failure: ObservationBudgetReached) {
                    if (completed > checkpointed) savePageProgress()
                    throw failure
                }
                checkDirectory()
                state.advanceNativePosition(relative, position)
                cursor = position
                partial = null
            }
        }
    }
    fun tryNativePages(state: EnumerationCheckpoint, backend: DirectoryPageBackend): Boolean {
        if (state.rejectedDirectoryCursor(relative, identity)) return false
        return try {
            walkNativePages(state, backend)
        } catch (failure: NativeCursorUnavailable) {
            if (backend.requiresDirectorySizeAtEnd || backend.isNilfs2) {
                throw IOException("Unable to verify native directory position", failure)
            }
            state.rejectDirectoryCursor(relative, identity)
            state.rememberStreamingListing(relative)
            throw DirectoryEvidenceChanged(
                relative, "Native directory cursor rejected. This directory will use streaming enumeration on retry.",
            ).apply { initCause(failure) }
        }
    }
    fun replayBufferedNames(input: InputStream, accept: (ByteArray, Int, Int, () -> Path) -> Unit) {
        visitListingRecords(input, work, offset = 0) { record, start, end, _ ->
            if (end - start <= 2 || record[start] != '.'.code.toByte() || record[start + 1] != '/'.code.toByte()) {
                throw IOException("Directory entry escaped its parent")
            }
            accept(record, start + 2, end) {
                decodeListedChild(path, record, start, end)
            }
        }
    }
    fun streamFind(state: EnumerationCheckpoint, listingPath: Path, linuxFind: Boolean = false) {
        visitStreamedListing(state, nativeNames = true) { accept ->
            work.nativeListing {
                withNativeListing(listingPath, work, linuxFind) { input -> replayBufferedNames(input, accept) }
            }
        }
    }
    fun visitUncachedListing(input: InputStream, nativeNames: Boolean) {
        if (enumeration == null) {
            checkDirectory()
            visitListing(input, persisted = false)
        } else {
            enumeration.rememberStreamingListing(relative)
            visitStreamedListing(enumeration, nativeNames) { accept -> replayBufferedNames(input, accept) }
        }
    }
    fun portableName(child: Path): ByteArray {
        val name = child.fileName.toString()
        if (path.resolve(name) != child) throw IOException("Directory entry cannot be represented as UTF-8")
        return name.encodeToByteArray()
    }
    fun visitPortableName(child: Path, accept: (ByteArray, Int, Int, () -> Path) -> Unit) {
        val name = portableName(child)
        accept(name, 0, name.size) { child }
    }

    fun visitPortableOverflow(input: InputStream, first: Path, children: Iterator<Path>) {
        if (enumeration == null) {
            visitListing(input, persisted = false)
            walkChild(first)
            for (child in children) {
                work.check()
                walkChild(child)
            }
            return
        }
        enumeration.rememberStreamingListing(relative)
        visitStreamedListing(enumeration, nativeNames = false) { accept ->
            replayBufferedNames(input, accept)
            visitPortableName(first, accept)
            for (child in children) visitPortableName(child, accept)
        }
    }
    fun resumeStreaming(state: EnumerationCheckpoint) {
        val portableEntries = state.listingPrefix(relative, native = false)?.entries ?: 0L
        val nativeEntries = state.listingPrefix(relative, native = true)?.entries ?: 0L
        val portableStalled = state.stalledListingPrefix(relative, native = false)
        val nativeStalled = state.stalledListingPrefix(relative, native = true)
        // Each reader verifies its own prefix before skipping entries.
        val preferNative = if (portableStalled == nativeStalled) nativeEntries >= portableEntries else portableStalled
        val tryNative = preferNative && work.canStartNativeListing()
        if (tryNative && native) {
            streamFind(state, path)
            return
        }
        val linuxDirectory = if (tryNative) linuxFindDirectory(path) else null
        if (linuxDirectory != null) {
            if (linuxDirectory.fingerprint != identity ||
                (mountScope != null && linuxDirectory.mountId.toString() != mountScope.substringAfterLast('/'))
            ) throw DirectoryEvidenceChanged(relative)
            try {
                withLinuxCatalogDirectory(path, linuxDirectory) { directory ->
                    streamFind(state, directory, linuxFind = true)
                }
            } catch (failure: LinuxCatalogFileChanged) {
                throw DirectoryEvidenceChanged(relative).apply { initCause(failure) }
            }
        } else {
            visitStreamedListing(state, nativeNames = false) { accept ->
                Files.newDirectoryStream(path).use { stream ->
                    for (child in stream) visitPortableName(child, accept)
                }
            }
        }
    }
    fun matchingCachedOffset(
        input: InputStream, prefixes: List<EnumerationCheckpoint.ListingPrefix>, onMatch: (Long) -> Unit,
    ): Long {
        val lastCandidate = prefixes.maxOf { it.entries }
        val digest = SHA256Digest()
        var entries = 0L
        var matchedOffset = 0L
        var supported = true
        visitListingRecords(input, work, offset = 0, stop = { !supported || entries == lastCandidate }) { record, start, end, next ->
            if (end - start <= 2 || record[start] != '.'.code.toByte() || record[start + 1] != '/'.code.toByte()) {
                supported = false
            } else {
                digest.update(record, start + 2, end - start - 2)
                digest.update(0.toByte())
                entries++
                if (prefixes.any { it.entries == entries }) {
                    val observed = ByteArray(digest.digestSize)
                    SHA256Digest(digest).doFinal(observed, 0)
                    if (prefixes.any { it.entries == entries && observed.contentEquals(it.digest) }) {
                        onMatch(next)
                        matchedOffset = next
                    }
                }
            }
        }
        return matchedOffset
    }
    val cached = enumeration?.listing(relative, identity)
    if (cached != null) {
        val state = requireNotNull(enumeration)
        val prefixes = if (resumed && checkpoint.offset == 0L && state.streamsNativeListing(relative)) {
            listOfNotNull(state.listingPrefix(relative, native = false), state.listingPrefix(relative, native = true))
                .filter { it.entries > 0 && it.digest.size == 32 }
        } else emptyList()
        if (prefixes.isEmpty()) {
            cached.use {
                checkDirectory()
                visitListing(it, persisted = true, offset = checkpoint.offset)
            }
        } else {
            val offset = cached.use {
                checkDirectory()
                try {
                    matchingCachedOffset(it, prefixes) { matched ->
                        checkDirectory()
                        state.advanceDirectory(relative, matched)
                    }
                } catch (invalid: InvalidDirectoryListing) {
                    throw DirectoryEvidenceChanged(relative, "Invalid cached directory listing").apply { initCause(invalid) }
                }
            }
            checkDirectory()
            val listing = state.listing(relative, identity)
                ?: throw DirectoryEvidenceChanged(relative, "Cached directory listing is unavailable")
            listing.use { visitListing(it, persisted = true, offset = offset) }
        }
    } else if (checkpoint.offset != 0L) {
        throw DirectoryEvidenceChanged(relative, "Cached listing needed by a traversal cursor is unavailable")
    } else if (pageBackend != null && enumeration != null && tryNativePages(enumeration, pageBackend)) {
        // All pages were consumed, including a positive end-of-directory read.
    } else if (enumeration?.streamsNativeListing(relative) == true) {
        resumeStreaming(enumeration)
    } else if (native && work.canStartNativeListing()) {
        var persisted = false
        readNativeListing(path, work, captureTimedOut = {
            enumeration?.rememberStreamingListing(relative)
            enumeration?.requestPriorityCapture(relative, identity, native = true)
        }, stream = {
            visitUncachedListing(it, nativeNames = true)
        }) { spool ->
            checkDirectory()
            if (spool.size <= MAX_DIRECTORY_LISTING_BYTES) {
                val listing = spool.rewind().readNBytes(spool.size.toInt())
                if (listing.size.toLong() != spool.size) throw IOException("Incomplete directory listing")
                if (listing.isNotEmpty() && listing.last() != 0.toByte()) throw IOException("Incomplete directory listing")
                persisted = enumeration?.recordListing(relative, identity, listing) == true
                if (!persisted) visitUncachedListing(listing.inputStream(), nativeNames = true)
            } else {
                val retained = enumeration?.recordCompletedSpool(relative, identity, spool.size, spool::retain) == true
                try {
                    persisted = retained ||
                        enumeration?.recordLargeListing(relative, identity, spool.size, spool.rewind(), work::check) == true
                } catch (failure: ObservationBudgetReached) {
                    enumeration?.rememberStreamingListing(relative)
                    throw failure
                }
                if (!persisted) visitUncachedListing(spool.rewind(), nativeNames = true)
            }
        }
        if (persisted) {
            val listing = enumeration?.listing(relative, identity)
                ?: throw IOException("Persisted directory listing is unavailable")
            listing.use {
                checkDirectory()
                visitListing(it, persisted = true)
            }
        }
    } else {
        var buffered: ByteArrayOutputStream? = ByteArrayOutputStream()
        var spool: ListingSpool? = null
        var persisted = false
        var capturing = true
        try {
            Files.newDirectoryStream(path).use { stream ->
                val children = stream.iterator()
                for (child in children) {
                    work.check()
                    val listing = buffered
                    if (listing != null || spool != null) {
                        val bytes = "./".encodeToByteArray() + portableName(child) + 0.toByte()
                        if (listing != null && listing.size() + bytes.size <= MAX_DIRECTORY_LISTING_BYTES) {
                            listing.write(bytes)
                            continue
                        }
                        if (listing != null) {
                            buffered = null
                            val prefix = listing.toByteArray()
                            val spill = ListingSpool(work)
                            spool = spill
                            if (!spill.append(prefix)) {
                                capturing = false
                                spill.close()
                                spool = null
                                visitPortableOverflow(prefix.inputStream(), child, children)
                                break
                            }
                        }
                        val spill = spool
                        if (spill != null) {
                            if (spill.append(bytes)) continue
                            // An oversized directory still supports streaming traversal.
                            capturing = false
                            visitPortableOverflow(spill.rewind(), child, children)
                            spill.close()
                            spool = null
                            break
                        }
                    }
                    walkChild(child)
                }
            }
            work.check()
            capturing = false
            checkDirectory()
            val spill = spool
            if (spill != null) {
                val retained = enumeration?.recordCompletedSpool(relative, identity, spill.size, spill::retain) == true
                persisted = retained ||
                    enumeration?.recordLargeListing(relative, identity, spill.size, spill.rewind(), work::check) == true
                checkDirectory()
                if (persisted) {
                    // Child captures can use this allowance once the listing has a durable owner.
                    spill.close()
                    spool = null
                    val listing = enumeration?.listing(relative, identity)
                        ?: throw DirectoryEvidenceChanged(relative, "Persisted directory listing is unavailable")
                    listing.use { visitListing(it, persisted = true) }
                } else visitUncachedListing(spill.rewind(), nativeNames = false)
            } else {
                buffered?.toByteArray()?.let { listing ->
                    persisted = enumeration?.recordListing(relative, identity, listing) == true
                    if (persisted) visitListing(listing.inputStream(), persisted = true)
                    else visitUncachedListing(listing.inputStream(), nativeNames = false)
                }
            }
        } catch (failure: DirectoryIteratorException) {
            throw failure.cause ?: failure
        } catch (failure: ObservationBudgetReached) {
            if (!persisted) enumeration?.rememberStreamingListing(relative)
            if (capturing) enumeration?.requestPriorityCapture(relative, identity, native = false)
            throw failure
        } finally {
            spool?.close()
        }
    }
    checkDirectory()
    visitor.postVisitDirectory(path, null)
    enumeration?.finishDirectory(relative)
}

private class ListingCaptureFull : IOException("Directory listing exceeds the spool budget")

private fun captureListingFirst(root: Path, scope: String?, state: EnumerationCheckpoint, work: ObservationWork) {
    work.check()
    if (!work.considerPriorityCapture()) return
    if (state.takeTraversalTurn()) return
    val request = state.pendingPriorityCapture() ?: return
    val path = publicationPath(root, request.path)
    fun matches(): Boolean = try {
        changeIndicators(path, directory = true).fingerprint == request.fingerprint &&
            path.toRealPath() == root.toRealPath().resolve(request.path) &&
            matchesScopedMount(path, scope)
    } catch (_: NoSuchFileException) {
        false
    } catch (_: UnsupportedObservationEntry) {
        false
    }
    if (!matches() || state.listing(request.path, request.fingerprint)?.use { true } == true) {
        state.finishPriorityCapture(request.path)
        return
    }
    fun retain(spool: ListingSpool) {
        work.check()
        if (!matches() || spool.size == 0L) return
        if (spool.size <= MAX_DIRECTORY_LISTING_BYTES) {
            val listing = spool.rewind().readNBytes(spool.size.toInt())
            if (listing.size.toLong() != spool.size || listing.last() != 0.toByte()) {
                throw DirectoryEvidenceChanged(request.path, "Incomplete priority directory listing")
            }
            state.recordListing(request.path, request.fingerprint, listing)
        } else {
            state.recordCompletedSpool(request.path, request.fingerprint, spool.size, spool::retain)
        }
    }
    work.check()
    state.recordPriorityCaptureStarted()
    try {
        // A portable request must capture with the same reader that produced
        // its saved prefix. Native enumeration can return a different order.
        val linuxDirectory = if (request.native) linuxFindDirectory(path) else null
        if (linuxDirectory != null) {
            if (linuxDirectory.fingerprint != request.fingerprint ||
                (scope != null && linuxDirectory.mountId.toString() != scope.substringAfterLast('/'))
            ) throw DirectoryEvidenceChanged(request.path)
            ListingSpool(work).use { spool ->
                val captured = withLinuxCatalogDirectory(path, linuxDirectory) { directory ->
                    spool.captureNative(directory, linuxFind = true)
                }
                if (captured) retain(spool)
            }
        } else if (request.native) {
            ListingSpool(work).use { spool ->
                if (spool.captureNative(path, linuxFind = false)) retain(spool)
            }
        } else {
            ListingSpool(work).use { spool ->
                Files.newDirectoryStream(path).use { children ->
                    for (child in children) {
                        work.check()
                        val name = child.fileName.toString()
                        if (path.resolve(name) != child) throw IOException("Directory entry cannot be represented as UTF-8")
                        if (!spool.append(("./$name").encodeToByteArray() + 0.toByte())) throw ListingCaptureFull()
                    }
                }
                retain(spool)
            }
        }
    } catch (failure: DirectoryIteratorException) {
        throw failure.cause ?: failure
    } catch (failure: LinuxCatalogFileChanged) {
        throw DirectoryEvidenceChanged(request.path).apply { initCause(failure) }
    } catch (_: ListingCaptureFull) {
        // The ordinary streaming path remains selected for this directory.
    } catch (failure: ObservationBudgetReached) {
        // Release this request after its attempt so other directories can advance.
        state.finishPriorityCapture(request.path, keepTraversalTurn = true)
        throw failure
    }
    state.finishPriorityCapture(request.path)
}

private class ListingSpool(private val work: ObservationWork) : AutoCloseable {
    private val path = Files.createTempFile(work.state, "directory-listing-", ".tmp")
    private val channel = try {
        FileChannel.open(path, READ, WRITE, NOFOLLOW_LINKS)
    } catch (error: IOException) {
        Files.deleteIfExists(path)
        throw error
    }
    private val output = Channels.newOutputStream(channel).buffered(64 * 1024)
    var size = 0L
        private set
    private var closed = false

    fun append(bytes: ByteArray, length: Int = bytes.size): Boolean {
        if (!work.reserveListingSpool(length)) return false
        size += length
        output.write(bytes, 0, length)
        return true
    }

    fun captureNative(directory: Path, linuxFind: Boolean): Boolean {
        check(size == 0L)
        work.check()
        val blocks = work.listingSpoolRemaining() / 512
        if (blocks == 0L) return false
        // POSIX sh applies the file limit to find itself. The shell is replaced
        // by find, so the owned process remains the only writer to the spool.
        val process = ProcessBuilder(
            "/bin/sh", "-c", "ulimit -f \"\$1\" && shift && exec \"\$@\"", "sietch-listing", blocks.toString(),
            *findListingCommand(linuxFind).toTypedArray(),
        ).directory(directory.toFile()).redirectOutput(path.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            if (!process.waitFor(work.nativeListingMillis(), TimeUnit.MILLISECONDS)) {
                throw ObservationBudgetReached("Priority directory capture timed out", timeLimited = true)
            }
            work.check()
            if (process.exitValue() != 0) return false
            val captured = channel.size()
            if (captured !in 0L..(blocks * 512) || !work.reserveListingSpool(captured.toInt())) return false
            size = captured
            return true
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    fun rewind(): InputStream {
        output.flush()
        channel.position(0)
        return Channels.newInputStream(channel)
    }

    fun retain(destination: Path) {
        output.flush()
        val end = ByteBuffer.allocate(1)
        if (size == 0L || channel.read(end, size - 1) != 1 || end.get(0) != 0.toByte()) {
            throw IOException("Incomplete directory listing spool")
        }
        channel.force(true)
        Files.move(path, destination, ATOMIC_MOVE, REPLACE_EXISTING)
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            output.close()
        } finally {
            work.releaseListingSpool(size)
            Files.deleteIfExists(path)
        }
    }
}

private fun decodeListedChild(parent: Path, record: ByteArray, start: Int, end: Int): Path = try {
    checkedListedChild(parent, record.decodeToString(start, end, throwOnInvalidSequence = true))
} catch (error: java.nio.charset.CharacterCodingException) {
    throw InvalidDirectoryListing("Invalid UTF-8 in directory listing", error)
} catch (error: java.nio.file.InvalidPathException) {
    throw InvalidDirectoryListing("Invalid path in directory listing", error)
}

private fun checkedListedChild(parent: Path, name: String): Path {
    val child = if (name.startsWith("./")) {
        val basename = name.substring(2)
        if (basename.isEmpty() || '/' in basename || basename == "." || basename == "..") {
            throw InvalidDirectoryListing("Directory entry escaped its parent")
        }
        parent.resolve(basename)
    } else {
        // Earlier captures stored absolute paths.
        Path.of(name)
    }
    if (child.parent != parent || child.fileName.toString() in setOf(".", "..")) {
        throw InvalidDirectoryListing("Directory entry escaped its parent")
    }
    return child
}

// The visitor consumes the byte range synchronously before the buffer is reused.
private fun visitListingRecords(input: InputStream, work: ObservationWork, offset: Long,
                                stop: () -> Boolean = { false }, visit: (ByteArray, Int, Int, Long) -> Unit) {
    if (offset < 0) throw InvalidDirectoryListing("Invalid directory listing cursor")
    if (offset > 0) {
        try {
            input.skipNBytes(offset - 1)
            if (input.read() != 0) throw InvalidDirectoryListing("Directory listing cursor is between entries")
        } catch (_: EOFException) {
            throw InvalidDirectoryListing("Directory listing cursor exceeds the cached listing")
        }
    }
    var position = offset
    val name = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        work.check()
        val count = input.read(buffer)
        if (count < 0) break
        var start = 0
        for (index in 0 until count) {
            if (buffer[index] != 0.toByte()) continue
            work.check()
            val nextOffset = position + index + 1
            if (name.size() == 0) {
                visit(buffer, start, index, nextOffset)
            } else {
                appendListingNameBytes(name, buffer, start, index - start)
                val record = name.toByteArray()
                visit(record, 0, record.size, nextOffset)
                name.reset()
            }
            if (stop()) return
            start = index + 1
        }
        appendListingNameBytes(name, buffer, start, count - start)
        position += count
    }
    if (name.size() != 0) throw InvalidDirectoryListing("Incomplete directory listing")
}

private fun appendListingNameBytes(name: ByteArrayOutputStream, buffer: ByteArray, offset: Int, length: Int) {
    if (name.size() + length > 1024 * 1024) throw InvalidDirectoryListing("Directory entry exceeds path budget")
    name.write(buffer, offset, length)
}

private fun readNativeListing(
    path: Path, work: ObservationWork, captureTimedOut: () -> Unit,
    stream: (InputStream) -> Unit, consume: (ListingSpool) -> Unit,
) {
    var capturing = true
    try {
        ListingSpool(work).use { spool ->
            val spooled = work.nativeListing {
                withNativeListing(path, work) { input ->
                    val buffer = ByteArray(64 * 1024)
                    var length = input.read(buffer)
                    while (length >= 0) {
                        work.check()
                        if (!spool.append(buffer, length)) {
                            capturing = false
                            val remainder = SequenceInputStream(buffer.inputStream(0, length), input)
                            SequenceInputStream(spool.rewind(), remainder).use(stream)
                            return@withNativeListing false
                        }
                        length = input.read(buffer)
                    }
                    true
                }
            }
            if (spooled) {
                work.check()
                capturing = false
                consume(spool)
            }
        }
    } catch (failure: ObservationBudgetReached) {
        if (capturing) captureTimedOut()
        throw failure
    }
}

private fun linuxFindDirectory(path: Path): LinuxScopedMetadata? =
    if (linuxDescriptorHashingAvailable() && Files.isExecutable(Path.of("/usr/bin/find"))) {
        linuxScopedMetadata(path, directory = true)
    } else null

private fun findListingCommand(linuxFind: Boolean): List<String> =
    listOf("/usr/bin/find") + (if (linuxFind) emptyList() else listOf("-x")) +
        listOf(".", "-mindepth", "1", "-maxdepth", "1", "-print0")

private fun <T> withNativeListing(path: Path, work: ObservationWork, linuxFind: Boolean = false, read: (InputStream) -> T): T {
    work.check()
    val process = ProcessBuilder(findListingCommand(linuxFind))
        .directory(path.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val timer = Timer(true)
    val timedOut = AtomicBoolean()
    try {
        timer.schedule(object : TimerTask() {
            override fun run() {
                timedOut.set(true)
                process.destroyForcibly()
            }
        }, work.nativeListingMillis())
        val result = try {
            process.inputStream.use(read)
        } catch (failure: IOException) {
            if (timedOut.get() && failure !is TraversalChanged) {
                throw ObservationBudgetReached("Native directory enumeration timed out", timeLimited = true)
                    .apply { addSuppressed(failure) }
            }
            throw failure
        }
        work.check()
        if (!process.waitFor(minOf(2_000, work.nativeListingMillis()), TimeUnit.MILLISECONDS) ||
            process.exitValue() != 0
        ) {
            if (timedOut.get()) throw ObservationBudgetReached("Native directory enumeration timed out", timeLimited = true)
            throw IOException("Native directory enumeration did not complete")
        }
        work.check()
        return result
    } finally {
        timer.cancel()
        if (process.isAlive) process.destroyForcibly()
    }
}

private fun hashObservedFile(
    file: Path,
    relativePath: String,
    expected: ChangeIndicators,
    work: ObservationWork,
    checkpoint: ObservationCheckpoint,
    hashCacheScope: String?,
): String {
    val (fingerprint, size) = expected
    val partialFingerprint = fingerprint + (hashCacheScope?.let { "/$it" } ?: "")
    val partial = checkpoint.partial(relativePath, partialFingerprint, size)
    val restored = partial?.let { runCatching { SHA256Digest(it.digestState) }.getOrNull() }
    val digest = restored ?: SHA256Digest()
    var offset = if (restored == null) 0L else requireNotNull(partial).offset
    var persisted = offset
    fun persistProgress(validateOpenedFile: () -> Unit) {
        if (offset <= persisted || offset >= size) return
        validateOpenedFile()
        if (changeIndicators(file) != expected) throw IOException("File changed during hashing")
        checkpoint.savePartial(relativePath, partialFingerprint, size, offset, digest)
        persisted = offset
    }
    fun readSource(input: FileChannel, validateOpenedFile: () -> Unit) {
        if (changeIndicators(file) != expected) throw IOException("File changed before hashing")
        input.position(offset)
        val buffer = ByteArray(64 * 1024)
        val bytes = ByteBuffer.wrap(buffer)
        while (offset < size) {
            try {
                work.check()
                if (work.hashAllowance(buffer.size) == 0) throw ObservationBudgetReached("Scan hash budget exhausted")
            } catch (error: IOException) {
                if (!Thread.currentThread().isInterrupted) persistProgress(validateOpenedFile)
                throw error
            }
            bytes.clear()
            bytes.limit(minOf(size - offset, work.hashAllowance(buffer.size).toLong()).toInt())
            val count = input.read(bytes)
            if (count <= 0) throw IOException("File could not be read to its expected size")
            work.hashed(count)
            digest.update(buffer, 0, count)
            offset += count
            if (offset - persisted >= 64L * 1024 * 1024) persistProgress(validateOpenedFile)
        }
        validateOpenedFile()
    }
    if (work.requireVerityFiles || hashCacheScope?.startsWith("linux-descriptor-v1/") == true) {
        val mountId = hashCacheScope?.substringAfterLast('/')?.toLongOrNull()
            ?: throw IOException("Linux file hash scope is unavailable")
        withLinuxCatalogFile(file, mountId, fingerprint, size, work.requireVerityFiles, ::readSource)
    } else {
        FileChannel.open(file, READ, NOFOLLOW_LINKS).use { readSource(it) {} }
    }
    if (changeIndicators(file) != expected) throw IOException("File changed during hashing")
    if (persisted > 0 && offset > persisted) {
        // Keep the final state until the observation reaches its own durable
        // checkpoint. Recovery can finalize the digest without rereading the tail.
        checkpoint.savePartial(relativePath, partialFingerprint, size, offset, digest)
    }
    val hash = ByteArray(digest.digestSize)
    digest.doFinal(hash, 0)
    return HexFormat.of().formatHex(hash)
}

private data class ChangeIndicators(val fingerprint: String, val size: Long, val device: Any?)

/** Reuse requires matching device, inode, ctime, mtime and size at the same relative name. */
private fun changeIndicators(path: Path, directory: Boolean = false): ChangeIndicators {
    val type = if (directory) "isDirectory" else "isRegularFile"
    val attrs = Files.readAttributes(path, "unix:dev,ino,ctime,lastModifiedTime,size,$type", NOFOLLOW_LINKS)
    if (attrs[type] != true) throw UnsupportedObservationEntry()
    val ctime = attrs["ctime"] as FileTime
    val mtime = attrs["lastModifiedTime"] as FileTime
    val device = attrs["dev"]
    return ChangeIndicators(listOf(device, attrs["ino"], ctime, mtime).joinToString(":"), attrs["size"] as Long, device)
}

internal fun replaceObservation(target: Path, contents: String) {
    replaceObservationFile(target) { stage -> Files.writeString(stage, contents) }
}

private fun replaceObservationFile(target: Path, beforePublish: () -> Unit = {}, write: (Path) -> Unit) {
    val stage = Files.createTempFile(target.parent, "observation-", ".tmp")
    try {
        write(stage)
        FileChannel.open(stage, WRITE).use { it.force(true) }
        beforePublish()
        Files.move(stage, target, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(stage)
    }
}
