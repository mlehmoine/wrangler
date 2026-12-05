package io.github.mlehmoine.wrangler

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.mlehmoine.wrangler.agents.DocumentFileOps
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path

/** The main checkout's file access for agents, against real files and IntelliJ documents. */
class DocumentFileOpsTest : BasePlatformTestCase() {
    private lateinit var root: Path
    private lateinit var ops: DocumentFileOps

    // The operations switch to the EDT themselves; run the test off it so they can.
    override fun runInDispatchThread() = false

    override fun setUp() {
        super.setUp()
        root = Files.createTempDirectory("wrangler-main").toRealPath()
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, root.toString())
        ops = DocumentFileOps(root) { project }
    }

    private fun document(file: Path) = ApplicationManager.getApplication().runReadAction<com.intellij.openapi.editor.Document> {
        FileDocumentManager.getInstance().getDocument(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)!!)!!
    }

    private fun typeInEditor(file: Path, text: String) {
        val doc = document(file)
        ApplicationManager.getApplication().invokeAndWait {
            WriteCommandAction.runWriteCommandAction(project) { doc.setText(text) }
        }
    }

    fun testReadsWhatTheEditorShowsIncludingUnsavedChanges() = runBlocking {
        val file = Files.writeString(root.resolve("a.txt"), "on disk\n")
        typeInEditor(file, "one\ntwo\nthree\n")
        assertEquals("one\ntwo\nthree\n", ops.read(file, null, null))
        assertEquals("two\nthree", ops.read(file, 2, 2))
        assertEquals("on disk\n", Files.readString(file))
    }

    fun testWritesGoThroughTheDocumentAndAreSaved() = runBlocking {
        val file = Files.writeString(root.resolve("b.txt"), "old\n")
        val doc = document(file)
        ops.write(file, "new\r\ncontent\n")
        assertEquals("new\ncontent\n", doc.text)
        assertFalse(FileDocumentManager.getInstance().isDocumentUnsaved(doc))
        assertTrue(Files.readString(file).startsWith("new"))
        // A new file, in a new directory.
        ops.write(root.resolve("src/new/C.kt"), "class C\n")
        assertEquals("class C\n", Files.readString(root.resolve("src/new/C.kt")))
    }

    fun testNeverOverwritesEditsTheAgentHasNotSeen() = runBlocking {
        val file = Files.writeString(root.resolve("c.txt"), "start\n")
        ops.read(file, null, null)
        typeInEditor(file, "start\nmy unsaved line\n")
        val refused = runCatching { ops.write(file, "agent's version\n") }.exceptionOrNull()
        assertNotNull("the write must be refused", refused)
        assertEquals("start\nmy unsaved line\n", document(file).text)
        // After reading again, the agent has seen the edit and may write.
        ops.read(file, null, null)
        ops.write(file, "start\nmy unsaved line\nagent line\n")
        assertEquals("start\nmy unsaved line\nagent line\n", document(file).text)
    }

    /** Saved edits count too: the IDE saves on its own (autosave), and the agent still hasn't seen them. */
    fun testNeverOverwritesSavedEditsTheAgentHasNotSeen() = runBlocking {
        val file = Files.writeString(root.resolve("d.txt"), "start\n")
        ops.read(file, null, null)
        typeInEditor(file, "start\nmy saved line\n")
        ApplicationManager.getApplication().invokeAndWait { FileDocumentManager.getInstance().saveAllDocuments() }
        assertNotNull("the write must be refused", runCatching { ops.write(file, "agent's version\n") }.exceptionOrNull())
        assertEquals("start\nmy saved line\n", Files.readString(file))
    }

    /** With no window open, files are read and written on disk; writes are still kept inside the project. */
    fun testWithoutAWindowUsesTheDisk() = runBlocking {
        val disk = DocumentFileOps(root) { null }
        val file = root.resolve("e/f.txt")
        disk.write(file, "on disk\n")
        assertEquals("on disk\n", disk.read(file, null, null))
        assertNotNull(runCatching { disk.write(root.resolve("../escape.txt"), "no") }.exceptionOrNull())
    }

    fun testWritesOnlyInsideTheProject() = runBlocking {
        val outside = Files.createTempDirectory("wrangler-outside").toRealPath()
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, outside.toString())
        assertNotNull(runCatching { ops.write(outside.resolve("x.txt"), "no") }.exceptionOrNull())
        assertNotNull(runCatching { ops.write(root.resolve("../escape.txt"), "no") }.exceptionOrNull())
        Files.createSymbolicLink(root.resolve("link"), outside)
        assertNotNull(runCatching { ops.write(root.resolve("link/x.txt"), "no") }.exceptionOrNull())
        assertFalse(Files.exists(outside.resolve("x.txt")))
        // A link to something that doesn't exist yet: writing through it would create a file outside.
        Files.createSymbolicLink(root.resolve("dangling"), outside.resolve("made.txt"))
        assertNotNull(runCatching { ops.write(root.resolve("dangling"), "no") }.exceptionOrNull())
        assertNotNull(runCatching { DocumentFileOps(root) { null }.write(root.resolve("dangling"), "no") }.exceptionOrNull())
        assertFalse(Files.exists(outside.resolve("made.txt")))
    }

    /** A file with a byte-order mark: read from disk, then written, without the write being refused. */
    fun testAFileWithAByteOrderMarkCanBeReadThenWritten() = runBlocking {
        val file = Files.write(root.resolve("bom.txt"), byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "hello\n".toByteArray())
        assertEquals("hello\n", ops.read(file, null, null))
        ops.write(file, "bye\n")
        assertEquals("bye\n", document(file).text)
    }

    fun testSlicesLines() {
        assertEquals("a\nb\nc", DocumentFileOps.slice("a\nb\nc", null, null))
        assertEquals("b\nc", DocumentFileOps.slice("a\nb\nc", 2, null))
        assertEquals("a", DocumentFileOps.slice("a\nb\nc", null, 1))
        assertEquals("", DocumentFileOps.slice("a\nb\nc", 9, 2))
    }
}
