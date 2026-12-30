package com.tyranor.next.core.engine.builtin

import com.core.engine.LaunchContract
import com.tyranor.next.core.engine.EngineType
import com.tyranor.next.core.game.launch.KrWgpu3Output
import com.tyranor.next.core.game.launch.krFontLaunchExtras
import com.tyranor.next.core.settings.EngineSettingsStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** KIRIKIRI 内核/版本宿主选择、krkrwgpu3 参数与字体 extra 装配的独立回归。 */
class KirikiriHostSelectionTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val kirikiroid134 = "com.akira.tyranoemu.remote.Kirikiroid134"
    private val kirikiroid139 = "com.akira.tyranoemu.remote.Kirikiroid139"
    private val krkrwgpu3 = "com.core.krkrwgpu3.KrkrWgpu3Activity"

    @Test
    fun krkrwgpu3KernelOverridesBothKirikiri2Versions() {
        for (version in listOf("1.3.4", "1.3.9", "auto", "")) {
            assertEquals("version=$version", krkrwgpu3, krHostActivity(EngineSettingsStore.KERNEL_KRKRWGPU3, version).name)
        }
        assertEquals(krkrwgpu3, krHostActivity(EngineSettingsStore.KERNEL_KRKRWGPU3, EngineSettingsStore.KR_134).name)
    }

    @Test
    fun kirikiri2KernelSelects134OnlyForExact134Otherwise139() {
        assertEquals(kirikiroid134, krHostActivity(EngineSettingsStore.KERNEL_KIRIKIRI2, EngineSettingsStore.KR_134).name)
        assertEquals(kirikiroid139, krHostActivity(EngineSettingsStore.KERNEL_KIRIKIRI2, "1.3.9").name)
        assertEquals(kirikiroid139, krHostActivity(EngineSettingsStore.KERNEL_KIRIKIRI2, "auto").name)
        assertEquals(kirikiroid139, krHostActivity(EngineSettingsStore.KERNEL_KIRIKIRI2, "").name)
        assertEquals(kirikiroid134, krHostActivity("unknown-kernel", EngineSettingsStore.KR_134).name)
        assertEquals(kirikiroid139, krHostActivity("unknown-kernel", "1.3.9").name)
    }

    @Test
    fun engineVersionExtraMapsOnly134AndFallsBackTo139() {
        assertEquals("1.3.4", krEngineVersionExtra(EngineSettingsStore.KR_134))
        assertEquals("1.3.9", krEngineVersionExtra("1.3.9"))
        assertEquals("1.3.9", krEngineVersionExtra("auto"))
        assertEquals("1.3.9", krEngineVersionExtra(""))
        assertEquals("1.3.9", krEngineVersionExtra("unknown"))
    }

    @Test
    fun krkrwgpu3ArgsKeepEntryAndRendererThenAppendReachableSaveDir() {
        val existing = temporary.newFolder("existing-savedata")
        assertEquals(
            listOf("game/data.xp3", "-render=wgpu", "-savedir=${existing.absolutePath}"),
            buildKrkrWgpu3Args("game/data.xp3", KrWgpu3Output.resolve("auto"), existing),
        )
        assertEquals(
            listOf("game/data.xp3", "-render=software"),
            buildKrkrWgpu3Args("game/data.xp3", KrWgpu3Output.resolve(" software "), null),
        )

        val missing = File(temporary.root, "nested/savedata")
        val missingArgs = buildKrkrWgpu3Args("game/startup.tjs", KrWgpu3Output.resolve("vulkan"), missing)
        assertFalse("args builder must not create files", missing.exists())
        assertEquals(
            listOf("game/startup.tjs", "-render=wgpu"),
            missingArgs,
        )
        val nested = File(temporary.root, "nested-prepare/savedata")
        assertTrue(nested.mkdirs())
        val preparedArgs = buildKrkrWgpu3Args("game/startup.tjs", KrWgpu3Output.resolve("vulkan"), nested)
        assertEquals(
            listOf("game/startup.tjs", "-render=wgpu", "-savedir=${nested.absolutePath}"),
            preparedArgs,
        )
    }

    @Test
    fun krkrwgpu3ArgsOmitSaveDirWhenDirectoryCannotBeCreated() {
        val blocker = temporary.newFile("blocker")
        val blocked = File(blocker, "savedata")
        val args = buildKrkrWgpu3Args("game/data.xp3", KrWgpu3Output.resolve("software"), blocked)
        assertEquals(listOf("game/data.xp3", "-render=software"), args)
        assertFalse(blocked.exists())
    }

    @Test
    fun registryPlansMatchKernelVariantsAndIdentity() {
        assertTrue(EngineType.KIRIKIRI in BuiltinEngineRegistry.migrated)
        assertTrue(BuiltinEngineRegistry.migrated.getValue(EngineType.KIRIKIRI) is KirikiriAdapter)
        assertEquals(20, BuiltinEngineRegistry.migrated.size)

        val defaultPlan = requireNotNull(BuiltinEngineRegistry.resolve(EngineType.KIRIKIRI))
        assertEquals(kirikiroid139, defaultPlan.activity.name)
        assertEquals(null, defaultPlan.pack)
        assertFalse(defaultPlan.optionalPack)

        val v134 = requireNotNull(BuiltinEngineRegistry.resolve(EngineType.KIRIKIRI, EngineSettingsStore.KR_134))
        assertEquals(kirikiroid134, v134.activity.name)
        assertEquals(null, v134.pack)
        assertFalse(v134.optionalPack)

        val v139 = requireNotNull(BuiltinEngineRegistry.resolve(EngineType.KIRIKIRI, "1.3.9"))
        assertEquals(kirikiroid139, v139.activity.name)

        val wgpu3 = requireNotNull(
            BuiltinEngineRegistry.resolve(EngineType.KIRIKIRI, EngineSettingsStore.KERNEL_KRKRWGPU3),
        )
        assertEquals(krkrwgpu3, wgpu3.activity.name)
        assertEquals("krkrwgpu3", wgpu3.pack)
        assertFalse(wgpu3.optionalPack)

        for (plan in listOf(defaultPlan, v134, v139, wgpu3)) {
            assertEquals(
                BuiltinEngineRegistry.Identity(BuiltinEngineRegistry.Role.GAME, EngineType.KIRIKIRI),
                BuiltinEngineRegistry.identify(plan.activity, plan.discriminator),
            )
        }
    }

    @Test
    fun fontLaunchExtrasKeepOrderingAndBooleanTypes() {
        val global = krFontLaunchExtras("", false, false, false, "", false)
        assertEquals(
            listOf(
                LaunchContract.DEFAULT_FONT to "",
                LaunchContract.FONT_GLOBAL_DEFAULT to "",
                LaunchContract.FORCE_DEFAULT_FONT to false,
                LaunchContract.FONT_GLOBAL_FORCE to false,
            ),
            global,
        )
        assertTrue(global.single { it.first == LaunchContract.FORCE_DEFAULT_FONT }.second is Boolean)

        val scoped = krFontLaunchExtras("/g.ttf", true, true, true, "/global.ttf", true)
        assertEquals(
            listOf(
                LaunchContract.DEFAULT_FONT to "/g.ttf",
                LaunchContract.FONT_GLOBAL_DEFAULT to "/global.ttf",
                LaunchContract.FONT_SCOPE_DEFAULT to LaunchContract.SCOPE_GAME,
                LaunchContract.FORCE_DEFAULT_FONT to true,
                LaunchContract.FONT_GLOBAL_FORCE to true,
                LaunchContract.FONT_SCOPE_FORCE to LaunchContract.SCOPE_GAME,
            ),
            scoped,
        )
        assertTrue(scoped.single { it.first == LaunchContract.FONT_GLOBAL_FORCE }.second is Boolean)
    }

    @Test
    fun krkrwgpu3ExtraArgsAndSteamLanguageResolutionHandleKrkrSteamAndCf() {
        val root = temporary.newFolder("hxv4-game")
        val pluginDir = File(root, "plugin").apply { assertTrue(mkdirs()) }
        File(pluginDir, "krkrsteam.dll").writeText("stub")
        File(root, "SteamConfig.ini").writeText("[Steam]\r\nLanguage = english\r\n")
        File(root, "lapla.cf").writeText(
            """
            # comment
            vomstyle="layer"
            wheel="message"
            readencoding="Shift_JIS"
            savedir="bad/override"
            render="vulkan"
            datapath="ignored"
            """.trimIndent(),
        )

        val autoLang = resolveKrSteamLanguage(root, EngineSettingsStore.KR_PATCH_OVERLAY_AUTO, null) { Charsets.UTF_8 }
        assertEquals("schinese", autoLang)
        val offLang = resolveKrSteamLanguage(root, EngineSettingsStore.KR_PATCH_OVERLAY_OFF, null) { Charsets.UTF_8 }
        assertEquals("english", offLang)
        val cfArgs = collectSafeKrCfArgs(root, File(root, "data.xp3").absolutePath) { Charsets.UTF_8 }
        assertEquals(listOf("-vomstyle=layer", "-wheel=message", "-readencoding=Shift_JIS"), cfArgs)

        val args = buildKrkrWgpu3Args(
            "game/data.xp3",
            KrWgpu3Output.resolve("auto"),
            null,
            listOf("-steamlang=$autoLang") + cfArgs,
        )
        assertEquals(
            listOf(
                "game/data.xp3",
                "-render=wgpu",
                "-steamlang=schinese",
                "-vomstyle=layer",
                "-wheel=message",
                "-readencoding=Shift_JIS",
            ),
            args,
        )
        assertTrue("SteamConfig.ini" in bridge.KrSafMirror.BOOTSTRAP_FILE_NAMES)

        val quotedRoot = temporary.newFolder("hxv4-quoted")
        File(quotedRoot, "SteamConfig.ini").writeText("[Steam]\r\nLanguage = \"english\"\r\n")
        File(quotedRoot, "game.cf").writeText(
            """
            --datapath=/bad
            --savedir=/bad
            --arcdelim=bad
            --startup=bad.tjs
            -wheel="message"
            """.trimIndent(),
        )
        assertEquals(
            "english",
            resolveKrSteamLanguage(quotedRoot, EngineSettingsStore.KR_PATCH_OVERLAY_OFF, null) { Charsets.UTF_8 },
        )
        assertEquals(
            listOf("-wheel=message"),
            collectSafeKrCfArgs(quotedRoot, File(quotedRoot, "data.xp3").absolutePath) { Charsets.UTF_8 },
        )

        val nonSteamRoot = temporary.newFolder("non-steam-ds")
        File(nonSteamRoot, "ds.ini").writeText("Language=japanese\r\n")
        assertEquals(
            null,
            resolveKrSteamLanguage(nonSteamRoot, EngineSettingsStore.KR_PATCH_OVERLAY_AUTO, null) { Charsets.UTF_8 },
        )

        val tchineseRoot = temporary.newFolder("hxv4-tchinese")
        File(tchineseRoot, "steamconfig.ini").writeText("[Steam]\r\nLanguage = 繁體中文 ; comment\r\n")
        assertEquals(
            "tchinese",
            resolveKrSteamLanguage(tchineseRoot, EngineSettingsStore.KR_PATCH_OVERLAY_AUTO, null) { Charsets.UTF_8 },
        )
        assertEquals(
            "schinese",
            resolveKrSteamLanguage(tchineseRoot, EngineSettingsStore.KR_PATCH_OVERLAY_FORCE, null) { Charsets.UTF_8 },
        )
        assertEquals(
            "tchinese",
            resolveKrSteamLanguage(tchineseRoot, EngineSettingsStore.KR_PATCH_OVERLAY_OFF, null) { Charsets.UTF_8 },
        )

        val emuRoot = temporary.newFolder("hxv4-emu-plugin")
        val emuPlugin = File(emuRoot, "Plugin").apply { assertTrue(mkdirs()) }
        File(emuPlugin, "STEAM_EMU.INI").writeText("[Settings]\r\nLanguage=\"ja-JP\"\r\n")
        assertEquals(
            "japanese",
            resolveKrSteamLanguage(emuRoot, EngineSettingsStore.KR_PATCH_OVERLAY_AUTO, null) { Charsets.UTF_8 },
        )

        val forceLangRoot = temporary.newFolder("hxv4-force-lang")
        val steamSettings = File(forceLangRoot, "Steam_Settings").apply { assertTrue(mkdirs()) }
        File(steamSettings, "force_language.txt").writeText("# comment\r\nSimplified Chinese\r\n")
        assertEquals(
            "schinese",
            resolveKrSteamLanguage(forceLangRoot, EngineSettingsStore.KR_PATCH_OVERLAY_AUTO, null) { Charsets.UTF_8 },
        )

        assertEquals("schinese", normalizeKrSteamLanguage("简体中文"))
        assertEquals("schinese", normalizeKrSteamLanguage("zh-CN"))
        assertEquals("tchinese", normalizeKrSteamLanguage("zh_TW"))
        assertEquals("japanese", normalizeKrSteamLanguage("ja-JP"))
        assertEquals("english", normalizeKrSteamLanguage("en-US"))
        assertEquals("koreana", normalizeKrSteamLanguage("ko-KR"))

        val bomFlatRoot = temporary.newFolder("hxv4-bom-flat")
        File(bomFlatRoot, "SteamConfig.ini").writeBytes(
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                "Language=tchinese\r\n".toByteArray(Charsets.UTF_8),
        )
        assertEquals(
            "tchinese",
            resolveKrSteamLanguage(bomFlatRoot, EngineSettingsStore.KR_PATCH_OVERLAY_AUTO, null) { Charsets.UTF_8 },
        )

        val blankFirstRoot = temporary.newFolder("hxv4-blank-first")
        File(blankFirstRoot, "SteamConfig.ini").writeText("Language= ; empty\r\nLanguage=japanese\r\n")
        assertEquals(
            "japanese",
            resolveKrSteamLanguage(blankFirstRoot, EngineSettingsStore.KR_PATCH_OVERLAY_AUTO, null) { Charsets.UTF_8 },
        )

        val bomForceRoot = temporary.newFolder("hxv4-bom-force")
        val bomSteamSettings = File(bomForceRoot, "steam_settings").apply { assertTrue(mkdirs()) }
        File(bomSteamSettings, "force_language.txt").writeText("\uFEFFtchinese\r\n")
        assertEquals(
            "tchinese",
            resolveKrSteamLanguage(bomForceRoot, EngineSettingsStore.KR_PATCH_OVERLAY_AUTO, null) { Charsets.UTF_8 },
        )
    }

    @Test
    fun collectSafeKrCfArgsDecodesKirikiriHexEscapesAndSkipsDangerousKeys() {
        val root = temporary.newFolder("hxv4-hex-cf")
        File(root, "lapla.cf").writeText(
            """
            datapath="\x24\x28\x61\x70\x70\x64\x61\x74\x61\x70\x61\x74\x68\x29\x2f\x50\x75\x72\x70\x6c\x65"
            vomstyle="\x6C\x61\x79\x65\x72"
            wheel="\x6D\x65\x73\x73\x61\x67\x65"
            steam="\x79\x65\x73"
            title="\x3042"
            esc="a\\b\"c\'d\te"
            bad="\xZZ\x"
            nul="a\x00g"
            nul2="a\x00\x62"
            sur="\xD83D\xDE00"
            readencoding=Shift_JIS
            custom=foo\x61
            win="C:\dir\file"
            single='\x61\X42'
            crlf="a\nb\rc"
            trail="abc\"
            trailbs="abc\\"
            empty=""
            lonehi="\xD83D"
            lonelo="\xDE00"
            split="\xD83D\x00\xDE00"
            fullwidth="\x１\xａ"
            """.trimIndent(),
        )

        val cfArgs = collectSafeKrCfArgs(root, File(root, "data.xp3").absolutePath) { Charsets.UTF_8 }
        assertEquals(
            listOf(
                "-vomstyle=layer",
                "-wheel=message",
                "-steam=yes",
                "-title=あ",
                "-esc=a\\b\"c'd\te",
                "-bad=\\xZZ\\x",
                "-nul=ag",
                "-nul2=ab",
                "-sur=😀",
                "-readencoding=Shift_JIS",
                "-custom=foo\\x61",
                "-win=C:\\dir\\file",
                "-single=aB",
                "-crlf=a\nb\rc",
                "-trail=abc\\",
                "-trailbs=abc\\",
                "-empty=",
                "-lonehi=\uFFFD",
                "-lonelo=\uFFFD",
                "-split=\uFFFD\uFFFD",
                "-fullwidth=\\x１\\xａ",
            ),
            cfArgs,
        )
    }
}
