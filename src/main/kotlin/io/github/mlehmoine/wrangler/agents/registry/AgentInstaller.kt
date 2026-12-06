package io.github.mlehmoine.wrangler.agents.registry

import com.intellij.util.io.Decompressor
import com.intellij.util.io.HttpRequests
import io.github.mlehmoine.wrangler.WranglerBundle
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Downloads a registry agent's archive for this platform into `<root>/<agent id>/<version>/`, checks its SHA-256 when
 * the registry gives one, and unpacks it. An installed version is reused; when a newer one is installed, all but
 * the previous version are removed.
 */
class AgentInstaller(private val root: Path, private val download: (url: String, to: Path) -> Unit = ::httpDownload) {

    /**
     * The executable to run, installing first if needed. Blocking; run under a progress indicator (see
     * [httpDownload]) so that cancelling stops the download.
     */
    fun ensure(agent: RegistryAgent, binary: RegistryAgent.Binary, progress: (String) -> Unit = {}): Path =
        synchronized(LOCKS.computeIfAbsent(agent.id) { Any() }) { install(agent, binary, progress) }

    private fun install(agent: RegistryAgent, binary: RegistryAgent.Binary, progress: (String) -> Unit): Path {
        val dir = root.resolve(safe(agent.id)).resolve(safe(agent.version))
        val exe = dir.resolve(binary.cmd).normalize()
        require(exe.startsWith(dir)) { WranglerBundle.message("agentInstaller.error.commandOutside", agent.name, binary.cmd) }
        if (Files.isRegularFile(dir.resolve(DONE)) && Files.exists(exe)) return exe

        progress(WranglerBundle.message("agentInstaller.progress.downloading", agent.name, agent.version))
        Files.createDirectories(root)
        val staging = Files.createTempDirectory(root, "install-")
        try {
            val archive = staging.resolve(fileName(binary.archive))
            download(binary.archive, archive)
            binary.sha256?.let { expected ->
                val actual = io.github.mlehmoine.wrangler.util.Hashes.sha256(archive)
                if (!actual.equals(expected, ignoreCase = true))
                    error(WranglerBundle.message("agentInstaller.error.checksum", agent.name, agent.version, expected, actual))
            }
            val unpacked = Files.createDirectories(staging.resolve("unpacked"))
            unpack(archive, unpacked, binary.cmd)
            val staged = unpacked.resolve(binary.cmd).normalize()
            if (!Files.isRegularFile(staged)) error(WranglerBundle.message("agentInstaller.error.notInDownload", agent.name, agent.version, binary.cmd))
            // A symlink in the archive could point the command anywhere on disk.
            if (!staged.toRealPath().startsWith(unpacked.toRealPath()))
                error(WranglerBundle.message("agentInstaller.error.linksOutside", agent.name, agent.version, binary.cmd))
            staged.toFile().setExecutable(true)
            Files.writeString(unpacked.resolve(DONE), binary.archive)
            deleteTree(dir)
            Files.createDirectories(dir.parent)
            Files.move(unpacked, dir)
        } finally {
            deleteTree(staging)
        }
        removeOtherVersions(dir)
        return exe
    }

    /** Recognised by content, not name: some downloads have no extension, or none that fits. */
    private fun unpack(archive: Path, into: Path, cmd: String) {
        when (kind(archive)) {
            Kind.ZIP -> Decompressor.Zip(archive).withZipExtensions().extract(into)
            Kind.TAR -> tar(archive, into)
            // Not an archive: the download is the executable itself.
            Kind.PLAIN -> Files.copy(archive, Files.createDirectories(into.resolve(cmd).normalize().parent).resolve(Path.of(cmd).fileName))
        }
    }

    private enum class Kind { ZIP, TAR, PLAIN }

    private fun kind(file: Path): Kind {
        val head = Files.newInputStream(file).use { it.readNBytes(262) }
        fun at(offset: Int, vararg bytes: Int) = head.size >= offset + bytes.size && bytes.indices.all { head[offset + it] == bytes[it].toByte() }
        return when {
            at(0, 0x50, 0x4B, 0x03, 0x04) -> Kind.ZIP
            at(0, 0x1F, 0x8B) || at(0, 0x42, 0x5A, 0x68) || at(0, 0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) -> Kind.TAR   // gzip, bzip2, xz
            at(257, 0x75, 0x73, 0x74, 0x61, 0x72) -> Kind.TAR   // "ustar"
            else -> Kind.PLAIN
        }
    }

    /** The system `tar` (bsdtar on macOS and Windows 10+, GNU tar on Linux) reads gz, bz2 and xz. */
    private fun tar(archive: Path, into: Path) {
        val p = ProcessBuilder("tar", "-xf", archive.toString(), "-C", into.toString()).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(5, TimeUnit.MINUTES)) { p.destroyForcibly(); error(WranglerBundle.message("agentInstaller.error.unpackTimeout", archive.fileName.toString())) }
        if (p.exitValue() != 0) error(WranglerBundle.message("agentInstaller.error.unpackFailed", archive.fileName.toString(), out.trim()))
    }

    /** Keeps [keep] and the newest other version, which a chat started before the update may still be running. */
    private fun removeOtherVersions(keep: Path) {
        val parent = keep.parent ?: return
        Files.list(parent).use { it.toList() }.filter { it != keep && Files.isDirectory(it) }
            .sortedByDescending { runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0) }
            .drop(1).forEach { runCatching { deleteTree(it) } }
    }

    companion object {
        private const val DONE = ".wrangler-installed"
        /** One install of an agent at a time: two chats may start the same new version together. Others go ahead. */
        private val LOCKS = java.util.concurrent.ConcurrentHashMap<String, Any>()

        /** Stops between chunks when the current progress indicator is cancelled (Stop while the agent downloads). */
        fun httpDownload(url: String, to: Path) {
            HttpRequests.request(url).productNameAsUserAgent().connectTimeout(15_000).readTimeout(60_000)
                .saveToFile(to, com.intellij.openapi.progress.ProgressManager.getGlobalProgressIndicator())
        }

        private fun fileName(url: String) = url.substringBefore('?').substringAfterLast('/').ifBlank { "download" }
        /** One path segment from registry text: never `.`, `..` or anything with a separator. */
        internal fun safe(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_").let { if (it.isEmpty() || it.all { c -> c == '.' }) "_$it" else it }

        internal fun deleteTree(path: Path) {
            if (!Files.exists(path)) return
            Files.walk(path).use { it.sorted(Comparator.reverseOrder()).toList() }.forEach { Files.deleteIfExists(it) }
        }
    }
}
