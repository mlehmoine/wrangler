package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.repo.FartImport
import io.github.mlehmoine.wrangler.repo.RepoEntry
import io.github.mlehmoine.wrangler.repo.WranglerReposState
import io.github.mlehmoine.wrangler.setup.ScriptContext
import io.github.mlehmoine.wrangler.setup.WranglerConfig
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Moving from Fart, the plugin's name before Wrangler. */
class FartImportTest {
    @get:Rule val tmp = TemporaryFolder()

    private val fartXml = """
        <application>
          <component name="FartRepos">
            <repos>
              <repo key="/home/me/projects/app">
                <FartState>
                  <option name="lastAgentId" value="claude-code" />
                  <tasks>
                    <task>
                      <option name="id" value="t_1" />
                      <option name="name" value="SEG-1 Fix it" />
                      <option name="branch" value="seg-1-fix-it" />
                      <option name="baseBranch" value="origin/main" />
                      <option name="worktreePath" value="/home/me/projects/app.fart/seg-1-fix-it" />
                      <option name="setup" value="OK" />
                      <sessionIds><option value="abc" /></sessionIds>
                    </task>
                    <task>
                      <option name="id" value="t_2" />
                      <option name="name" value="Two" />
                    </task>
                  </tasks>
                  <approvedScripts><option value="scripts/fart-worktree.sh" /></approvedScripts>
                </FartState>
              </repo>
            </repos>
          </component>
          <component name="FartSettings">
            <option name="defaultModeId" value="plan" />
          </component>
        </application>
    """.trimIndent()

    @Test fun importsTasksAndKeepsWhatWranglerAlreadyHas() {
        val options = tmp.newFolder("options").toPath()
        Files.writeString(options.resolve("fart.xml"), fartXml)
        val repos = WranglerReposState()
        repos.repos += RepoEntry().also { e ->
            e.key = "/home/me/projects/app"
            e.state.tasks += TaskRecord().also { it.id = "t_2"; it.name = "Already here" }
        }

        val result = FartImport.importState(options, repos, settings = null, expand = {})!!

        assertEquals(1, result.tasks)
        val state = repos.repos.single().state
        assertEquals(listOf("Already here", "SEG-1 Fix it"), state.tasks.map { it.name })
        val task = state.tasks.first { it.id == "t_1" }
        assertEquals("/home/me/projects/app.fart/seg-1-fix-it", task.worktreePath)
        assertEquals(listOf("abc"), task.sessionIds.toList())
        assertEquals("origin/main", task.baseBranch)
        assertEquals("claude-code", state.lastAgentId)
        assertEquals(setOf("scripts/fart-worktree.sh"), state.approvedScripts)
    }

    @Test fun nothingToImportWithoutFartXml() {
        assertNull(FartImport.importState(tmp.newFolder().toPath(), WranglerReposState(), settings = null, expand = {}))
    }

    @Test fun copiesLogsWithoutOverwriting() {
        val system = tmp.newFolder("system").toPath()
        val old = Files.createDirectories(system.resolve("fart/repo-1/t_1"))
        Files.writeString(old.resolve("setup.log"), "old")
        Files.writeString(old.resolve("teardown.log"), "old")
        val new = Files.createDirectories(system.resolve("wrangler/repo-1/t_1"))
        Files.writeString(new.resolve("teardown.log"), "new")

        FartImport.copyData(system)

        assertEquals("old", Files.readString(new.resolve("setup.log")))
        assertEquals("new", Files.readString(new.resolve("teardown.log")))
        assertTrue(Files.exists(old.resolve("setup.log")), "Fart's own files stay")
    }

    @Test fun readsFartJsonWhenWranglerJsonIsMissing() {
        val repo = tmp.newFolder("repo").toPath()
        Files.writeString(repo.resolve(".fart.json"), """{ "baseBranch": "origin/main" }""")
        val legacy = WranglerConfig.load(repo)
        assertEquals("origin/main", legacy.baseBranch)
        assertTrue(legacy.legacy)

        Files.writeString(repo.resolve(".wrangler.json"), """{ "baseBranch": "main" }""")
        val current = WranglerConfig.load(repo)
        assertEquals("main", current.baseBranch)
        assertFalse(current.legacy)
    }

    @Test fun scriptsFromFartJsonAlsoGetFartVariables() {
        val ctx = ScriptContext(
            event = ScriptContext.Event.TEARDOWN, taskId = "t_1", taskName = "n", taskSlug = "s", taskNumber = 3,
            branch = "b", baseBranch = "main", worktree = "/w", mainCheckout = "/m", ticketId = null, ticketUrl = null,
            outputFile = "/o", info = mapOf("PORT" to "3002"),
        )
        assertNull(ctx.environment()["FART_TASK_NUMBER"])
        val env = ctx.copy(legacyNames = true).environment()
        assertEquals("3", env["WRANGLER_TASK_NUMBER"])
        assertEquals("3", env["FART_TASK_NUMBER"])
        assertEquals("/o", env["FART_OUTPUT"])
        assertEquals("3002", env["FART_INFO_PORT"])
    }
}
