package io.github.mlehmoine.wrangler.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import io.github.mlehmoine.wrangler.agents.SessionMode
import io.github.mlehmoine.wrangler.agents.SessionModes

/** IDE-wide Wrangler preferences (Settings → Tools → Wrangler). */
@Service(Service.Level.APP)
// Not synced (Settings Sync, Backup and Sync): custom agents' env may hold API keys, and the repositories part is machine paths.
@State(name = "WranglerSettings", storages = [Storage("wrangler.xml", roamingType = com.intellij.openapi.components.RoamingType.DISABLED)])
class WranglerSettings : PersistentStateComponent<WranglerSettings.State> {
    class State {
        /**
         * Permission mode every new or resumed chat starts in, unless the chat chose its own.
         * Empty = leave it to the agent.
         */
        var defaultModeId: String = SessionModes.AUTO

        /** Balloons when a task needs you, finishes, or stalls (DESIGN §5.4). */
        var notify: Boolean = true

        /** Also the operating system's notifications, while the IDE is in the background. */
        var systemNotify: Boolean = false

        /** Minutes a working agent may go without sending anything before its task shows Stalled; 0 = never. */
        var stallMinutes: Int = 10

        /** Whether agents get the MCP servers in the repository's `.mcp.json` (DESIGN §4.2.1). */
        var passMcpServers: Boolean = true

        /** Whether Claude Code agents get the Claude in Chrome browser tools. */
        var chrome: ChromeChoice = ChromeChoice.FOLLOW_CLAUDE_CODE

        /** Claude Code's models and efforts, from before they were remembered per agent ([agents]); read only. */
        @com.intellij.util.xmlb.annotations.XCollection(style = com.intellij.util.xmlb.annotations.XCollection.Style.v2)
        var knownModels: MutableList<ModelBean> = mutableListOf()

        @com.intellij.util.xmlb.annotations.XCollection(style = com.intellij.util.xmlb.annotations.XCollection.Style.v2)
        var knownEfforts: MutableList<ModelBean> = mutableListOf()

        /** What each agent offered last time, so a chat can pick before its agent starts. */
        @com.intellij.util.xmlb.annotations.XCollection(style = com.intellij.util.xmlb.annotations.XCollection.Style.v2)
        var agents: MutableList<AgentMemory> = mutableListOf()

        /** Agents added from the ACP Registry, by registry id. */
        @com.intellij.util.xmlb.annotations.XCollection(style = com.intellij.util.xmlb.annotations.XCollection.Style.v2, elementName = "registryAgent")
        var registryAgents: MutableList<String> = mutableListOf()

        /** Agents the user configured by command. */
        @com.intellij.util.xmlb.annotations.XCollection(style = com.intellij.util.xmlb.annotations.XCollection.Style.v2)
        var customAgents: MutableList<CustomAgentBean> = mutableListOf()
    }

    @com.intellij.util.xmlb.annotations.Tag("agent")
    class AgentMemory {
        @com.intellij.util.xmlb.annotations.Attribute var id: String = ""
        @com.intellij.util.xmlb.annotations.XCollection(style = com.intellij.util.xmlb.annotations.XCollection.Style.v2, propertyElementName = "models")
        var models: MutableList<ModelBean> = mutableListOf()
        @com.intellij.util.xmlb.annotations.XCollection(style = com.intellij.util.xmlb.annotations.XCollection.Style.v2, propertyElementName = "efforts")
        var efforts: MutableList<ModelBean> = mutableListOf()
        @com.intellij.util.xmlb.annotations.XCollection(style = com.intellij.util.xmlb.annotations.XCollection.Style.v2, propertyElementName = "modes")
        var modes: MutableList<ModelBean> = mutableListOf()
    }

    /** An ACP agent started with a command line (Settings → Tools → Wrangler → Agents). */
    @com.intellij.util.xmlb.annotations.Tag("customAgent")
    class CustomAgentBean {
        var name: String = ""
        var command: String = ""
        @com.intellij.util.xmlb.annotations.XCollection(style = com.intellij.util.xmlb.annotations.XCollection.Style.v2, elementName = "arg")
        var args: MutableList<String> = mutableListOf()
        @com.intellij.util.xmlb.annotations.MapAnnotation(surroundWithTag = false)
        var env: MutableMap<String, String> = linkedMapOf()

        fun copy() = CustomAgentBean().also { it.name = name; it.command = command; it.args = args.toMutableList(); it.env = LinkedHashMap(env) }
    }

    @com.intellij.util.xmlb.annotations.Tag("model")
    class ModelBean {
        var id: String = ""
        var name: String = ""
        var description: String? = null
    }

    /**
     * Agents report what they offer from background threads while the IDE may be saving: an update builds a new
     * entry and a new list and swaps it in, so a save never sees a list or an entry change under it.
     */
    private fun updateMemory(agentId: String, change: (AgentMemory) -> Unit) = synchronized(this) {
        val old = state.agents.firstOrNull { it.id == agentId }
        val updated = AgentMemory().also { m ->
            m.id = agentId
            if (old != null) { m.models = old.models; m.efforts = old.efforts; m.modes = old.modes }
            change(m)
        }
        state.agents = state.agents.filterTo(mutableListOf()) { it.id != agentId }.also { it += updated }
    }
    private fun remembered(agentId: String): AgentMemory? = synchronized(this) { state.agents.firstOrNull { it.id == agentId } }
    private val legacyAgent = io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter.ID

    fun knownModels(agentId: String): List<io.github.mlehmoine.wrangler.agents.SessionModel> =
        (remembered(agentId)?.models?.takeIf { it.isNotEmpty() } ?: state.knownModels.takeIf { agentId == legacyAgent }.orEmpty()).map(::fromBean)

    fun rememberModels(agentId: String, models: List<io.github.mlehmoine.wrangler.agents.SessionModel>) {
        updateMemory(agentId) { it.models = models.mapTo(mutableListOf(), ::toBean) }
    }

    fun knownEfforts(agentId: String): List<io.github.mlehmoine.wrangler.agents.SessionModel> =
        (remembered(agentId)?.efforts?.takeIf { it.isNotEmpty() } ?: state.knownEfforts.takeIf { agentId == legacyAgent }.orEmpty()).map(::fromBean)

    fun rememberEfforts(agentId: String, efforts: List<io.github.mlehmoine.wrangler.agents.SessionModel>) {
        updateMemory(agentId) { it.efforts = efforts.mapTo(mutableListOf(), ::toBean) }
    }

    /** The modes [agentId] offered last time; Claude Code's are known before it ever runs. */
    fun knownModes(agentId: String): List<SessionMode> =
        remembered(agentId)?.modes?.takeIf { it.isNotEmpty() }?.map { SessionMode(it.id, it.name, it.description) }
            ?: SessionModes.CLAUDE.takeIf { agentId == legacyAgent }.orEmpty()

    fun rememberModes(agentId: String, modes: List<SessionMode>) {
        updateMemory(agentId) { mem -> mem.modes = modes.mapTo(mutableListOf()) { m -> ModelBean().also { it.id = m.id; it.name = m.name; it.description = m.description } } }
    }

    private fun fromBean(b: ModelBean) = io.github.mlehmoine.wrangler.agents.SessionModel(b.id, b.name, b.description)
    private fun toBean(m: io.github.mlehmoine.wrangler.agents.SessionModel) = ModelBean().also { it.id = m.id; it.name = m.name; it.description = m.description }

    @Volatile private var state = State()
    override fun getState(): State = state
    override fun loadState(loaded: State) { state = loaded }

    enum class ChromeChoice(val label: String) {
        FOLLOW_CLAUDE_CODE("Same as Claude Code's “Enabled by default”"),
        ON("Always on"),
        OFF("Off"),
    }

    /** Null when the agent's own default should be used. */
    val defaultModeId: String? get() = state.defaultModeId.ifBlank { null }

    companion object {
        fun getInstance(): WranglerSettings = service()
    }
}

class WranglerConfigurable : BoundConfigurable("Wrangler") {
    override fun createPanel(): DialogPanel {
        val settings = WranglerSettings.getInstance()
        val agentDefault = SessionMode("", "Agent's default")
        val choices = listOf(agentDefault) + SessionModes.CLAUDE
        return panel {
            group("Notifications") {
                lateinit var notify: com.intellij.ui.dsl.builder.Cell<javax.swing.JCheckBox>
                row {
                    notify = checkBox("Notify me when a task needs me, finishes, or stalls")
                        .bindSelected({ settings.state.notify }, { settings.state.notify = it })
                        .comment("Not for the chat you're looking at.")
                }
                row {
                    checkBox("Also as system notifications while the IDE is in the background")
                        .bindSelected({ settings.state.systemNotify }, { settings.state.systemNotify = it })
                        .enabledIf(notify.selected)
                }
            }
            group("Chat") {
                row("Default mode:") {
                    comboBox(choices, textListCellRenderer { it?.name ?: "" })
                        .bindItem(
                            { choices.firstOrNull { it.id == settings.state.defaultModeId } ?: agentDefault },
                            { settings.state.defaultModeId = it?.id.orEmpty() },
                        )
                        .comment("The permission mode new chats start in, for agents that offer it. Each chat can pick its own " +
                            "mode in its header; that choice is kept for the chat and wins over this default.")
                }
                row("Claude in Chrome:") {
                    comboBox(WranglerSettings.ChromeChoice.entries, textListCellRenderer { it?.label ?: "" })
                        .bindItem({ settings.state.chrome }, { settings.state.chrome = it ?: WranglerSettings.ChromeChoice.FOLLOW_CLAUDE_CODE })
                        .comment("Lets agents drive your Chrome browser, as <code>claude --chrome</code> does in a terminal. " +
                            "Needs the Claude in Chrome extension. Applies to agents started after the change.")
                }
                row("Stalled after:") {
                    intTextField(0..1440)
                        .bindIntText({ settings.state.stallMinutes }, { settings.state.stallMinutes = it })
                        .gap(com.intellij.ui.dsl.builder.RightGap.SMALL)
                    label("minutes without activity")
                }.rowComment("A working agent that sends nothing for this long shows as Stalled. A long build or test run " +
                    "can be quiet too. 0 turns this off.")
                row {
                    checkBox("Give agents the repository's MCP servers (.mcp.json)")
                        .bindSelected({ settings.state.passMcpServers }, { settings.state.passMcpServers = it })
                        .comment("For agents that don't read <code>.mcp.json</code> themselves (Claude Code does). Only in " +
                            "trusted projects, and Wrangler asks you first whenever the file changes.")
                }
            }
        }
    }
}
