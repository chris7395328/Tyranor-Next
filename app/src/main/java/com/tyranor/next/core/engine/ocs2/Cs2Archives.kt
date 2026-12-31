package com.tyranor.next.core.engine.ocs2

/** 以小写相对路径区分封包。已安装的 .int 优先，同名安装介质仍随游戏原样提取。 */
internal class Cs2Archives<T> {
    private val installed = mutableMapOf<String, T>()
    private val media = mutableMapOf<String, T>()

    fun add(path: String, entry: T) {
        when {
            path.endsWith(".int") -> installed[path] = entry
            path.endsWith(".int.fwp") -> media[path.removeSuffix(".fwp")] = entry
        }
    }

    val hasEnoughArchives: Boolean
        get() = installed.size >= 2 || media.size >= 2 || installed.isNotEmpty() && needsFwp
    val needsFwp: Boolean get() = media.keys.any { it !in installed }

    fun totalSize(size: (T) -> Long): Long =
        installed.values.sumOf(size) + media.entries.sumOf { (name, entry) -> if (name in installed) 0L else size(entry) }

    /** 仅在当前目录有 config/startup.xml 时调用。安装介质无需先提供密码或读取 KIF 头。 */
    fun matchesDisc(readHead: (T) -> ByteArray?): Boolean {
        if (!hasEnoughArchives) return false
        return needsFwp || installed.values.any { entry ->
            val head = readHead(entry)
            head != null && head.size >= KIF_BYTES && head[0] == 'K'.code.toByte() &&
                head[1] == 'I'.code.toByte() && head[2] == 'F'.code.toByte() && head[3] == 0.toByte()
        }
    }

    companion object {
        const val KIF_BYTES = 4
    }
}
