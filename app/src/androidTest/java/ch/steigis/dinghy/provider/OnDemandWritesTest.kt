package ch.steigis.dinghy.provider

import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ch.steigis.dinghy.engine.EntryInfo
import ch.steigis.dinghy.engine.SyncEngine
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Writes through the provider into an on-demand folder of the test's own,
 * shared with nobody, so it needs no peer.
 */
@RunWith(AndroidJUnit4::class)
class OnDemandWritesTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = context.contentResolver
    private val folderId = "dinghy-write-test-${System.currentTimeMillis()}"

    @Before
    fun setUp() {
        assumeTrue("engine did not start", SyncEngine.ensureStartedBlocking(context))
        runBlocking { SyncEngine.addFolder(folderId, onDemand = true) }
    }

    @After
    fun tearDown() {
        runBlocking { runCatching { SyncEngine.removeFolder(folderId, deleteLocalFiles = true) } }
    }

    /** Ignored under its new name, a file would only be deleted on the peers. */
    @Test
    fun aRenamedFileStaysSelected() {
        val uri = create("before.txt")
        awaitSelected("before.txt")

        requireNotNull(DocumentsContract.renameDocument(resolver, uri, "after.txt"))

        awaitSelected("after.txt")
    }

    @Test
    fun aFileInARenamedDirectoryStaysSelected() {
        // Selected on its own rather than through its directory.
        val directory = File(root(), "dir").apply { mkdirs() }
        File(directory, "[a]!.txt").writeText("content")
        runBlocking { SyncEngine.selectLocalFile(folderId, "dir/[a]!.txt") }

        requireNotNull(DocumentsContract.renameDocument(resolver, document("dir"), "moved"))

        awaitSelected("moved/[a]!.txt")
    }

    @Test
    fun aRenameDoesNotReplaceAnotherFile() {
        val uri = create("one.txt")
        create("two.txt")
        assertThrows(Exception::class.java) {
            requireNotNull(DocumentsContract.renameDocument(resolver, uri, "two.txt"))
        }
        assertEquals("two.txt", File(root(), "two.txt").readText())
        assertTrue(File(root(), "one.txt").exists())
    }

    @Test
    fun theFolderItselfAndItsIgnoresCannotBeChanged() {
        listOf("", ".stignore").forEach { path ->
            assertThrows(Exception::class.java) {
                check(DocumentsContract.deleteDocument(resolver, document(path)))
            }
        }
        assertTrue(File(root(), ".stignore").exists())
    }

    @Test
    fun aFolderCanBeRenamedAndGoesBackToItsId() {
        fun label() = runBlocking { SyncEngine.folders() }.first { it.id == folderId }.label

        runBlocking { SyncEngine.setFolderLabel(folderId, "  Holiday photos ") }
        assertEquals("Holiday photos", label())
        runBlocking { SyncEngine.setFolderLabel(folderId, "") }
        assertEquals(folderId, label())
    }

    private fun root() = requireNotNull(runBlocking { SyncEngine.folderPath(folderId) })

    private fun document(path: String) =
        DocumentsContract.buildDocumentUri(DinghyDocumentsProvider.AUTHORITY, "$folderId:$path")

    /** Creates a file holding its own name. */
    private fun create(name: String) = requireNotNull(
        DocumentsContract.createDocument(resolver, document(""), "text/plain", name),
    ).also { uri ->
        requireNotNull(resolver.openOutputStream(uri, "w")).use { it.write(name.toByteArray()) }
    }

    private fun awaitSelected(path: String) {
        var last: EntryInfo? = null
        val found = runBlocking {
            withTimeoutOrNull(20_000) {
                while (last?.isSelected != true || last?.isLocallyPresent != true) {
                    delay(200)
                    last = SyncEngine.entry(folderId, path)
                }
                true
            }
        }
        assertTrue("$path is not indexed and selected: $last", found == true)
    }
}
