package io.github.mlehmoine.wrangler.agents

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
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

    /** Each document's modification stamp when the agent last read or wrote it. */
    private val seen = ConcurrentHashMap<Path, Long>()

    override suspend fun read(path: Path, line: Int?, limit: Int?): String {
        val file = resolve(path)
        val inEditor = readAction {
            val vf = LocalFileSystem.getInstance().findFileByNioFile(file) ?: return@readAction null
            // Only a loaded document can differ from the disk.
            val doc = FileDocumentManager.getInstance().getCachedDocument(vf) ?: return@readAction null
            seen[file] = doc.modificationStamp
            doc.text
        }
        val text = inEditor ?: withContext(Dispatchers.IO) { Files.readString(file) }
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
            WriteCommandAction.writeCommandAction(project).withName("Agent: edit ${file.fileName}").run<Exception> {
                val fdm = FileDocumentManager.getInstance()
                val vf = LocalFileSystem.getInstance().findFileByNioFile(file)
                    ?: VfsUtil.createDirectoryIfMissing(file.parent.toString())?.createChildData(this@DocumentFileOps, file.fileName.toString())
                    ?: error("Couldn't create $file")
                val doc = fdm.getDocument(vf) ?: error("$file isn't a text file")
                if (fdm.isDocumentUnsaved(doc) && seen[file] != doc.modificationStamp)
                    error("$file has changes in the editor that you haven't seen. Read it again, then write your change.")
                doc.setText(text)
                fdm.saveDocument(doc)
                seen[file] = doc.modificationStamp
            }
        }
    }

    /** ACP paths are absolute; a relative one is taken as relative to the project. */
    private fun resolve(path: Path): Path = root.resolve(path).normalize()

    companion object {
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
            while (existing != null && !Files.exists(existing)) existing = existing.parent
            val real = existing?.let { runCatching { it.toRealPath() }.getOrNull() } ?: return false
            return real.startsWith(realRoot)
        }
    }
}
