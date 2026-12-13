package vision.salient.sietch.core

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import java.io.IOException
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal data class DarwinDirectoryCursor(val start: Long, val next: Long, val digest: String)

internal class DarwinDirectoryPages private constructor(
    private val descriptor: Int,
    private val readEntries: Function,
    private val seek: Function,
    private val closeDescriptor: Function,
) : AutoCloseable {
    private val buffer = Memory(8192)
    private val base = Memory(Long.SIZE_BYTES.toLong())

    fun read(offset: Long): Pair<DarwinDirectoryCursor, List<String>>? {
        if (offset < 0 || seek.invokeLong(arrayOf(descriptor, offset, 0)) != offset) {
            throw TraversalChanged("Unable to restore native directory position")
        }
        buffer.clear()
        val flagsOffset = buffer.size() - Int.SIZE_BYTES
        val count = readEntries.invokeLong(arrayOf(descriptor, buffer, buffer.size(), base))
        if (count < 0 || count > flagsOffset) throw IOException("Native directory page read failed")
        if (base.getLong(0) != offset) throw TraversalChanged("Native directory page started at an unexpected position")
        if (count == 0L) {
            if (buffer.getInt(flagsOffset) and 1 != 0) return null
            throw IOException("Native directory returned no entries without confirming the end")
        }
        val next = seek.invokeLong(arrayOf(descriptor, 0L, 1))
        if (next <= offset) throw TraversalChanged("Native directory position did not advance")
        val names = mutableListOf<String>()
        val digest = MessageDigest.getInstance("SHA-256")
        var position = 0L
        while (position < count) {
            if (count - position < 22) throw IOException("Invalid native directory record")
            val record = buffer.getShort(position + 16).toInt() and 0xffff
            val length = buffer.getShort(position + 18).toInt() and 0xffff
            if (record < 22 || position + record > count || length >= record - 21 ||
                buffer.getByte(position + 21 + length) != 0.toByte()
            ) throw IOException("Invalid native directory name")
            if (buffer.getLong(position) != 0L) {
                val bytes = buffer.getByteArray(position + 21, length)
                val name = bytes.decodeToString(throwOnInvalidSequence = true)
                if (name.isEmpty() || '/' in name || '\u0000' in name) throw IOException("Invalid native directory name")
                if (name != "." && name != "..") names.add(name)
                digest.update(bytes)
                digest.update(0.toByte())
            }
            position += record
        }
        return DarwinDirectoryCursor(offset, next, HexFormat.of().formatHex(digest.digest())) to names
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
        private const val DIRECTORY_FLAGS = 0x00100000 or 0x01000000 or 0x00000100

        fun open(path: Path): DarwinDirectoryPages? {
            val library = try {
                NativeLibrary.getInstance("System")
            } catch (_: UnsatisfiedLinkError) {
                return null
            }
            val functions = try {
                listOf("__getdirentries64", "lseek", "close", "open").map(library::getFunction)
            } catch (_: UnsatisfiedLinkError) {
                return null
            }
            val (read, seek, close, open) = functions
            val descriptor = open.invokeInt(arrayOf(path.toString(), DIRECTORY_FLAGS))
            if (descriptor < 0) throw IOException("Unable to open native directory")
            try {
                return DarwinDirectoryPages(descriptor, read, seek, close)
            } catch (error: Throwable) {
                close.invokeInt(arrayOf(descriptor))
                throw error
            }
        }
    }
}
