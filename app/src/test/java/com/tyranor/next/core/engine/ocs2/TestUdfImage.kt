package com.tyranor.next.core.engine.ocs2

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 小型单分区 UDF 测试盘，含短目录区段、多个长文件区段和两种压缩 Unicode 文件名。 */
internal fun testUdfImage(invalidReference: Boolean = false): ByteArray {
    val blockSize = 2048
    val start = 257
    val bytes = ByteArray((start + 12) * blockSize)
    fun block(index: Int) = ByteBuffer.wrap(bytes, index * blockSize, blockSize).slice().order(ByteOrder.LITTLE_ENDIAN)
    fun descriptor(index: Int, tag: Int): ByteBuffer = block(index).apply {
        putShort(0, tag.toShort())
        putShort(2, 2)
        putInt(12, if (index < start) index else index - start)
        put(4, (0..15).sumOf { get(it).toInt() }.toByte())
    }
    fun file(index: Int, size: Int) {
        descriptor(start + index, 261).apply {
            put(27, 5)
            putShort(34, 1)
            putLong(56, size.toLong())
            putInt(172, if (size > blockSize) 32 else 16)
            putInt(176, minOf(blockSize, size))
            putInt(180, index + 1)
            if (size > blockSize) {
                putInt(192, size - blockSize)
                putInt(196, index + 2)
            }
        }
    }
    fun directory(index: Int, vararg children: Pair<String, Int>) {
        val data = block(start + index + 1)
        var offset = 0
        for ((name, child) in children) {
            val wide = name.any { it.code > 255 }
            val id = name.toByteArray(if (wide) Charsets.UTF_16BE else Charsets.ISO_8859_1)
            data.putShort(offset, 257)
            data.put(offset + 18, if (name == "config") 2 else 0)
            data.put(offset + 19, (id.size + 1).toByte())
            data.putInt(offset + 20, blockSize)
            data.putInt(offset + 24, child)
            data.put(offset + 38, if (wide) 16 else 8)
            data.position(offset + 39)
            data.put(id)
            offset = (data.position() + 3) and -4
        }
        descriptor(start + index, 261).apply {
            put(27, 4)
            putLong(56, offset.toLong())
            putInt(172, 8)
            putInt(176, offset)
            putInt(180, index + 1)
        }
    }
    listOf("BEA01", "NSR02", "TEA01").forEachIndexed { i, id ->
        id.toByteArray().copyInto(bytes, (16 + i) * blockSize + 1)
    }
    descriptor(256, 2).putInt(16, 3 * blockSize).putInt(20, 32)
    descriptor(32, 5).putInt(188, start).putInt(192, 12)
    descriptor(33, 6).apply {
        putInt(212, blockSize)
        putInt(248, blockSize)
        putInt(264, 6)
        putInt(268, 1)
        put(440, 1)
        put(441, 6)
    }
    descriptor(34, 8)
    descriptor(start, 256).putInt(400, if (invalidReference) 0 else blockSize).putInt(404, 1)
    directory(1, "config" to 3, "scene.int.FWP" to 7, "画像.int" to 10)
    directory(3, "startup.xml" to 5)
    file(5, 1)
    file(7, 2050)
    block(start + 9).put(1, 42)
    file(10, 8)
    return bytes
}
