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
import vision.salient.sietch.core.observeRootSummary
import java.nio.file.Files
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
private data class Enrollment(
    val format: Int,
    val originId: String,
    val rootId: String,
    val volumeUuid: String,
    val partitionUuid: String,
    val relativeRoot: String,
)

class ObserveCommand : CliktCommand(name = "observe", help = "Publish a local observation for an enrolled macOS root") {
    private val enrollmentFile by argument("enrollment-file")
    private val maxSeconds by option("--max-seconds", help = "Time budget for enumerating and hashing").long().default(120L)
    private val maxEntries by option("--max-entries", help = "Maximum filesystem entries examined").long().default(20_000L)
    private val maxHashBytes by option("--max-hash-bytes", help = "Maximum source bytes hashed").long().default(2_147_483_648L)

    override fun run() {
        try {
            runObservation()
        } catch (failure: ObservationDeferred) {
            throw CliktError("Catalog scan deferred. ${failure.message}. Progress saved.", statusCode = 75)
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
        UUID.fromString(enrollment.volumeUuid)
        UUID.fromString(enrollment.partitionUuid)
        val relative = Path.of(enrollment.relativeRoot)
        require(!relative.isAbsolute && relative.toString().isNotEmpty() && relative.none { it.toString() in listOf(".", "..") })
        val state = file.parent.toRealPath().resolve(enrollment.rootId)
        val mount = findEnrolledMount(enrollment)
        val initialRoot = resolveEnrolledRoot(mount, relative)
        require(!state.startsWith(initialRoot) && !Files.isSymbolicLink(state)) {
            "State must be outside the enrolled root"
        }
        val observation = observeRootSummary(
            enrollment.originId, enrollment.rootId, state,
            ObservationLimits(maxSeconds, maxEntries, maxHashBytes),
            { metrics ->
                echo("Scan directories=${metrics.directories} entries=${metrics.entries} " +
                    "bytesHashed=${metrics.bytesHashed} elapsedMs=${metrics.elapsedMillis}", err = true)
            },
        ) {
            require(matchesEnrollment(mount, enrollment)) { "Enrolled volume changed during scan" }
            val root = resolveEnrolledRoot(mount, relative)
            require(!state.toAbsolutePath().normalize().startsWith(root)) { "State must be outside the enrolled root" }
            root
        }
        echo("Committed revision ${observation.revision} with ${observation.fileCount} observed files")
    }
}

private fun matchesEnrollment(mount: Path, enrollment: Enrollment): Boolean {
    val info = volumeInfo(mount)
    return info["Mount Point"] == mount.toString() &&
        info["Volume UUID"].equals(enrollment.volumeUuid, ignoreCase = true) &&
        info["Disk / Partition UUID"].equals(enrollment.partitionUuid, ignoreCase = true)
}

private fun findEnrolledMount(enrollment: Enrollment): Path {
    val candidates = Files.list(Path.of("/Volumes")).use { mounts ->
        mounts.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }
            .filter { matchesEnrollment(it, enrollment) }
            .toList()
    }
    require(candidates.size == 1) { "Enrolled volume is unavailable or ambiguous" }
    return candidates.single()
}

private fun resolveEnrolledRoot(mount: Path, relative: Path): Path {
    val root = mount.resolve(relative)
    require(root == root.toRealPath() && Files.isDirectory(root, NOFOLLOW_LINKS) &&
        Files.getAttribute(root, "unix:dev", NOFOLLOW_LINKS) ==
        Files.getAttribute(mount, "unix:dev", NOFOLLOW_LINKS)) { "Enrolled root is unavailable or outside the volume" }
    return root
}

private fun volumeInfo(path: Path): Map<String, String> {
    val process = ProcessBuilder("/usr/sbin/diskutil", "info", path.toString())
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .apply { environment()["LC_ALL"] = "C" }
        .start()
    try {
        check(process.waitFor(5, TimeUnit.SECONDS)) { "Volume lookup timed out" }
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
