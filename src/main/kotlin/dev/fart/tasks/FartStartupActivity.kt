package dev.fart.tasks

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** Reconcile on project open, on VCS change events, and on a slow poll (DESIGN §3.4, §3.5). */
class FartStartupActivity : ProjectActivity {
    /** Dev-only smoke check (runIde -Dfart.debug.openFirstChat=true): open a chat tab and log the outcome. */
    private fun debugOpenFirstChat(project: Project, service: TaskService) {
        val log = com.intellij.openapi.diagnostic.logger<FartStartupActivity>()
        service.scope.launch {
            delay(3_000)
            val task = service.model.value.tasks.firstOrNull() ?: run { log.warn("FART-DEBUG no tasks"); return@launch }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.EDT) {
                try {
                    dev.fart.ui.chat.ChatFiles.getInstance(project).open(task)
                    val editors = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
                        .getEditors(dev.fart.ui.chat.ChatFiles.getInstance(project).file(task))
                    log.warn("FART-DEBUG chat opened: " + editors.joinToString { it.javaClass.simpleName })
                } catch (e: Throwable) {
                    log.warn("FART-DEBUG chat failed", e)
                }
            }
        }
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    override suspend fun execute(project: Project) {
        val service = TaskService.getInstance(project)
        if (System.getProperty("fart.debug.openFirstChat") == "true") debugOpenFirstChat(project, service)
        if (service.repoRoot() == null) return
        val ticks = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        project.messageBus.connect(service.scope).subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener { ticks.tryEmit(Unit) })
        service.scope.launch { ticks.debounce(500.milliseconds).collect { service.refreshGit() } }
        service.scope.launch {
            while (true) {
                ticks.tryEmit(Unit)
                delay(1.minutes)
            }
        }
    }
}
