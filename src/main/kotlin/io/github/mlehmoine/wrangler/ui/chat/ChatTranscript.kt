@file:OptIn(org.jetbrains.jewel.foundation.ExperimentalJewelApi::class)

package io.github.mlehmoine.wrangler.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.intellij.ide.BrowserUtil
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.agents.FileDiff
import io.github.mlehmoine.wrangler.agents.PlanItem
import io.github.mlehmoine.wrangler.agents.SessionState
import io.github.mlehmoine.wrangler.agents.ToolStatus
import kotlinx.coroutines.delay
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.markdown.bridge.ProvideMarkdownStyling
import org.jetbrains.jewel.intui.markdown.bridge.styling.create
import org.jetbrains.jewel.intui.markdown.bridge.styling.extensions.github.tables.create
import org.jetbrains.jewel.markdown.extensions.autolink.AutolinkProcessorExtension
import org.jetbrains.jewel.markdown.extensions.github.strikethrough.GitHubStrikethroughProcessorExtension
import org.jetbrains.jewel.markdown.extensions.github.strikethrough.GitHubStrikethroughRendererExtension
import org.jetbrains.jewel.markdown.extensions.github.tables.GfmTableStyling
import org.jetbrains.jewel.markdown.extensions.github.tables.GitHubTableProcessorExtension
import org.jetbrains.jewel.markdown.extensions.github.tables.GitHubTableRendererExtension
import org.jetbrains.jewel.markdown.processing.MarkdownProcessor
import org.jetbrains.jewel.markdown.rendering.MarkdownStyling
import org.jetbrains.jewel.markdown.Markdown
import org.jetbrains.jewel.ui.component.DefaultButton
import org.jetbrains.jewel.ui.component.OutlinedButton
import org.jetbrains.jewel.ui.component.Text
import java.nio.file.Path

private val CardShape = RoundedCornerShape(6.dp)
private val Added = Color(0x3332A852)
private val Removed = Color(0x33E5534B)

@Composable
fun ChatTranscript(
    state: ChatState,
    onPermission: (requestId: String, optionId: String?) -> Unit,
    onOpenPath: (path: String) -> Unit,
) {
    // GitHub's tables, ~~strikethrough~~ and bare links, as agents write them; the plain bridge setup has none.
    val styling = remember(JewelTheme.instanceUuid) { MarkdownStyling.create() }
    val processor = remember { MarkdownProcessor(listOf(GitHubTableProcessorExtension, GitHubStrikethroughProcessorExtension(), AutolinkProcessorExtension)) }
    // Jewel's rendering, changed so you can select links and copy code (#27).
    val renderer = remember(styling) {
        ChatBlockRenderer(styling, listOf(GitHubTableRendererExtension(GfmTableStyling.create(), styling), GitHubStrikethroughRendererExtension))
    }
    ProvideMarkdownStyling(markdownStyling = styling, markdownProcessor = processor, markdownBlockRenderer = renderer) {
        Column(Modifier.fillMaxSize().background(JewelTheme.globalColors.panelBackground)) {
            if (state.plan.isNotEmpty()) PlanPanel(state.plan)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Transcript(state, onPermission, onOpenPath)
            }
            WorkingFooter(state)
        }
    }
}

@Composable
private fun Transcript(state: ChatState, onPermission: (String, String?) -> Unit, onOpenPath: (String) -> Unit) {
    val listState = rememberLazyListState()
    // A sub-agent's tool calls are shown inside the Agent card that started it.
    val nested = Subagents.nest(state.items)
    val items = listOfNotNull(state.setup) + nested.items + terminalItems(state.terminal)
    LaunchedEffect(listState) { stickToBottom(listState) }
    if (items.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(WranglerBundle.message("chatTranscript.empty"), color = JewelTheme.globalColors.text.info)
        }
        return
    }
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(items, key = { it.key }) { item ->
            when (item) {
                is ChatItem.UserMsg -> UserMessage(item)
                is ChatItem.AssistantMsg -> AssistantMessage(item, onOpenPath)
                is ChatItem.Thought -> ThoughtItem(item)
                is ChatItem.ToolCard -> ToolCardItem(item, onOpenPath) { nested.children[it].orEmpty() }
                is ChatItem.PermissionCard -> PermissionCardItem(item, onPermission, onOpenPath)
                is ChatItem.SystemNote -> Note(item)
            }
        }
    }
}

/**
 * Opens a chat at its newest message and follows the stream while you're at the bottom; doesn't yank the view
 * once you've scrolled up to read (#26).
 *
 * The first visible item (by key) and its offset only move when the list is scrolled; content growing below it
 * (streamed text, history loading in, a taller card) or the view getting shorter leaves them put. So a moved
 * position means a scroll, and whether it ended at the bottom decides whether to keep following; otherwise, more
 * below while following means snap back down.
 */
private suspend fun stickToBottom(listState: LazyListState) {
    var following = true
    var lastPosition: Pair<Any?, Int>? = null
    snapshotFlow {
        val first = listState.layoutInfo.visibleItemsInfo.firstOrNull()
        Triple(first?.key, listState.firstVisibleItemScrollOffset, listState.canScrollForward)
    }.collect { (key, offset, canScrollForward) ->
        val position = key to offset
        // Nothing laid out yet (no items, or no size) isn't a position you scrolled from.
        val scrolled = lastPosition?.first != null && key != null && position != lastPosition
        lastPosition = position
        if (scrolled) following = !canScrollForward
        else if (following && canScrollForward) {
            val last = listState.layoutInfo.totalItemsCount - 1
            if (last >= 0) listState.scrollToItem(last, Int.MAX_VALUE / 2)
        }
    }
}

/** A terminal session's conversation, under a note saying it's read-only and how to continue it here. */
internal fun terminalItems(view: TerminalView?): List<ChatItem> {
    view ?: return emptyList()
    val header = if (view.live) WranglerBundle.message("chatTranscript.terminal.live")
        else WranglerBundle.message("chatTranscript.terminal.ended")
    return listOf(ChatItem.SystemNote("term-header-${view.live}", header)) + view.items
}

/** Your messages: marked with an accent bar and "You", with space above, so each turn starts visibly. */
@Composable
private fun UserMessage(m: ChatItem.UserMsg) {
    val accent = JewelTheme.globalColors.outlines.focused
    Row(
        Modifier.fillMaxWidth().padding(top = 10.dp).height(IntrinsicSize.Min)
            .background(accent.copy(alpha = 0.10f), CardShape)
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(accent, RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp)))
        Column(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(WranglerBundle.message("chatTranscript.you"), color = accent, fontWeight = FontWeight.Bold)
            SelectionContainer { Text(m.text, fontWeight = FontWeight.Medium) }
        }
    }
}

/** What clicking a link in agent output does. */
internal sealed interface LinkAction {
    data class Browse(val url: String) : LinkAction
    /** A file, relative to the task's worktree or absolute: opened in the editor. */
    data class OpenFile(val path: String) : LinkAction
    /** Any other scheme could launch something through the OS, and the link text can hide where it goes. */
    data class Confirm(val url: String) : LinkAction
    data object Nothing : LinkAction
}

/**
 * Web and mail links open in the browser; links without a scheme (`src/Foo.kt`, as agents write them) and `file:`
 * links open in the editor; anything else is shown, with its real target, before it opens.
 */
internal fun linkAction(url: String): LinkAction {
    // Two letters at least: `C:\…` is a Windows path, not a scheme.
    val scheme = Regex("^([A-Za-z][A-Za-z0-9+.-]+):").find(url)?.groupValues?.get(1)?.lowercase()
    return when (scheme) {
        null -> {
            val path = url.substringBefore('#').substringBefore('?').let { runCatching { java.net.URLDecoder.decode(it.replace("+", "%2B"), Charsets.UTF_8) }.getOrDefault(it) }
            if (path.isBlank()) LinkAction.Nothing else LinkAction.OpenFile(path)
        }
        "http", "https", "mailto" -> LinkAction.Browse(url)
        "file" -> runCatching { Path.of(java.net.URI(url)).toString() }.getOrNull()?.let { LinkAction.OpenFile(it) } ?: LinkAction.Confirm(url)
        else -> LinkAction.Confirm(url)
    }
}

private fun openLink(url: String, onOpenPath: (String) -> Unit) {
    when (val action = linkAction(url)) {
        is LinkAction.Browse -> BrowserUtil.browse(action.url)
        is LinkAction.OpenFile -> onOpenPath(action.path)
        is LinkAction.Confirm -> if (com.intellij.openapi.ui.Messages.showYesNoDialog(
                WranglerBundle.message("chatTranscript.openLink.message", action.url), WranglerBundle.message("chatTranscript.openLink.title"), com.intellij.openapi.ui.Messages.getWarningIcon(),
            ) == com.intellij.openapi.ui.Messages.YES) BrowserUtil.browse(action.url)
        LinkAction.Nothing -> {}
    }
}

@Composable
private fun AssistantMessage(m: ChatItem.AssistantMsg, onOpenPath: (String) -> Unit) {
    Markdown(
        m.markdown,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        selectable = true,
        onUrlClick = { openLink(it, onOpenPath) },
    )
}

@Composable
private fun ThoughtItem(t: ChatItem.Thought) {
    var expanded by rememberSaveable(t.key) { mutableStateOf(false) }
    val info = JewelTheme.globalColors.text.info
    Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }) {
        Text((if (expanded) "▾ " else "▸ ") + WranglerBundle.message("chatTranscript.thinking"), color = info, fontStyle = FontStyle.Italic)
        if (expanded) SelectionContainer { Text(t.text, color = info, fontStyle = FontStyle.Italic, modifier = Modifier.padding(start = 12.dp)) }
    }
}

@Composable
private fun ToolCardItem(c: ChatItem.ToolCard, onOpenPath: (String) -> Unit, childrenOf: (String) -> List<ChatItem.ToolCard> = { emptyList() }) {
    val children = if (c.subagent) childrenOf(c.id) else emptyList()
    // Completed tool cards collapse to one line (DESIGN §6.3 long sessions). Setup shows its output while it runs or
    // when it failed.
    var expanded by rememberSaveable(c.key) { mutableStateOf(c.kind == "setup" && c.status != ToolStatus.COMPLETED) }
    Column(Modifier.fillMaxWidth().border(1.dp, JewelTheme.globalColors.borders.normal, CardShape)) {
        Row(
            Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(statusGlyph(c.status), color = statusColor(c.status))
            Spacer(Modifier.width(6.dp))
            Text(if (c.subagent) WranglerBundle.message("chatTranscript.subagent") else kindLabel(c.kind), color = JewelTheme.globalColors.text.info)
            Spacer(Modifier.width(6.dp))
            Text(c.title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f), fontWeight = FontWeight.Medium)
            c.durationMs?.let { Text(formatDuration(it), color = JewelTheme.globalColors.text.info) }
            Spacer(Modifier.width(6.dp))
            Text(if (expanded) "▾" else "▸", color = JewelTheme.globalColors.text.info)
        }
        // A sub-agent at work: what it's doing now, without opening the card.
        if (!expanded && c.subagent) children.lastOrNull { !it.status.finished }?.let { now ->
            Text("↳ ${now.title}", color = JewelTheme.globalColors.text.info, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 24.dp, end = 8.dp, bottom = 5.dp))
        }
        if (expanded) {
            Column(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // The sub-agent's own tool calls, then its report (the output).
                children.forEach { ToolCardItem(it, onOpenPath, childrenOf) }
                c.locations.distinct().forEach { PathLink(it, onOpenPath) }
                c.diffs.forEach { DiffView(it, onOpenPath) }
                c.output?.let { CodeBlock(it) }
            }
        }
    }
}

@Composable
private fun PermissionCardItem(p: ChatItem.PermissionCard, onPermission: (String, String?) -> Unit, onOpenPath: (String) -> Unit) {
    val pending = p.outcome == null
    val border = if (pending) JewelTheme.globalColors.text.warning else JewelTheme.globalColors.borders.normal
    Column(Modifier.fillMaxWidth().border(if (pending) 2.dp else 1.dp, border, CardShape).padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(if (pending) WranglerBundle.message("chatTranscript.permission.pending") else WranglerBundle.message("chatTranscript.permission.resolved"), color = JewelTheme.globalColors.text.info)
        SelectionContainer { Text(p.title, fontWeight = FontWeight.Bold) }
        p.diffs.forEach { DiffView(it, onOpenPath) }
        if (p.diffs.isEmpty()) p.detail?.let { CodeBlock(it) }
        if (pending) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                p.options.forEachIndexed { i, o ->
                    if (i == 0 && o.allows) DefaultButton(onClick = { onPermission(p.requestId, o.id) }) { Text(o.name) }
                    else OutlinedButton(onClick = { onPermission(p.requestId, o.id) }) { Text(o.name) }
                }
            }
        } else {
            Text("→ ${p.outcome}", color = JewelTheme.globalColors.text.info)
        }
    }
}

@Composable
private fun Note(n: ChatItem.SystemNote) {
    SelectionContainer {
        Text(
            n.text,
            color = if (n.error) JewelTheme.globalColors.text.error else JewelTheme.globalColors.text.info,
            fontStyle = FontStyle.Italic,
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        )
    }
}

@Composable
private fun PlanPanel(plan: List<PlanItem>) {
    val done = plan.count { it.status == "completed" }
    var expanded by remember { mutableStateOf(true) }
    Column(
        Modifier.fillMaxWidth().background(JewelTheme.globalColors.borders.normal.copy(alpha = 0.15f))
            .clickable { expanded = !expanded }.padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        val current = plan.firstOrNull { it.status == "in_progress" }?.text
        Text(WranglerBundle.message("chatTranscript.plan", done.toString(), plan.size.toString()) + (current?.let { " — $it" } ?: ""), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (expanded) plan.forEach { item ->
            val glyph = when (item.status) { "completed" -> "✓"; "in_progress" -> "▶"; else -> "○" }
            Text("$glyph ${item.text}", color = if (item.status == "completed") JewelTheme.globalColors.text.info else Color.Unspecified)
        }
    }
}

@Composable
private fun WorkingFooter(state: ChatState) {
    val started = state.turnStartedAt ?: return
    if (state.session !is SessionState.Working && state.session !is SessionState.AwaitingPermission) return
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(started) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    val elapsed = formatDuration(now - started)
    Text(
        if (state.session is SessionState.AwaitingPermission) WranglerBundle.message("chatTranscript.footer.waiting", elapsed) else WranglerBundle.message("chatTranscript.footer.working", elapsed),
        color = JewelTheme.globalColors.text.info,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

@Composable
private fun PathLink(path: String, onOpenPath: (String) -> Unit) {
    Text(
        // From the agent: a string that isn't a valid path just shows as is.
        runCatching { Path.of(path).fileName?.toString() }.getOrNull() ?: path,
        color = JewelTheme.globalColors.text.info,
        modifier = Modifier.clickable { onOpenPath(path) },
        fontWeight = FontWeight.Medium,
    )
}

@Composable
private fun DiffView(d: FileDiff, onOpenPath: (String) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        PathLink(d.path, onOpenPath)
        Column(Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
            d.oldText?.lines()?.dropLastWhile { it.isEmpty() }?.forEach { DiffLine("- $it", Removed) }
            d.newText.lines().dropLastWhile { it.isEmpty() }.forEach { DiffLine("+ $it", Added) }
        }
    }
}

@Composable
private fun DiffLine(text: String, bg: Color) {
    Text(text, style = JewelTheme.editorTextStyle, modifier = Modifier.fillMaxWidth().background(bg).padding(horizontal = 4.dp))
}

@Composable
private fun CodeBlock(text: String) {
    val code = text.removePrefix("```console\n").removePrefix("```\n").removeSuffix("\n```")
    WithCopyButton(code, Modifier.fillMaxWidth()) { cursor ->
        Box(
            Modifier.fillMaxWidth().heightIn(max = 300.dp)
                .background(JewelTheme.globalColors.borders.normal.copy(alpha = 0.15f), CardShape)
                .verticalScroll(rememberScrollState()).padding(6.dp).then(cursor)
        ) {
            SelectionContainer { Text(code, style = JewelTheme.editorTextStyle) }
        }
    }
}

private fun statusGlyph(s: ToolStatus) = when (s) {
    ToolStatus.PENDING -> "○"
    ToolStatus.IN_PROGRESS -> "◐"
    ToolStatus.COMPLETED -> "✓"
    ToolStatus.FAILED -> "✗"
}

@Composable
private fun statusColor(s: ToolStatus) = when (s) {
    ToolStatus.FAILED -> JewelTheme.globalColors.text.error
    ToolStatus.COMPLETED -> JewelTheme.globalColors.text.info
    else -> JewelTheme.globalColors.text.normal
}

private fun kindLabel(kind: String) = when (kind) {
    "read" -> WranglerBundle.message("chatTranscript.kind.read"); "edit" -> WranglerBundle.message("chatTranscript.kind.edit"); "delete" -> WranglerBundle.message("chatTranscript.kind.delete")
    "move" -> WranglerBundle.message("chatTranscript.kind.move"); "search" -> WranglerBundle.message("chatTranscript.kind.search"); "execute" -> WranglerBundle.message("chatTranscript.kind.execute")
    "setup" -> WranglerBundle.message("chatTranscript.kind.setup"); "think" -> WranglerBundle.message("chatTranscript.kind.think"); "fetch" -> WranglerBundle.message("chatTranscript.kind.fetch")
    "switch_mode" -> WranglerBundle.message("chatTranscript.kind.switchMode"); else -> WranglerBundle.message("chatTranscript.kind.other")
}

fun formatDuration(ms: Long): String = io.github.mlehmoine.wrangler.ui.TaskDetails.elapsed(ms)
