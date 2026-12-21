package org.ninelym.togai.integration

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInfo
import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
class TotalCommanderServiceTest {

    private lateinit var app: Application
    private lateinit var tc: TotalCommanderService
    private lateinit var root: File

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        tc = TotalCommanderService(app)
        root = File(app.cacheDir, "tc-test").apply { deleteRecursively(); mkdirs() }
        // FileProvider caches its roots statically; each Robolectric test has a new data directory
        androidx.core.content.FileProvider::class.java.getDeclaredField("sCache")
            .apply { isAccessible = true }.get(null).let { (it as MutableMap<*, *>).clear() }
    }

    private fun file(path: String, text: String) = File(root, path).apply { parentFile?.mkdirs(); writeText(text) }

    @Test
    fun `copy, move, rename and delete work in-process`() = runBlocking {
        val a = file("src/a.txt", "alpha")
        file("src/sub/b.txt", "beta")
        assertTrue(tc.copy(File(root, "src").path, File(root, "dst").path).isSuccess)
        assertEquals("beta", File(root, "dst/src/sub/b.txt").readText())

        assertTrue(tc.move(a.path, File(root, "moved").path).isSuccess)
        assertFalse(a.exists())
        assertEquals("alpha", File(root, "moved/a.txt").readText())

        assertEquals("c.txt", tc.renameFile(File(root, "moved/a.txt").path, "c.txt").name)
        assertTrue(runCatching { tc.renameFile(File(root, "moved/c.txt").path, "../escape.txt") }.isFailure)

        assertTrue(tc.delete(File(root, "dst").path).isSuccess)
        assertFalse(File(root, "dst").exists())
        assertTrue("deleting a missing file is an error", tc.delete(File(root, "dst").path).isFailure)
    }

    @Test
    fun `copy refuses to overwrite unless asked`() {
        val a = file("a.txt", "new")
        file("out/a.txt", "old")
        assertTrue(runCatching { tc.copyFiles(listOf(a.path), File(root, "out").path) }.isFailure)
        assertEquals("old", File(root, "out/a.txt").readText())
        tc.copyFiles(listOf(a.path), File(root, "out").path, overwrite = true)
        assertEquals("new", File(root, "out/a.txt").readText())
    }

    @Test
    fun `zip and unzip round trip`() = runBlocking {
        file("docs/one.txt", "1")
        file("docs/deep/two.txt", "2")
        val archive = File(root, "docs.zip")
        assertTrue(tc.zip(listOf(File(root, "docs").path), archive.path).isSuccess)
        assertTrue(tc.unzip(archive.path, File(root, "out").path).isSuccess)
        assertEquals("1", File(root, "out/docs/one.txt").readText())
        assertEquals("2", File(root, "out/docs/deep/two.txt").readText())
    }

    @Test
    fun `unsupported archive options fail clearly`() {
        val src = file("x.txt", "x")
        val pw = runCatching { tc.createArchive(listOf(src.path), File(root, "x.zip").path, TotalCommanderService.FileOperationOptions(password = "p")) }
        assertTrue(pw.exceptionOrNull()?.message!!.contains("Password"))
        val sevenZip = runCatching {
            tc.createArchive(listOf(src.path), File(root, "x.7z").path,
                TotalCommanderService.FileOperationOptions(archiveFormat = TotalCommanderService.ArchiveFormat.SEVEN_ZIP))
        }
        assertTrue(sevenZip.isFailure)
    }

    @Test
    fun `extraction rejects entries that leave the destination`() {
        val evil = File(root, "evil.zip")
        ZipOutputStream(evil.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("../../escaped.txt")); zip.write("x".toByteArray()); zip.closeEntry()
        }
        assertTrue(runCatching { tc.extractArchive(evil.path, File(root, "out").path) }.isFailure)
        assertFalse(File(root.parentFile, "escaped.txt").exists())
        assertTrue(runCatching { ArchivePaths.safeEntryName("/etc/passwd") }.isFailure)
        assertEquals("a/b.txt", ArchivePaths.safeEntryName("./a//b.txt"))
    }

    @Test
    fun `two-way sync copies the newer file in both directions`() = runBlocking {
        val left = File(root, "left"); val right = File(root, "right")
        file("left/l.txt", "from left")
        file("right/r.txt", "from right")
        val report = tc.syncFolders(left.path, right.path, TotalCommanderService.SyncMode.TWO_WAY)
        assertTrue(report.errors.toString(), report.success)
        assertEquals("from left", File(right, "l.txt").readText())
        assertEquals("from right", File(left, "r.txt").readText())
    }

    @Test
    fun `view hands Total Commander a content URI, never a file URI`() {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = TotalCommanderService.TC_PACKAGE })
        val doc = file("note.txt", "hello")
        assertTrue(tc.viewFile(doc.path).isSuccess)
        val started = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(TotalCommanderService.TC_PACKAGE, started.`package`)
        assertEquals("content", started.data?.scheme)
        assertEquals("${app.packageName}.fileprovider", started.data?.authority)
        assertTrue(started.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test
    fun `without Total Commander files go to the chooser`() {
        val doc = file("note.txt", "hello")
        tc.sendFiles(listOf(doc.path)).let { assertTrue(it.exceptionOrNull()?.stackTraceToString() ?: "", it.isSuccess) }
        val started = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, started.action)
        @Suppress("DEPRECATION")
        val inner = started.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(inner)
        assertEquals(Intent.ACTION_SEND, inner!!.action)
        assertNull(inner.`package`)
    }

    @Test
    fun `document folder operations copy, zip, unzip and mirror`() {
        val docRoot = File(root, "tree").apply { mkdirs() }
        val tree = DocumentFile.fromFile(docRoot)
        // File-backed streams: Robolectric's ParcelFileDescriptor streams don't run on this JDK
        val ops = DocumentTreeOperations({ File(it.path!!).inputStream() }, { File(it.path!!).outputStream() })
        file("local/a.txt", "A")
        file("local/sub/b.txt", "B")

        assertEquals(2, ops.copyInto(File(root, "local"), tree))
        assertEquals("B", File(docRoot, "local/sub/b.txt").readText())
        assertEquals(setOf("local", "local/a.txt", "local/sub", "local/sub/b.txt"), ops.list(tree, recursive = true).map { it.name }.toSet())

        val zip = File(root, "tree.zip")
        assertEquals(2, ops.zip(tree, zip))
        val target = DocumentFile.fromFile(File(root, "tree2").apply { mkdirs() })
        assertEquals(2, ops.unzip(zip, target))
        assertEquals("A", File(root, "tree2/local/a.txt").readText())

        File(root, "local/a.txt").delete()
        val mirror = DocumentFile.fromFile(File(root, "mirror").apply { mkdirs() })
        ops.syncInto(File(root, "local"), mirror, TotalCommanderService.SyncMode.MIRROR)
        file("mirror/stale.txt", "old")
        val report = ops.syncInto(File(root, "local"), mirror, TotalCommanderService.SyncMode.MIRROR)
        assertTrue(report.errors.toString(), report.success)
        assertFalse(File(root, "mirror/stale.txt").exists())
        assertEquals("B", File(root, "mirror/sub/b.txt").readText())
    }

    @Test
    fun `model-supplied folder names cannot leave the destination`() {
        assertEquals("Documents", safeFolderName("Documents"))
        assertEquals("etc", safeFolderName("../../etc"))
        assertNull(safeFolderName("../.."))
    }
}
