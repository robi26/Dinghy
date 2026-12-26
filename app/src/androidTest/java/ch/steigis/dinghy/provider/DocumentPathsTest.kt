package ch.steigis.dinghy.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileNotFoundException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** An app granted one directory must not reach anything outside it. */
@RunWith(AndroidJUnit4::class)
class DocumentPathsTest {

    private val base = File(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "paths-${System.nanoTime()}",
    )
    private val root = File(base, "folder").apply { mkdirs() }

    @After
    fun tearDown() {
        File(root, "link").delete()
        base.deleteRecursively()
    }

    @Test
    fun aChildIdCannotClimbOutOfItsParent() {
        val provider = DinghyDocumentsProvider()
        assertTrue(provider.isChildDocument("f:sub", "f:sub/a.txt"))
        assertTrue(provider.isChildDocument("f:sub", "f:sub/..a/b..txt"))
        assertFalse(provider.isChildDocument("f:sub", "f:sub/../a.txt"))
        assertFalse(provider.isChildDocument("f:", "f:../../config/key.pem"))
        assertFalse(provider.isChildDocument("f:sub", "g:sub/a.txt"))
        assertFalse(provider.isChildDocument("f:sub", "f:subway/a.txt"))
    }

    @Test
    fun aNameIsOneFile() {
        assertEquals("a..b.txt", requirePlainName("a..b.txt"))
        listOf("", ".", "..", "../a", "a/b", "/a", "a\u0000b").forEach {
            assertThrows(it, FileNotFoundException::class.java) { requirePlainName(it) }
        }
    }

    @Test
    fun aFileIsInsideItsFolder() {
        assertEquals(File(root, "a/b.txt"), fileInside(root.path, "a/b.txt"))
        assertEquals(root, fileInside(root.path, ""))
        assertThrows(FileNotFoundException::class.java) { fileInside(root.path, "../secret") }
    }

    @Test
    fun aLinkCannotLeadOutOfTheFolder() {
        val outside = File(base, "outside").apply { mkdirs() }
        android.system.Os.symlink(outside.path, File(root, "link").path)
        assertThrows(FileNotFoundException::class.java) { fileInside(root.path, "link/secret") }
    }

    @Test
    fun syncthingsOwnFilesAreRecognised() {
        listOf(".stignore", ".STIGNORE", "/.stignore", ".stfolder/x", ".stversions").forEach {
            assertTrue(it, isSyncthingInternal(it))
        }
        assertFalse(isSyncthingInternal("sub/.stignore-notes"))
    }
}
