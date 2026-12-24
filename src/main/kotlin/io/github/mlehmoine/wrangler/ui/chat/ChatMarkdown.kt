@file:OptIn(org.jetbrains.jewel.foundation.ExperimentalJewelApi::class)

package io.github.mlehmoine.wrangler.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.intellij.openapi.ide.CopyPasteManager
import io.github.mlehmoine.wrangler.WranglerBundle
import kotlinx.coroutines.delay
import org.jetbrains.jewel.markdown.InlineMarkdown
import org.jetbrains.jewel.markdown.MarkdownBlock
import org.jetbrains.jewel.markdown.extensions.MarkdownRendererExtension
import org.jetbrains.jewel.markdown.rendering.DefaultMarkdownBlockRenderer
import org.jetbrains.jewel.markdown.rendering.InlineMarkdownRenderer
import org.jetbrains.jewel.markdown.rendering.InlinesStyling
import org.jetbrains.jewel.markdown.rendering.MarkdownBlockRenderer
import org.jetbrains.jewel.markdown.rendering.MarkdownStyling
import org.jetbrains.jewel.markdown.rendering.create
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.IconButton
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import java.awt.datatransfer.StringSelection
import kotlin.math.abs

/** Marks a link's target in text where the link isn't a Compose link (see [SelectableLinks]). */
internal const val URL_TAG = "wrangler.url"

/**
 * The link handler a paragraph passes to the inline renderer, asking for links you can select (#27).
 *
 * A Compose link takes the mouse press, so a drag that starts on it never selects: you couldn't copy a URL by
 * selecting it. Paragraphs instead get links as styled text tagged [URL_TAG], and [linkClicks] opens one on a click
 * that doesn't move, so a drag from a link selects like any other text.
 */
internal class SelectableLinks(val open: (String) -> Unit) : (String) -> Unit {
    override fun invoke(url: String) = open(url)
}

/** Jewel's inline rendering, with [SelectableLinks] links turned into tagged, styled text. */
internal class ChatInlineRenderer(private val base: InlineMarkdownRenderer) : InlineMarkdownRenderer {
    override fun renderAsAnnotatedString(
        inlineMarkdown: Iterable<InlineMarkdown>,
        styling: InlinesStyling,
        enabled: Boolean,
        onUrlClicked: ((String) -> Unit)?,
    ): AnnotatedString {
        val text = base.renderAsAnnotatedString(inlineMarkdown, styling, enabled, onUrlClicked)
        return if (onUrlClicked is SelectableLinks) withSelectableLinks(text) else text
    }
}

/** [text] with its links replaced by their link style and a [URL_TAG] annotation holding the target. */
internal fun withSelectableLinks(text: AnnotatedString): AnnotatedString {
    val links = text.getLinkAnnotations(0, text.length)
    if (links.isEmpty()) return text
    return buildAnnotatedString {
        // Text and styles; the other string annotations (e.g. inline images) are copied over as they are.
        append(AnnotatedString(text.text, text.spanStyles, text.paragraphStyles))
        text.getStringAnnotations(0, text.length).forEach { addStringAnnotation(it.tag, it.item, it.start, it.end) }
        for (range in links) {
            val (url, styles) = when (val link = range.item) {
                is LinkAnnotation.Url -> link.url to link.styles
                is LinkAnnotation.Clickable -> link.tag to link.styles
                else -> continue
            }
            styles?.style?.let { addStyle(it, range.start, range.end) }
            addStringAnnotation(URL_TAG, url, range.start, range.end)
        }
    }
}

/** The [URL_TAG] link under [position] in a laid-out text, if any. */
internal fun urlAt(layout: TextLayoutResult, position: Offset): String? {
    val text = layout.layoutInput.text
    if (text.isEmpty()) return null
    val offset = layout.getOffsetForPosition(position)
    // The nearest caret position can be on either side of the character under the pointer.
    return listOf(offset, offset - 1).filter { it in text.indices }.firstNotNullOfOrNull { i ->
        if (!layout.getBoundingBox(i).contains(position)) null
        else text.getStringAnnotations(URL_TAG, i, i + 1).firstOrNull()?.item
    }
}

/**
 * Opens the [URL_TAG] link under a click (press and release without moving), and shows the hand over links.
 * It only watches the pointer, so selection still gets every press and drag.
 */
private fun Modifier.linkClicks(layout: () -> TextLayoutResult?, open: (String) -> Unit, onHover: (Boolean) -> Unit): Modifier =
    pointerInput(open) {
        val slop = viewConfiguration.touchSlop
        awaitPointerEventScope {
            var down: Offset? = null
            var downUrl: String? = null
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull() ?: continue
                val url = layout()?.let { urlAt(it, change.position) }
                when (event.type) {
                    PointerEventType.Press -> if (event.buttons.isPrimaryPressed && !event.keyboardModifiers.isShiftPressed) {
                        down = change.position; downUrl = url
                    } else {
                        down = null; downUrl = null
                    }
                    PointerEventType.Move -> {
                        onHover(url != null)
                        val start = down
                        if (start != null && (abs(change.position.x - start.x) > slop || abs(change.position.y - start.y) > slop)) {
                            down = null; downUrl = null
                        }
                    }
                    PointerEventType.Release -> {
                        val target = downUrl
                        down = null; downUrl = null
                        if (target != null && target == url) open(target)
                    }
                    PointerEventType.Exit -> onHover(false)
                    else -> {}
                }
            }
        }
    }

/**
 * Jewel's Markdown rendering for the chat, changed so you can copy what agents write (#27): paragraph links can be
 * selected (see [SelectableLinks]), and code blocks show the text cursor and have a Copy button.
 */
internal class ChatBlockRenderer(
    rootStyling: MarkdownStyling,
    rendererExtensions: List<MarkdownRendererExtension>,
    inlineRenderer: InlineMarkdownRenderer = ChatInlineRenderer(InlineMarkdownRenderer.create(rendererExtensions)),
) : DefaultMarkdownBlockRenderer(rootStyling, rendererExtensions, inlineRenderer) {

    override fun createCopy(
        rootStyling: MarkdownStyling?,
        rendererExtensions: List<MarkdownRendererExtension>?,
        inlineRenderer: InlineMarkdownRenderer?,
    ): MarkdownBlockRenderer = ChatBlockRenderer(
        rootStyling ?: this.rootStyling,
        rendererExtensions ?: this.rendererExtensions,
        inlineRenderer ?: this.inlineRenderer,
    )

    @Composable
    override fun RenderParagraph(
        block: MarkdownBlock.Paragraph,
        styling: MarkdownStyling.Paragraph,
        enabled: Boolean,
        onUrlClick: (String) -> Unit,
        onTextLayout: (TextLayoutResult) -> Unit,
        modifier: Modifier,
        overflow: TextOverflow,
        softWrap: Boolean,
        maxLines: Int,
    ) {
        val links = remember(onUrlClick) { SelectableLinks(onUrlClick) }
        var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
        var overLink by remember { mutableStateOf(false) }
        super.RenderParagraph(
            block, styling, enabled, links,
            { layout = it; onTextLayout(it) },
            modifier
                .linkClicks({ layout }, links.open) { overLink = it }
                .then(if (overLink) Modifier.pointerHoverIcon(PointerIcon.Hand, overrideDescendants = true) else Modifier),
            overflow, softWrap, maxLines,
        )
    }

    @Composable
    override fun RenderFencedCodeBlock(
        block: MarkdownBlock.CodeBlock.FencedCodeBlock,
        styling: MarkdownStyling.Code.Fenced,
        enabled: Boolean,
        modifier: Modifier,
    ) {
        WithCopyButton(block.content, modifier) { super.RenderFencedCodeBlock(block, styling, enabled, it) }
    }

    @Composable
    override fun RenderIndentedCodeBlock(
        block: MarkdownBlock.CodeBlock.IndentedCodeBlock,
        styling: MarkdownStyling.Code.Indented,
        enabled: Boolean,
        modifier: Modifier,
    ) {
        WithCopyButton(block.content, modifier) { super.RenderIndentedCodeBlock(block, styling, enabled, it) }
    }
}

/**
 * A code block with a Copy button in its corner. Jewel shows the arrow over code, which reads as "can't select";
 * this shows the text cursor, as over the rest of the chat.
 */
@Composable
internal fun WithCopyButton(text: String, modifier: Modifier = Modifier, content: @Composable (Modifier) -> Unit) {
    Box(modifier) {
        content(Modifier.pointerHoverIcon(PointerIcon.Text, overrideDescendants = true))
        CopyButton(text, Modifier.align(Alignment.TopEnd).padding(2.dp))
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class) // Jewel's Tooltip
@Composable
internal fun CopyButton(text: String, modifier: Modifier = Modifier) {
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }
    val label = WranglerBundle.message(if (copied) "chatTranscript.copied" else "chatTranscript.copy")
    Tooltip({ Text(label) }, modifier) {
        IconButton(onClick = { CopyPasteManager.getInstance().setContents(StringSelection(text)); copied = true }) {
            Icon(if (copied) AllIconsKeys.Actions.Checked else AllIconsKeys.Actions.Copy, contentDescription = label)
        }
    }
}
