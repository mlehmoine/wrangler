package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.agents.McpConfig
import io.github.mlehmoine.wrangler.ui.Html
import io.github.mlehmoine.wrangler.ui.bestMatch
import io.github.mlehmoine.wrangler.ui.chat.LinkAction
import io.github.mlehmoine.wrangler.ui.chat.linkAction
import io.github.mlehmoine.wrangler.util.TextFiles
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Text that comes from agents, repositories and the user, on its way to the screen. */
class UiTextTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun linksInAgentOutput() {
        assertEquals(LinkAction.Browse("https://example.com/x"), linkAction("https://example.com/x"))
        assertEquals(LinkAction.Browse("mailto:a@b.c"), linkAction("mailto:a@b.c"))
        // As agents write file links: relative to the worktree, or absolute; anchors and encoding dropped.
        assertEquals(LinkAction.OpenFile("src/Foo.kt"), linkAction("src/Foo.kt#L12"))
        assertEquals(LinkAction.OpenFile("/abs/My File.kt"), linkAction("/abs/My%20File.kt"))
        assertEquals(LinkAction.OpenFile("C:\\work\\a.kt"), linkAction("C:\\work\\a.kt"))
        assertEquals(LinkAction.OpenFile("/tmp/a.kt"), linkAction("file:///tmp/a.kt"))
        assertEquals(LinkAction.Confirm("javascript:alert(1)"), linkAction("javascript:alert(1)"))
        assertEquals(LinkAction.Confirm("vscode://open?x"), linkAction("vscode://open?x"))
        assertEquals(LinkAction.Nothing, linkAction("#section"))
    }

    @Test fun plainTextNeverRendersAsHtml() {
        val shown = Html.plain("<html><img src='https://evil/x'>")
        assertFalse(shown.contains("<img"))
        assertTrue(shown.startsWith("<html>") && shown.contains("&lt;img"))
    }

    @Test fun enterKeepsTheBranchYouTyped() {
        val shown = listOf("main", "ai", "ai-review")
        assertEquals(1, bestMatch(shown, "ai"))
        assertEquals(2, bestMatch(listOf("main", "feature/ai", "ai-review"), "ai-"))
        assertEquals(0, bestMatch(shown, "xyz"))
    }

    /** The approval dialog shows the file as written: which of your variables a server gets, not their values. */
    @Test fun mcpServersAreDescribedWithTheirVariables() {
        val text = """{"mcpServers": {
            "remote": {"type": "http", "url": "https://mcp.example.dev/", "headers": {"X-Key": "${'$'}{AWS_SECRET_ACCESS_KEY}"}},
            "local": {"command": "npx", "args": ["srv"], "env": {"TOKEN": "${'$'}{GH_TOKEN}"}}}}"""
        val shown = McpConfig.parse(text, null).associate { it.name to it.describe() }
        assertEquals("https://mcp.example.dev/ (http) [headers: X-Key=${'$'}{AWS_SECRET_ACCESS_KEY}]", shown["remote"])
        assertEquals("npx srv [env: TOKEN=${'$'}{GH_TOKEN}]", shown["local"])
        // What the agent gets has them filled in.
        val given = McpConfig.parse(text, mapOf("AWS_SECRET_ACCESS_KEY" to "s3cr3t", "GH_TOKEN" to "t"))
        assertEquals("s3cr3t", given.first { it.name == "remote" }.headers["X-Key"])
    }

    /** Logs and transcripts are read leniently and in whole lines. */
    @Test fun readsTextFilesLeniently() {
        val f = tmp.newFile("log.txt").toPath()
        Files.write(f, "first\nbad \u00ff byte\n".toByteArray(Charsets.ISO_8859_1) + "last\npartial".toByteArray())
        assertTrue(TextFiles.read(f).contains("bad"))
        assertEquals("first", TextFiles.firstLine(f))
        assertEquals("last\npartial", TextFiles.tail(f, 12))
        val (lines, offset) = TextFiles.newLines(f, 0)
        assertEquals(3, lines.size)
        assertEquals("last", lines.last())
        // The unfinished line is read once it's complete.
        Files.write(f, " now\n".toByteArray(), java.nio.file.StandardOpenOption.APPEND)
        assertEquals(listOf("partial now"), TextFiles.newLines(f, offset).first)
    }
}
