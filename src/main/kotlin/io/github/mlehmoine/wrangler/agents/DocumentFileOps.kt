package io.github.mlehmoine.wrangler.agents

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import io.github.mlehmoine.wrangler.WranglerBundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * The agent's file access for a task in the main checkout (DESIGN §3.8, §4.2.1), where the files are live in the IDE:
 * - Reads return what the editor shows, unsaved changes included.
 * - Writes go through IntelliJ documents: they appear in open editors, can be undone, and are saved (so Local History
 *   and the agent's own shell commands see them).
 * - A write never overwrites edits the agent hasn't seen: if a file was changed in the editor since the agent last
 *   read it, the write is refused and the agent is told to read it again.
 * - Writes only inside [root]; reads anywhere, as the agent could read those files itself.
 *
 * [project] is the window to edit in; with none open, files are read and written on disk.
 */
class DocumentFileOps(root: Path, private val project: () -> Project?) : ClientFileOps {
    private val root: Path = root.toAbsolutePath().normalize()

    /**
     * What each file held when the agent last read or wrote it (a fingerprint of the text). By content, not by
     * modification stamp: an edit the IDE has saved since is still one the agent hasn't seen.
     */
    private val seen = ConcurrentHashMap<Path, Long>()

    override suspend fun read(path: Path, line: Int?, limit: Int?): String {
        val file = resolve(path)
        // Current with the disk first: the agent's own shell commands change files too.
        val vf = withContext(Dispatchers.IO) { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file) }
        val text = vf?.let {
            readAction {
                // Only a loaded document can differ from the disk. Otherwise decoded as a document would be (its
                // charset, no BOM), so that a write compares like with like.
                FileDocumentManager.getInstance().getCachedDocument(vf)?.text
                    ?: if (vf.isDirectory || vf.fileType.isBinary) null else LoadTextUtil.loadText(vf).toString()
            }
        } ?: withContext(Dispatchers.IO) { Files.readString(file) }
        seen[file] = fingerprint(text)
        return slice(text, line, limit)
    }

    override suspend fun write(path: Path, content: String) {
        val file = resolve(path)
        require(isInside(root, file)) { "Wrangler only lets the agent write inside the project ($root), not $file." }
        val text = StringUtil.convertLineSeparators(content)
        val project = project()
        if (project == null) {
            withContext(Dispatchers.IO) { Files.createDirectories(file.parent); Files.writeString(file, content) }
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)
            return
        }
        withContext(Dispatchers.EDT) {
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)
            WriteCommandAction.writeCommandAction(project).withName(WranglerBundle.message("documentFileOps.command.edit", file.fileName.toString())).run<Exception> {
                val fdm = FileDocumentManager.getInstance()
                val vf = LocalFileSystem.getInstance().findFileByNioFile(file)
                if (vf == null) {
                    // A new file: nobody can have edited it, so its content goes straight to disk. A new document's
                    // save can come a moment later, and the agent's next shell command must see the file whole.
                    val created = VfsUtil.createDirectoryIfMissing(file.parent.toString())?.createChildData(this@DocumentFileOps, file.fileName.toString())
                        ?: error("Could not create $file")
                    VfsUtil.saveText(created, text)
                    seen[file] = fingerprint(text)
                } else {
                    val doc = fdm.getDocument(vf) ?: error("$file is not a text file")
                    val before = seen[file]
                    val changed = if (before != null) before != fingerprint(doc.text) else fdm.isDocumentUnsaved(doc)
                    if (changed) error("$file has changes in the editor that you haven't seen. Read it again, then write your change.")
                    doc.setText(text)
                    fdm.saveDocument(doc)
                    seen[file] = fingerprint(doc.text)
                }
            }
        }
    }

    /** ACP paths are absolute; a relative one is taken as relative to the project. */
    private fun resolve(path: Path): Path = root.resolve(path).normalize()

    companion object {
        /** Line separators as a document has them, so text read from disk and from the editor compare equal. */
        private fun fingerprint(text: String): Long {
            val t = StringUtil.convertLineSeparators(text)
            return (t.length.toLong() shl 32) xor (t.hashCode().toLong() and 0xffffffffL)
        }

        /** [line] is 1-based; [limit] is a number of lines. Either may be absent. */
        fun slice(text: String, line: Int?, limit: Int?): String {
            if (line == null && limit == null) return text
            val lines = text.split('\n')
            val from = ((line ?: 1) - 1).coerceIn(0, lines.size)
            val to = if (limit == null) lines.size else (from + limit.coerceAtLeast(0)).coerceAtMost(lines.size)
            return lines.subList(from, to).joinToString("\n")
        }

        /**
         * [file] is inside [root], also after following symlinks: the nearest part of [file] that exists must really
         * be in [root], so a link in the project can't lead a write elsewhere.
         */
        fun isInside(root: Path, file: Path): Boolean {
            val normalRoot = root.toAbsolutePath().normalize()
            val normal = file.toAbsolutePath().normalize()
            if (!normal.startsWith(normalRoot)) return false
            val realRoot = runCatching { normalRoot.toRealPath() }.getOrNull() ?: return false
            var existing: Path? = normal
            // A link counts as existing even when what it points to doesn't: following it is what's checked.
            while (existing != null && !Files.exists(existing, java.nio.file.LinkOption.NOFOLLOW_LINKS)) existing = existing.parent
            val real = existing?.let { runCatching { it.toRealPath() }.getOrNull() } ?: return false
            return real.startsWith(realRoot)
        }
    }
}
