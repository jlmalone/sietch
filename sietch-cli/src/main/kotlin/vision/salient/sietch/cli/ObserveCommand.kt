package vision.salient.sietch.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.long
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import vision.salient.sietch.core.ObservationLimits
import vision.salient.sietch.core.ObservationDeferred
import vision.salient.sietch.core.matchesMountedApfsSnapshot
import vision.salient.sietch.core.mountedApfsSnapshotTransaction
import vision.salient.sietch.core.mountedLinuxBtrfsSnapshotIdentity
import vision.salient.sietch.core.BtrfsSeriesSnapshot
import vision.salient.sietch.core.mountedLinuxBtrfsSeriesSnapshot
import java.nio.channels.FileChannel
import vision.salient.sietch.core.observeRootSummary
import vision.salient.sietch.core.mountedLinuxZfsSnapshotIdentity
import vision.salient.sietch.core.mountedLinuxNilfsSnapshotIdentity
import vision.salient.sietch.core.findMountedApfsSnapshot
import java.nio.file.Files
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
private data class Enrollment(
    val format: Int,
    val originId: String,
    val rootId: String,
    val volumeUuid: String = "",
    val partitionUuid: String = "",
    val relativeRoot: String,
    val mountPath: String? = null,
    val mountRoot: String = "/",
    val snapshotUuid: String? = null,
    val apfsSnapshotSeries: Boolean = false,
    val btrfsSnapshotUuid: String? = null,
    val btrfsSnapshotSourceUuid: String? = null,
    val zfsSnapshot: String? = null,
    val zfsSnapshotGuid: String? = null,
    val zfsDatasetGuid: String? = null,
    val requireVerityFiles: Boolean = false,
    val nilfsCheckpoint: String? = null,
    val maxListingSpoolBytes: Long = ObservationLimits.DEFAULT_LISTING_SPOOL_BYTES,
    val resumeSealedFiles: Boolean = false,
)

class ObserveCommand : CliktCommand(name = "observe", help = "Publish a local observation for an enrolled root") {
    private val enrollmentFile by argument("enrollment-file")
    private val maxSeconds by option("--max-seconds", help = "Time budget for traversal, hashing and validation").long().default(120L)
    private val maxEntries by option("--max-entries", help = "Maximum filesystem entries examined").long().default(20_000L)
    private val maxHashBytes by option("--max-hash-bytes", help = "Maximum source bytes hashed").long().default(2_147_483_648L)

    override fun run() {
        try {
            runObservation()
        } catch (failure: ObservationDeferred) {
            val detail = failure.message?.trimEnd('.') ?: "Scan needs another cycle"
            throw CliktError(
                "Catalog scan deferred. $detail. The previous catalog, if any, is retained.",
                statusCode = if (failure.timeLimited && System.getenv("SIETCH_CLASSIFY_DEFERRALS") == "1") 79 else 75,
            )
        } catch (failure: FileSystemException) {
            if (failure !is AccessDeniedException &&
                failure.reason !in setOf("Permission denied", "Operation not permitted")
            ) throw failure
            throw CliktError("Catalog scan requires access to its enrollment, state and volume.",
                statusCode = 77)
        }
    }

    private fun runObservation() {
        val file = Path.of(enrollmentFile).toAbsolutePath()
        val enrollment = Json.decodeFromString<Enrollment>(Files.readString(file))
        require(enrollment.format == 1)
        UUID.fromString(enrollment.originId)
        UUID.fromString(enrollment.rootId)
        val os = System.getProperty("os.name")
        val linux = os == "Linux"
        require(!enrollment.requireVerityFiles || linux) { "Sealed file validation requires Linux" }
        enrollment.snapshotUuid?.let { uuid ->
            require(os.startsWith("Mac") && isCanonicalUuid(uuid)) {
                "An APFS snapshot enrollment requires its UUID on macOS"
            }
        }
        require(!enrollment.apfsSnapshotSeries || enrollment.snapshotUuid != null && isCanonicalUuid(enrollment.volumeUuid)) {
            "An APFS snapshot series requires the volume UUID and the selected snapshot UUID"
        }
        val zfsSource = enrollment.zfsSnapshot
        val zfsGuid = enrollment.zfsSnapshotGuid
        val zfsDatasetGuid = enrollment.zfsDatasetGuid
        require(zfsDatasetGuid == null || zfsSource != null && isZfsNumber(zfsDatasetGuid)) {
            "A ZFS snapshot series requires the decimal source dataset GUID"
        }
        val btrfsUuid = enrollment.btrfsSnapshotUuid?.let { uuid ->
            require(linux && zfsSource == null && enrollment.mountPath != null && isCanonicalUuid(uuid)) {
                "A Btrfs snapshot enrollment requires its UUID and mounted path on Linux"
            }
            UUID.fromString(uuid)
        }
        val btrfsSourceUuid = enrollment.btrfsSnapshotSourceUuid?.let { uuid ->
            require(linux && zfsSource == null && btrfsUuid == null && enrollment.mountPath != null && isCanonicalUuid(uuid)) {
                "A Btrfs snapshot series requires its source UUID and mounted path on Linux"
            }
            UUID.fromString(uuid)
        }
        val nilfsCheckpoint = enrollment.nilfsCheckpoint?.let { value ->
            val checkpoint = value.toULongOrNull()
            require(linux && checkpoint != null && checkpoint != 0uL && checkpoint.toString() == value &&
                enrollment.mountPath != null && enrollment.mountRoot == "/" && enrollment.relativeRoot == "." &&
                zfsSource == null && btrfsUuid == null && btrfsSourceUuid == null && !enrollment.requireVerityFiles
            ) { "A NILFS2 snapshot enrollment requires a decimal checkpoint number and the full mounted root" }
            checkpoint
        }
        val zfsMount = if (zfsSource == null) {
            require(zfsGuid == null) { "A ZFS snapshot GUID requires its snapshot name" }
            null
        } else {
            require(linux && enrollment.snapshotUuid == null && enrollment.relativeRoot == "." &&
                enrollment.mountRoot == "/" && enrollment.volumeUuid.isEmpty() && enrollment.partitionUuid.isEmpty() &&
                zfsSource.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:/%-]*@[A-Za-z0-9_.:%-]+")) &&
                zfsGuid?.toULongOrNull()?.takeIf { it != 0uL }?.toString() == zfsGuid && zfsGuid != null
            ) { "A Linux ZFS enrollment requires a snapshot name, GUID and the full mounted root" }
            val target = enrollment.mountPath?.let { Path.of(it) } ?: error("Missing ZFS snapshot mount path")
            require(target.isAbsolute && target == target.normalize() && target == target.toRealPath()) {
                "The ZFS snapshot mount path must be absolute and canonical"
            }
            target
        }
        if (linux && zfsMount == null) {
            require(enrollment.volumeUuid.matches(Regex("[0-9a-fA-F]{4}-[0-9a-fA-F]{4}|[0-9a-fA-F]{16}")) ||
                isCanonicalUuid(enrollment.volumeUuid)
            ) { "Invalid Linux filesystem identifier" }
            require(enrollment.partitionUuid.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{2}")) ||
                isCanonicalUuid(enrollment.partitionUuid)
            ) { "Invalid Linux partition identifier" }
        } else if (!linux) {
            UUID.fromString(enrollment.volumeUuid)
            UUID.fromString(enrollment.partitionUuid)
        }
        val relative = Path.of(enrollment.relativeRoot)
        val fullSnapshot = enrollment.relativeRoot == "." &&
            (btrfsUuid != null || btrfsSourceUuid != null || enrollment.snapshotUuid != null || nilfsCheckpoint != null)
        require(zfsMount != null || fullSnapshot || !relative.isAbsolute && relative.toString().isNotEmpty() &&
            relative.none { it.toString() in listOf(".", "..") })
        val enrolledRelative = if (fullSnapshot) Path.of("") else relative
        val state = file.parent.toRealPath().resolve(enrollment.rootId)
        val mounted = if (linux && zfsMount == null) linuxMount(enrollment) else null
        val mount = zfsMount ?: mounted?.target ?: findEnrolledMount(enrollment)
        val nilfsIdentity = nilfsCheckpoint?.let {
            requireNotNull(mountedLinuxNilfsSnapshotIdentity(mount, it)) { "Enrolled NILFS2 snapshot is unavailable" }
        }
        val zfsIdentity = if (zfsMount != null) {
            val source = requireNotNull(zfsSource)
            val identity = requireNotNull(mountedLinuxZfsSnapshotIdentity(mount, source)) { "Enrolled ZFS snapshot is unavailable" }
            require(readZfsSnapshotGuid(source) == zfsGuid && mountedLinuxZfsSnapshotIdentity(mount, source) == identity) {
                "Enrolled ZFS snapshot identity does not match"
            }
            identity
        } else null
        val zfsHead = zfsDatasetGuid?.let {
            val source = requireNotNull(zfsSource)
            require(readZfsProperty(source.substringBefore('@'), "guid") == it) {
                "The mounted ZFS snapshot is not from the enrolled dataset"
            }
            val transaction = readZfsProperty(source, "createtxg")?.toULongOrNull()?.takeIf { value -> value > 0uL }
                ?: error("ZFS snapshot creation transaction is unavailable")
            SnapshotSeriesHead(requireNotNull(zfsGuid), transaction)
        }
        val initialRoot = zfsMount ?: resolveEnrolledRoot(mount, enrolledRelative)
        val apfsHead = if (enrollment.apfsSnapshotSeries) {
            val uuid = requireNotNull(enrollment.snapshotUuid)
            val transaction = requireNotNull(mountedApfsSnapshotTransaction(mount, uuid)) {
                "APFS snapshot creation transaction is unavailable"
            }
            SnapshotSeriesHead(uuid.lowercase().replace("-", ""), transaction)
        } else null
        val btrfsIdentity = btrfsUuid?.let {
            requireNotNull(mountedLinuxBtrfsSnapshotIdentity(initialRoot, it)) {
                "Enrolled read-only Btrfs snapshot is unavailable or does not match its UUID"
            }
        }
        val seriesSnapshot = btrfsSourceUuid?.let {
            requireNotNull(mountedLinuxBtrfsSeriesSnapshot(initialRoot, it)) {
                "Mounted Btrfs snapshot does not belong to the enrolled source subvolume"
            }
        }
        require(!state.startsWith(initialRoot) && !Files.isSymbolicLink(state)) {
            "State must be outside the enrolled root"
        }
        bindSnapshotEnrollment(state, enrollment.snapshotUuid.takeUnless { enrollment.apfsSnapshotSeries })
        bindSnapshotEnrollment(state, enrollment.volumeUuid.takeIf { enrollment.apfsSnapshotSeries }, "apfs-series-enrollment")
        bindSnapshotEnrollment(state, btrfsUuid?.toString(), "btrfs-snapshot-enrollment")
        bindSnapshotEnrollment(state, btrfsSourceUuid?.toString(), "btrfs-series-enrollment")
        bindSnapshotEnrollment(state, zfsGuid.takeIf { zfsDatasetGuid == null }, "zfs-snapshot-enrollment")
        bindSnapshotEnrollment(state, zfsDatasetGuid, "zfs-series-enrollment")
        bindSnapshotEnrollment(state, nilfsCheckpoint?.let {
            "${enrollment.volumeUuid.lowercase()}/${enrollment.partitionUuid.lowercase()}/$it"
        }, "nilfs2-snapshot-enrollment")
        seriesSnapshot?.let { selectSnapshotSeriesHead(state, "btrfs-series", it.selection) }
        zfsHead?.let { selectSnapshotSeriesHead(state, "zfs-series", it) }
        apfsHead?.let { selectSnapshotSeriesHead(state, "apfs-series", it) }
        val observation = observeRootSummary(
            enrollment.originId, enrollment.rootId, state,
            ObservationLimits(maxSeconds, maxEntries, maxHashBytes, enrollment.requireVerityFiles,
                enrollment.maxListingSpoolBytes, enrollment.resumeSealedFiles),
            { metrics ->
                echo("Scan directories=${metrics.directories} entries=${metrics.entries} " +
                    "bytesHashed=${metrics.bytesHashed} elapsedMs=${metrics.elapsedMillis}", err = true)
            },
        ) {
            if (zfsIdentity != null) {
                if (zfsHead != null) {
                    val source = requireNotNull(zfsSource)
                    require(readZfsProperty(source.substringBefore('@'), "guid") == zfsDatasetGuid &&
                        readZfsSnapshotGuid(source) == zfsHead.id &&
                        readSnapshotSeriesHead(state, "zfs-series") == zfsHead
                    ) { "The selected ZFS snapshot changed during the scan" }
                }
                require(mountedLinuxZfsSnapshotIdentity(mount, requireNotNull(zfsSource)) == zfsIdentity) {
                    "Enrolled ZFS snapshot changed during scan"
                }
                return@observeRootSummary mount
            }
            require(if (mounted == null) matchesEnrollment(mount, enrollment) else linuxMount(enrollment) == mounted) {
                "Enrolled volume changed during scan"
            }
            val root = resolveEnrolledRoot(mount, enrolledRelative)
            if (nilfsCheckpoint != null) {
                require(mountedLinuxNilfsSnapshotIdentity(root, nilfsCheckpoint) == nilfsIdentity) {
                    "Enrolled NILFS2 snapshot changed during scan"
                }
            }
            if (apfsHead != null) {
                require(readSnapshotSeriesHead(state, "apfs-series") == apfsHead) {
                    "The selected APFS snapshot changed during the scan"
                }
            }
            if (btrfsUuid != null) {
                require(mountedLinuxBtrfsSnapshotIdentity(root, btrfsUuid) == btrfsIdentity) {
                    "Enrolled Btrfs snapshot changed during scan"
                }
            }
            if (btrfsSourceUuid != null) {
                require(mountedLinuxBtrfsSeriesSnapshot(root, btrfsSourceUuid) == seriesSnapshot &&
                    readSnapshotSeriesHead(state, "btrfs-series") == requireNotNull(seriesSnapshot).selection
                ) { "The selected Btrfs snapshot changed during the scan" }
            }
            require(!state.toAbsolutePath().normalize().startsWith(root)) { "State must be outside the enrolled root" }
            root
        }
        echo("Committed revision ${observation.revision} with ${observation.fileCount} observed files")
    }
}

private data class LinuxMount(val id: Long, val target: Path, val deviceNumber: String)

private data class SnapshotSeriesHead(val id: String, val transaction: ULong)
private val BtrfsSeriesSnapshot.selection get() = SnapshotSeriesHead(uuid, creationTransaction)

private fun readSnapshotSeriesHead(state: Path, series: String): SnapshotSeriesHead? {
    val head = state.resolve("$series-head")
    if (Files.notExists(head, NOFOLLOW_LINKS)) return null
    val value = Files.newInputStream(head, NOFOLLOW_LINKS).use { it.readNBytes(64).decodeToString() }
    val fields = value.split(' ')
    require(fields.size == 2 && (fields[0].matches(Regex("[a-f0-9]{32}")) || isZfsNumber(fields[0]))) {
        "Invalid snapshot series head"
    }
    return SnapshotSeriesHead(fields[0], fields[1].toULong())
}

private fun selectSnapshotSeriesHead(state: Path, series: String, selected: SnapshotSeriesHead) {
    FileChannel.open(state.resolve("$series.lock"), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
        val lock = channel.tryLock() ?: error("A snapshot selection is in progress")
        lock.use {
            val current = readSnapshotSeriesHead(state, series)
            if (current == selected) return
            require(current == null || selected.transaction > current.transaction) {
                "Select a newer snapshot from the enrolled source"
            }
            val temporary = Files.createTempFile(state, "$series-", ".tmp")
            try {
                Files.writeString(temporary, "${selected.id} ${selected.transaction}")
                FileChannel.open(temporary, WRITE).use { it.force(true) }
                Files.move(temporary, state.resolve("$series-head"), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }
}

private fun isCanonicalUuid(value: String): Boolean =
    runCatching { UUID.fromString(value).toString().equals(value, ignoreCase = true) }.getOrDefault(false)

private fun bindSnapshotEnrollment(state: Path, snapshotId: String?, filename: String = "apfs-snapshot-enrollment") {
    val binding = state.resolve(filename)
    if (Files.notExists(binding, NOFOLLOW_LINKS)) {
        if (snapshotId == null) return
        if (!Files.notExists(state, NOFOLLOW_LINKS)) {
            require(Files.isDirectory(state, NOFOLLOW_LINKS) && Files.list(state).use { !it.findAny().isPresent }) {
                "Use a new root ID when enrolling a snapshot"
            }
        }
        Files.createDirectories(state)
        try {
            Files.writeString(binding, snapshotId.lowercase(), CREATE_NEW, WRITE)
        } catch (_: FileAlreadyExistsException) {
            // A concurrent scan reached the same enrollment. Verify its binding below.
        }
    }
    require(snapshotId != null && Files.isRegularFile(binding, NOFOLLOW_LINKS) &&
        Files.size(binding) == snapshotId.length.toLong() &&
        Files.newInputStream(binding, NOFOLLOW_LINKS).use { it.readNBytes(37).decodeToString() }
            .equals(snapshotId, ignoreCase = true)
    ) { "The saved catalog root belongs to a different enrollment" }
}

private fun isZfsNumber(value: String): Boolean =
    value.toULongOrNull()?.takeIf { it > 0uL }?.toString() == value

private fun readZfsSnapshotGuid(source: String): String? = readZfsProperty(source, "guid")

private fun readZfsProperty(source: String, property: String): String? {
    val executable = listOf("/usr/sbin/zfs", "/sbin/zfs").map { Path.of(it) }.firstOrNull(Files::isExecutable)
        ?: error("The OpenZFS CLI is required for snapshot enrollment")
    val process = ProcessBuilder(executable.toString(), "get", "-Hp", "-o", "value", property, source)
        .redirectError(ProcessBuilder.Redirect.DISCARD).start()
    return try {
        if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0) null
        else process.inputStream.use { it.readNBytes(24).decodeToString().trim().takeIf { value -> value.length <= 20 } }
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

private fun linuxMount(enrollment: Enrollment): LinuxMount {
    val device = linuxDiskAlias(Path.of("/dev/disk/by-uuid"), enrollment.volumeUuid)
    val partition = linuxDiskAlias(Path.of("/dev/disk/by-partuuid"), enrollment.partitionUuid)
    require(device == partition) { "Enrolled filesystem and partition identify different devices" }
    val expectedRoot = Path.of(enrollment.mountRoot)
    val expectedTarget = enrollment.mountPath?.let { Path.of(it) }
    require(expectedRoot.isAbsolute && expectedRoot == expectedRoot.normalize() &&
        (expectedTarget == null || expectedTarget.isAbsolute && expectedTarget == expectedTarget.normalize())
    ) { "Linux mount paths must be absolute and normalized" }
    val mountTable = Files.newInputStream(Path.of("/proc/self/mountinfo")).use { input ->
        val limit = 512 * 1024
        val bytes = input.readNBytes(limit + 1)
        require(bytes.size <= limit) { "Mount table exceeds the supported lookup budget" }
        bytes.decodeToString(throwOnInvalidSequence = true)
    }
    val targets = mutableListOf<Path>()
    val candidates = mountTable.lineSequence().filter { it.isNotEmpty() }.mapNotNull { line ->
        val separator = line.indexOf(" - ")
        require(separator >= 0) { "Invalid Linux mount table record" }
        val fields = line.substring(0, separator).split(' ')
        val filesystem = line.substring(separator + 3).split(' ')
        require(fields.size >= 6 && filesystem.size >= 3) { "Invalid Linux mount table record" }
        val target = Path.of(decodeMountField(fields[4]))
        targets.add(target)
        if (expectedTarget != null && target != expectedTarget) return@mapNotNull null
        val source = Path.of(decodeMountField(filesystem[1]))
        if (!source.startsWith("/dev") || Path.of(decodeMountField(fields[3])) != expectedRoot) return@mapNotNull null
        val resolvedSource = try {
            source.toRealPath()
        } catch (_: java.nio.file.NoSuchFileException) {
            return@mapNotNull null
        }
        if (device != resolvedSource) return@mapNotNull null
        LinuxMount(fields[0].toLong(), target, fields[2])
    }.toList()
    require(candidates.size == 1) { "Enrolled Linux mount is unavailable or ambiguous" }
    val candidate = candidates.single()
    val coveringMounts = targets.filter { candidate.target.startsWith(it) }
    val deviceId = (Files.getAttribute(candidate.target, "unix:dev", NOFOLLOW_LINKS) as Number).toLong()
    val major = ((deviceId ushr 8) and 0xfff) or ((deviceId ushr 32) and 0xfffff000L)
    val minor = (deviceId and 0xff) or ((deviceId ushr 12) and 0xffffff00L)
    require(candidate.deviceNumber == "$major:$minor" && coveringMounts.size == coveringMounts.distinct().size) {
        "Enrolled Linux mount is hidden or has changed"
    }
    return candidate
}

private fun linuxDiskAlias(directory: Path, identifier: String): Path {
    val matches = Files.list(directory).use { entries ->
        entries.filter { it.fileName.toString().equals(identifier, ignoreCase = true) }.limit(2).toList()
    }
    require(matches.size == 1 && Files.isSymbolicLink(matches.single())) { "Enrolled disk alias is unavailable or ambiguous" }
    return matches.single().toRealPath()
}

private val mountEscape = Regex("""\\(040|011|012|134)""")

private fun decodeMountField(value: String): String =
    mountEscape.replace(value) { it.groupValues[1].toInt(8).toChar().toString() }

private fun matchesEnrollment(
    mount: Path,
    enrollment: Enrollment,
    deadline: Long = volumeLookupDeadline(),
): Boolean {
    val info = volumeInfo(mount, deadline)
    return info["Mount Point"] == mount.toString() &&
        info["Volume UUID"].equals(enrollment.volumeUuid, ignoreCase = true) &&
        info["Disk / Partition UUID"].equals(enrollment.partitionUuid, ignoreCase = true) &&
        (enrollment.snapshotUuid == null || info["Volume Read-Only"] == "Yes" &&
            (info["APFS Snapshot UUID"]?.equals(enrollment.snapshotUuid, ignoreCase = true)
                ?: matchesMountedApfsSnapshot(mount, enrollment.snapshotUuid)))
}

private fun findEnrolledMount(enrollment: Enrollment): Path {
    enrollment.mountPath?.let { value ->
        val path = Path.of(value)
        require(path.isAbsolute && path == path.toRealPath() && Files.isDirectory(path, NOFOLLOW_LINKS) &&
            matchesEnrollment(path, enrollment)
        ) { "Enrolled mount path is unavailable or does not match the volume" }
        return path
    }
    enrollment.snapshotUuid?.let { uuid ->
        val path = findMountedApfsSnapshot(UUID.fromString(uuid))
        require(path != null && matchesEnrollment(path, enrollment)) {
            "Enrolled APFS snapshot mount is unavailable, ambiguous, or has a different volume identity"
        }
        return path
    }
    val deadline = volumeLookupDeadline()
    var candidate: Path? = null
    Files.newDirectoryStream(Path.of("/Volumes")).use { mounts ->
        for (mount in mounts) {
            remainingVolumeLookupNanos(deadline)
            if (Files.isDirectory(mount, NOFOLLOW_LINKS) && matchesEnrollment(mount, enrollment, deadline)) {
                require(candidate == null) { "Enrolled volume is ambiguous" }
                candidate = mount
            }
        }
    }
    remainingVolumeLookupNanos(deadline)
    return requireNotNull(candidate) { "Enrolled volume is unavailable" }
}

private fun resolveEnrolledRoot(mount: Path, relative: Path): Path {
    val root = mount.resolve(relative)
    require(root == root.toRealPath() && Files.isDirectory(root, NOFOLLOW_LINKS) &&
        Files.getAttribute(root, "unix:dev", NOFOLLOW_LINKS) ==
        Files.getAttribute(mount, "unix:dev", NOFOLLOW_LINKS)) { "Enrolled root is unavailable or outside the volume" }
    return root
}

private fun volumeLookupDeadline(): Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)

private fun remainingVolumeLookupNanos(deadline: Long): Long {
    val remaining = deadline - System.nanoTime()
    check(remaining > 0) { "Volume lookup timed out" }
    return remaining
}

private fun volumeInfo(path: Path, deadline: Long): Map<String, String> {
    remainingVolumeLookupNanos(deadline)
    val process = ProcessBuilder("/usr/sbin/diskutil", "info", path.toString())
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .apply { environment()["LC_ALL"] = "C" }
        .start()
    try {
        check(process.waitFor(remainingVolumeLookupNanos(deadline), TimeUnit.NANOSECONDS)) {
            "Volume lookup timed out"
        }
        remainingVolumeLookupNanos(deadline)
        if (process.exitValue() != 0) return emptyMap()
        return process.inputStream.bufferedReader().useLines { lines ->
            lines.mapNotNull { line ->
                val colon = line.indexOf(':')
                if (colon < 1) null else line.substring(0, colon).trim() to line.substring(colon + 1).trim()
            }.toMap()
        }
    } finally {
        if (process.isAlive) process.destroyForcibly()
        process.inputStream.close()
    }
}
