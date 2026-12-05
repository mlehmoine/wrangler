package io.github.mlehmoine.wrangler.agents.registry

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.io.HttpRequests
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The ACP Registry's agent list, cached in `<system>/wrangler/acp-registry.json` so agents start offline. The cache
 * is refreshed in the background once a day, and on demand from Settings.
 */
@Service(Service.Level.APP)
class AcpRegistry {
    private val cacheFile: Path = Path.of(PathManager.getSystemPath(), "wrangler", "acp-registry.json")
    @Volatile private var cached: Pair<Long, List<RegistryAgent>>? = null
    private val refreshing = AtomicBoolean()

    /** The cached list (empty before the first download). Starts a background refresh when it's a day old. */
    fun agents(): List<RegistryAgent> {
        if (isStale()) refreshInBackground()
        return read()
    }

    fun find(id: String): RegistryAgent? = agents().firstOrNull { it.id == id }

    /** Downloads the list now. Blocking: call off the EDT. */
    fun refresh(): List<RegistryAgent> {
        val text = HttpRequests.request(URL).productNameAsUserAgent().connectTimeout(10_000).readTimeout(30_000).readString()
        val agents = RegistryParser.parse(text)
        if (agents.isEmpty()) error("The ACP Registry returned no agents")
        Files.createDirectories(cacheFile.parent)
        val tmp = Files.createTempFile(cacheFile.parent, "acp-registry", ".json")
        try {
            Files.writeString(tmp, text)
            Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
        cached = null
        return read()
    }

    private fun refreshInBackground() {
        if (!refreshing.compareAndSet(false, true)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            try { refresh() } catch (e: Exception) { LOG.info("Couldn't refresh the ACP Registry: ${e.message}") } finally { refreshing.set(false) }
        }
    }

    private fun isStale(): Boolean = runCatching {
        Files.getLastModifiedTime(cacheFile).toInstant().isBefore(Instant.now().minus(Duration.ofDays(1)))
    }.getOrDefault(true)

    private fun read(): List<RegistryAgent> {
        val mtime = runCatching { Files.getLastModifiedTime(cacheFile).toMillis() }.getOrNull() ?: return emptyList()
        cached?.takeIf { it.first == mtime }?.let { return it.second }
        val agents = runCatching { RegistryParser.parse(Files.readString(cacheFile)) }
            .onFailure { LOG.warn("Ignoring unreadable $cacheFile", it) }.getOrDefault(emptyList())
        cached = mtime to agents
        return agents
    }

    companion object {
        const val URL = "https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json"
        const val PAGE = "https://agentclientprotocol.com/registry"
        /** Claude Code is built in, with Wrangler's own settings (Claude in Chrome), so the registry's copy is left out. */
        val HIDDEN = setOf("claude-acp")
        private val LOG = logger<AcpRegistry>()
        fun getInstance(): AcpRegistry = service()
    }
}
