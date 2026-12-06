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

        /** The login-shell environment, so nvm/asdf/homebrew PATH entries work in a Dock-launched IDE. */
        fun shellEnv(): Map<String, String> = EnvironmentUtil.getEnvironmentMap()

        fun npx(): Path? = CommandAgent.resolve("npx")
    }
}
