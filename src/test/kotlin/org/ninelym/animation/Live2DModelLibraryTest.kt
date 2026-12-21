package org.ninelym.animation

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Importing Live2D models (folders and .zip files), the checks on them, and assignments. */
class Live2DModelLibraryTest {

    private val temp = Files.createTempDirectory("l2dlib").toFile()
    private val library = Live2DModelLibrary(File(temp, "library"))
    private val moc = Live2DModelLibraryTest::class.java.getResource("/live2d/3d8e869a678a1dac.moc3")!!.readBytes()

    @After
    fun cleanUp() {
        temp.deleteRecursively()
    }

    /** A complete model folder: settings, the CC0 moc, a texture, a motion and an expression. */
    private fun modelFolder(name: String = "sample", settings: String? = null): File {
        val dir = File(temp, "src-$name").apply { mkdirs() }
        File(dir, "$name.moc3").writeBytes(moc)
        File(dir, "tex").mkdirs()
        File(dir, "tex/texture_00.png").writeBytes(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()))
        File(dir, "idle.motion3.json").writeText("""{"Version":3,"Meta":{"Duration":1},"Curves":[]}""")
        File(dir, "smile.exp3.json").writeText("""{"Parameters":[{"Id":"ParamMouthForm","Value":1}]}""")
        File(dir, "$name.model3.json").writeText(
            settings ?: """{"Version":3,"FileReferences":{"Moc":"$name.moc3","Textures":["tex/texture_00.png"],
               "Motions":{"Idle":[{"File":"idle.motion3.json"}]},"Expressions":[{"Name":"smile","File":"smile.exp3.json"}]}}"""
        )
        return dir
    }

    private fun zipOf(dir: File, prefix: String = ""): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                zip.putNextEntry(ZipEntry(prefix + f.relativeTo(dir).path.replace(File.separatorChar, '/')))
                zip.write(f.readBytes())
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun failure(result: Result<*>): String {
        assertTrue("expected a failure, got $result", result.isFailure)
        return result.exceptionOrNull()!!.message!!
    }

    @Test
    fun aFolderWithoutModelSettingsIsRejectedClearly() {
        val dir = File(temp, "not-a-model").apply { mkdirs() }
        File(dir, "readme.txt").writeText("hello")
        val message = failure(library.importDirectory(dir, "my folder"))
        assertEquals("No .model3.json file in my folder: a Live2D model folder or .zip must contain one", message)
        assertTrue(library.models().isEmpty())
        assertTrue(File(temp, "library/models").listFiles().orEmpty().isEmpty())   // nothing half-imported
    }

    @Test
    fun missingFilesAreNamed() {
        val dir = modelFolder()
        File(dir, "tex/texture_00.png").delete()
        File(dir, "idle.motion3.json").delete()
        val message = failure(library.importDirectory(dir, "the folder"))
        assertTrue(message, message.contains("refers to missing files: tex/texture_00.png, idle.motion3.json"))
    }

    @Test
    fun aMocThatIsNotAMocIsRejected() {
        val dir = modelFolder()
        File(dir, "sample.moc3").writeText("hello")
        assertTrue(failure(library.importDirectory(dir)).contains("sample.moc3 is not a .moc3 file"))
        val validated = Live2DModelLibrary(File(temp, "v"), mocValidator = { throw IllegalArgumentException("corrupt") })
        assertTrue(failure(validated.importDirectory(modelFolder("other"))).contains("cannot be loaded: corrupt"))
    }

    @Test
    fun malformedMotionsAndSettingsAreRejected() {
        val dir = modelFolder()
        File(dir, "idle.motion3.json").writeText("""{"Version":3}""")
        assertTrue(failure(library.importDirectory(dir)).contains("idle.motion3.json has no Meta"))
        val bad = modelFolder("bad", settings = """{"Version":3,"FileReferences":{}}""")
        assertTrue(failure(library.importDirectory(bad)).contains("FileReferences.Moc"))
        val escaping = modelFolder("esc", settings = """{"FileReferences":{"Moc":"../src-sample/sample.moc3","Textures":["tex/texture_00.png"]}}""")
        assertTrue(failure(library.importDirectory(escaping)).contains("outside its folder"))
    }

    @Test
    fun aFolderIsImportedAndAssigned() {
        val model = library.importDirectory(modelFolder(), "sample").getOrThrow()
        assertEquals("sample", model.id)
        assertEquals("sample", model.name)
        assertTrue(File(model.directory, "sample.moc3").isFile)
        assertEquals("sample.moc3", model.settings().moc)
        assertEquals(listOf(model), library.models())
        // A second import of the same model gets its own id
        assertEquals("sample-2", library.importDirectory(modelFolder(), "again").getOrThrow().id)

        assertNull(library.assignedModel("toga"))
        library.assign("toga", "sample").getOrThrow()
        assertEquals(model, library.assignedModel("toga"))
        // Assignments survive a new library instance (stored in assignments.json)
        assertEquals(mapOf("toga" to "sample"), Live2DModelLibrary(library.root).assignments())
        assertTrue(library.assign("toga", "nope").isFailure)
        library.assign("toga", null).getOrThrow()
        assertNull(library.assignedModel("toga"))

        library.assign("assistant", "sample").getOrThrow()
        assertTrue(library.delete("sample"))
        assertNull(library.assignedModel("assistant"))
        assertFalse(library.delete("sample"))
        assertFalse(library.delete("../library"))
    }

    @Test
    fun aZipWithTheModelInASubfolderIsImported() {
        val zip = zipOf(modelFolder("hiyori"), prefix = "Hiyori/runtime/")
        val model = library.importZip(ByteArrayInputStream(zip), "hiyori.zip").getOrThrow()
        assertEquals("hiyori", model.id)
        assertTrue(File(model.directory, "tex/texture_00.png").isFile)
        assertTrue(File(model.directory, "hiyori.model3.json").isFile)
    }

    @Test
    fun badArchivesAreRejected() {
        assertEquals(
            "notes.zip is not a .zip archive or is empty",
            failure(library.importZip(ByteArrayInputStream("plain text".toByteArray()), "notes.zip"))
        )
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("../../evil.txt")); zip.write(1); zip.closeEntry()
        }
        assertTrue(failure(library.importZip(ByteArrayInputStream(bytes.toByteArray()), "evil.zip")).contains("outside its folder"))
        assertFalse(File(temp, "evil.txt").exists())
        val two = File(temp, "two").apply { mkdirs() }
        modelFolder("a").copyRecursively(two)
        modelFolder("b").copyRecursively(two, overwrite = true)
        assertTrue(failure(library.importDirectory(two)).contains("several models"))
    }
}
