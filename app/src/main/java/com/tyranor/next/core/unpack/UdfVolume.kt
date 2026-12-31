package com.tyranor.next.core.unpack

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 只读 UDF 1.02 安装盘。仅接受一个物理分区和已记录的短/长区段，不解析链接或虚拟分区。 */
internal class UdfVolume(
    private val readBlock: (Long) -> ByteArray,
    private val readDirectory: (DiscEntry) -> ByteArray,
) {
    private var start = 0L
    private var blocks = 0L
    private var extentCount = 0

    fun root(): DiscEntry {
        val anchor = descriptor(256, 2)
        val first = anchor.u32(20)
        val length = anchor.u32(16)
        checkDisc(length in BLOCK.toLong()..(64L * BLOCK) && length % BLOCK == 0L)
        var partition: ByteBuffer? = null
        var logical: ByteBuffer? = null
        for (index in 0 until length / BLOCK) {
            val block = descriptor(first + index)
            when (block.u16(0)) {
                5 -> {
                    checkDisc(partition == null)
                    partition = block
                }
                6 -> {
                    checkDisc(logical == null)
                    logical = block
                }
                8 -> break
            }
        }
        val pd = partition ?: corrupt()
        val lvd = logical ?: corrupt()
        checkDisc(lvd.u32(212) == BLOCK.toLong() && lvd.u32(264) == 6L && lvd.u32(268) == 1L)
        checkDisc(lvd.u8(440) == 1 && lvd.u8(441) == 6 && lvd.u16(444) == pd.u16(22))
        start = pd.u32(188)
        blocks = pd.u32(192)
        val fileSet = descriptor(lvd.address(248), 256, relative = true)
        return entry("", fileSet.address(400), true)
    }

    fun list(directory: DiscEntry): List<DiscEntry> {
        val data = ByteBuffer.wrap(readDirectory(directory)).order(ByteOrder.LITTLE_ENDIAN)
        val children = ArrayList<DiscEntry>()
        var offset = 0
        // 文件标识描述符按 4 字节对齐，可跨越扇区。
        while (offset < data.limit()) {
            checkDisc(data.limit() - offset >= 38 && data.u16(offset) == 257)
            val flags = data.u8(offset + 18)
            val length = data.u8(offset + 19)
            val nameAt = offset + 38 + data.u16(offset + 36)
            val next = (nameAt + length + 3) and -4
            checkDisc(next <= data.limit())
            if (flags and 0x0c == 0) { // 跳过已删除记录和父目录
                checkDisc(length > 1)
                val charset = when (data.u8(nameAt)) {
                    8 -> Charsets.ISO_8859_1
                    16 -> {
                        checkDisc(length % 2 == 1)
                        Charsets.UTF_16BE
                    }
                    else -> corrupt()
                }
                val name = String(data.array(), nameAt + 1, length - 1, charset)
                children.add(entry(name, data.address(offset + 20), flags and 2 != 0))
            }
            offset = next
        }
        return children
    }

    private fun entry(name: String, location: Long, directory: Boolean): DiscEntry {
        val fe = descriptor(location, 261, relative = true)
        checkDisc(fe.u8(27) == if (directory) 4 else 5)
        val stride = when (fe.u16(34) and 7) {
            0 -> 8
            1 -> 16
            else -> corrupt()
        }
        val size = fe.getLong(56)
        val begin = 176L + fe.u32(168)
        val end = begin + fe.u32(172)
        checkDisc(end <= BLOCK && (end - begin) % stride == 0L)
        val extents = ArrayList<DiscEntry.Extent>()
        for (offset in begin.toInt() until end.toInt() step stride) {
            checkDisc(++extentCount <= 200_000)
            val bytes = fe.u32(offset)
            checkDisc(bytes in 1..0x3fff_ffffL)
            val sector = if (stride == 16) fe.address(offset) else fe.u32(offset + 4)
            checkDisc(sector + (bytes + BLOCK - 1) / BLOCK <= blocks)
            extents.add(DiscEntry.Extent(start + sector, bytes))
        }
        checkDisc(extents.sumOf { it.size } == size && (!directory || size > 0))
        return DiscEntry(name, directory, extents)
    }

    private fun descriptor(location: Long, tag: Int? = null, relative: Boolean = false): ByteBuffer {
        if (relative) checkDisc(location < blocks)
        val bytes = readBlock(if (relative) start + location else location)
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val checksum = (0..15).sumOf { if (it == 4) 0 else data.u8(it) }
        checkDisc(data.u8(4) == (checksum and 255) && data.u32(12) == location)
        if (tag != null) checkDisc(data.u16(0) == tag)
        return data
    }

    /** long_ad 的分区引用为逻辑卷分区映射表下标。 */
    private fun ByteBuffer.address(offset: Int): Long {
        checkDisc(u32(offset) in 1..0x3fff_ffffL && u16(offset + 8) == 0)
        return u32(offset + 4)
    }

    private fun ByteBuffer.u8(offset: Int) = get(offset).toInt() and 255
    private fun ByteBuffer.u16(offset: Int) = getShort(offset).toInt() and 65535
    private fun ByteBuffer.u32(offset: Int) = getInt(offset).toLong() and 0xffff_ffffL

    private fun checkDisc(valid: Boolean) {
        if (!valid) corrupt()
    }

    private fun corrupt(): Nothing = throw DiscImageCorruptException("invalid or unsupported UDF structure")

    private companion object {
        const val BLOCK = DiscImage.SECTOR
    }
}
