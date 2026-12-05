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

    fun testWritesOnlyInsideTheProject() = runBlocking {
        val outside = Files.createTempDirectory("wrangler-outside").toRealPath()
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, outside.toString())
        assertNotNull(runCatching { ops.write(outside.resolve("x.txt"), "no") }.exceptionOrNull())
        assertNotNull(runCatching { ops.write(root.resolve("../escape.txt"), "no") }.exceptionOrNull())
        Files.createSymbolicLink(root.resolve("link"), outside)
        assertNotNull(runCatching { ops.write(root.resolve("link/x.txt"), "no") }.exceptionOrNull())
        assertFalse(Files.exists(outside.resolve("x.txt")))
    }

    fun testSlicesLines() {
        assertEquals("a\nb\nc", DocumentFileOps.slice("a\nb\nc", null, null))
        assertEquals("b\nc", DocumentFileOps.slice("a\nb\nc", 2, null))
        assertEquals("a", DocumentFileOps.slice("a\nb\nc", null, 1))
        assertEquals("", DocumentFileOps.slice("a\nb\nc", 9, 2))
    }
}
