package com.tyranor.next.core.game.launch

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import com.core.engine.LaunchContract
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/**
 * OCS2（CatSystem2）启动侧私有文件契约：配置固定为 `filesDir/ocs2/launch.cfg`，按游戏 URI
 * 哈希隔离 `games/<hash>/{fes-settings,fes-saves,own-saves}`，失败回执固定为
 * `filesDir/ocs2/launch-error.txt`。
 *
 * 配置与文件操作只依赖 `File`，不读取 Android Context 或日志设施，JVM 可直接测试。
 * 写入使用同目录临时文件 + 原子替换；游戏目录只读，绝不作为输出位置。
 */
object Ocs2LaunchFiles {
    const val DIR_NAME = "ocs2"
    const val LAUNCH_CONFIG_NAME = "launch.cfg"
    const val LAUNCH_ERROR_NAME = "launch-error.txt"
    const val GAMES_DIR = "games"
    const val FES_SETTINGS_DIR = "fes-settings"
    const val FES_SAVES_DIR = "fes-saves"
    const val OWN_SAVES_DIR = "own-saves"

    internal const val MAX_ARGUMENTS = 64
    internal const val MAX_ARGUMENT_BYTES = 4096
    private const val GAME_HASH_BYTES = 8

    internal data class GameDirs(
        val data: File,
        val fesSettings: File,
        val fesSaves: File,
        val ownSaves: File,
    )

    fun runtimeDir(filesDir: File): File = File(filesDir, DIR_NAME)

    fun launchConfig(filesDir: File): File = File(runtimeDir(filesDir), LAUNCH_CONFIG_NAME)

    fun launchError(filesDir: File): File = File(runtimeDir(filesDir), LAUNCH_ERROR_NAME)

    /** 每个游戏独立的数据目录：`filesDir/ocs2/games/<sha256(uri) 前 8 字节 hex>`。 */
    fun gameDataDir(filesDir: File, gameIdentity: String): File =
        File(File(runtimeDir(filesDir), GAMES_DIR), gameHash(gameIdentity))

    internal fun gameDirs(filesDir: File, gameIdentity: String): GameDirs {
        val data = gameDataDir(filesDir, gameIdentity)
        return GameDirs(
            data = data,
            fesSettings = File(data, FES_SETTINGS_DIR),
            fesSaves = File(data, FES_SAVES_DIR),
            ownSaves = File(data, OWN_SAVES_DIR),
        )
    }

    internal fun gameHash(gameIdentity: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(gameIdentity.toByteArray(StandardCharsets.UTF_8))
        return digest.take(GAME_HASH_BYTES).joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }
    }

    /** `:ocs2` 独立宿主进程是否仍在运行；用于避免覆盖另一个正在运行游戏的 launch.cfg。 */
    internal fun isRunning(context: Context): Boolean? {
        val expected = context.packageName + ":ocs2"
        return try {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            manager?.runningAppProcesses?.takeIf { it.isNotEmpty() }?.any {
                it.processName == expected && it.uid == Process.myUid()
            }
        } catch (cancelled: java.util.concurrent.CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            null // 系统暂时无法提供进程列表，不代表旧宿主已经退出。
        }
    }

    internal fun isCanonicalUuid(value: String): Boolean =
        runCatching { UUID.fromString(value).toString() }.getOrNull() == value

    internal fun hasControlCharacters(value: String): Boolean = value.any(Char::isISOControl)

    /**
     * 纯函数：校验字段并生成 UTF-8 配置文本；任何控制字符、空值、非规范 UUID、参数条数/
     * 单参数长度或总长度超出冻结契约（4096 字节）时返回 null。
     */
    internal fun buildLaunchConfigText(
        token: String,
        gameDir: String,
        rootUri: String,
        settingsDir: String,
        saveDir: String,
        ownSaveDir: String,
    ): String? {
        val bytes = buildLaunchConfigBytes(token, gameDir, rootUri, settingsDir, saveDir, ownSaveDir)
            ?: return null
        return String(bytes, StandardCharsets.UTF_8)
    }

    internal fun buildLaunchConfigBytes(
        token: String,
        gameDir: String,
        rootUri: String,
        settingsDir: String,
        saveDir: String,
        ownSaveDir: String,
    ): ByteArray? {
        if (!isCanonicalUuid(token)) return null
        val values = listOf(gameDir, rootUri, settingsDir, saveDir, ownSaveDir)
        if (values.any { it.isEmpty() || hasControlCharacters(it) }) return null
        val arguments = listOf(
            "--game-dir", gameDir,
            "--fes-boot",
            "--fes-settings-dir", settingsDir,
            "--fes-save-dir", saveDir,
            "--own-save-dir", ownSaveDir,
        )
        if (arguments.size > MAX_ARGUMENTS) return null
        if (arguments.any { it.toByteArray(StandardCharsets.UTF_8).size > MAX_ARGUMENT_BYTES }) return null
        val text = buildString {
            append("token=").append(token).append('\n')
            append("game_dir=").append(gameDir).append('\n')
            append("root_uri=").append(rootUri).append('\n')
            append("settings_dir=").append(settingsDir).append('\n')
            append("save_dir=").append(saveDir).append('\n')
            append("own_save_dir=").append(ownSaveDir).append('\n')
            for (argument in arguments) {
                append("arg=").append(argument).append('\n')
            }
        }
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > LaunchContract.OCS2_LAUNCH_CONFIG_MAX_BYTES) return null
        return bytes
    }

    /**
     * 生成一次性 UUID 令牌并写入启动配置；成功返回令牌，任何目录/校验/写入失败返回 null。
     */
    fun write(
        filesDir: File,
        gameIdentity: String,
        gameDirectory: File,
        rootUri: String,
    ): String? {
        val token = UUID.randomUUID().toString()
        return if (writeWithToken(filesDir, gameIdentity, gameDirectory, rootUri, token)) token else null
    }

    /** 使用指定令牌写入配置；供适配器/测试固定令牌时复用同一校验与原子写入路径。 */
    internal fun writeWithToken(
        filesDir: File,
        gameIdentity: String,
        gameDirectory: File,
        rootUri: String,
        token: String,
    ): Boolean {
        // Android exposes the app data directory through aliases such as /data/user/0
        // (a symlink in the app process mount namespace); ocs2 rejects symlinked save
        // ancestors, so hand it canonical paths.
        val canonicalFilesDir = runCatching { filesDir.canonicalFile }.getOrNull() ?: return false
        val canonicalGameDirectory = runCatching { gameDirectory.canonicalFile }.getOrNull()
            ?: return false
        if (!canonicalGameDirectory.isDirectory || !canonicalGameDirectory.canRead()) return false
        val gameDirPath = canonicalGameDirectory.path
        if (hasControlCharacters(gameDirPath)) return false
        val dirs = ensureGameDirs(canonicalFilesDir, gameIdentity) ?: return false
        val bytes = buildLaunchConfigBytes(
            token = token,
            gameDir = gameDirPath,
            rootUri = rootUri,
            settingsDir = dirs.fesSettings.path,
            saveDir = dirs.fesSaves.path,
            ownSaveDir = dirs.ownSaves.path,
        ) ?: return false
        val target = launchConfig(canonicalFilesDir)
        val parent = target.parentFile ?: return false
        var temporary: File? = null
        return try {
            if (!parent.isDirectory && !parent.mkdirs()) return false
            val temp = File.createTempFile("launch.cfg.", ".tmp", parent)
            temporary = temp
            temp.writeBytes(bytes)
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            if (!target.isFile || target.length() != bytes.size.toLong()) return false
            temp.delete()
            launchError(canonicalFilesDir).delete()
            true
        } catch (_: Exception) {
            false
        } finally {
            runCatching { temporary?.delete() }
        }
    }

    internal fun ensureGameDirs(filesDir: File, gameIdentity: String): GameDirs? {
        val dirs = gameDirs(filesDir, gameIdentity)
        return try {
            for (directory in listOf(dirs.data, dirs.fesSettings, dirs.fesSaves, dirs.ownSaves)) {
                if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) return null
                if (!directory.isDirectory) return null
            }
            dirs
        } catch (_: SecurityException) {
            null
        }
    }
}
