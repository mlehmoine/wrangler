package dev.fart.settings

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
import dev.fart.agents.SessionMode
import dev.fart.agents.SessionModes

/** IDE-wide Fart preferences (Settings → Tools → Fart). */
@Service(Service.Level.APP)
@State(name = "FartSettings", storages = [Storage("fart.xml")])
class FartSettings : PersistentStateComponent<FartSettings.State> {
    class State {
        /**
         * Permission mode every new or resumed chat starts in, unless the chat chose its own.
         * Empty = leave it to the agent.
         */
        var defaultModeId: String = SessionModes.AUTO
    }

    private var state = State()
    override fun getState(): State = state
    override fun loadState(loaded: State) { state = loaded }

    /** Null when the agent's own default should be used. */
    val defaultModeId: String? get() = state.defaultModeId.ifBlank { null }

    companion object {
        fun getInstance(): FartSettings = service()
    }
}

class FartConfigurable : BoundConfigurable("Fart") {
    override fun createPanel(): DialogPanel {
        val settings = FartSettings.getInstance()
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
            }
        }
    }
}
