package com.tyranor.next.core.unpack

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.charset.Charset

/** 镜像目录结构损坏，或文件数据超出镜像末尾（下载不完整）。 */
internal class DiscImageCorruptException(detail: String) : IOException(detail)

/** 光盘内的文件或目录。超过 4 GiB 的文件可能拆成多个区段，按 [extents] 顺序拼接。 */
internal class DiscEntry(
    val name: String,
    val isDirectory: Boolean,
    val extents: List<Extent>,
) {
    class Extent(val sector: Long, val size: Long)

    val size: Long get() = extents.sumOf { it.size }
}

/**
 * 只读的 ISO 9660 / Joliet / UDF 1.02 光盘镜像。
 *
 * ISO 与 MDF 只是扩展名不同，扇区布局按卷描述符的实际位置判断，不依赖 MDS / CCD 等描述文件：
 * DVD 镜像是 2048 字节纯数据扇区，CD 镜像可能是 2352 字节原始扇区，或再附 96 字节子通道。
 */
internal class DiscImage private constructor(
    private val file: RandomAccessFile,
    private val layout: Layout,
) : Closeable {
    private enum class Layout(val stride: Int, val dataOffset: Int) {
        COOKED(2048, 0),
        MODE1(2352, 16),
        MODE2(2352, 24),
        MODE1_SUBCHANNEL(2448, 16),
        MODE2_SUBCHANNEL(2448, 24),
        MODE2_HEADERLESS(2336, 8),
    }

    private val sectorCount = (file.length() - layout.dataOffset + layout.stride - SECTOR) / layout.stride
    private var udf: UdfVolume? = null
    private var joliet = false
    private var probedSectors = 0L

    /** 主卷描述符的系统标识，PSP 游戏固定为 `PSP GAME`。 */
    var systemId: String = ""
        private set

    lateinit var root: DiscEntry
        private set

    private fun readVolume() {
        val primary = readSector(FIRST_DESCRIPTOR)
        systemId = String(primary, 8, 32, Charsets.US_ASCII).trim()
        var descriptor = primary
        for (sector in FIRST_DESCRIPTOR + 1 until FIRST_DESCRIPTOR + MAX_DESCRIPTORS) {
            if (sector >= sectorCount) break
            val candidate = readSector(sector)
            if (!hasMagic(candidate) || candidate[0] == DESCRIPTOR_TERMINATOR) break
            // Joliet 用 UCS-2 保存长文件名，日文名不会像主卷那样被截断或替换。
            if (candidate[0] == DESCRIPTOR_SUPPLEMENTARY && candidate[88] == '%'.code.toByte() &&
                candidate[89] == '/'.code.toByte() && candidate[90].toInt().toChar() in "@CE"
            ) {
                descriptor = candidate
                joliet = true
                break
            }
        }
        root = DiscEntry("", true, listOf(DiscEntry.Extent(uint32(descriptor, 156 + 2), uint32(descriptor, 156 + 10))))
    }

    fun list(directory: DiscEntry): List<DiscEntry> {
        require(directory.isDirectory)
        if (directory.size > MAX_DIRECTORY_BYTES) throw DiscImageCorruptException("directory too large")
        udf?.let { return it.list(directory) }
        val entries = ArrayList<DiscEntry>()
        var pendingExtents = ArrayList<DiscEntry.Extent>()
        var pendingId = ByteArray(0)
        var pendingDirectory = false
        for (extent in directory.extents) {
            requireInside(extent)
            var consumed = 0L
            var sector = extent.sector
            while (consumed < extent.size) {
                chargeProbe(1)
                val data = readSector(sector++)
                var offset = 0
                // 目录记录不跨扇区，长度为 0 表示本扇区余下部分是填充。
                while (offset < SECTOR) {
                    val length = data[offset].toInt() and 0xff
                    if (length == 0) break
                    if (length < RECORD_HEADER || offset + length > SECTOR) {
                        throw DiscImageCorruptException("invalid directory record")
                    }
                    val nameLength = data[offset + 32].toInt() and 0xff
                    if (nameLength == 0 || RECORD_HEADER + nameLength > length) {
                        throw DiscImageCorruptException("invalid directory record")
                    }
                    val flags = data[offset + 25].toInt()
                    val special = nameLength == 1 && data[offset + 33] in 0..1
                    if (!special) {
                        // 同一文件各区段的标识完全相同，包括 `;版本` 后缀。
                        val id = data.copyOfRange(offset + 33, offset + 33 + nameLength)
                        val isDirectory = flags and FLAG_DIRECTORY != 0
                        if (pendingExtents.isNotEmpty() && (!id.contentEquals(pendingId) || isDirectory != pendingDirectory)) {
                            throw DiscImageCorruptException("extents of different files")
                        }
                        pendingId = id
                        pendingDirectory = isDirectory
                        pendingExtents.add(DiscEntry.Extent(uint32(data, offset + 2), uint32(data, offset + 10)))
                        if (flags and FLAG_MULTI_EXTENT == 0) {
                            entries.add(DiscEntry(decodeName(id), isDirectory, pendingExtents))
                            if (entries.size > MAX_DIRECTORY_ENTRIES) throw DiscImageCorruptException("too many entries")
                            pendingExtents = ArrayList()
                        }
                    }
                    offset += length
                }
                consumed += SECTOR
            }
        }
        if (pendingExtents.isNotEmpty()) throw DiscImageCorruptException("incomplete file extents")
        return entries
    }

    /** 数据是否完整落在镜像内。 */
    fun requireInside(entry: DiscEntry) = entry.extents.forEach(::requireInside)

    private fun requireInside(extent: DiscEntry.Extent) {
        if (extent.sector + (extent.size + SECTOR - 1) / SECTOR > sectorCount) {
            throw DiscImageCorruptException("data beyond the end of the image")
        }
    }

    /** 损坏镜像可让许多记录重叠引用同一片数据，目录与文件头的累计读取量要有上限。 */
    private fun chargeProbe(sectors: Int) {
        probedSectors += sectors
        if (probedSectors > MAX_PROBED_SECTORS) throw DiscImageCorruptException("too much data probed")
    }

    private fun readUdfVolume() {
        val volume = UdfVolume(
            readBlock = {
                chargeProbe(1)
                readSector(it)
            },
            readDirectory = { readHead(it, it.size.toInt()) },
        )
        root = volume.root()
        udf = volume
    }

    fun readHead(entry: DiscEntry, limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        copy(entry, limit.toLong(), output, probing = true) {}
        return output.toByteArray()
    }

    /** [onChunk] 在每块写出后以本块字节数回调，可抛异常中止。 */
    fun copyTo(entry: DiscEntry, output: OutputStream, onChunk: (Int) -> Unit) =
        copy(entry, Long.MAX_VALUE, output, probing = false, onChunk)

    private fun copy(entry: DiscEntry, limit: Long, output: OutputStream, probing: Boolean, onChunk: (Int) -> Unit) {
        var remainingLimit = limit
        // 识别时会对大量文件只读几个字节，缓冲区按实际读取量分配。
        val chunkSectors = ((minOf(limit, entry.size, SECTOR.toLong() * COPY_SECTORS) + SECTOR - 1) / SECTOR).toInt()
        val buffer = ByteArray(layout.stride * chunkSectors)
        for (extent in entry.extents) {
            var sector = extent.sector
            var remaining = minOf(extent.size, remainingLimit)
            remainingLimit -= remaining
            while (remaining > 0) {
                val bytes = minOf(remaining, SECTOR.toLong() * chunkSectors).toInt()
                val sectors = (bytes + SECTOR - 1) / SECTOR
                if (probing) chargeProbe(sectors)
                readSectors(sector, sectors, buffer)
                output.write(buffer, 0, bytes)
                sector += sectors
                remaining -= bytes
                onChunk(bytes)
            }
        }
    }

    private fun readSector(sector: Long): ByteArray {
        val buffer = ByteArray(layout.stride)
        readSectors(sector, 1, buffer)
        return buffer.copyOf(SECTOR)
    }

    /** 读入连续扇区，并把每扇区的 2048 字节用户数据紧排到 [buffer] 开头。 */
    private fun readSectors(sector: Long, count: Int, buffer: ByteArray) {
        file.seek(sector * layout.stride + layout.dataOffset)
        // 最后一个扇区只读到用户数据为止，镜像末尾允许缺少校验区。
        try {
            file.readFully(buffer, 0, (count - 1) * layout.stride + SECTOR)
        } catch (_: EOFException) {
            throw DiscImageCorruptException("unexpected end of image")
        }
        if (layout.stride == SECTOR) return
        for (index in 1 until count) {
            System.arraycopy(buffer, index * layout.stride, buffer, index * SECTOR, SECTOR)
        }
    }

    private fun decodeName(id: ByteArray): String {
        val name = String(id, if (joliet) Charsets.UTF_16BE else CP932)
        return name.substringBeforeLast(';').let { if (joliet) it else it.removeSuffix(".") }
    }

    override fun close() = file.close()

    companion object {
        const val SECTOR = 2048
        private const val COPY_SECTORS = 512
        private const val FIRST_DESCRIPTOR = 16L
        private const val MAX_DESCRIPTORS = 32
        private const val DESCRIPTOR_SUPPLEMENTARY: Byte = 2
        private const val DESCRIPTOR_TERMINATOR: Byte = -1
        private const val RECORD_HEADER = 33
        private const val FLAG_DIRECTORY = 0x02
        private const val FLAG_MULTI_EXTENT = 0x80
        private const val MAX_DIRECTORY_BYTES = 16L * 1024 * 1024
        private const val MAX_PROBED_SECTORS = 65_536L
        private const val MAX_DIRECTORY_ENTRIES = 100_000
        private val MAGIC = "CD001".toByteArray(Charsets.US_ASCII)
        private val CP932: Charset = Charset.forName("windows-31j")

        /** 打开镜像；优先使用原有 ISO 9660 路径，纯 UDF 盘按卷识别序列探测。 */
        fun open(source: File): DiscImage? {
            val file = RandomAccessFile(source, "r")
            try {
                val layout = Layout.entries.firstOrNull { hasPrimaryVolume(file, it) }
                if (layout != null) return DiscImage(file, layout).apply { readVolume() }
                if (file.length() >= 257L * SECTOR) {
                    val image = DiscImage(file, Layout.COOKED)
                    fun identifier(sector: Long) = String(image.readSector(sector), 1, 5, Charsets.US_ASCII)
                    if (identifier(16) == "BEA01" && identifier(17) == "NSR02" && identifier(18) == "TEA01") {
                        return image.apply { readUdfVolume() }
                    }
                }
                file.close()
                return null
            } catch (error: Throwable) {
                file.close()
                throw error
            }
        }

        private fun hasPrimaryVolume(file: RandomAccessFile, layout: Layout): Boolean {
            val offset = FIRST_DESCRIPTOR * layout.stride + layout.dataOffset
            if (offset + SECTOR > file.length()) return false
            val head = ByteArray(6)
            file.seek(offset)
            file.readFully(head)
            return head[0] == 1.toByte() && hasMagic(head)
        }

        private fun hasMagic(sector: ByteArray): Boolean = MAGIC.indices.all { sector[it + 1] == MAGIC[it] }

        private fun uint32(data: ByteArray, offset: Int): Long =
            (0..3).fold(0L) { value, index -> value or ((data[offset + index].toLong() and 0xff) shl (index * 8)) }
    }
}
