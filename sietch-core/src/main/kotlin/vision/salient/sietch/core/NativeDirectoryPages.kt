package vision.salient.sietch.core

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.charset.CharacterCodingException
import java.nio.file.attribute.FileTime
import java.time.DateTimeException
import java.time.Instant
import java.security.MessageDigest
import java.util.HexFormat

internal data class NativeDirectoryCursor(val start: Long, val next: Long, val digest: String)

internal class NativeCursorUnavailable(message: String) : IOException(message)

internal enum class DirectoryPageBackend(val library: String, val readSymbol: String, val openFlags: Int) {
    // O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW for each supported ABI.
    DARWIN_APFS("System", "__getdirentries64", 0x01100100),
    DARWIN_NTFS_READ_ONLY("System", "__getdirentries64", 0x01100100),
    DARWIN_FAT_READ_ONLY("System", "__getdirentries64", 0x01100100),
    DARWIN_HFS_READ_ONLY("System", "__getdirentries64", 0x01100100),
    LINUX_EXT4_X64("c", "getdents64", 0x000B0000),
    LINUX_EXT4_ARM64("c", "getdents64", 0x0008C000),
    LINUX_BTRFS_X64("c", "getdents64", 0x000B0000),
    LINUX_BTRFS_ARM64("c", "getdents64", 0x0008C000),
    LINUX_XFS_X64("c", "getdents64", 0x000B0000),
    LINUX_XFS_ARM64("c", "getdents64", 0x0008C000),
    LINUX_ZFS_X64("c", "getdents64", 0x000B0000),
    LINUX_ZFS_ARM64("c", "getdents64", 0x0008C000),
    LINUX_FAT_X64("c", "getdents64", 0x000B0000),
    LINUX_FAT_ARM64("c", "getdents64", 0x0008C000),
    LINUX_NTFS3_X64("c", "getdents64", 0x000B0000),
    LINUX_NTFS3_ARM64("c", "getdents64", 0x0008C000),
    LINUX_EXFAT_X64("c", "getdents64", 0x000B0000),
    LINUX_EXFAT_ARM64("c", "getdents64", 0x0008C000),
    LINUX_EXT2_X64("c", "getdents64", 0x000B0000),
    LINUX_EXT2_ARM64("c", "getdents64", 0x0008C000),
    LINUX_TMPFS_X64("c", "getdents64", 0x000B0000),
    LINUX_TMPFS_ARM64("c", "getdents64", 0x0008C000),
    LINUX_HFS_X64("c", "getdents64", 0x000B0000),
    LINUX_HFS_ARM64("c", "getdents64", 0x0008C000),
    LINUX_HFSPLUS_X64("c", "getdents64", 0x000B0000),
    LINUX_HFSPLUS_ARM64("c", "getdents64", 0x0008C000),
    LINUX_ISO9660_X64("c", "getdents64", 0x000B0000),
    LINUX_ISO9660_ARM64("c", "getdents64", 0x0008C000),
    LINUX_EROFS_X64("c", "getdents64", 0x000B0000),
    LINUX_EROFS_ARM64("c", "getdents64", 0x0008C000),
    LINUX_SQUASHFS_X64("c", "getdents64", 0x000B0000),
    LINUX_SQUASHFS_ARM64("c", "getdents64", 0x0008C000),
    LINUX_CRAMFS_X64("c", "getdents64", 0x000B0000),
    LINUX_CRAMFS_ARM64("c", "getdents64", 0x0008C000),
    LINUX_QNX4_X64("c", "getdents64", 0x000B0000),
    LINUX_QNX4_ARM64("c", "getdents64", 0x0008C000),
    LINUX_NILFS2_X64("c", "getdents64", 0x000B0000),
    LINUX_NILFS2_ARM64("c", "getdents64", 0x0008C000),
    LINUX_F2FS_X64("c", "getdents64", 0x000B0000),
    LINUX_F2FS_ARM64("c", "getdents64", 0x0008C000);

    val isBtrfs: Boolean get() = this == LINUX_BTRFS_X64 || this == LINUX_BTRFS_ARM64
    val readOnlyDarwinFilesystem: String?
        get() = when (this) {
            DARWIN_NTFS_READ_ONLY -> "ntfs"
            DARWIN_FAT_READ_ONLY -> "msdos"
            DARWIN_HFS_READ_ONLY -> "hfs"
            else -> null
        }
    val isDarwin: Boolean get() = this == DARWIN_APFS || readOnlyDarwinFilesystem != null
    val isZfs: Boolean get() = this == LINUX_ZFS_X64 || this == LINUX_ZFS_ARM64
    val isNtfs3: Boolean get() = this == LINUX_NTFS3_X64 || this == LINUX_NTFS3_ARM64
    val isSquashfs: Boolean get() = this == LINUX_SQUASHFS_X64 || this == LINUX_SQUASHFS_ARM64
    val isErofs: Boolean get() = this == LINUX_EROFS_X64 || this == LINUX_EROFS_ARM64
    val requiresExactDirectorySizeAtEnd: Boolean
        get() = isSquashfs || this == LINUX_HFS_X64 || this == LINUX_HFS_ARM64 ||
            this == LINUX_HFSPLUS_X64 || this == LINUX_HFSPLUS_ARM64 ||
            this == LINUX_CRAMFS_X64 || this == LINUX_CRAMFS_ARM64 ||
            this == LINUX_QNX4_X64 || this == LINUX_QNX4_ARM64
    val isNilfs2: Boolean get() = this == LINUX_NILFS2_X64 || this == LINUX_NILFS2_ARM64
    val requiresPageBoundaryProbe: Boolean get() = isNilfs2 || this == LINUX_EXT2_X64 || this == LINUX_EXT2_ARM64
    val requiresDirectorySizeAtEnd: Boolean
        get() = requiresExactDirectorySizeAtEnd || isErofs || this == LINUX_ISO9660_X64 || this == LINUX_ISO9660_ARM64
    val hasDarwinDirectoryHint: Boolean get() = this == DARWIN_NTFS_READ_ONLY || this == DARWIN_HFS_READ_ONLY
    val usesTerminalCursor: Boolean get() = isZfs || hasDarwinDirectoryHint

    companion object {
        fun forFilesystem(os: String, filesystem: String, architecture: String): DirectoryPageBackend? =
            when {
                os.startsWith("Mac") && filesystem == "apfs" -> DARWIN_APFS
                os.startsWith("Mac") && filesystem == "ntfs" -> DARWIN_NTFS_READ_ONLY
                os.startsWith("Mac") && filesystem == "msdos" -> DARWIN_FAT_READ_ONLY
                os.startsWith("Mac") && filesystem == "hfs" -> DARWIN_HFS_READ_ONLY
                os == "Linux" && filesystem == "ext2" && architecture in setOf("amd64", "x86_64") -> LINUX_EXT2_X64
                os == "Linux" && filesystem == "ext2" && architecture in setOf("aarch64", "arm64") -> LINUX_EXT2_ARM64
                os == "Linux" && filesystem == "tmpfs" && architecture in setOf("amd64", "x86_64") -> LINUX_TMPFS_X64
                os == "Linux" && filesystem == "tmpfs" && architecture in setOf("aarch64", "arm64") -> LINUX_TMPFS_ARM64
                os == "Linux" && filesystem == "hfs" && architecture in setOf("amd64", "x86_64") -> LINUX_HFS_X64
                os == "Linux" && filesystem == "hfs" && architecture in setOf("aarch64", "arm64") -> LINUX_HFS_ARM64
                os == "Linux" && filesystem == "hfsplus" && architecture in setOf("amd64", "x86_64") -> LINUX_HFSPLUS_X64
                os == "Linux" && filesystem == "hfsplus" && architecture in setOf("aarch64", "arm64") -> LINUX_HFSPLUS_ARM64
                os == "Linux" && filesystem == "iso9660" && architecture in setOf("amd64", "x86_64") -> LINUX_ISO9660_X64
                os == "Linux" && filesystem == "iso9660" && architecture in setOf("aarch64", "arm64") -> LINUX_ISO9660_ARM64
                os == "Linux" && filesystem == "erofs" && architecture in setOf("amd64", "x86_64") -> LINUX_EROFS_X64
                os == "Linux" && filesystem == "erofs" && architecture in setOf("aarch64", "arm64") -> LINUX_EROFS_ARM64
                os == "Linux" && filesystem == "squashfs" && architecture in setOf("amd64", "x86_64") -> LINUX_SQUASHFS_X64
                os == "Linux" && filesystem == "squashfs" && architecture in setOf("aarch64", "arm64") -> LINUX_SQUASHFS_ARM64
                os == "Linux" && filesystem == "cramfs" && architecture in setOf("amd64", "x86_64") -> LINUX_CRAMFS_X64
                os == "Linux" && filesystem == "cramfs" && architecture in setOf("aarch64", "arm64") -> LINUX_CRAMFS_ARM64
                os == "Linux" && filesystem == "qnx4" && architecture in setOf("amd64", "x86_64") -> LINUX_QNX4_X64
                os == "Linux" && filesystem == "qnx4" && architecture in setOf("aarch64", "arm64") -> LINUX_QNX4_ARM64
                os == "Linux" && filesystem == "nilfs2" && architecture in setOf("amd64", "x86_64") -> LINUX_NILFS2_X64
                os == "Linux" && filesystem == "nilfs2" && architecture in setOf("aarch64", "arm64") -> LINUX_NILFS2_ARM64
                os == "Linux" && filesystem == "ext4" && architecture in setOf("amd64", "x86_64") -> LINUX_EXT4_X64
                os == "Linux" && filesystem == "ext4" && architecture in setOf("aarch64", "arm64") -> LINUX_EXT4_ARM64
                os == "Linux" && filesystem == "f2fs" && architecture in setOf("amd64", "x86_64") -> LINUX_F2FS_X64
                os == "Linux" && filesystem == "f2fs" && architecture in setOf("aarch64", "arm64") -> LINUX_F2FS_ARM64
                os == "Linux" && filesystem == "btrfs" && architecture in setOf("amd64", "x86_64") -> LINUX_BTRFS_X64
                os == "Linux" && filesystem == "btrfs" && architecture in setOf("aarch64", "arm64") -> LINUX_BTRFS_ARM64
                os == "Linux" && filesystem == "xfs" && architecture in setOf("amd64", "x86_64") -> LINUX_XFS_X64
                os == "Linux" && filesystem == "xfs" && architecture in setOf("aarch64", "arm64") -> LINUX_XFS_ARM64
                os == "Linux" && filesystem == "zfs" && architecture in setOf("amd64", "x86_64") -> LINUX_ZFS_X64
                os == "Linux" && filesystem == "zfs" && architecture in setOf("aarch64", "arm64") -> LINUX_ZFS_ARM64
                os == "Linux" && filesystem in setOf("vfat", "msdos") && architecture in setOf("amd64", "x86_64") -> LINUX_FAT_X64
                os == "Linux" && filesystem in setOf("vfat", "msdos") && architecture in setOf("aarch64", "arm64") -> LINUX_FAT_ARM64
                os == "Linux" && filesystem == "ntfs3" && architecture in setOf("amd64", "x86_64") -> LINUX_NTFS3_X64
                os == "Linux" && filesystem == "ntfs3" && architecture in setOf("aarch64", "arm64") -> LINUX_NTFS3_ARM64
                os == "Linux" && filesystem == "exfat" && architecture in setOf("amd64", "x86_64") -> LINUX_EXFAT_X64
                os == "Linux" && filesystem == "exfat" && architecture in setOf("aarch64", "arm64") -> LINUX_EXFAT_ARM64
                else -> null
            }
    }
}

internal fun uniqueLinuxMountId(path: Path): Long? = linuxStatxMountId(path, 0x4000)

internal fun linuxMountInfoId(path: Path): Long? = linuxStatxMountId(path, 0x1000)

private val linuxStatx by lazy {
    try {
        NativeLibrary.getInstance("c").getFunction("statx")
    } catch (_: UnsatisfiedLinkError) {
        null
    }
}

private val linuxStatxBuffer = ThreadLocal<Memory>()

internal fun <T> withLinuxStatxBatch(read: () -> T): T {
    if (System.getProperty("os.name") != "Linux" || linuxStatxBuffer.get() != null) return read()
    return Memory(256).use { buffer ->
        linuxStatxBuffer.set(buffer)
        try {
            read()
        } finally {
            linuxStatxBuffer.remove()
        }
    }
}

private inline fun <T> readLinuxStatxBuffer(read: (Memory) -> T): T {
    val existing = linuxStatxBuffer.get()
    if (existing != null) {
        existing.clear()
        return read(existing)
    }
    return Memory(256).use { buffer ->
        buffer.clear()
        read(buffer)
    }
}

private fun linuxStatxMountId(path: Path, requestedId: Int): Long? {
    val statx = linuxStatx ?: return null
    return readLinuxStatxBuffer { stat ->
        // AT_FDCWD, AT_SYMLINK_NOFOLLOW, STATX_MNT_ID or STATX_MNT_ID_UNIQUE.
        if (statx.invokeInt(arrayOf(-100, path.toString(), 0x100, requestedId, stat)) != 0 ||
            stat.getInt(0) and requestedId == 0
        ) null else stat.getLong(0x90).takeIf { it > 0 }
    }
}

internal data class LinuxScopedMetadata(
    val mountId: Long, val device: Long, val size: Long, val fingerprint: String, val verity: Boolean,
)

internal fun linuxScopedMetadata(
    path: Path, directory: Boolean = false, reportPathErrors: Boolean = false,
): LinuxScopedMetadata? =
    linuxScopedMetadata(-100, path.toString(), 0x100, directory, reportPathErrors)

private fun linuxScopedMetadata(
    descriptor: Int, path: String, flags: Int, directory: Boolean, reportPathErrors: Boolean = false,
): LinuxScopedMetadata? {
    val statx = linuxStatx ?: return null
    // STATX_TYPE | STATX_MTIME | STATX_CTIME | STATX_INO | STATX_SIZE | STATX_MNT_ID_UNIQUE.
    val requested = 0x43c1
    val expectedType = if (directory) 0x4000 else 0x8000
    return readLinuxStatxBuffer { stat ->
        if (statx.invokeInt(arrayOf(descriptor, path, flags, requested, stat)) != 0) {
            if (reportPathErrors) {
                when (Native.getLastError()) {
                    1, 13 -> throw AccessDeniedException(path)
                    2 -> throw NoSuchFileException(path)
                }
            }
            return null
        }
        if (stat.getInt(0) and requested != requested || stat.getShort(0x1c).toInt() and 0xf000 != expectedType
        ) return null
        val major = stat.getInt(0x88).toLong() and 0xffffffffL
        val minor = stat.getInt(0x8c).toLong() and 0xffffffffL
        // Linux encodes the split major/minor values into dev_t for unix:dev.
        val device = ((major and 0xfffff000L) shl 32) or ((major and 0xfffL) shl 8) or
            ((minor and 0xffffff00L) shl 12) or (minor and 0xffL)
        fun time(offset: Long): FileTime? {
            val nanos = stat.getInt(offset + 8)
            if (nanos !in 0..999_999_999) return null
            return try {
                FileTime.from(Instant.ofEpochSecond(stat.getLong(offset), nanos.toLong()))
            } catch (_: DateTimeException) {
                null
            }
        }
        val ctime = time(0x60) ?: return null
        val mtime = time(0x70) ?: return null
        val mountId = stat.getLong(0x90)
        val size = stat.getLong(0x28)
        if (mountId <= 0 || size < 0) return null
        val verityFlag = 0x00100000L // STATX_ATTR_VERITY
        val verity = stat.getLong(0x38) and stat.getLong(0x08) and verityFlag != 0L
        LinuxScopedMetadata(mountId, device, size, "$device:${stat.getLong(0x20)}:$ctime:$mtime", verity)
    }
}

private fun linuxCatalogNoFollowFlag(): Int? = when (System.getProperty("os.arch")) {
    "amd64", "x86_64" -> 0x20000
    "aarch64", "arm64" -> 0x8000
    else -> null
}

internal fun linuxDescriptorHashingAvailable(): Boolean =
    System.getProperty("os.name") == "Linux" && linuxCatalogNoFollowFlag() != null

internal class LinuxCatalogFileChanged : IOException("Opened file no longer matches the enrolled source")

internal fun <T> withLinuxCatalogFile(
    path: Path, mountId: Long, fingerprint: String, size: Long, requireVerity: Boolean,
    read: (FileChannel, () -> Unit) -> T,
): T = withLinuxCatalogDescriptor(path) { descriptor ->
    fun validate() {
        val attributes = linuxScopedMetadata(descriptor, "", 0x1000, directory = false)
        if (attributes == null || (requireVerity && !attributes.verity) || attributes.mountId != mountId ||
            attributes.fingerprint != fingerprint || attributes.size != size
        ) throw LinuxCatalogFileChanged()
    }
    validate()
    FileChannel.open(Path.of("/proc/self/fd/$descriptor"), READ).use { read(it, ::validate) }
}

internal fun <T> withLinuxCatalogDirectory(path: Path, expected: LinuxScopedMetadata, read: (Path) -> T): T =
    withValidatedLinuxCatalogDirectory(path, expected) { descriptor ->
        read(Path.of("/proc", ProcessHandle.current().pid().toString(), "fd", descriptor.toString()))
    }

internal fun linuxCatalogChildAbsent(parent: Path, expected: LinuxScopedMetadata, name: Path): Boolean {
    require(!name.isAbsolute && name.nameCount == 1 && name.toString() !in setOf("", ".", ".."))
    return withValidatedLinuxCatalogDirectory(parent, expected) { descriptor ->
        try {
            // Only ENOENT proves absence. Other results can describe a present special entry.
            linuxScopedMetadata(descriptor, name.toString(), 0x100, directory = false, reportPathErrors = true)
            false
        } catch (_: NoSuchFileException) {
            true
        }
    }
}

private fun <T> withValidatedLinuxCatalogDirectory(path: Path, expected: LinuxScopedMetadata, read: (Int) -> T): T =
    withLinuxCatalogDescriptor(path) { descriptor ->
        fun validate() {
            if (linuxScopedMetadata(descriptor, "", 0x1000, directory = true) != expected) {
                throw LinuxCatalogFileChanged()
            }
        }
        validate()
        val result = read(descriptor)
        validate()
        result
    }

private fun <T> withLinuxCatalogDescriptor(path: Path, use: (Int) -> T): T {
    val noFollow = linuxCatalogNoFollowFlag() ?: throw IOException("File descriptor validation is unavailable on this architecture")
    val library = NativeLibrary.getInstance("c")
    val close = library.getFunction("close")
    // O_PATH | O_CLOEXEC | O_NOFOLLOW prevents opening a replaced special file.
    val descriptor = library.getFunction("open").invokeInt(arrayOf(path.toString(), 0x280000 or noFollow))
    if (descriptor < 0) {
        when (val error = Native.getLastError()) {
            1, 13 -> throw AccessDeniedException(path.toString())
            2 -> throw NoSuchFileException(path.toString())
            else -> throw IOException("Unable to open source descriptor (errno $error)")
        }
    }
    try {
        return use(descriptor)
    } finally {
        close.invokeInt(arrayOf(descriptor))
    }
}

internal data class DarwinSnapshotMount(val mountPoint: Path, val source: String, val filesystemId: Long)

private const val DARWIN_STATFS_SIZE = 2168L
private val darwinStatfs by lazy { darwinFsFunction("statfs") }
private val darwinGetfsstat by lazy { darwinFsFunction("getfsstat") }

private fun darwinFsFunction(name: String): Function? {
    val symbol = when (System.getProperty("os.arch")) {
        "aarch64", "arm64" -> name
        "amd64", "x86_64" -> "$name\$INODE64"
        else -> return null
    }
    return try {
        NativeLibrary.getInstance("System").getFunction(symbol)
    } catch (_: UnsatisfiedLinkError) {
        null
    }
}

internal fun darwinSnapshotMount(path: Path): DarwinSnapshotMount? {
    return darwinReadOnlyMount(path, "apfs", requiredFlags = 0x40000001)
}

internal fun darwinReadOnlyMountIdentity(path: Path, filesystem: String): String? =
    darwinReadOnlyMount(path, filesystem, requiredFlags = 1)?.let {
        "${it.filesystemId}/${it.source}/${it.mountPoint}"
    }

private fun darwinReadOnlyMount(path: Path, filesystem: String, requiredFlags: Int): DarwinSnapshotMount? {
    val statfs = darwinStatfs ?: return null
    // Darwin's 64-bit statfs ABI: f_flags, f_fstypename, f_mntonname, f_mntfromname.
    return Memory(DARWIN_STATFS_SIZE).use { stat ->
        stat.clear()
        if (statfs.invokeInt(arrayOf(path.toString(), stat)) != 0 ||
            stat.getInt(64) and requiredFlags != requiredFlags ||
            stat.getString(72) != filesystem
        ) return null
        val mountPoint = Path.of(stat.getString(88))
        val source = stat.getString(1112)
        if (!mountPoint.isAbsolute || source.isEmpty()) return null
        DarwinSnapshotMount(mountPoint, source, stat.getLong(48))
    }
}

internal fun darwinHasNoNestedMounts(root: Path): Boolean {
    val getfsstat = darwinGetfsstat ?: return false
    val nowait = 2
    val expected = getfsstat.invokeInt(arrayOf(null, 0, nowait))
    if (expected !in 1..256) return false
    val capacity = expected + 1
    return Memory(DARWIN_STATFS_SIZE * capacity).use { entries ->
        entries.clear()
        val count = getfsstat.invokeInt(arrayOf(entries, entries.size().toInt(), nowait))
        count in 1 until capacity && (0 until count).none { index ->
            val mountPoint = Path.of(entries.getString(index * DARWIN_STATFS_SIZE + 88))
            !mountPoint.isAbsolute || mountPoint != root && mountPoint.startsWith(root)
        }
    }
}

internal data class BtrfsSnapshotRecord(
    val uuid: String, val parentUuid: String, val treeId: Long, val generation: Long,
    val creationTransaction: ULong, val received: Boolean,
)

internal class NativeDirectoryPages private constructor(
    private val backend: DirectoryPageBackend,
    private val descriptor: Int,
    private val readEntries: Function,
    private val seek: Function,
    private val closeDescriptor: Function,
) : AutoCloseable {
    private val buffer = Memory(8192)
    private val base = Memory(Long.SIZE_BYTES.toLong())
    private var ntfs3Started = false
    private var verifiedLinuxPosition: Long? = null
    private val linuxPageSize by lazy {
        NativeLibrary.getInstance(backend.library).getFunction("getpagesize").invokeInt(emptyArray())
            .also { check(it > 0) { "Unable to determine the Linux directory page size" } }
    }

    fun matchesLinuxDirectory(mountId: Long, fingerprint: String): Boolean {
        val metadata = linuxScopedMetadata(descriptor, "", 0x1000, directory = true) ?: return false
        return metadata.mountId == mountId && metadata.fingerprint == fingerprint
    }

    fun btrfsSnapshotIdentity(): BtrfsSnapshotRecord? {
        if (!backend.isBtrfs) return null
        val ioctl = try {
            NativeLibrary.getInstance(backend.library).getFunction("ioctl")
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        // BTRFS_IOC_GET_SUBVOL_INFO returns the 504-byte Linux 64-bit UAPI record.
        Memory(504).use { info ->
            info.clear()
            if (ioctl.invokeInt(arrayOf(descriptor, 0x81f8943cL, info)) != 0) return null
            // GET_SUBVOL_INFO reports the root item flags, not SUBVOL_GETFLAGS.
            if (info.getLong(288) and 1L == 0L) return null
            val uuid = info.getByteArray(296, 16)
            val parent = info.getByteArray(312, 16)
            if (uuid.all { it == 0.toByte() } || parent.all { it == 0.toByte() }) return null
            val hex = HexFormat.of()
            return BtrfsSnapshotRecord(
                hex.formatHex(uuid), hex.formatHex(parent), info.getLong(0), info.getLong(280),
                info.getLong(352).toULong(), info.getByteArray(328, 16).any { it != 0.toByte() },
            )
        }
    }

    fun read(offset: Long): Pair<NativeDirectoryCursor, List<String>>? {
        val page = readRaw(offset) ?: return null
        if (backend.requiresPageBoundaryProbe && page.first.next % linuxPageSize == 0L) {
            // On ext2 and NILFS2, a failed page can advance the offset even
            // when getdents64 returns earlier entries instead of the error.
            try {
                readRaw(page.first.next - linuxPageSize)
                if (readRaw(offset) != page) throw IOException("Native directory page changed during verification")
            } catch (failure: NativeCursorUnavailable) {
                throw IOException("Unable to verify the native directory page boundary", failure)
            }
        }
        if (!backend.hasDarwinDirectoryHint || page.first.next == Long.MAX_VALUE) return page
        val position = darwinHintPosition(page.first.next)
        if (position <= offset) throw NativeCursorUnavailable("Logical directory position did not advance")
        if (position != page.first.next) {
            // The upper bits can encode a transient directory hint. Only
            // preserve the logical position if both seeks expose the same page.
            val tagged = readRaw(page.first.next)
            val logical = readRaw(position)
            if (tagged?.first?.digest != logical?.first?.digest ||
                tagged?.first?.next?.let(::darwinHintPosition) != logical?.first?.next?.let(::darwinHintPosition)
            ) throw NativeCursorUnavailable("Darwin directory hint cannot be restored safely")
        }
        return page.first.copy(next = position) to page.second
    }

    private fun darwinHintPosition(offset: Long): Long {
        if (offset == Long.MAX_VALUE) return offset
        if (offset !in 0L..0xffffffffL) throw NativeCursorUnavailable("Unsupported tagged directory offset")
        return offset and 0x03ffffffL
    }

    private fun readRaw(offset: Long): Pair<NativeDirectoryCursor, List<String>>? {
        val sequential = verifiedLinuxPosition == offset
        verifiedLinuxPosition = null
        if (backend.isNtfs3 && !ntfs3Started && offset != 0L) {
            // The driver tracks a directory version from its initial read at offset zero.
            // Prime the reopened descriptor without consuming catalog entries.
            val primed = readEntries.invokeLong(arrayOf(descriptor, buffer, 48L))
            if (primed < 0) throw nativeDirectoryFailure(backend, "Unable to initialize native NTFS3 directory position")
            if (primed != 48L) throw NativeCursorUnavailable("Unexpected initial NTFS3 directory records")
        }
        if (offset < 0 || (!sequential && seek.invokeLong(arrayOf(descriptor, offset, 0)) != offset)) {
            throw NativeCursorUnavailable("Unable to restore native directory position")
        }
        buffer.clear()
        val darwin = backend.isDarwin
        val payloadLimit = buffer.size() - if (darwin) Int.SIZE_BYTES else 0
        val arguments = if (darwin) arrayOf(descriptor, buffer, buffer.size(), base)
            else arrayOf(descriptor, buffer, buffer.size())
        val count = readEntries.invokeLong(arguments)
        if (count < 0) throw nativeDirectoryFailure(backend, "Unable to read native directory page")
        if (backend.isNtfs3) ntfs3Started = true
        if (count > payloadLimit) throw NativeCursorUnavailable("Invalid native directory page size")
        if (darwin && base.getLong(0) != offset) {
            throw NativeCursorUnavailable("Native directory page started at an unexpected position")
        }
        if (count == 0L) {
            if (backend.requiresDirectorySizeAtEnd) {
                // Verify the driver-specific terminal cursor on the held descriptor.
                val position = seek.invokeLong(arrayOf(descriptor, 0L, 1))
                val directorySize = seek.invokeLong(arrayOf(descriptor, 0L, 2))
                if (directorySize < 0 || position < directorySize || position < offset ||
                    (backend.requiresExactDirectorySizeAtEnd && position != directorySize) ||
                    // Newer EROFS drivers may emit an omitted dot after the last on-disk entry.
                    (backend.isErofs && position - directorySize > 1)
                ) {
                    throw IOException("Native listing did not establish the directory end")
                }
            }
            if (!darwin || buffer.getInt(payloadLimit) and 1 != 0) return null
            throw NativeCursorUnavailable("Native directory returned no entries without confirming the end")
        }
        val confirmedDarwinEnd = backend.hasDarwinDirectoryHint && buffer.getInt(payloadLimit) and 1 != 0
        val rawNext = if (confirmedDarwinEnd) Long.MAX_VALUE else seek.invokeLong(arrayOf(descriptor, 0L, 1))
        val names = mutableListOf<String>()
        val digest = MessageDigest.getInstance("SHA-256")
        var position = 0L
        val nameOffset = if (darwin) 21 else 19
        while (position < count) {
            if (count - position <= nameOffset) throw NativeCursorUnavailable("Invalid native directory record")
            val record = buffer.getShort(position + 16).toInt() and 0xffff
            if (record <= nameOffset || position + record > count) throw NativeCursorUnavailable("Invalid native directory record")
            val length = if (darwin) buffer.getShort(position + 18).toInt() and 0xffff
                else (0 until record - nameOffset).firstOrNull { buffer.getByte(position + nameOffset + it) == 0.toByte() }
                    ?: throw NativeCursorUnavailable("Unterminated native directory name")
            if (length >= record - nameOffset ||
                buffer.getByte(position + nameOffset + length) != 0.toByte()
            ) throw NativeCursorUnavailable("Invalid native directory name")
            if (buffer.getLong(position) != 0L) {
                val bytes = buffer.getByteArray(position + nameOffset, length)
                val name = try {
                    bytes.decodeToString(throwOnInvalidSequence = true)
                } catch (_: CharacterCodingException) {
                    throw NativeCursorUnavailable("Native directory name cannot be represented as UTF-8")
                }
                if (name.isEmpty() || '/' in name || '\u0000' in name) {
                    throw NativeCursorUnavailable("Invalid native directory name")
                }
                if (name != "." && name != "..") names.add(name)
                digest.update(bytes)
                digest.update(0.toByte())
            }
            if (!darwin && position + record == count && buffer.getLong(position + 8) != rawNext) {
                throw NativeCursorUnavailable("Linux directory cookie does not match the page end")
            }
            position += record
        }
        // OpenZFS serializes a hash and collision index into an opaque position.
        // Its EOF value is accepted only after the final dirent agrees.
        val next = if (backend.isZfs && rawNext == -1L) Long.MAX_VALUE else rawNext
        if (next < 0 || when {
                backend.isZfs -> next == 0L || next == offset || rawNext == Long.MAX_VALUE
                backend.hasDarwinDirectoryHint -> false
                else -> next <= offset
            }) throw NativeCursorUnavailable("Native directory position did not advance")
        if (!darwin && rawNext == next) verifiedLinuxPosition = next
        return NativeDirectoryCursor(offset, next, HexFormat.of().formatHex(digest.digest())) to names
    }

    override fun close() {
        try {
            closeDescriptor.invokeInt(arrayOf(descriptor))
        } finally {
            base.close()
            buffer.close()
        }
    }

    companion object {
        fun open(path: Path, backend: DirectoryPageBackend): NativeDirectoryPages? {
            val library = try {
                NativeLibrary.getInstance(backend.library)
            } catch (_: UnsatisfiedLinkError) {
                return null
            }
            val functions = try {
                listOf(backend.readSymbol, "lseek", "close", "open").map(library::getFunction)
            } catch (_: UnsatisfiedLinkError) {
                return null
            }
            val (read, seek, close, open) = functions
            val descriptor = open.invokeInt(arrayOf(path.toString(), backend.openFlags))
            if (descriptor < 0) throw nativeDirectoryFailure(backend, "Unable to open native directory", path)
            try {
                return NativeDirectoryPages(backend, descriptor, read, seek, close)
            } catch (error: Throwable) {
                close.invokeInt(arrayOf(descriptor))
                throw error
            }
        }
    }
}

private fun nativeDirectoryFailure(backend: DirectoryPageBackend, message: String, path: Path? = null): IOException =
    when (val error = Native.getLastError()) {
        1, 13 -> AccessDeniedException(path?.toString(), null, message)
        else -> {
            val unsupported = if (backend.isDarwin) setOf(22, 45, 78) else setOf(22, 38, 95)
            if (error in unsupported) NativeCursorUnavailable("$message (errno $error)")
            else IOException("$message (errno $error)")
        }
    }
