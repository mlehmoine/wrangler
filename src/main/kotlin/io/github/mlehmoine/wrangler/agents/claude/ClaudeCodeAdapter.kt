package io.github.mlehmoine.wrangler.agents.claude

import com.intellij.util.EnvironmentUtil
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.agents.Availability
import io.github.mlehmoine.wrangler.agents.CommandAgent
import io.github.mlehmoine.wrangler.agents.acp.AcpCommand
import java.nio.file.Files
import java.nio.file.Path

/**
 * Claude Code over ACP via the `claude-agent-acp` adapter (DESIGN §4.2.1). Uses the user's existing
 * Claude Code login; Wrangler stores no credentials.
 */
class ClaudeCodeAdapter : CommandAgent() {
    override val id = ID
    override val displayName = "Claude Code"
    override val readsMcpJson = true

    override fun availability(): Availability =
        if (npx() != null) Availability.Available
        else Availability.Unavailable(WranglerBundle.message("claudeCodeAdapter.unavailable.noNpx"))

    override fun command(progress: (String) -> Unit): AcpCommand =
        AcpCommand((npx() ?: error((availability() as Availability.Unavailable).reason)).toString(), listOf("-y", PACKAGE))

    companion object {
        const val ID = "claude-code"
        /** Pinned: the version Wrangler's fixtures were recorded against (src/test/resources/acp). */
        const val PACKAGE = "@agentclientprotocol/claude-agent-acp@0.107.0"

        /**
         * Under the SDK, which the ACP adapter runs Claude Code through, Claude Code ignores its own "Claude in
         * Chrome: Enabled by default" setting; Chrome is connected only with `--chrome` or `CLAUDE_CODE_ENABLE_CFC=1`.
         * So Wrangler decides, from its setting, and says so explicitly either way.
         */
        fun chromeEnv(enabled: Boolean): Map<String, String> = mapOf("CLAUDE_CODE_ENABLE_CFC" to if (enabled) "1" else "0")

        fun chromeEnabled(
            choice: io.github.mlehmoine.wrangler.settings.WranglerSettings.ChromeChoice = io.github.mlehmoine.wrangler.settings.WranglerSettings.getInstance().state.chrome,
            env: Map<String, String> = shellEnv(),
        ): Boolean = when (choice) {
            io.github.mlehmoine.wrangler.settings.WranglerSettings.ChromeChoice.ON -> true
            io.github.mlehmoine.wrangler.settings.WranglerSettings.ChromeChoice.OFF -> false
            io.github.mlehmoine.wrangler.settings.WranglerSettings.ChromeChoice.FOLLOW_CLAUDE_CODE -> claudeChromeDefault(globalConfig(env))
        }

        /** Claude Code's global config: `$CLAUDE_CONFIG_DIR/.claude.json`, else `~/.claude.json`. */
        fun globalConfig(env: Map<String, String>): Path =
            env["CLAUDE_CONFIG_DIR"]?.takeIf { it.isNotBlank() }?.let { Path.of(it, ".claude.json") }
                ?: Path.of(System.getProperty("user.home"), ".claude.json")

        /** `claudeInChromeDefaultEnabled` from that config; false when it's missing or unreadable. */
        fun claudeChromeDefault(config: Path): Boolean = runCatching {
            val json = kotlinx.serialization.json.Json.parseToJsonElement(Files.readString(config))
            ((json as kotlinx.serialization.json.JsonObject)["claudeInChromeDefaultEnabled"] as? kotlinx.serialization.json.JsonPrimitive)
                ?.content == "true"
        }.getOrDefault(false)

        /**
         * How many `permissions.allow` rules of the project's `.claude/settings.json` (in [checkout]) Claude Code is
         * ignoring because the folder isn't trusted: until its trust dialog is accepted, it applies none of them and
         * asks for each command instead, explaining only on its stderr. Trust is recorded in its [config] as
         * `projects["<dir>"].hasTrustDialogAccepted`, for the repository's main checkout ([mainRoot]; worktrees share it)
         * or a folder above it. 0 when there are no rules, the folder is trusted, or the config can't be read.
         * Wrangler never trusts a folder itself: that's for the user to decide.
         */
        fun ignoredAllowRules(config: Path, checkout: Path, mainRoot: Path): Int {
            val rules = projectAllowRules(checkout)
            if (rules == 0) return 0
            val projects = if (!Files.exists(config)) kotlinx.serialization.json.JsonObject(emptyMap())
            else runCatching {
                val json = kotlinx.serialization.json.Json.parseToJsonElement(Files.readString(config)) as kotlinx.serialization.json.JsonObject
                json["projects"] as? kotlinx.serialization.json.JsonObject ?: kotlinx.serialization.json.JsonObject(emptyMap())
            }.getOrNull() ?: return 0
            val trustedDirs = projects.filterValues {
                ((it as? kotlinx.serialization.json.JsonObject)?.get("hasTrustDialogAccepted") as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
            }.keys.mapNotNull { key -> runCatching { variants(Path.of(key)) }.getOrNull() }.flatten().toSet()
            val trusted = listOf(mainRoot, checkout).any { dir ->
                variants(dir).any { v -> generateSequence(v) { it.parent }.any { it in trustedDirs } }
            }
            return if (trusted) 0 else rules
        }

        /** A path as written and with symlinks resolved (e.g. macOS's /tmp → /private/tmp), so either spelling matches. */
        private fun variants(dir: Path): Set<Path> {
            val abs = dir.toAbsolutePath().normalize()
            return setOfNotNull(abs, runCatching { abs.toRealPath() }.getOrNull())
        }

        /** Entries of `permissions.allow` in [checkout]'s `.claude/settings.json`; 0 when it has none or can't be read. */
        fun projectAllowRules(checkout: Path): Int = runCatching {
            val json = kotlinx.serialization.json.Json.parseToJsonElement(Files.readString(checkout.resolve(".claude").resolve("settings.json")))
            val permissions = (json as kotlinx.serialization.json.JsonObject)["permissions"] as? kotlinx.serialization.json.JsonObject
            (permissions?.get("allow") as? kotlinx.serialization.json.JsonArray)?.size ?: 0
        }.getOrDefault(0)

        /** The login-shell environment, so nvm/asdf/homebrew PATH entries work in a Dock-launched IDE. */
        fun shellEnv(): Map<String, String> = EnvironmentUtil.getEnvironmentMap()

        fun npx(): Path? = CommandAgent.resolve("npx")
    }
}
