package io.github.mlehmoine.wrangler.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import io.github.mlehmoine.wrangler.agents.SessionMode
import io.github.mlehmoine.wrangler.agents.SessionModes

/** IDE-wide Wrangler preferences (Settings → Tools → Wrangler). */
@Service(Service.Level.APP)
@State(name = "WranglerSettings", storages = [Storage("wrangler.xml")])
class WranglerSettings : PersistentStateComponent<WranglerSettings.State> {
    class State {
        /**
         * Permission mode every new or resumed chat starts in, unless the chat chose its own.
         * Empty = leave it to the agent.
         */
        var defaultModeId: String = SessionModes.AUTO

        /** Whether Claude Code agents get the Claude in Chrome browser tools. */
        var chrome: ChromeChoice = ChromeChoice.FOLLOW_CLAUDE_CODE

        /** The models the agent offered last time, so a chat can pick one before its agent starts. */
        @com.intellij.util.xmlb.annotations.XCollection(style = com.intellij.util.xmlb.annotations.XCollection.Style.v2)
        var knownModels: MutableList<ModelBean> = mutableListOf()

        /** The effort levels offered last time (they vary by model; empty lists are not remembered). */
        @com.intellij.util.xmlb.annotations.XCollection(style = com.intellij.util.xmlb.annotations.XCollection.Style.v2)
        var knownEfforts: MutableList<ModelBean> = mutableListOf()
    }

    @com.intellij.util.xmlb.annotations.Tag("model")
    class ModelBean {
        var id: String = ""
        var name: String = ""
        var description: String? = null
    }

    var knownModels: List<io.github.mlehmoine.wrangler.agents.SessionModel>
        get() = state.knownModels.map(::fromBean)
        set(models) { state.knownModels = models.mapTo(mutableListOf(), ::toBean) }

    var knownEfforts: List<io.github.mlehmoine.wrangler.agents.SessionModel>
        get() = state.knownEfforts.map(::fromBean)
        set(efforts) { state.knownEfforts = efforts.mapTo(mutableListOf(), ::toBean) }

    private fun fromBean(b: ModelBean) = io.github.mlehmoine.wrangler.agents.SessionModel(b.id, b.name, b.description)
    private fun toBean(m: io.github.mlehmoine.wrangler.agents.SessionModel) = ModelBean().also { it.id = m.id; it.name = m.name; it.description = m.description }

    private var state = State()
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
            group("Chat") {
                row("Default mode:") {
                    comboBox(choices, textListCellRenderer { it?.name ?: "" })
                        .bindItem(
                            { choices.firstOrNull { it.id == settings.state.defaultModeId } ?: agentDefault },
                            { settings.state.defaultModeId = it?.id.orEmpty() },
                        )
                        .comment("The permission mode new chats start in. Each chat can pick its own mode in its header; " +
                            "that choice is kept for the chat and wins over this default.")
                }
                row("Claude in Chrome:") {
                    comboBox(WranglerSettings.ChromeChoice.entries, textListCellRenderer { it?.label ?: "" })
                        .bindItem({ settings.state.chrome }, { settings.state.chrome = it ?: WranglerSettings.ChromeChoice.FOLLOW_CLAUDE_CODE })
                        .comment("Lets agents drive your Chrome browser, as <code>claude --chrome</code> does in a terminal. " +
                            "Needs the Claude in Chrome extension. Applies to agents started after the change.")
                }
            }
        }
    }
}
