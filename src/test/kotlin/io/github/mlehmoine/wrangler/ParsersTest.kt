package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.git.GitStatusParser
import io.github.mlehmoine.wrangler.git.WorktreeListParser
import io.github.mlehmoine.wrangler.setup.WranglerConfig
import io.github.mlehmoine.wrangler.setup.WranglerConfigException
import io.github.mlehmoine.wrangler.setup.WranglerOutput
import io.github.mlehmoine.wrangler.setup.ScriptCommand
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

            worktree /repo.wrangler/a
            HEAD 2222222222222222222222222222222222222222
            detached
            locked reason here

            worktree /repo.wrangler/b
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
        val out = "M  staged.txt\u0000 M unstaged.txt\u0000?? new.txt\u0000R  new-name.txt\u0000old-name.txt\u0000" +
            " R wt-renamed.txt\u0000wt-old.txt\u0000!! ignored\u0000"
        val s = GitStatusParser.parse(out)
        assertEquals(listOf("staged.txt", "unstaged.txt", "new.txt", "new-name.txt", "wt-renamed.txt"), s.entries.map { it.path })
        assertEquals(listOf("new.txt"), s.entries.filter { it.untracked }.map { it.path })
        assertTrue(s.hasUncommittedWork)
        assertFalse(GitStatusParser.parse("").hasUncommittedWork)
    }

    @Test fun wranglerConfig() {
        val c = WranglerConfig.parse(
            """
            {
              "branchTemplate": "{user}/{slug}", // comment
              "baseBranch": "main",
              "worktree": { "setup": "scripts/wrangler/setup.sh", "teardown": ["bash", "scripts/x.sh"], },
              "unknown": 1
            }
            """.trimIndent()
        )
        assertEquals("main", c.baseBranch)
        assertEquals(ScriptCommand(listOf("scripts/wrangler/setup.sh")), c.setup)
        assertEquals(ScriptCommand(listOf("bash", "scripts/x.sh")), c.teardown)
        assertEquals(WranglerConfig(), WranglerConfig.parse("{}"))
        assertFailsWith<WranglerConfigException> { WranglerConfig.parse("""{"worktree": {"setup": 3}}""") }
        assertFailsWith<WranglerConfigException> { WranglerConfig.parse("[]") }
    }

    @Test fun wranglerOutput() {
        assertEquals(
            mapOf("WEB_URL" to "http://localhost:3002", "PORT" to "3002"),
            WranglerOutput.parse("WEB_URL=http://localhost:3002\r\nbad-key=x\nPORT=3002\n# comment\n"),
        )
    }
}

class RepoScopingTest {
    private fun task(id: String, path: String, archived: Boolean = false) =
        io.github.mlehmoine.wrangler.tasks.TaskRecord().apply { this.id = id; name = id; worktreePath = path; this.archived = archived }

    @org.junit.Test fun worktreeWindowListsOnlyItsTask() {
        val model = io.github.mlehmoine.wrangler.tasks.WranglerModel(
            tasks = listOf(task("a", "/r/wt-a"), task("b", "/r/wt-b"), task("m", "/r")),
            folders = listOf(io.github.mlehmoine.wrangler.tasks.FolderRecord().apply { id = "f"; name = "F" }),
            unmanaged = listOf(io.github.mlehmoine.wrangler.git.WorktreeInfo("/r/other", null, "other")),
        )
        val items = io.github.mlehmoine.wrangler.ui.TaskTreeModel.build(model, io.github.mlehmoine.wrangler.ui.TaskFilter.ACTIVE, "/r/wt-b")
        kotlin.test.assertEquals(listOf("b"), items.map { (it as io.github.mlehmoine.wrangler.ui.TreeItem.Task).task.id })
    }

    @org.junit.Test fun untrackedWorktreeWindowOffersOnlyItself() {
        val model = io.github.mlehmoine.wrangler.tasks.WranglerModel(
            tasks = listOf(task("a", "/r/wt-a")),
            unmanaged = listOf(io.github.mlehmoine.wrangler.git.WorktreeInfo("/r/mine", null, "mine"), io.github.mlehmoine.wrangler.git.WorktreeInfo("/r/other", null, "other")),
        )
        val items = io.github.mlehmoine.wrangler.ui.TaskTreeModel.build(model, io.github.mlehmoine.wrangler.ui.TaskFilter.ACTIVE, "/r/mine")
        val group = items.single() as io.github.mlehmoine.wrangler.ui.TreeItem.Unmanaged
        kotlin.test.assertEquals(listOf("/r/mine"), group.worktrees.map { it.path })
    }

    @org.junit.Test fun repoStateRoundTripsThroughXml() {
        val state = io.github.mlehmoine.wrangler.repo.WranglerReposState().apply {
            repos += io.github.mlehmoine.wrangler.repo.RepoEntry().apply {
                key = "/r"
                state.tasks += task("t_1", "/r/wt-a")
                state.folders += io.github.mlehmoine.wrangler.tasks.FolderRecord().apply { id = "f"; name = "Folder" }
                state.lastAgentId = "claude-code"
            }
        }
        val xml = com.intellij.util.xmlb.XmlSerializer.serialize(state)
        val back = com.intellij.util.xmlb.XmlSerializer.deserialize(xml, io.github.mlehmoine.wrangler.repo.WranglerReposState::class.java)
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
        io.github.mlehmoine.wrangler.git.DefaultBranch.pick(head, locals, remotes)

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
        val files = io.github.mlehmoine.wrangler.git.NameStatusParser.parse(out)
        kotlin.test.assertEquals(
            listOf("M src/a.kt", "R old.kt -> new.kt", "A added.kt", "D gone.kt", "M link"),
            io.github.mlehmoine.wrangler.ui.WorktreeViews.summary(files),
        )
        kotlin.test.assertEquals("old.kt", files[1].beforePath)
        kotlin.test.assertEquals(null, files[2].beforePath)
        kotlin.test.assertEquals(false, files[3].existsNow)
    }

    @org.junit.Test fun parsesUntrackedAndEmptyOutput() {
        kotlin.test.assertEquals(emptyList(), io.github.mlehmoine.wrangler.git.NameStatusParser.parse(""))
        kotlin.test.assertEquals(listOf("U a b.txt", "U dir/c.txt"),
            io.github.mlehmoine.wrangler.ui.WorktreeViews.summary(io.github.mlehmoine.wrangler.git.NameStatusParser.untracked("a b.txt\u0000dir/c.txt\u0000")))
    }
}

class ClaudeInChromeSettingTest {
    private fun config(json: String?): java.nio.file.Path {
        val dir = java.nio.file.Files.createTempDirectory("wrangler-claude-config")
        if (json != null) java.nio.file.Files.writeString(dir.resolve(".claude.json"), json)
        return dir
    }

    @Test fun followsClaudeCodesEnabledByDefault() {
        run {
            val follow = io.github.mlehmoine.wrangler.settings.WranglerSettings.ChromeChoice.FOLLOW_CLAUDE_CODE
            fun enabled(json: String?) = io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter.chromeEnabled(follow, mapOf("CLAUDE_CONFIG_DIR" to config(json).toString()))
            assertTrue(enabled("""{"claudeInChromeDefaultEnabled": true, "other": 1}"""))
            assertFalse(enabled("""{"claudeInChromeDefaultEnabled": false}"""))
            assertFalse(enabled("""{}"""))
            assertFalse(enabled(null), "no config file")
            assertFalse(enabled("not json"))
        }
    }

    @Test fun explicitChoiceWins() {
        val env = mapOf("CLAUDE_CONFIG_DIR" to config("""{"claudeInChromeDefaultEnabled": true}""").toString())
        assertFalse(io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter.chromeEnabled(io.github.mlehmoine.wrangler.settings.WranglerSettings.ChromeChoice.OFF, env))
        assertTrue(io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter.chromeEnabled(io.github.mlehmoine.wrangler.settings.WranglerSettings.ChromeChoice.ON, mapOf("CLAUDE_CONFIG_DIR" to config(null).toString())))
        assertEquals(mapOf("CLAUDE_CODE_ENABLE_CFC" to "1"), io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter.chromeEnv(true))
        assertEquals(mapOf("CLAUDE_CODE_ENABLE_CFC" to "0"), io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter.chromeEnv(false))
    }
}

class IgnoredAllowlistTest {
    private val adapter = io.github.mlehmoine.wrangler.agents.claude.ClaudeCodeAdapter
    private val root = java.nio.file.Files.createTempDirectory("wrangler-allowlist").toRealPath()
    private val main = java.nio.file.Files.createDirectories(root.resolve("repo"))
    private val worktree = java.nio.file.Files.createDirectories(root.resolve("repo.wrangler/task"))
    private val config = root.resolve(".claude.json")

    private fun settings(dir: java.nio.file.Path, json: String) {
        java.nio.file.Files.createDirectories(dir.resolve(".claude"))
        java.nio.file.Files.writeString(dir.resolve(".claude/settings.json"), json)
    }
    private fun trust(dir: java.nio.file.Path, accepted: Boolean = true) {
        val key = kotlinx.serialization.json.JsonPrimitive(dir.toString()).toString()
        java.nio.file.Files.writeString(config, """{"projects": {$key: {"hasTrustDialogAccepted": $accepted}}}""")
    }
    private fun ignored() = adapter.ignoredAllowRules(config, worktree, main)

    @Test fun countsRulesWhileTheMainCheckoutIsUntrusted() {
        settings(worktree, """{"permissions": {"allow": ["Bash(./gradlew:*)", "Bash(git status)"]}}""")
        assertEquals(2, ignored(), "no config file at all")
        trust(main, accepted = false)
        assertEquals(2, ignored())
        trust(worktree.resolve("elsewhere"))
        assertEquals(2, ignored(), "a folder below doesn't count")
    }

    @Test fun trustOfTheMainCheckoutOrAFolderAboveIt() {
        settings(worktree, """{"permissions": {"allow": ["Bash(./gradlew:*)"]}}""")
        trust(main)
        assertEquals(0, ignored())
        trust(root)
        assertEquals(0, ignored())
        trust(worktree)
        assertEquals(0, ignored())
    }

    @Test fun quietWithoutRulesOrAReadableConfig() {
        assertEquals(0, ignored(), "no settings")
        settings(worktree, """{"permissions": {"deny": ["Bash(rm:*)"]}}""")
        assertEquals(0, ignored(), "no allow rules")
        settings(worktree, """{"permissions": {"allow": ["Bash(ls)"]}}""")
        java.nio.file.Files.writeString(config, "not json")
        assertEquals(0, ignored(), "can't tell")
    }
}
