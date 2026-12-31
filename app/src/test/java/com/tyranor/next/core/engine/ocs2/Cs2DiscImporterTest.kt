package com.tyranor.next.core.engine.ocs2

import com.tyranor.next.core.engine.EngineType
import com.tyranor.next.core.engine.ocs2.TestDiscImage.Companion.catSystem2
import com.tyranor.next.core.engine.ocs2.TestDiscImage.Companion.kif
import com.tyranor.next.core.engine.ocs2.TestDiscImage.Companion.withBytes
import com.tyranor.next.core.game.scan.EngineScanner
import com.tyranor.next.core.unpack.DiscEntry
import com.tyranor.next.core.unpack.DiscImage
import com.tyranor.next.core.unpack.DiscImageCorruptException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class Cs2DiscImporterTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun outputNames() = folder.root.list()!!.filterNot { it.endsWith(".iso") || it.endsWith(".mdf") }

    @Test
    fun sameNamedImageContainerUsesStableSiblingWithoutOverwriting() {
        val source = folder.newFolder("初恋 テスト", "Disc1")
        val bytes = catSystem2().build()
        val image = source.resolve("game.iso").withBytes(bytes)
        val result = Cs2DiscImporter.import(image, folder.root)
        assertEquals("初恋 テスト (CatSystem2)", result.folderName)
        val game = folder.root.resolve(result.folderName!!)
        assertEquals(EngineType.CATSYSTEM2, EngineScanner.detectEngine(game).engine)
        assertArrayEquals(bytes, image.readBytes())
        assertEquals(Cs2DiscError.TARGET_EXISTS, Cs2DiscImporter.import(image, folder.root).error)
    }

    @Test
    fun alreadyExtractedFolderContainingItsImageStillBlocksImport() {
        val source = folder.newFolder("初恋 テスト")
        source.resolve("CONFIG").mkdir()
        source.resolve("CONFIG/STARTUP.XML").createNewFile()
        val image = source.resolve("game.iso").withBytes(catSystem2().build())
        assertEquals(Cs2DiscError.TARGET_EXISTS, Cs2DiscImporter.import(image, folder.root).error)
    }

    @Test
    fun extractsUdfMediaAndRejectsIncompleteOrUnallocatedData() {
        val bytes = testUdfImage()
        val image = folder.newFile("udf.mdf").withBytes(bytes)
        val result = Cs2DiscImporter.import(image, folder.root)
        assertEquals(Cs2FwpRequirement.PASSWORD_AND_DLL, result.fwpRequirement)
        val game = folder.root.resolve("udf")
        assertArrayEquals(ByteArray(2050).apply { this[2049] = 42 }, game.resolve("scene.int.FWP").readBytes())
        assertTrue(game.resolve("画像.int").isFile)
        assertEquals(EngineType.CATSYSTEM2, EngineScanner.detectEngine(game).engine)
        val truncated = folder.newFile("short.iso").withBytes(bytes.copyOf(259 * TestDiscImage.SECTOR))
        val invalid = folder.newFile("invalid.iso").withBytes(testUdfImage(invalidReference = true))
        for (bad in listOf(truncated, invalid)) {
            assertEquals(Cs2DiscError.CORRUPTED, Cs2DiscImporter.import(bad, folder.root).error)
        }
    }

    @Test
    fun extractsFrontWingMediaAndFindsLibraryAtDiscRoot() {
        val media = ByteArray(4000) { 7 }
        val library = byteArrayOf(1, 2, 3)
        val disc = TestDiscImage().file("setup/config/startup.xml", byteArrayOf(1))
            .file("setup/a.INT.FWP", media).file("setup/b.int.fwp", media)
            .file("FWINSTPS.DLL", library)
        val image = folder.newFile("FrontWing.iso").withBytes(disc.build())
        assertTrue(EngineScanner.romGamesForFile(arrayOf(image), null).isEmpty())
        val outcome = Cs2DiscImporter.import(image, folder.root)
        assertEquals(Cs2FwpRequirement.PASSWORD, outcome.fwpRequirement)
        val game = folder.root.resolve("FrontWing")
        assertArrayEquals(media, game.resolve("a.INT.FWP").readBytes())
        assertArrayEquals(library, game.resolve("fwinstps.dll").readBytes())
        assertEquals(EngineType.CATSYSTEM2, EngineScanner.detectEngine(game).engine)
    }

    @Test
    fun mixedMediaReportsMissingDllAndInstalledArchiveTakesPriority() {
        val disc = TestDiscImage().file("config/startup.xml", byteArrayOf(1))
            .file("a.int", kif(12)).file("b.int.FWP", ByteArray(8))
        val image = folder.newFile("mixed.mdf").withBytes(disc.buildRaw(2352, 16))
        val result = Cs2DiscImporter.import(image, folder.root)
        assertEquals(Cs2FwpRequirement.PASSWORD_AND_DLL, result.fwpRequirement)
        assertEquals(EngineType.CATSYSTEM2, EngineScanner.detectEngine(folder.root.resolve("mixed")).engine)
        val installed = folder.newFile("installed.iso").withBytes(disc.file("B.INT", kif(20)).build())
        assertEquals(Cs2DiscOutcome("installed.iso", "installed"), Cs2DiscImporter.import(installed, folder.root))
        val game = folder.root.resolve("installed")
        assertTrue(game.resolve("b.int.FWP").isFile)
        assertEquals(EngineType.CATSYSTEM2, EngineScanner.detectEngine(game).engine)
    }

    @Test
    fun duplicateArchiveDoesNotInflateDiscCountAndPspKeepsItsSystemId() {
        val disc = TestDiscImage().file("config/startup.xml", byteArrayOf(1))
            .file("scene.int", kif(20)).file("SCENE.INT.FWP", ByteArray(10))
        assertFalse(Cs2DiscImporter.isCatSystem2Image(folder.newFile("single.iso").withBytes(disc.build())))
        val psp = TestDiscImage(systemId = "PSP GAME").file("config/startup.xml", byteArrayOf(1))
            .file("scene.int.FWP", ByteArray(10)).file("bgm.int.FWP", ByteArray(10))
        val image = folder.newFile("psp.iso").withBytes(psp.build())
        assertFalse(Cs2DiscImporter.isCatSystem2Image(image))
        assertEquals(Cs2DiscError.NOT_CATSYSTEM2, Cs2DiscImporter.import(image, folder.root).error)
    }

    @Test
    fun extractsGameRootFromSubdirectoryAndScannerRecognizesIt() {
        val image = folder.newFile("GAME.iso").withBytes(catSystem2().build())

        val outcome = Cs2DiscImporter.import(image, folder.root)

        assertEquals(Cs2DiscOutcome("GAME.iso", folderName = "初恋 テスト"), outcome)
        val game = File(folder.root, "初恋 テスト")
        assertEquals(
            setOf("cs2.exe", "scene.int", "image.int", "config/startup.xml", "install.dfn"),
            game.walk().filter(File::isFile).map { it.relativeTo(game).invariantSeparatorsPath }.toSet(),
        )
        assertArrayEquals(kif(6000), File(game, "scene.int").readBytes())
        assertEquals(EngineType.CATSYSTEM2, EngineScanner.detectEngine(game).engine)
        assertEquals(listOf("初恋 テスト"), outputNames())
    }

    @Test
    fun readsRawCdSectorsAndSkipsDiscOnlyFilesAtDiscRoot() {
        for ((index, layout) in listOf(2352 to 16, 2352 to 24, 2448 to 16, 2336 to 8).withIndex()) {
            val output = folder.newFolder("out$index")
            val disc = catSystem2(prefix = "").file("check01.dat", ByteArray(100))
            val image = folder.newFile("raw$index.mdf").withBytes(disc.buildRaw(layout.first, layout.second))

            val game = File(output, Cs2DiscImporter.import(image, output).folderName!!)

            assertArrayEquals(kif(6000), File(game, "scene.int").readBytes())
            assertTrue(File(game, "cs2.exe").isFile)
            for (name in listOf("DirectX", "autorun.inf", "check01.dat")) assertFalse(name, File(game, name).exists())
        }
    }

    @Test
    fun readsPrimaryVolumeWithoutJoliet() {
        val image = folder.newFile("plain.iso").withBytes(catSystem2(joliet = false).build())
        assertEquals("初恋 テスト", Cs2DiscImporter.import(image, folder.root).folderName)
    }

    @Test
    fun rejectsOtherImagesWithoutLeavingFiles() {
        val other = TestDiscImage().file("data/scene.int", ByteArray(10)).file("data/image.int", ByteArray(10))
            .file("data/config/startup.xml", ByteArray(1))
        val notCs2 = folder.newFile("other.iso").withBytes(other.build())
        val garbage = folder.newFile("garbage.mdf").withBytes(ByteArray(100_000))
        val full = catSystem2().build()
        val truncated = folder.newFile("short.iso").withBytes(full.copyOf(full.size - 2 * TestDiscImage.SECTOR))

        assertEquals(Cs2DiscError.NOT_CATSYSTEM2, Cs2DiscImporter.import(notCs2, folder.root).error)
        assertEquals(Cs2DiscError.UNSUPPORTED_IMAGE, Cs2DiscImporter.import(garbage, folder.root).error)
        assertEquals(Cs2DiscError.CORRUPTED, Cs2DiscImporter.import(truncated, folder.root).error)
        assertEquals(emptyList<String>(), outputNames())
    }

    @Test
    fun damagedDirectoryRecordsNeverBreakTheLibraryScan() {
        val bytes = TestDiscImage().file("data/x", ByteArray(1)).build()
        val rootSector = 20 * TestDiscImage.SECTOR
        // 前面全部换成 33 字节以上的合法 `.` 记录，让最后一条落在扇区末尾并越界。
        val record = bytes.copyOfRange(rootSector, rootSector + 34)
        for (index in 0 until 60) record.copyInto(bytes, rootSector + index * 34)
        bytes[rootSector + 60 * 34] = 40
        val image = folder.newFile("bad.iso").withBytes(bytes)

        assertFalse(Cs2DiscImporter.isCatSystem2Image(image))
        assertEquals(Cs2DiscError.CORRUPTED, Cs2DiscImporter.import(image, folder.root).error)
    }

    @Test
    fun incompleteCatSystem2DiscIsStillNotAPspGame() {
        val full = catSystem2().file("setup/a.int", kif(200_000)).build()
        val image = folder.newFile("part.iso").withBytes(full.copyOf(full.size - 50 * TestDiscImage.SECTOR))
        assertTrue(Cs2DiscImporter.isCatSystem2Image(image))
        assertEquals(Cs2DiscError.CORRUPTED, Cs2DiscImporter.import(image, folder.root).error)
    }

    @Test
    fun removesOnlyItsOwnLeftovers() {
        val stale = folder.newFolder(".a.tyn-extracting")
        File(stale, ".tyn-cs2-disc").createNewFile()
        File(stale, "game/config").mkdirs()
        File(stale, "game/scene.int").writeText("x")
        // 名字相同但没有归属标记，是用户自己的目录，空的也保留。
        folder.newFolder(".empty.tyn-extracting")
        val foreign = folder.newFolder(".备份.tyn-extracting")
        File(foreign, "original.iso").writeText("x")
        folder.newFolder(".hidden")
        folder.newFolder("旧游戏")

        assertTrue(Cs2DiscImporter.isStagingDirectory(stale.name))
        Cs2DiscImporter.deleteStaleStaging(folder.root)

        assertEquals(setOf(".hidden", "旧游戏", ".empty.tyn-extracting", foreign.name), outputNames().toSet())
        assertTrue(File(foreign, "original.iso").isFile)
    }

    @Test
    fun rejectsPathTraversalNames() {
        for (name in listOf("..", "a\\b")) {
            val image = folder.newFile().withBytes(catSystem2().file("setup/$name", ByteArray(1)).build())
            assertEquals(name, Cs2DiscError.CORRUPTED, Cs2DiscImporter.import(image, folder.newFolder()).error)
        }
    }

    @Test
    fun rejectsNamesThatWouldOverwriteEachOther() {
        val image = folder.newFile("dup.iso").withBytes(catSystem2().file("setup/SCENE.INT", kif(10)).build())
        assertEquals(Cs2DiscError.CORRUPTED, Cs2DiscImporter.import(image, folder.root).error)
        assertEquals(emptyList<String>(), outputNames())
    }

    @Test
    fun rejectsFileWhoseLastExtentIsMissing() {
        val bytes = catSystem2(joliet = false).build()
        // 把根目录最后一条记录标成「后面还有区段」。
        var offset = 20 * TestDiscImage.SECTOR
        while (bytes[offset + bytes[offset]].toInt() != 0) offset += bytes[offset]
        bytes[offset + 25] = (bytes[offset + 25].toInt() or 0x80).toByte()
        val image = folder.newFile("cut.iso").withBytes(bytes)
        assertEquals(Cs2DiscError.CORRUPTED, Cs2DiscImporter.import(image, folder.root).error)
    }

    @Test
    fun rejectsExtentsOfDifferentFiles() {
        val bytes = catSystem2(joliet = false).build()
        val name = "cs2.exe;1".toByteArray()
        val record = (0 until bytes.size - name.size).first { at -> name.indices.all { bytes[at + it] == name[it] } } - 33
        bytes[record + 25] = (bytes[record + 25].toInt() or 0x80).toByte()
        val image = folder.newFile("mixed.iso").withBytes(bytes)
        assertEquals(Cs2DiscError.CORRUPTED, Cs2DiscImporter.import(image, folder.root).error)
        assertEquals(emptyList<String>(), outputNames())
    }

    /** 把 cs2.exe 与紧随其后的 scene.int 改成相邻的两段，[secondId] 是第二段的文件标识。 */
    private fun splitExe(secondId: String): File {
        val bytes = catSystem2(joliet = false).build()
        fun recordOf(text: String): Int {
            val name = text.toByteArray()
            return (0 until bytes.size - name.size).first { at -> name.indices.all { bytes[at + it] == name[it] } } - 33
        }
        val first = recordOf("cs2.exe;1")
        val second = recordOf("scene.int;1")
        bytes[first + 25] = 0x80.toByte()
        secondId.toByteArray().copyInto(bytes, second + 33)
        bytes[second + 32] = secondId.length.toByte()
        return folder.newFile().withBytes(bytes)
    }

    @Test
    fun rejectsExtentsOfDifferentVersions() {
        val outcome = Cs2DiscImporter.import(splitExe("cs2.exe;2"), folder.newFolder("out"))
        assertEquals(Cs2DiscError.CORRUPTED, outcome.error)
    }

    @Test
    fun joinsExtentsOfOneFile() {
        DiscImage.open(splitExe("cs2.exe;1"))!!.use { image ->
            val setup = image.list(image.root).single { it.name == "setup" }
            val entry = image.list(setup).single { it.name == "cs2.exe" }
            assertArrayEquals(ByteArray(5000) { 7 } + kif(6000), image.readHead(entry, 20_000))
        }
    }

    @Test
    fun keepsFolderCreatedByOthersDuringExtraction() {
        val image = folder.newFile("GAME.iso").withBytes(catSystem2().build())
        val outcome = Cs2DiscImporter.import(image, folder.root) { copied, _ ->
            if (copied > 0) File(folder.root, "初恋 テスト").mkdir()
        }
        assertEquals(Cs2DiscError.TARGET_EXISTS, outcome.error)
        assertEquals(listOf("初恋 テスト"), outputNames())
        assertEquals(0, File(folder.root, "初恋 テスト").list()!!.size)
    }

    @Test
    fun checksEveryConfigDirectory() {
        val disc = TestDiscImage().file("config/readme.txt", ByteArray(1)).file("CONFIG/startup.xml", ByteArray(1))
            .file("scene.int", kif(6000)).file("image.int", kif(10))
        assertTrue(Cs2DiscImporter.isCatSystem2Image(folder.newFile("case.iso").withBytes(disc.build())))
    }

    @Test
    fun limitsTheAmountOfDataProbed() {
        val image = folder.newFile("reread.iso").withBytes(catSystem2().build())
        DiscImage.open(image)!!.use { disc ->
            // 只声明 1 字节的目录同样要读一整个扇区。
            val tiny = DiscEntry("d", true, listOf(DiscEntry.Extent(disc.root.extents.first().sector, 1)))
            assertThrows(DiscImageCorruptException::class.java) { repeat(65_537) { disc.list(tiny) } }
        }
        DiscImage.open(image)!!.use { disc ->
            val file = disc.list(disc.root).first { !it.isDirectory }
            // 每个区段各读一个扇区，按 4 个扇区计入。
            val split = DiscEntry("f", false, List(4) { DiscEntry.Extent(file.extents.first().sector, 1) })
            repeat(16_383) { disc.readHead(split, 4) }
            assertThrows(DiscImageCorruptException::class.java) { disc.readHead(split, 4) }
        }
    }

    @Test
    fun copiesFilesLargerThanOneChunk() {
        val data = kif(3 * 1024 * 1024 + 5)
        val image = folder.newFile("large.mdf").withBytes(catSystem2().file("setup/big.int", data).buildRaw(2352, 16))
        val game = File(folder.root, Cs2DiscImporter.import(image, folder.root).folderName!!)
        assertArrayEquals(data, File(game, "big.int").readBytes())
    }

    @Test
    fun limitsTheNumberOfDirectoriesProbed() {
        val disc = TestDiscImage(joliet = false)
        for (a in 0 until 45) for (b in 0 until 45) for (c in 0 until 3) disc.file("$a/$b/$c/x", ByteArray(0))
        val image = folder.newFile("many.iso").withBytes(disc.build())
        assertFalse(Cs2DiscImporter.isCatSystem2Image(image))
        assertEquals(Cs2DiscError.CORRUPTED, Cs2DiscImporter.import(image, folder.root).error)
    }

    /** 40 个目录各自重叠引用同一片 10 万条记录，全部排队会占用数百 MiB，超出测试进程的堆。 */
    @Test
    fun overlappingDirectoriesDoNotFillTheProbeQueue() {
        val sector = TestDiscImage.SECTOR
        val disc = TestDiscImage(joliet = false)
        for (index in 0 until 40) disc.file("d$index/x", ByteArray(0))
        val base = disc.build()
        val first = base.size / sector
        fun int32(target: ByteArray, at: Int, value: Int) = repeat(4) { target[at + it] = (value shr (it * 8)).toByte() }
        // 跳过 `.` 与 `..`，把各子目录改成从相邻扇区开始的 2000 个扇区。
        var record = 20 * sector + 2 * 34
        for (index in 0 until 40) {
            int32(base, record + 2, first + index)
            int32(base, record + 10, 2000 * sector)
            record += base[record]
        }
        val child = ByteArray(36).also {
            it[0] = 36
            int32(it, 2, first)
            int32(it, 10, sector)
            it[25] = 2
            it[32] = 2
            it[33] = 'a'.code.toByte()
            it[34] = 'b'.code.toByte()
        }
        val page = ByteArray(sector).also { page -> repeat(50) { child.copyInto(page, it * 36) } }
        val image = folder.newFile("overlap.iso")
        image.outputStream().buffered().use { output ->
            output.write(base)
            repeat(2040) { output.write(page) }
        }
        assertFalse(Cs2DiscImporter.isCatSystem2Image(image))
    }

    @Test
    fun interruptedScanStopsReadingTheImage() {
        val image = folder.newFile("GAME.iso").withBytes(catSystem2().build())
        Thread.currentThread().interrupt()
        try {
            assertThrows(CancellationException::class.java) { Cs2DiscImporter.isCatSystem2Image(image) }
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun shortensLongTitlesToValidFolderNames() {
        assertEquals("あ".repeat(60), Cs2DiscImporter.sanitizeFolderName("あ".repeat(60_000)))
        assertEquals("a".repeat(180), Cs2DiscImporter.sanitizeFolderName("a".repeat(60_000)))
        assertEquals("a" + "😀".repeat(44), Cs2DiscImporter.sanitizeFolderName("a" + "😀".repeat(300)))
        assertEquals("a".repeat(179), Cs2DiscImporter.sanitizeFolderName("a".repeat(179) + "😀"))
    }

    @Test
    fun keepsExistingFolderAndCleansUpAfterCancellation() {
        val image = folder.newFile("GAME.iso").withBytes(catSystem2().build())
        assertThrows(CancellationException::class.java) {
            Cs2DiscImporter.import(image, folder.root) { copied, _ ->
                if (copied > 0) throw CancellationException()
            }
        }
        assertEquals(emptyList<String>(), outputNames())

        val existing = folder.newFolder("初恋 テスト")
        File(existing, "keep").writeText("x")
        assertEquals(Cs2DiscError.TARGET_EXISTS, Cs2DiscImporter.import(image, folder.root).error)
        assertEquals(listOf("keep"), existing.list()!!.toList())
    }

    @Test
    fun findsNestedImagesOnceAndIgnoresDescriptors() {
        val nested = folder.newFolder("a", "b")
        File(nested, "Disc.ISO").writeBytes(ByteArray(10))
        File(nested, "disc.mdf").writeBytes(ByteArray(20))
        File(nested, "disc.mds").writeBytes(ByteArray(30))
        assertEquals(listOf("disc.mdf"), Cs2DiscImporter.findImages(folder.root).map { it.name })
    }

    @Test
    fun scannerDoesNotAddCatSystem2DiscsAsPspGames() {
        val directory = folder.newFolder()
        File(directory, "cs2.iso").withBytes(catSystem2().build())
        File(directory, "psp.iso").withBytes(TestDiscImage(systemId = "PSP GAME").file("PSP_GAME/x", ByteArray(1)).build())
        File(directory, "unknown.iso").withBytes(ByteArray(10))
        val games = EngineScanner.romGamesForFile(directory.listFiles()!!, coverUri = null)
        assertEquals(setOf("psp.iso", "unknown.iso"), games.map { it.launchTarget }.toSet())
    }
}
