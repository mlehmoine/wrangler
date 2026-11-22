package dev.fart

import dev.fart.git.GitStatusParser
import dev.fart.git.WorktreeListParser
import dev.fart.setup.FartConfig
import dev.fart.setup.FartConfigException
import dev.fart.setup.FartOutput
import dev.fart.setup.ScriptCommand
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParsersTest {
    @Test fun worktreeList() {
        val out = """
            worktree /repo
            HEAD 1111111111111111111111111111111111111111
            branch refs/heads/main

            worktree /repo.fart/a
            HEAD 2222222222222222222222222222222222222222
            detached
            locked reason here

            worktree /repo.fart/b
            HEAD 3333333333333333333333333333333333333333
            branch refs/heads/jdoe/b
            prunable gitdir file points to non-existent location

        """.trimIndent()
        val list = WorktreeListParser.parse(out)
        assertEquals(3, list.size)
        assertEquals("main", list[0].branch)
        assertTrue(list[1].detached); assertTrue(list[1].locked); assertEquals("reason here", list[1].lockedReason)
        assertNull(list[1].branch)
        assertEquals("jdoe/b", list[2].branch); assertTrue(list[2].prunable)
    }

    @Test fun gitStatus() {
        val out = "M  staged.txt\u0000 M unstaged.txt\u0000?? new.txt\u0000R  new-name.txt\u0000old-name.txt\u0000!! ignored\u0000"
        val s = GitStatusParser.parse(out)
        assertEquals(listOf("staged.txt", "unstaged.txt", "new.txt", "new-name.txt"), s.entries.map { it.path })
        assertEquals(2, s.staged); assertEquals(1, s.unstaged); assertEquals(1, s.untracked)
        assertTrue(s.hasUncommittedWork)
        assertFalse(GitStatusParser.parse("").hasUncommittedWork)
    }

    @Test fun fartConfig() {
        val c = FartConfig.parse(
            """
            {
              "branchTemplate": "{user}/{slug}", // comment
              "baseBranch": "main",
              "worktree": { "setup": "scripts/fart/setup.sh", "teardown": ["bash", "scripts/x.sh"], },
              "unknown": 1
            }
            """.trimIndent()
        )
        assertEquals("main", c.baseBranch)
        assertEquals(ScriptCommand(listOf("scripts/fart/setup.sh")), c.setup)
        assertEquals(ScriptCommand(listOf("bash", "scripts/x.sh")), c.teardown)
        assertEquals(FartConfig(), FartConfig.parse("{}"))
        assertFailsWith<FartConfigException> { FartConfig.parse("""{"worktree": {"setup": 3}}""") }
        assertFailsWith<FartConfigException> { FartConfig.parse("[]") }
    }

    @Test fun fartOutput() {
        assertEquals(
            mapOf("WEB_URL" to "http://localhost:3002", "PORT" to "3002"),
            FartOutput.parse("WEB_URL=http://localhost:3002\r\nbad-key=x\nPORT=3002\n# comment\n"),
        )
    }
}

class RepoScopingTest {
    private fun task(id: String, path: String, archived: Boolean = false) =
        dev.fart.tasks.TaskRecord().apply { this.id = id; name = id; worktreePath = path; this.archived = archived }

    @org.junit.Test fun worktreeWindowListsOnlyItsTask() {
        val model = dev.fart.tasks.FartModel(
            tasks = listOf(task("a", "/r/wt-a"), task("b", "/r/wt-b"), task("m", "/r")),
            folders = listOf(dev.fart.tasks.FolderRecord().apply { id = "f"; name = "F" }),
            unmanaged = listOf(dev.fart.git.WorktreeInfo("/r/other", null, "other")),
        )
        val items = dev.fart.ui.TaskTreeModel.build(model, dev.fart.ui.TaskFilter.ACTIVE, "/r/wt-b")
        kotlin.test.assertEquals(listOf("b"), items.map { (it as dev.fart.ui.TreeItem.Task).task.id })
    }

    @org.junit.Test fun untrackedWorktreeWindowOffersOnlyItself() {
        val model = dev.fart.tasks.FartModel(
            tasks = listOf(task("a", "/r/wt-a")),
            unmanaged = listOf(dev.fart.git.WorktreeInfo("/r/mine", null, "mine"), dev.fart.git.WorktreeInfo("/r/other", null, "other")),
        )
        val items = dev.fart.ui.TaskTreeModel.build(model, dev.fart.ui.TaskFilter.ACTIVE, "/r/mine")
        val group = items.single() as dev.fart.ui.TreeItem.Unmanaged
        kotlin.test.assertEquals(listOf("/r/mine"), group.worktrees.map { it.path })
    }

    @org.junit.Test fun repoStateRoundTripsThroughXml() {
        val state = dev.fart.repo.FartReposState().apply {
            repos += dev.fart.repo.RepoEntry().apply {
                key = "/r"
                state.tasks += task("t_1", "/r/wt-a")
                state.folders += dev.fart.tasks.FolderRecord().apply { id = "f"; name = "Folder" }
                state.lastAgentId = "claude-code"
            }
        }
        val xml = com.intellij.util.xmlb.XmlSerializer.serialize(state)
        val back = com.intellij.util.xmlb.XmlSerializer.deserialize(xml, dev.fart.repo.FartReposState::class.java)
        val entry = back.repos.single()
        kotlin.test.assertEquals("/r", entry.key)
        kotlin.test.assertEquals(listOf("t_1"), entry.state.tasks.map { it.id })
        kotlin.test.assertEquals("/r/wt-a", entry.state.tasks.single().worktreePath)
        kotlin.test.assertEquals("Folder", entry.state.folders.single().name)
        kotlin.test.assertEquals("claude-code", entry.state.lastAgentId)
    }
}

class DefaultBranchTest {
    private fun pick(head: String?, locals: List<String>, remotes: List<String> = emptyList()) =
        dev.fart.git.DefaultBranch.pick(head, locals, remotes)

    @org.junit.Test fun prefersOriginHead() {
        kotlin.test.assertEquals("develop", pick("origin/develop", listOf("main", "develop")))
        kotlin.test.assertEquals("origin/develop", pick("origin/develop", listOf("main")))
    }

    @org.junit.Test fun fallsBackToMainThenMaster() {
        kotlin.test.assertEquals("main", pick(null, listOf("feature", "master", "main")))
        kotlin.test.assertEquals("master", pick(null, listOf("feature", "master")))
        kotlin.test.assertEquals("origin/master", pick(null, listOf("feature"), listOf("origin/master")))
        kotlin.test.assertEquals(null, pick(null, listOf("feature")))
    }
}

class NameStatusParserTest {
    @org.junit.Test fun parsesNulSeparatedNameStatus() {
        val out = "M\u0000src/a.kt\u0000R087\u0000old.kt\u0000new.kt\u0000A\u0000added.kt\u0000D\u0000gone.kt\u0000T\u0000link\u0000"
        val files = dev.fart.git.NameStatusParser.parse(out)
        kotlin.test.assertEquals(
            listOf("M src/a.kt", "R old.kt -> new.kt", "A added.kt", "D gone.kt", "M link"),
            dev.fart.ui.WorktreeViews.summary(files),
        )
        kotlin.test.assertEquals("old.kt", files[1].beforePath)
        kotlin.test.assertEquals(null, files[2].beforePath)
        kotlin.test.assertEquals(false, files[3].existsNow)
    }

    @org.junit.Test fun parsesUntrackedAndEmptyOutput() {
        kotlin.test.assertEquals(emptyList(), dev.fart.git.NameStatusParser.parse(""))
        kotlin.test.assertEquals(listOf("U a b.txt", "U dir/c.txt"),
            dev.fart.ui.WorktreeViews.summary(dev.fart.git.NameStatusParser.untracked("a b.txt\u0000dir/c.txt\u0000")))
    }
}

class ClaudeInChromeSettingTest {
    private fun config(json: String?): java.nio.file.Path {
        val dir = java.nio.file.Files.createTempDirectory("fart-claude-config")
        if (json != null) java.nio.file.Files.writeString(dir.resolve(".claude.json"), json)
        return dir
    }

    @Test fun followsClaudeCodesEnabledByDefault() {
        run {
            val follow = dev.fart.settings.FartSettings.ChromeChoice.FOLLOW_CLAUDE_CODE
            fun enabled(json: String?) = dev.fart.agents.claude.ClaudeCodeAdapter.chromeEnabled(follow, mapOf("CLAUDE_CONFIG_DIR" to config(json).toString()))
            assertTrue(enabled("""{"claudeInChromeDefaultEnabled": true, "other": 1}"""))
            assertFalse(enabled("""{"claudeInChromeDefaultEnabled": false}"""))
            assertFalse(enabled("""{}"""))
            assertFalse(enabled(null), "no config file")
            assertFalse(enabled("not json"))
        }
    }

    @Test fun explicitChoiceWins() {
        val env = mapOf("CLAUDE_CONFIG_DIR" to config("""{"claudeInChromeDefaultEnabled": true}""").toString())
        assertFalse(dev.fart.agents.claude.ClaudeCodeAdapter.chromeEnabled(dev.fart.settings.FartSettings.ChromeChoice.OFF, env))
        assertTrue(dev.fart.agents.claude.ClaudeCodeAdapter.chromeEnabled(dev.fart.settings.FartSettings.ChromeChoice.ON, mapOf("CLAUDE_CONFIG_DIR" to config(null).toString())))
        assertEquals(mapOf("CLAUDE_CODE_ENABLE_CFC" to "1"), dev.fart.agents.claude.ClaudeCodeAdapter.chromeEnv(true))
        assertEquals(mapOf("CLAUDE_CODE_ENABLE_CFC" to "0"), dev.fart.agents.claude.ClaudeCodeAdapter.chromeEnv(false))
    }
}
