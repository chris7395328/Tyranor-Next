package com.tyranor.next.core.engine.ocs2

import com.tyranor.next.core.diagnostics.AppDiagnosticOperation
import com.tyranor.next.core.diagnostics.AppDiagnostics
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

enum class Ocs2GameKeyKind(internal val field: String) {
    NAME_SEED("name_seed"),
    PASSPHRASE("passphrase"),
}

sealed interface Ocs2GameKeyState {
    data object Missing : Ocs2GameKeyState

    /** 文件存在但不符合 OCS2 的格式要求，启动加密游戏时会被引擎拒绝。 */
    data object Invalid : Ocs2GameKeyState

    /** 读不了游戏目录或文件，内容是否有效未知。 */
    data object Unreadable : Ocs2GameKeyState
    data class Present(
        val kind: Ocs2GameKeyKind?,
        val value: String,
        val fwpKey: String? = null,
    ) : Ocs2GameKeyState {
        /** 密钥材料不得进入日志。 */
        override fun toString(): String = "Present($kind)"
    }
}

/** 密钥文件未能修改的原因，文案由 UI 映射。 */
enum class Ocs2GameKeyError { INVALID_VALUE, ACCESS_DENIED, IO }

sealed interface Ocs2GameKeyResult {
    data object Success : Ocs2GameKeyResult
    data class Failed(val error: Ocs2GameKeyError) : Ocs2GameKeyResult
}

/**
 * 游戏根目录的 `game-key.json`：用户自备的封包名称密钥和 FrontWing 安装介质启动密码。
 * 格式契约见 ocs2 仓库的 `GAME_KEY_GUIDE.md`，这里的校验与引擎一致。
 */
internal object Ocs2GameKey {
    const val FILE_NAME = "game-key.json"
    private const val FWP_BYTES = 40
    private const val MAX_BYTES = 4096
    private const val MAX_SEED = 0xffff_ffffL
    private val CP932: Charset = Charset.forName("windows-31j")
    private val HEX_SEED = Regex("0[xX][0-9a-fA-F]{1,8}")
    private val DECIMAL_SEED = Regex("[0-9]{1,32}")

    // Android 的 org.json 会放过尾随内容、重复字段和无引号的值，引擎则一律拒绝，所以结构自己严格匹配。
    private const val JSON_SPACE = "[ \\t\\r\\n]*"
    private const val JSON_STRING = """"(?:[^"\\\x00-\x1f]|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+""""
    private const val JSON_MEMBER = "$JSON_SPACE($JSON_STRING)$JSON_SPACE:$JSON_SPACE($JSON_STRING|0|[1-9][0-9]*)$JSON_SPACE"
    private val KEY_FILE = Regex("$JSON_SPACE\\{$JSON_MEMBER,$JSON_MEMBER(?:,$JSON_MEMBER)?\\}$JSON_SPACE")

    fun read(gameDirectory: File): Ocs2GameKeyState {
        val path = File(gameDirectory, FILE_NAME).toPath()
        return try {
            when {
                !Files.exists(path, LinkOption.NOFOLLOW_LINKS) -> Ocs2GameKeyState.Missing
                !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_BYTES ->
                    Ocs2GameKeyState.Invalid
                else -> parse(Files.readAllBytes(path))
            }
        } catch (error: IOException) {
            recordFailure("READ_KEY", error)
            Ocs2GameKeyState.Unreadable
        } catch (error: SecurityException) {
            recordFailure("READ_KEY", error)
            Ocs2GameKeyState.Unreadable
        }
    }

    private fun parse(bytes: ByteArray): Ocs2GameKeyState {
        val text = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            return Ocs2GameKeyState.Invalid
        }
        val match = KEY_FILE.matchEntire(text) ?: return Ocs2GameKeyState.Invalid
        val members = mutableMapOf<String, String>()
        for (index in 1..5 step 2) {
            val name = match.groups[index]?.value ?: break
            val field = unquote(name)
            if (members.put(field, match.groupValues[index + 1]) != null) return Ocs2GameKeyState.Invalid
        }
        if (members.remove("format") != "1") return Ocs2GameKeyState.Invalid
        val fwpKey = members.remove("fwp_key")?.let {
            if (!it.startsWith('"')) return Ocs2GameKeyState.Invalid
            unquote(it)
        }
        val kind = Ocs2GameKeyKind.entries.singleOrNull { it.field in members }
        val raw = kind?.let { members.remove(it.field) }.orEmpty()
        if (members.isNotEmpty()) return Ocs2GameKeyState.Invalid
        val value = when {
            raw.startsWith('"') -> unquote(raw)
            kind == Ocs2GameKeyKind.PASSPHRASE -> return Ocs2GameKeyState.Invalid
            else -> raw
        }
        return if (validFields(kind, value, fwpKey)) {
            Ocs2GameKeyState.Present(kind, value, fwpKey)
        } else {
            Ocs2GameKeyState.Invalid
        }
    }

    /** [literal] 已确认是合法的 JSON 字符串。 */
    private fun unquote(literal: String): String = JSONArray("[$literal]").getString(0)

    /** 只记录异常类型与过滤后的栈，不含路径和密钥。 */
    private fun recordFailure(stage: String, error: Exception) =
        AppDiagnostics.record(AppDiagnosticOperation.CS2_DISC, stage, error = error)

    fun isValid(kind: Ocs2GameKeyKind, value: String): Boolean = when (kind) {
        Ocs2GameKeyKind.NAME_SEED ->
            HEX_SEED.matches(value) || (DECIMAL_SEED.matches(value) && value.toBigInteger() <= MAX_SEED.toBigInteger())
        Ocs2GameKeyKind.PASSPHRASE ->
            value.length in 1..MAX_BYTES && cp932Size(value) != null
    }

    fun isValidFwpKey(value: String): Boolean = value.length <= FWP_BYTES && cp932Size(value) == FWP_BYTES

    private fun validFields(kind: Ocs2GameKeyKind?, value: String, fwpKey: String?): Boolean {
        if (fwpKey != null && !isValidFwpKey(fwpKey)) return false
        return if (kind == null) value.isEmpty() && fwpKey != null else isValid(kind, value)
    }

    fun canSave(kind: Ocs2GameKeyKind?, value: String, fwpKey: String?): Boolean =
        validFields(kind, value, fwpKey) && encode(kind, value, fwpKey).size <= MAX_BYTES

    /** 写入密钥文件并替换旧文件；内容无效或写入失败时，旧文件保持不变。 */
    fun write(
        gameDirectory: File,
        kind: Ocs2GameKeyKind?,
        value: String,
        fwpKey: String? = null,
    ): Ocs2GameKeyResult {
        if (!canSave(kind, value, fwpKey)) return Ocs2GameKeyResult.Failed(Ocs2GameKeyError.INVALID_VALUE)
        var temporary: File? = null
        return try {
            val temp = File.createTempFile(".game-key", ".tmp", gameDirectory).also { temporary = it }
            temp.writeBytes(encode(kind, value, fwpKey))
            val target = File(gameDirectory, FILE_NAME).toPath()
            try {
                Files.move(temp.toPath(), target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target, StandardCopyOption.REPLACE_EXISTING)
            }
            Ocs2GameKeyResult.Success
        } catch (error: IOException) {
            failed("WRITE_KEY", error)
        } catch (error: SecurityException) {
            failed("WRITE_KEY", error)
        } finally {
            temporary?.delete()
        }
    }

    fun delete(gameDirectory: File): Ocs2GameKeyResult = try {
        Files.deleteIfExists(File(gameDirectory, FILE_NAME).toPath())
        Ocs2GameKeyResult.Success
    } catch (error: IOException) {
        failed("DELETE_KEY", error)
    } catch (error: SecurityException) {
        failed("DELETE_KEY", error)
    }

    private fun failed(stage: String, error: Exception): Ocs2GameKeyResult {
        recordFailure(stage, error)
        val denied = error is SecurityException || error is AccessDeniedException
        return Ocs2GameKeyResult.Failed(if (denied) Ocs2GameKeyError.ACCESS_DENIED else Ocs2GameKeyError.IO)
    }

    private fun encode(kind: Ocs2GameKeyKind?, value: String, fwpKey: String?): ByteArray =
        JSONObject().apply {
            put("format", 1)
            if (kind != null) put(kind.field, value)
            if (fwpKey != null) put("fwp_key", fwpKey)
        }.toString().toByteArray(Charsets.UTF_8)

    private fun cp932Size(value: String): Int? {
        if (value.any(Char::isISOControl)) return null
        return try {
            CP932.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(value)).remaining()
        } catch (_: CharacterCodingException) {
            null
        }
    }
}
