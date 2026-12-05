package io.github.mlehmoine.wrangler.repo

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.PathMacroManager
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.util.JDOMUtil
import com.intellij.util.xmlb.XmlSerializer
import io.github.mlehmoine.wrangler.settings.WranglerSettings
import org.jdom.Element
import java.nio.file.Files
import java.nio.file.Path

/**
 * One-time import from Fart, the plugin's name before it became Wrangler. Fart kept its tasks and settings in
 * `<config>/options/fart.xml` and its logs and chat histories under `<system>/fart/`. Both are copied, never moved,
 * so Fart's own data stays as it was. Worktrees stay where they are: agents key their saved sessions on the path.
 */
object FartImport {
    const val FART_PLUGIN_ID = "dev.fart"

    data class Result(val tasks: Int, val repos: Int)

    /** Reads Fart's state from [optionsDir] and merges it into [repos] and [settings]. Null when there's nothing to import. */
    fun importState(optionsDir: Path, repos: WranglerReposState, settings: WranglerSettings?, expand: (Element) -> Unit = ::expandMacros): Result? {
        val file = optionsDir.resolve("fart.xml")
        if (!Files.isRegularFile(file)) return null
        val root = JDOMUtil.load(file)
        expand(root)
        renameFartTags(root)
        fun component(name: String) = root.getChildren("component").firstOrNull { it.getAttributeValue("name") == name }

        var tasks = 0
        var count = 0
        component("FartRepos")?.let { XmlSerializer.deserialize(it, WranglerReposState::class.java) }?.repos?.forEach { old ->
            val entry = repos.repos.firstOrNull { it.key == old.key } ?: RepoEntry().also { it.key = old.key; repos.repos += it }
            val added = entry.state.mergeFrom(old.state)
            if (old.state.tasks.isNotEmpty()) count++
            tasks += added
        }
        if (settings != null) component("FartSettings")?.let {
            settings.loadState(XmlSerializer.deserialize(it, WranglerSettings.State::class.java))
        }
        return Result(tasks, count)
    }

    /** Fart's class names became element names (`<FartState>`); the renamed classes expect `<WranglerState>`. */
    private fun renameFartTags(element: Element) {
        if (element.name.startsWith("Fart")) element.name = "Wrangler" + element.name.removePrefix("Fart")
        element.children.forEach(::renameFartTags)
    }

    /** Copies `<system>/fart/` into `<system>/wrangler/`, never overwriting. */
    fun copyData(systemDir: Path) {
        val from = systemDir.resolve("fart")
        if (Files.isDirectory(from)) copyTree(from, systemDir.resolve("wrangler"))
    }

    private fun copyTree(from: Path, to: Path) {
        Files.createDirectories(to)
        Files.list(from).use { it.toList() }.forEach { src ->
            val dst = to.resolve(src.fileName.toString())
            when {
                Files.isDirectory(src) -> copyTree(src, dst)
                !Files.exists(dst) -> Files.copy(src, dst)
            }
        }
    }

    /** True while the Fart plugin is installed and enabled: both would manage the same worktrees. */
    fun fartEnabled(): Boolean {
        val id = PluginId.findId(FART_PLUGIN_ID) ?: return false
        return PluginManagerCore.getPlugin(id)?.let { !PluginManagerCore.isDisabled(id) } == true
    }

    /** Runs the whole import against the IDE's own directories. */
    fun run(repos: WranglerReposState): Result? {
        val result = runCatching { importState(Path.of(PathManager.getOptionsPath()), repos, WranglerSettings.getInstance()) }
            .onFailure { LOG.warn("Couldn't import Fart's tasks", it) }.getOrNull()
        if (result != null) runCatching { copyData(Path.of(PathManager.getSystemPath())) }
            .onFailure { LOG.warn("Couldn't copy Fart's logs", it) }
        return result
    }

    private fun expandMacros(element: Element) =
        PathMacroManager.getInstance(ApplicationManager.getApplication()).expandPaths(element)

    private val LOG = com.intellij.openapi.diagnostic.logger<FartImport>()
}
