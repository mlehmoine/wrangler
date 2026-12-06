package io.github.mlehmoine.wrangler.ui

import io.github.mlehmoine.wrangler.WranglerBundle
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.UIUtil
import io.github.mlehmoine.wrangler.git.BranchCheck
import io.github.mlehmoine.wrangler.git.BranchTemplate
import io.github.mlehmoine.wrangler.git.WorktreeInfo
import io.github.mlehmoine.wrangler.git.WorktreePaths
import io.github.mlehmoine.wrangler.setup.SetupService
import io.github.mlehmoine.wrangler.agents.SessionManager
import io.github.mlehmoine.wrangler.ui.chat.ChatFiles
import io.github.mlehmoine.wrangler.tasks.CreateTaskRequest
import io.github.mlehmoine.wrangler.tasks.FolderRecord
import io.github.mlehmoine.wrangler.tasks.TaskNaming
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskService
import io.github.mlehmoine.wrangler.tickets.TicketResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.awt.FlowLayout
import javax.swing.Box
import javax.swing.ButtonGroup
import javax.swing.JPanel
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

/** Everything the dialog needs, loaded off the EDT before it opens so live checks are instant. */
internal class NewTaskContext(
    val template: String,
    val userName: String?,
    val defaultBase: String,
    val currentBranch: String?,
    val localBranches: List<String>,
    val remoteBranches: List<String>,
    val mainDirty: Boolean,
    /** False for a repo with no commits yet: worktrees need a commit to branch from. */
    val hasCommits: Boolean,
    val mainHolder: TaskRecord?,
    val worktreeRoot: Path,
    val usedFallbackRoot: Boolean,
    val takenPaths: Set<Path>,
    val folders: List<FolderRecord>,
    /** (id, display name) of every available agent, built-in first. */
    val agents: List<Pair<String, String>> = emptyList(),
    val lastAgentId: String? = null,
    /** Worktrees of this repo that no task tracks yet; offered under "Existing worktree" (DESIGN §3.4). */
    val unmanaged: List<WorktreeInfo> = emptyList(),
    /** True when a setup script is configured, so adopting can offer to run it. */
    val hasSetupScript: Boolean = false,
    /** In a window opened on a worktree no task tracks yet: preselect adopting it. */
    val preferredExisting: String? = null,
)

class NewTaskDialog internal constructor(
    private val project: Project,
    internal val ctx: NewTaskContext,
    initialFolderId: String?,
) : DialogWrapper(project) {

    internal val taskField = JBTextField().apply { emptyText.text = WranglerBundle.message("newTaskDialog.task.placeholder") }
    private val nameField = JBTextField()
    internal val branchField = JBTextField()
    internal val worktreeField = JBTextField()
    private val branchNote = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    internal val useExisting = JBCheckBox(WranglerBundle.message("newTaskDialog.useExistingBranch"))
    private val inWorktree = JBRadioButton(WranglerBundle.message("newTaskDialog.runIn.newWorktree"), true)
    internal val inMain = JBRadioButton(WranglerBundle.message("newTaskDialog.runIn.mainCheckout"))
    internal val inExisting = JBRadioButton(WranglerBundle.message("newTaskDialog.runIn.existingWorktree"))
    internal val existingCombo = ComboBox(ctx.unmanaged.toTypedArray()).apply {
        renderer = textListCellRenderer { wt -> wt?.let { "${it.branch ?: WranglerBundle.message("newTaskDialog.detached")} — ${it.path}" } ?: "" }
    }
    internal val runSetupForExisting = JBCheckBox(WranglerBundle.message("newTaskDialog.runSetupNow"))
    private val mainNote = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val mainNewBranch = JBCheckBox(WranglerBundle.message("newTaskDialog.mainNewBranch"))
    /** Every branch the base can be, default first: local, then remote. */
    internal val baseChoices = (listOf(ctx.defaultBase) + ctx.localBranches + ctx.remoteBranches).distinct()
    /** Typed into directly; the dropdown lists the branches matching what's typed. */
    internal val baseField = BranchPickerField(baseChoices, ctx.defaultBase)
    private val folderCombo = ComboBox(arrayOf<FolderRecord?>(null) + ctx.folders)
    internal val agentCombo = ComboBox(ctx.agents.toTypedArray()).apply {
        renderer = textListCellRenderer { it?.second ?: "" }
        selectedItem = ctx.agents.firstOrNull { it.first == ctx.lastAgentId } ?: ctx.agents.firstOrNull()
    }

    private var nameEdited = false
    private var branchEdited = false
    private var worktreeEdited = false
    private var updating = false
    private lateinit var newWorktreeRow: Row
    private lateinit var existingRows: List<Row>
    private var naming = TaskNaming.derive("", null)

    init {
        title = WranglerBundle.message("newTaskDialog.title")
        setOKButtonText(WranglerBundle.message("newTaskDialog.ok"))
        ButtonGroup().apply { add(inWorktree); add(inMain); add(inExisting) }
        if (ctx.unmanaged.isEmpty()) {
            inExisting.isEnabled = false
            inExisting.toolTipText = WranglerBundle.message("newTaskDialog.existing.noneLeft")
        }
        ctx.preferredExisting?.let { path ->
            ctx.unmanaged.firstOrNull { io.github.mlehmoine.wrangler.repo.RepoLocator.samePath(it.path, path) }?.let { wt ->
                existingCombo.selectedItem = wt
                inExisting.isSelected = true
            }
        }
        folderCombo.renderer = textListCellRenderer { it?.name ?: WranglerBundle.message("newTaskDialog.folder.none") }
        folderCombo.selectedItem = ctx.folders.firstOrNull { it.id == initialFolderId }

        if (ctx.mainHolder != null) {
            inMain.isEnabled = false
            mainNote.text = WranglerBundle.message("newTaskDialog.main.inUse", ctx.mainHolder.name)
        } else {
            mainNote.text = WranglerBundle.message("newTaskDialog.main.current", ctx.currentBranch ?: WranglerBundle.message("newTaskDialog.detached"))
        }
        if (!ctx.hasCommits) {
            inWorktree.isEnabled = false
            inWorktree.toolTipText = WranglerBundle.message("newTaskDialog.noCommits.tooltip")
            if (inMain.isEnabled) inMain.isSelected = true
            mainNewBranch.isEnabled = false
        }
        if (ctx.mainDirty) {
            mainNewBranch.isEnabled = false
            mainNewBranch.toolTipText = WranglerBundle.message("newTaskDialog.mainDirty.tooltip")
        }

        taskField.document.addDocumentListener(onChange { recompute() })
        nameField.document.addDocumentListener(onChange { if (!updating) nameEdited = true })
        branchField.document.addDocumentListener(onChange { if (!updating) branchEdited = true; checkBranch() })
        worktreeField.document.addDocumentListener(onChange { if (!updating) worktreeEdited = true })
        listOf(inWorktree, inMain, inExisting, mainNewBranch, useExisting).forEach { it.addActionListener { updateEnablement(); checkBranch() } }
        existingCombo.addActionListener { updateEnablement(); checkBranch() }
        init()
        recompute()
    }

    override fun getPreferredFocusedComponent(): JComponent = taskField

    override fun createCenterPanel(): JComponent = panel {
        row(WranglerBundle.message("newTaskDialog.label.task")) { cell(taskField).align(AlignX.FILL) }
        separator()
        row(WranglerBundle.message("newTaskDialog.label.name")) { cell(nameField).align(AlignX.FILL) }
        // Radios go in a plain panel: the DSL rejects bare radio cells outside buttonsGroup{}, and we manage the ButtonGroup ourselves.
        row(WranglerBundle.message("newTaskDialog.label.runIn")) {
            cell(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; add(inWorktree); add(Box.createHorizontalStrut(12)); add(inMain); add(Box.createHorizontalStrut(12)); add(inExisting) })
            cell(mainNote)
        }
        if (!ctx.hasCommits) row("") { comment(WranglerBundle.message("newTaskDialog.noCommits.comment")) }
        row("") { cell(mainNewBranch) }
        row(WranglerBundle.message("newTaskDialog.label.branch")) { cell(branchField).align(AlignX.FILL) }
        row("") { cell(branchNote); cell(useExisting) }
        newWorktreeRow = row(WranglerBundle.message("newTaskDialog.label.worktree")) { cell(worktreeField).align(AlignX.FILL) }
        existingRows = listOf(
            row(WranglerBundle.message("newTaskDialog.label.worktree")) { cell(existingCombo).align(AlignX.FILL) },
            row("") { cell(runSetupForExisting) }.visible(ctx.hasSetupScript),
        )
        collapsibleGroup(WranglerBundle.message("newTaskDialog.options")) {
            row(WranglerBundle.message("newTaskDialog.label.baseBranch")) { cell(baseField).align(AlignX.FILL) }
            row(WranglerBundle.message("newTaskDialog.label.agent")) { cell(agentCombo) }
            row(WranglerBundle.message("newTaskDialog.label.folder")) { cell(folderCombo) }
            if (ctx.usedFallbackRoot) row { comment(WranglerBundle.message("newTaskDialog.fallbackRoot.comment")) }
        }
    }

    // ---- Live derivation ----------------------------------------------------------------

    private fun recompute() {
        val input = taskField.text
        naming = TaskNaming.derive(input, TicketResolver.resolveAny(input))
        updating = true
        try {
            if (!nameEdited) nameField.text = naming.name
            if (!branchEdited) branchField.text = derivedBranch()
            if (!worktreeEdited) worktreeField.text = WorktreePaths.uniqueDir(ctx.worktreeRoot, naming.slug, ctx.takenPaths).toString()
        } finally {
            updating = false
        }
        updateEnablement()
        checkBranch()
    }

    private fun derivedBranch() = if (naming.slug.isEmpty()) "" else BranchTemplate.render(ctx.template, naming, ctx.userName)

    private fun isMain() = inMain.isSelected
    private fun isExisting() = inExisting.isSelected
    private fun selectedExisting() = existingCombo.selectedItem as? WorktreeInfo

    private fun updateEnablement() {
        val main = isMain()
        val existing = isExisting()
        mainNewBranch.isVisible = main
        if (::newWorktreeRow.isInitialized) {
            newWorktreeRow.visible(!existing)
            existingRows[0].visible(existing)
            existingRows[1].visible(existing && ctx.hasSetupScript)
        }
        worktreeField.isEnabled = !main
        baseField.isEnabled = !main
        branchField.isEnabled = !existing && (!main || mainNewBranch.isSelected)
        if (existing) {
            val wt = selectedExisting()
            updating = true
            branchField.text = wt?.branch.orEmpty()
            // With no task text, name the task after the worktree, as adopting from the tree does.
            if (!nameEdited && taskField.text.isBlank()) nameField.text = wt?.let(::defaultName).orEmpty()
            updating = false
        } else if (main && !mainNewBranch.isSelected) {
            updating = true; branchField.text = ctx.currentBranch.orEmpty(); updating = false
        } else if (main || !branchEdited) {
            updating = true; branchField.text = derivedBranch(); updating = false
        }
        if (!existing && !nameEdited && taskField.text.isBlank()) { updating = true; nameField.text = naming.name; updating = false }
    }

    private fun defaultName(wt: WorktreeInfo) = wt.branch ?: Path.of(wt.path).fileName.toString()

    private fun branchCheck(): BranchCheck? {
        if (isExisting()) return null
        if (isMain() && !mainNewBranch.isSelected) return null
        val b = branchField.text.trim()
        if (b.isEmpty()) return null
        return BranchCheck.of(b, ctx.localBranches, ctx.remoteBranches)
    }

    private fun checkBranch() {
        val check = branchCheck()
        val allowExisting = !isMain() && (check is BranchCheck.ExistsLocally || check is BranchCheck.ExistsOnRemote)
        useExisting.isVisible = allowExisting
        if (!allowExisting) useExisting.isSelected = false
        branchNote.text = when (check) {
            null, BranchCheck.Ok -> ""
            is BranchCheck.Invalid -> check.reason
            is BranchCheck.ExistsLocally -> WranglerBundle.message("newTaskDialog.branch.existsLocally", suffixed())
            is BranchCheck.ExistsOnRemote -> WranglerBundle.message("newTaskDialog.branch.existsOnRemote", check.remoteRef, suffixed())
            is BranchCheck.PrefixCollision ->
                WranglerBundle.message("newTaskDialog.branch.prefixCollision", check.existing)
        }
        if (ctx.userName == null && ctx.template.contains("{user}") && branchNote.text.isEmpty())
            branchNote.text = WranglerBundle.message("newTaskDialog.branch.noUserName")
    }

    private fun suffixed() = BranchCheck.suffixed(branchField.text.trim(), ctx.localBranches, ctx.remoteBranches)

    /**
     * By default a failed Create disables the button and nothing re-validates, so the error sticks even
     * after it's fixed (e.g. ticking "Use existing branch"). Keep Create enabled, and once an error has
     * been shown, validate continuously so it clears as soon as the input is fixed.
     */
    public override fun doValidate(): ValidationInfo? = validateInputs()?.withOKEnabled()

    private var trackingValidation = false

    override fun doValidateAll(): List<ValidationInfo> {
        val errors = super.doValidateAll()
        if (errors.isNotEmpty() && !trackingValidation) {
            trackingValidation = true
            javax.swing.SwingUtilities.invokeLater { if (!isDisposed) initValidation() }
        }
        return errors
    }

    private fun validateInputs(): ValidationInfo? {
        if (nameField.text.isBlank()) return ValidationInfo(WranglerBundle.message("newTaskDialog.validation.enterName"), taskField)
        if (isExisting()) {
            val wt = selectedExisting() ?: return ValidationInfo(WranglerBundle.message("newTaskDialog.validation.chooseWorktree"), existingCombo)
            if (wt.prunable || !java.nio.file.Files.isDirectory(Path.of(wt.path)))
                return ValidationInfo(WranglerBundle.message("newTaskDialog.validation.worktreeMissing"), existingCombo)
            return null
        }
        val check = branchCheck()
        if (isMain() && !mainNewBranch.isSelected && ctx.currentBranch == null)
            return ValidationInfo(WranglerBundle.message("newTaskDialog.validation.detachedHead"), inMain)
        if (!isMain() && !ctx.hasCommits)
            return ValidationInfo(WranglerBundle.message("newTaskDialog.validation.noCommits"), inWorktree)
        if (isMain() && ctx.mainHolder != null) return ValidationInfo(WranglerBundle.message("newTaskDialog.validation.mainInUse", ctx.mainHolder.name), inMain)
        when (check) {
            is BranchCheck.Invalid -> return ValidationInfo(check.reason, branchField)
            is BranchCheck.PrefixCollision -> return ValidationInfo(WranglerBundle.message("newTaskDialog.validation.prefixCollision", check.existing), branchField)
            is BranchCheck.ExistsLocally, is BranchCheck.ExistsOnRemote ->
                if (isMain()) return ValidationInfo(WranglerBundle.message("newTaskDialog.validation.branchExistsMain"), branchField)
                else if (!useExisting.isSelected) return ValidationInfo(WranglerBundle.message("newTaskDialog.validation.branchExists"), branchField)
            else -> {}
        }
        if (!isMain()) {
            if (!io.github.mlehmoine.wrangler.git.WorktreeOps.isSafeRef(baseField.text.trim().ifEmpty { ctx.defaultBase }))
                return ValidationInfo(WranglerBundle.message("newTaskDialog.validation.chooseBase"), baseField)
            if (worktreeField.text.isBlank()) return ValidationInfo(WranglerBundle.message("newTaskDialog.validation.chooseWorktreeDir"), worktreeField)
            val dir = runCatching { Path.of(worktreeField.text.trim()) }.getOrNull()
            if (dir == null || !dir.isAbsolute || dir.parent == null) return ValidationInfo(WranglerBundle.message("newTaskDialog.validation.fullPath"), worktreeField)
            if (java.nio.file.Files.exists(dir)) return ValidationInfo(WranglerBundle.message("newTaskDialog.validation.dirExists"), worktreeField)
        }
        return null
    }

    fun request(): CreateTaskRequest {
        if (isExisting()) {
            val wt = selectedExisting()!!
            return CreateTaskRequest(
                naming = naming.copy(name = nameField.text.trim(), slug = naming.slug.ifEmpty { io.github.mlehmoine.wrangler.tasks.Slug.of(Path.of(wt.path).fileName.toString()) }),
                branch = wt.branch.orEmpty(),
                createBranch = false,
                baseBranch = baseField.text.trim().ifEmpty { ctx.defaultBase },
                worktreePath = Path.of(wt.path),
                folderId = (folderCombo.selectedItem as? FolderRecord)?.id,
                agentId = (agentCombo.selectedItem as? Pair<*, *>)?.first as? String,
                existingWorktree = wt,
            )
        }
        val main = isMain()
        val existing = useExisting.isSelected
        val branch = branchField.text.trim()
        return CreateTaskRequest(
            naming = naming.copy(name = nameField.text.trim()),
            branch = branch,
            createBranch = if (main) mainNewBranch.isSelected else !existing,
            baseBranch = if (main) (ctx.currentBranch ?: "HEAD") else baseField.text.trim().ifEmpty { ctx.defaultBase },
            worktreePath = if (main) null else Path.of(worktreeField.text.trim()),
            folderId = (folderCombo.selectedItem as? FolderRecord)?.id,
            agentId = (agentCombo.selectedItem as? Pair<*, *>)?.first as? String,
        )
    }

    private fun onChange(f: () -> Unit) = object : DocumentAdapter() {
        override fun textChanged(e: DocumentEvent) = f()
    }

    companion object {
        fun show(project: Project, folderId: String?) {
            val service = TaskService.getInstance(project)
            val ctx = runWithModalProgressBlocking(project, WranglerBundle.message("newTaskDialog.progress.preparing")) {
                val repo = service.repoRoot() ?: return@runWithModalProgressBlocking null
                val config = service.config(repo)
                val (root, fallback) = WorktreePaths.chooseRoot(repo)
                val model = service.model.value
                NewTaskContext(
                    template = service.branchTemplate(config),
                    userName = service.userName(repo),
                    defaultBase = service.defaultBaseBranch(repo, config),
                    currentBranch = service.ops.currentBranch(repo),
                    localBranches = service.ops.localBranches(repo),
                    remoteBranches = service.ops.remoteBranches(repo),
                    mainDirty = service.ops.status(repo).hasUncommittedWork,
                    hasCommits = service.ops.hasCommits(repo),
                    mainHolder = model.mainCheckoutHolder,
                    worktreeRoot = root,
                    usedFallbackRoot = fallback,
                    takenPaths = model.tasks.map { Path.of(it.worktreePath).normalize() }.toSet(),
                    folders = model.folders,
                    agents = io.github.mlehmoine.wrangler.agents.AgentRegistry.all().map { it.id to it.displayName },
                    lastAgentId = service.settings().lastAgentId,
                    unmanaged = runCatching { service.unmanagedWorktrees(repo) }.getOrDefault(emptyList()).filter { !it.prunable },
                    hasSetupScript = service.setupCommand(config) != null,
                    preferredExisting = io.github.mlehmoine.wrangler.repo.WranglerProject.getInstance(project).scopedWorktree,
                )
            }
            if (ctx == null) {
                Messages.showErrorDialog(project, WranglerBundle.message("newTaskDialog.noRepo.message"), WranglerBundle.message("newTaskDialog.noRepo.title"))
                return
            }
            val dialog = NewTaskDialog(project, ctx, folderId ?: service.settings().lastFolderId)
            if (!dialog.showAndGet()) return
            val req = dialog.request()
            val runSetupForExisting = dialog.runSetupForExisting.isSelected   // read on the EDT, before the dialog is gone
            service.scope.launch {
                val task = try {
                    withBackgroundProgress(project, WranglerBundle.message("newTaskDialog.progress.creating", req.naming.name)) { service.createTask(req) }
                } catch (e: Exception) {
                    withContext(Dispatchers.EDT) {
                        Messages.showErrorDialog(project, e.message ?: e.toString(), WranglerBundle.message("newTaskDialog.createFailed.title"))
                    }
                    return@launch
                }
                if (ctx.usedFallbackRoot) {
                    NotificationGroupManager.getInstance().getNotificationGroup("Wrangler").createNotification(
                        WranglerBundle.message("newTaskDialog.notification.fallbackRoot", ctx.worktreeRoot.toString()),
                        NotificationType.INFORMATION,
                    ).notify(project)
                }
                // DESIGN §3.1 step 4 / §3.7: open the chat; start the agent only once setup succeeded.
                withContext(Dispatchers.EDT) { ChatFiles.getInstance(project).open(task) }
                val adopted = req.existingWorktree != null
                // Adopted worktrees were set up outside Wrangler; only run setup when asked (DESIGN §3.7).
                val setupOk = if (adopted && !runSetupForExisting) true
                    else SetupService.getInstance(project).runSetup(task, explicit = adopted)
                val sessions = SessionManager.getInstance(project)
                if (setupOk) sessions.start(task.id)
                else sessions.chat(task.id).accept(io.github.mlehmoine.wrangler.agents.AgentEvent.Note(
                    WranglerBundle.message("newTaskDialog.note.setupFailed")))
            }
        }
    }
}
