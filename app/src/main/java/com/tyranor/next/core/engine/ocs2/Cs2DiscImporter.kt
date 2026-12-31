package com.tyranor.next.core.engine.ocs2

import com.tyranor.next.core.diagnostics.AppDiagnosticOperation
import com.tyranor.next.core.diagnostics.AppDiagnostics
import com.tyranor.next.core.unpack.DiscEntry
import com.tyranor.next.core.unpack.DiscImage
import com.tyranor.next.core.unpack.DiscImageCorruptException
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.Locale
import java.util.UUID

/** 单个镜像未能导入的原因，文案由 UI 映射。 */
enum class Cs2DiscError { UNSUPPORTED_IMAGE, NOT_CATSYSTEM2, CORRUPTED, TARGET_EXISTS, NO_SPACE, IO }

enum class Cs2FwpRequirement { PASSWORD, PASSWORD_AND_DLL }

data class Cs2DiscOutcome(
    val imageName: String,
    /** 成功时为所选目录下新建的游戏文件夹名。 */
    val folderName: String? = null,
    val error: Cs2DiscError? = null,
    val fwpRequirement: Cs2FwpRequirement? = null,
)

data class Cs2DiscProgress(
    val imageName: String,
    val imageIndex: Int,
    val imageCount: Int,
    val copiedBytes: Long,
    val totalBytes: Long,
)

/**
 * 从 ISO / MDF 封盘镜像提取 CatSystem2 游戏。
 *
 * 光盘把安装后的文件原样放在根目录或 `setup/`、`data/` 之类的子目录里，找到同时含
 * `config/startup.xml` 与 KIF 封包或 FrontWing 安装介质的目录作为游戏根。
 * 主程序也一并取出，OCS2 要从中读取封包密钥。
 */
internal object Cs2DiscImporter {
    /** 查找所选目录及其下几层里的镜像。同名的 ISO 与 MDF 是同一张盘，只取较大的一份。 */
    fun findImages(directory: File, checkCancelled: () -> Unit = {}): List<File> =
        directory.walkTopDown().maxDepth(MAX_SEARCH_DEPTH)
            .onEnter { checkCancelled(); it == directory || !it.name.startsWith(".") }
            .filter { it.isFile && it.extension.lowercase(Locale.ROOT) in IMAGE_EXTENSIONS }
            .groupBy { File(it.parentFile, it.nameWithoutExtension).path.lowercase(Locale.ROOT) }
            .values.map { group -> group.maxBy(File::length) }
            .sortedBy(File::getPath)

    /** 提取中的临时目录，进程中途退出时会留下，游戏扫描须跳过。 */
    fun isStagingDirectory(name: String): Boolean = name.startsWith(".") && name.endsWith(STAGING_SUFFIX)

    /** 清掉以前中途退出留下的半成品。调用方须保证没有其他提取在进行。 */
    fun deleteStaleStaging(outputRoot: File) {
        outputRoot.listFiles { file -> file.isDirectory && isStagingDirectory(file.name) }?.forEach(::deleteStaging)
    }

    /** 只清理带归属标记的临时目录；没有标记的同名目录可能是用户自己的，原样保留。 */
    private fun deleteStaging(staging: File) {
        val marker = File(staging, STAGING_MARKER)
        if (!marker.isFile) return
        // 标记最后删除，清理中途退出后下次仍认得出。
        if (File(staging, STAGING_CONTENT).deleteRecursively() && marker.delete()) staging.delete()
    }

    /** 供游戏扫描区分 CatSystem2 光盘与 PSP 的 `.iso`。读不了的文件按「不是」处理。 */
    fun isCatSystem2Image(file: File): Boolean = try {
        DiscImage.open(file)?.use { findGameRoot(it, ::checkInterrupted) != null } == true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    /** 扫描取消时会中断线程，而读文件不响应中断。 */
    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw CancellationException("Cancelled while reading a disc image")
    }

    /** 把 [image] 里的游戏提取到 [outputRoot] 下的新文件夹。[checkCancelled] 通过抛异常取消，半成品会被清掉。 */
    fun import(
        image: File,
        outputRoot: File,
        checkCancelled: () -> Unit = {},
        onProgress: (copied: Long, total: Long) -> Unit = { _, _ -> },
    ): Cs2DiscOutcome {
        fun failed(error: Cs2DiscError) = Cs2DiscOutcome(image.name, error = error)
        return try {
            val disc = DiscImage.open(image) ?: return failed(Cs2DiscError.UNSUPPORTED_IMAGE)
            disc.use {
                val gameRoot = findGameRoot(disc, checkCancelled) ?: return failed(Cs2DiscError.NOT_CATSYSTEM2)
                val files = collectFiles(disc, gameRoot.directory, checkCancelled)
                val requirement = if (gameRoot.needsFwp) prepareFwp(disc, files) else null
                val folderName = outputName(outputRoot, image, folderName(disc, gameRoot.directory, image))
                val target = File(outputRoot, folderName)
                if (target.exists()) return failed(Cs2DiscError.TARGET_EXISTS)
                val total = files.sumOf { it.entry.size }
                // 全部写完才改成正式名称，扫描会跳过临时目录，不会认到半份游戏。
                if (outputRoot.usableSpace < total + FREE_SPACE_HEADROOM) return failed(Cs2DiscError.NO_SPACE)
                val staging = File(outputRoot, ".${UUID.randomUUID()}$STAGING_SUFFIX")
                if (!staging.mkdir()) throw IOException("cannot create the staging directory")
                try {
                    if (!File(staging, STAGING_MARKER).createNewFile()) throw IOException("cannot mark the staging directory")
                    val content = File(staging, STAGING_CONTENT)
                    extract(disc, files, content, total, checkCancelled, onProgress)
                    // 提取期间可能有别的应用建了同名文件夹，move 不带 REPLACE_EXISTING 会拒绝覆盖。
                    Files.move(content.toPath(), target.toPath())
                } catch (_: FileAlreadyExistsException) {
                    return failed(Cs2DiscError.TARGET_EXISTS)
                } finally {
                    deleteStaging(staging)
                    // 本次新建的目录，没来得及写标记时也要移除；非空时不会删除。
                    staging.delete()
                }
                Cs2DiscOutcome(image.name, folderName = folderName, fwpRequirement = requirement)
            }
        } catch (error: DiscImageCorruptException) {
            AppDiagnostics.record(AppDiagnosticOperation.CS2_DISC, "IMPORT", "CORRUPTED", error)
            failed(Cs2DiscError.CORRUPTED)
        } catch (error: IOException) {
            AppDiagnostics.record(AppDiagnosticOperation.CS2_DISC, "IMPORT", "IO", error)
            failed(Cs2DiscError.IO)
        } catch (error: SecurityException) {
            AppDiagnostics.record(AppDiagnosticOperation.CS2_DISC, "IMPORT", "IO", error)
            failed(Cs2DiscError.IO)
        }
    }

    private class GameRoot(val directory: DiscEntry, val needsFwp: Boolean)

    private fun findGameRoot(disc: DiscImage, checkCancelled: () -> Unit = {}): GameRoot? {
        if (disc.systemId == PSP_SYSTEM_ID) return null
        var best: GameRoot? = null
        var bestSize = 0L
        // 正常光盘不会有两条记录指向同一目录。入队前就去重并计数，损坏镜像撑不大候选队列。
        val queued = hashSetOf(disc.root.extents.first().sector)
        var level = listOf(disc.root)
        repeat(MAX_GAME_ROOT_DEPTH) { depth ->
            val next = ArrayList<DiscEntry>()
            for (directory in level) {
                checkCancelled()
                val children = disc.list(directory)
                val archives = Cs2Archives<DiscEntry>()
                for (child in children) {
                    if (!child.isDirectory) archives.add(child.name.lowercase(Locale.ROOT), child)
                }
                val size = archives.totalSize { it.size }
                if (size > bestSize && archives.hasEnoughArchives && hasStartupConfig(disc, children, checkCancelled) &&
                    archives.matchesDisc {
                        checkCancelled()
                        disc.readHead(it, Cs2Archives.KIF_BYTES)
                    }
                ) {
                    best = GameRoot(directory, archives.needsFwp)
                    bestSize = size
                }
                if (depth == MAX_GAME_ROOT_DEPTH - 1) continue
                for (child in children) {
                    if (!child.isDirectory || isRedistributable(child) || !queued.add(child.extents.first().sector)) continue
                    if (queued.size > MAX_DIRECTORIES) throw DiscImageCorruptException("too many directories")
                    next.add(child)
                }
            }
            level = next
        }
        return best
    }

    private fun hasStartupConfig(disc: DiscImage, children: List<DiscEntry>, checkCancelled: () -> Unit): Boolean =
        children.filter { it.isDirectory && it.name.equals("config", ignoreCase = true) }.any { config ->
            checkCancelled()
            disc.list(config).any { !it.isDirectory && it.name.equals("startup.xml", ignoreCase = true) }
        }

    private class DiscFile(val path: String, val entry: DiscEntry)

    /** 安装器有时把 DLL 放在光盘根而非游戏目录。只复制指定文件，不执行安装器。 */
    private fun prepareFwp(disc: DiscImage, files: MutableList<DiscFile>): Cs2FwpRequirement {
        if (files.none { it.path.equals(FWP_DLL, ignoreCase = true) }) {
            val candidates = disc.list(disc.root).filter { !it.isDirectory && it.name.equals(FWP_DLL, ignoreCase = true) }
            if (candidates.size > 1) throw DiscImageCorruptException("duplicate FWP library")
            candidates.singleOrNull()?.let {
                disc.requireInside(it)
                files.add(DiscFile(FWP_DLL, it))
            }
        }
        return if (files.any { it.path.equals(FWP_DLL, ignoreCase = true) && it.entry.size > 0 }) {
            Cs2FwpRequirement.PASSWORD
        } else {
            Cs2FwpRequirement.PASSWORD_AND_DLL
        }
    }

    private fun collectFiles(disc: DiscImage, gameRoot: DiscEntry, checkCancelled: () -> Unit): MutableList<DiscFile> {
        val files = ArrayList<DiscFile>()
        val visited = HashSet<Long>()
        val paths = HashSet<String>()
        var records = 0
        fun visit(directory: DiscEntry, prefix: String, depth: Int) {
            checkCancelled()
            if (!visited.add(directory.extents.first().sector)) throw DiscImageCorruptException("directory loop")
            if (depth > MAX_TREE_DEPTH) throw DiscImageCorruptException("directory tree too deep")
            val children = disc.list(directory)
            // 递归期间各层列表同时在内存里，按目录记录总数限制。
            records += children.sumOf { it.extents.size }
            if (records > MAX_RECORDS) throw DiscImageCorruptException("too many entries")
            for (entry in children) {
                if (!isSafeName(entry.name)) throw DiscImageCorruptException("illegal file name")
                val path = prefix + entry.name
                if (entry.isDirectory) {
                    if (depth > 0 || !isRedistributable(entry)) visit(entry, "$path/", depth + 1)
                } else if (depth > 0 || !DISC_ONLY_FILE.matches(entry.name)) {
                    disc.requireInside(entry)
                    // 共享存储不区分大小写，重名文件会互相覆盖，游戏却显示提取成功。
                    if (!paths.add(path.lowercase(Locale.ROOT))) throw DiscImageCorruptException("duplicate file name")
                    files.add(DiscFile(path, entry))
                }
            }
        }
        visit(gameRoot, "", 0)
        return files
    }

    private fun extract(
        disc: DiscImage,
        files: List<DiscFile>,
        staging: File,
        total: Long,
        checkCancelled: () -> Unit,
        onProgress: (Long, Long) -> Unit,
    ) {
        var copied = 0L
        onProgress(0L, total)
        for (file in files) {
            checkCancelled()
            val output = File(staging, file.path)
            val parent = output.parentFile!!
            if (!parent.isDirectory && !parent.mkdirs()) throw IOException("cannot create directory")
            output.outputStream().use { stream ->
                disc.copyTo(file.entry, stream) { bytes ->
                    checkCancelled()
                    copied += bytes
                    onProgress(copied, total)
                }
            }
        }
    }

    /** 同名目录可能只是用户存放镜像的上级目录。固定备用名，重复导入仍拒绝覆盖。 */
    private fun outputName(outputRoot: File, image: File, title: String): String {
        val target = File(outputRoot, title)
        if (!target.isDirectory || !image.canonicalFile.toPath().startsWith(target.canonicalFile.toPath())) {
            return title
        }
        val children = target.listFiles() ?: return title
        for (config in children) {
            if (!config.name.equals("config", ignoreCase = true) || !config.isDirectory) continue
            val entries = config.listFiles() ?: return title
            if (entries.any { it.name.equals("startup.xml", ignoreCase = true) && it.isFile }) return title
        }
        val suffix = " (CatSystem2)"
        return (sanitizeFolderName(title, MAX_FOLDER_BYTES - suffix.length) ?: DEFAULT_FOLDER) + suffix
    }

    /** 安装脚本里的正式标题最适合刮削，没有时用镜像文件名。 */
    private fun folderName(disc: DiscImage, gameRoot: DiscEntry, image: File): String {
        val script = disc.list(gameRoot).firstOrNull { !it.isDirectory && it.name.equals("install.dfn", ignoreCase = true) }
        val title = script?.let { INSTALL_TITLE.find(String(disc.readHead(it, MAX_SCRIPT_BYTES), CP932)) }?.groupValues?.get(1)
        return title?.let { sanitizeFolderName(it) } ?: sanitizeFolderName(image.nameWithoutExtension) ?: DEFAULT_FOLDER
    }

    internal fun sanitizeFolderName(name: String, maxBytes: Int = MAX_FOLDER_BYTES): String? {
        // 每个字符至少一个字节，先按字符截短，避免对超长标题反复整串编码。
        var result = name.take(maxBytes).dropLastWhile(Char::isHighSurrogate)
            .map { if (it.isISOControl() || it in "\\/:*?\"<>|") ' ' else it }.joinToString("")
        while (result.toByteArray().size > maxBytes) {
            result = result.dropLast(if (result.length > 1 && result.last().isLowSurrogate()) 2 else 1)
        }
        return result.trim { it.isWhitespace() || it == '.' }.ifEmpty { null }
    }

    private fun isSafeName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.isISOControl() }

    private fun isRedistributable(entry: DiscEntry): Boolean = entry.name.equals("directx", ignoreCase = true)

    private const val MAX_SEARCH_DEPTH = 4
    private const val MAX_GAME_ROOT_DEPTH = 4
    private const val MAX_TREE_DEPTH = 16
    private const val MAX_RECORDS = 200_000
    private const val MAX_DIRECTORIES = 4096
    private const val FWP_DLL = "fwinstps.dll"
    private const val MAX_SCRIPT_BYTES = 64 * 1024
    private const val MAX_FOLDER_BYTES = 180
    private const val FREE_SPACE_HEADROOM = 64L * 1024 * 1024
    private const val STAGING_SUFFIX = ".tyn-extracting"
    private const val STAGING_MARKER = ".tyn-cs2-disc"
    private const val STAGING_CONTENT = "game"
    private const val DEFAULT_FOLDER = "CatSystem2"
    private const val PSP_SYSTEM_ID = "PSP GAME"
    private val IMAGE_EXTENSIONS = setOf("iso", "mdf")
    private val CP932: Charset = Charset.forName("windows-31j")
    private val INSTALL_TITLE = Regex("""^[ \t]*title[ \t]+"([^"\r\n]+)"""", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))

    /** 只在光盘上有用的文件：自动运行配置，以及 FrontWing 用来撑大盘面的 100 MiB 校验填充。 */
    private val DISC_ONLY_FILE = Regex("""autorun\.inf|check\d{2}\.dat""", RegexOption.IGNORE_CASE)
}
