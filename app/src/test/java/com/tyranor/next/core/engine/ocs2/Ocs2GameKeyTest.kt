package com.tyranor.next.core.engine.ocs2

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class Ocs2GameKeyTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file get() = File(folder.root, Ocs2GameKey.FILE_NAME)

    @Test
    fun roundTripsFwpAloneAndWithEitherNameKey() {
        val password = " " + "あ".repeat(19) + " "
        for ((kind, value) in listOf(
            Ocs2GameKeyKind.NAME_SEED to "42",
            Ocs2GameKeyKind.PASSPHRASE to " test ",
            null to "",
        )) {
            assertEquals(Ocs2GameKeyResult.Success, Ocs2GameKey.write(folder.root, kind, value, password))
            val json = JSONObject(file.readText())
            assertEquals(setOfNotNull("format", "fwp_key", kind?.field), json.keys().asSequence().toSet())
            assertEquals(password, json.getString("fwp_key"))
            val state = Ocs2GameKey.read(folder.root)
            assertEquals(Ocs2GameKeyState.Present(kind, value, password), state)
            assertFalse(state.toString().contains(password))
        }
    }

    @Test
    fun validatesCombinedFileSizeAndFwpBytesBeforeReplacingFile() {
        val password = "x".repeat(40)
        file.writeText("""{"fwp_key":"$password","name_seed":42,"format":1}""")
        val original = file.readText()
        assertEquals(Ocs2GameKeyState.Present(Ocs2GameKeyKind.NAME_SEED, "42", password), Ocs2GameKey.read(folder.root))
        val invalid = Ocs2GameKeyResult.Failed(Ocs2GameKeyError.INVALID_VALUE)
        for (bad in listOf(
            "", "x".repeat(39), "x".repeat(41), "あ".repeat(21),
            "x".repeat(39) + "\n", "x".repeat(39) + "😀",
        )) {
            assertEquals(invalid, Ocs2GameKey.write(folder.root, Ocs2GameKeyKind.NAME_SEED, "1", bad))
        }
        assertEquals(invalid, Ocs2GameKey.write(folder.root, null, ""))
        val longPhrase = "a".repeat(4050)
        assertEquals(invalid, Ocs2GameKey.write(folder.root, Ocs2GameKeyKind.PASSPHRASE, longPhrase, password))
        assertEquals(original, file.readText())
        assertEquals(Ocs2GameKeyResult.Success, Ocs2GameKey.write(folder.root, Ocs2GameKeyKind.PASSPHRASE, longPhrase))
        assertEquals(Ocs2GameKeyState.Present(Ocs2GameKeyKind.PASSPHRASE, longPhrase), Ocs2GameKey.read(folder.root))
    }

    @Test
    fun rejectsMalformedFwpFilesEvenWithAValidNameKey() {
        val password = "x".repeat(40)
        for (fields in listOf(
            """"fwp_key":1""",
            """"fwp_key":"","name_seed":1""",
            """"fwp_key":"$password","fwp\u005fkey":"$password"""",
            """"fwp_key":"$password","other":1""",
            """"fwp_key":"$password","name_seed":1,"passphrase":"a"""",
        )) {
            file.writeText("""{"format":1,$fields}""")
            assertEquals(Ocs2GameKeyState.Invalid, Ocs2GameKey.read(folder.root))
        }
    }

    @Test
    fun writesTheDocumentedFormatAndReadsItBack() {
        assertEquals(Ocs2GameKeyState.Missing, Ocs2GameKey.read(folder.root))
        for ((kind, value) in listOf(
            Ocs2GameKeyKind.NAME_SEED to "0x1234abcd",
            Ocs2GameKeyKind.NAME_SEED to "4294967295",
            Ocs2GameKeyKind.PASSPHRASE to " 魔界\"天使\\ ",
        )) {
            assertEquals(Ocs2GameKeyResult.Success, Ocs2GameKey.write(folder.root, kind, value))
            val json = JSONObject(file.readText())
            assertEquals(setOf("format", kind.field), json.keys().asSequence().toSet())
            assertEquals(1, json.get("format"))
            assertEquals(value, json.get(kind.field))
            assertEquals(Ocs2GameKeyState.Present(kind, value), Ocs2GameKey.read(folder.root))
            assertEquals(listOf(Ocs2GameKey.FILE_NAME), folder.root.list()!!.toList())
        }
        assertEquals(Ocs2GameKeyResult.Success, Ocs2GameKey.delete(folder.root))
        assertEquals(Ocs2GameKeyState.Missing, Ocs2GameKey.read(folder.root))
    }

    @Test
    fun rejectsKeysTheEngineWouldRefuseAndKeepsTheOldFile() {
        val invalid = Ocs2GameKeyResult.Failed(Ocs2GameKeyError.INVALID_VALUE)
        assertEquals(Ocs2GameKeyResult.Success, Ocs2GameKey.write(folder.root, Ocs2GameKeyKind.NAME_SEED, "1"))
        for (seed in listOf("", "1234abcd", "0x", "0x123456789", "4294967296", "-1", "1 ")) {
            assertEquals(seed, invalid, Ocs2GameKey.write(folder.root, Ocs2GameKeyKind.NAME_SEED, seed))
        }
        for (passphrase in listOf("", "a\nb", "a\u0085", "한국어", "😀", "a".repeat(4096))) {
            assertEquals(passphrase, invalid, Ocs2GameKey.write(folder.root, Ocs2GameKeyKind.PASSPHRASE, passphrase))
        }
        assertEquals(Ocs2GameKeyState.Present(Ocs2GameKeyKind.NAME_SEED, "1"), Ocs2GameKey.read(folder.root))
    }

    @Test
    fun readsIntegerSeedsAndFlagsInvalidFiles() {
        file.writeText("""{"format":1,"name_seed":305441741}""")
        assertEquals(Ocs2GameKeyState.Present(Ocs2GameKeyKind.NAME_SEED, "305441741"), Ocs2GameKey.read(folder.root))
        file.writeText("""{ "pass\u0070hrase" : "a\"b" , "format" : 1 }""")
        assertEquals(Ocs2GameKeyState.Present(Ocs2GameKeyKind.PASSPHRASE, "a\"b"), Ocs2GameKey.read(folder.root))
        for (text in listOf(
            "", "[]", """{"format":1}""", """{"name_seed":1}""", """{"format":2,"name_seed":1}""",
            """{"format":1,"name_seed":1,"passphrase":"a"}""", """{"format":1,"name_seed":1,"x":1}""",
            """{"format":1,"name_seed":1} x""", """{"format":1,"name_seed":1,"name_seed":2}""",
            """{"format":1,"name_seed":0x12}""", "\uFEFF{\"format\":1,\"name_seed\":1}",
            """{"format":1,"name_seed":-1}""", """{"format":1,"passphrase":1}""",
        )) {
            file.writeText(text)
            assertEquals(text, Ocs2GameKeyState.Invalid, Ocs2GameKey.read(folder.root))
        }
    }

    @Test
    fun reportsWriteAndDeleteFailures() {
        val failed = Ocs2GameKeyResult.Failed(Ocs2GameKeyError.IO)
        assertEquals(failed, Ocs2GameKey.write(File(folder.root, "missing"), Ocs2GameKeyKind.NAME_SEED, "1"))
        // 同名非空目录既不能替换也不能删除。
        File(file, "child").mkdirs()
        assertEquals(failed, Ocs2GameKey.delete(folder.root))
        assertEquals(listOf(Ocs2GameKey.FILE_NAME), folder.root.list()!!.toList())
    }

    @Test
    fun stateDoesNotExposeTheKeyInText() {
        assertFalse(Ocs2GameKeyState.Present(Ocs2GameKeyKind.PASSPHRASE, "secret").toString().contains("secret"))
    }
}
