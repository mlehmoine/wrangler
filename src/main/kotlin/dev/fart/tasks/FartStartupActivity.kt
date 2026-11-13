package dev.fart.tasks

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
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    override suspend fun execute(project: Project) {
        val service = TaskService.getInstance(project)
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
