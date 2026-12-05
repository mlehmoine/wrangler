package io.github.mlehmoine.wrangler.tasks

import com.intellij.util.xmlb.annotations.MapAnnotation
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection

/** One repository's tasks and preferences, stored in the IDE's `wrangler.xml` (DESIGN §7). Mutable beans for XmlSerializer. */
class WranglerState {
    @XCollection(style = XCollection.Style.v2)
    var tasks: MutableList<TaskRecord> = mutableListOf()

    /** Manual order: index 0 is the top folder. */
    @XCollection(style = XCollection.Style.v2)
    var folders: MutableList<FolderRecord> = mutableListOf()

    var lastFolderId: String? = null
    var lastAgentId: String? = null

    /** Personal overrides (DESIGN §3.3, §3.7). Null/empty means "use .wrangler.json / default". */
    var branchTemplateOverride: String? = null
    var userTokenOverride: String? = null
    var baseBranchOverride: String? = null
    var setupScriptOverride: String? = null
    var teardownScriptOverride: String? = null
    var includeTicketInPrompt: Boolean = true

    /** Script commands the user approved to run (DESIGN §3.7 safety): re-asked when they change. */
    @XCollection(style = XCollection.Style.v2)
    var approvedScripts: MutableSet<String> = mutableSetOf()

    /** A deep copy, for saving while tasks keep changing. Call with this state's lock held. */
    fun copy(): WranglerState = WranglerState().also {
        it.tasks = tasks.mapTo(mutableListOf()) { t -> t.copy() }
        it.folders = folders.mapTo(mutableListOf()) { f -> f.copy() }
        it.lastFolderId = lastFolderId; it.lastAgentId = lastAgentId
        it.branchTemplateOverride = branchTemplateOverride; it.userTokenOverride = userTokenOverride
        it.baseBranchOverride = baseBranchOverride; it.setupScriptOverride = setupScriptOverride
        it.teardownScriptOverride = teardownScriptOverride; it.includeTicketInPrompt = includeTicketInPrompt
        it.approvedScripts = approvedScripts.toMutableSet()
    }

    /**
     * Merges tasks and preferences from [other] (an import from Fart): tasks and folders whose ids are already here
     * win, and settings fill in only what's unset. Returns the number of tasks added.
     */
    fun mergeFrom(other: WranglerState): Int {
        val ids = tasks.map { it.id }.toSet()
        val added = other.tasks.filter { it.id !in ids }.map { it.copy() }
        tasks += added
        val folderIds = folders.map { it.id }.toSet()
        folders += other.folders.filter { it.id !in folderIds }.map { it.copy() }
        if (lastFolderId == null) lastFolderId = other.lastFolderId
        if (lastAgentId == null) lastAgentId = other.lastAgentId
        if (branchTemplateOverride == null) branchTemplateOverride = other.branchTemplateOverride
        if (userTokenOverride == null) userTokenOverride = other.userTokenOverride
        if (baseBranchOverride == null) baseBranchOverride = other.baseBranchOverride
        if (setupScriptOverride == null) setupScriptOverride = other.setupScriptOverride
        if (teardownScriptOverride == null) teardownScriptOverride = other.teardownScriptOverride
        approvedScripts += other.approvedScripts
        return added.size
    }
}

@Tag("task")
class TaskRecord {
    var id: String = ""
    var name: String = ""
    var slug: String = ""
    var ticketId: String? = null
    var ticketUrl: String? = null
    var worktreePath: String = ""
    var branch: String = ""
    var baseBranch: String = ""
    var folderId: String? = null
    var agentId: String? = null
    /** Permission mode the user picked for this chat; null = the default from Settings → Tools → Wrangler. */
    var modeId: String? = null
    /** Model the user picked for this chat; null = the agent's default. */
    var modelId: String? = null
    /** Effort level the user picked for this chat; null = the agent's default. */
    var effortId: String? = null
    @XCollection(style = XCollection.Style.v2)
    var sessionIds: MutableList<String> = mutableListOf()
    var archived: Boolean = false
    /** True for the (at most one) task running in the main checkout (DESIGN §3.8). */
    var mainCheckout: Boolean = false
    /** True when the worktree was created outside Wrangler and adopted (DESIGN §3.4). */
    var adopted: Boolean = false
    /** Claude Code started in the task's terminal reports its status through hooks (DESIGN §4.2.2). */
    var observed: Boolean = false
    var lastUpdated: Long = 0
    var lastRead: Long = 0
    var taskNumber: Int = 0
    var setup: SetupState = SetupState.NONE
    @MapAnnotation(sortBeforeSave = true)
    var info: MutableMap<String, String> = mutableMapOf()
    var notes: String = ""

    fun copy(): TaskRecord = TaskRecord().also {
        it.id = id; it.name = name; it.slug = slug; it.ticketId = ticketId; it.ticketUrl = ticketUrl
        it.worktreePath = worktreePath; it.branch = branch; it.baseBranch = baseBranch; it.folderId = folderId
        it.agentId = agentId; it.modeId = modeId; it.modelId = modelId; it.effortId = effortId; it.sessionIds = sessionIds.toMutableList(); it.archived = archived
        it.mainCheckout = mainCheckout; it.adopted = adopted; it.observed = observed; it.lastUpdated = lastUpdated; it.lastRead = lastRead
        it.taskNumber = taskNumber; it.setup = setup; it.info = info.toMutableMap(); it.notes = notes
    }
}

enum class SetupState { NONE, RUNNING, FAILED, OK, SKIPPED }

@Tag("folder")
class FolderRecord {
    var id: String = ""
    var name: String = ""
    var expanded: Boolean = true

    fun copy(): FolderRecord = FolderRecord().also { it.id = id; it.name = name; it.expanded = expanded }
}
