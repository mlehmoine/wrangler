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
