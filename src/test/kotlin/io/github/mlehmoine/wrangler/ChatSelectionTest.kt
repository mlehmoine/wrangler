package io.github.mlehmoine.wrangler

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.use
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.mlehmoine.wrangler.ui.chat.ChatItem
import io.github.mlehmoine.wrangler.ui.chat.ChatState
import io.github.mlehmoine.wrangler.ui.chat.ChatTranscript
import io.github.mlehmoine.wrangler.ui.chat.CopyButton
import io.github.mlehmoine.wrangler.ui.chat.URL_TAG
import io.github.mlehmoine.wrangler.ui.chat.withSelectableLinks
import org.jetbrains.jewel.bridge.theme.SwingBridgeTheme
import java.awt.datatransfer.DataFlavor

/** You can select and copy what agents write (#27): links take part in selection, code blocks have Copy. */
class ChatSelectionTest : BasePlatformTestCase() {
    fun testLinksBecomeTaggedStyledText() {
        val blue = SpanStyle(color = Color.Blue)
        val text = buildAnnotatedString {
            append("see ")
            withLink(LinkAnnotation.Clickable("src/Foo.kt", TextLinkStyles(blue)) {}) { append("Foo") }
            append(" and ")
            withLink(LinkAnnotation.Url("https://example.com")) { append("site") }
        }
        val out = withSelectableLinks(text)
        assertEquals(text.text, out.text)
        // No Compose links left to take the mouse press.
        assertTrue(out.getLinkAnnotations(0, out.length).isEmpty())
        assertEquals(listOf("src/Foo.kt" to "Foo", "https://example.com" to "site"),
            out.getStringAnnotations(URL_TAG, 0, out.length).map { it.item to out.text.substring(it.start, it.end) })
        // Still looks like a link.
        assertTrue(out.spanStyles.any { it.item == blue && out.text.substring(it.start, it.end) == "Foo" })
    }

    fun testDragFromALinkSelectsAndAClickOpensIt() {
        val opened = mutableListOf<String>()
        val state = ChatState(items = listOf(ChatItem.AssistantMsg("a1", "m1", "[src/Foo.kt](src/Foo.kt) is the file to change.", false)))
        ImageComposeScene(600, 200) {
            SwingBridgeTheme { ChatTranscript(state, { _, _ -> }, { opened += it }) }
        }.use { scene ->
            var time = 0L
            fun frames() = repeat(5) { time += 16_000_000; scene.render(time) }
            frames()
            // The link starts the first line, inside the transcript's padding.
            val onLink = Offset(22f, 20f)

            // A drag that starts on the link selects; it doesn't open the link.
            scene.sendPointerEvent(PointerEventType.Move, onLink)
            scene.sendPointerEvent(PointerEventType.Press, onLink, button = PointerButton.Primary)
            for (i in 1..10) { scene.sendPointerEvent(PointerEventType.Move, onLink + Offset(i * 20f, 0f)); frames() }
            scene.sendPointerEvent(PointerEventType.Release, onLink + Offset(200f, 0f), button = PointerButton.Primary)
            frames()
            assertEquals(emptyList<String>(), opened)

            // A click opens it.
            scene.sendPointerEvent(PointerEventType.Move, onLink)
            scene.sendPointerEvent(PointerEventType.Press, onLink, button = PointerButton.Primary)
            frames()
            scene.sendPointerEvent(PointerEventType.Release, onLink, button = PointerButton.Primary)
            frames()
            assertEquals(listOf("src/Foo.kt"), opened)
        }
    }

    fun testCopyButtonCopiesTheCode() {
        ImageComposeScene(100, 100) {
            SwingBridgeTheme { CopyButton("terraform apply reset.tfplan") }
        }.use { scene ->
            var time = 0L
            fun frames() = repeat(5) { time += 16_000_000; scene.render(time) }
            frames()
            scene.sendPointerEvent(PointerEventType.Move, Offset(8f, 8f))
            scene.sendPointerEvent(PointerEventType.Press, Offset(8f, 8f), button = PointerButton.Primary)
            frames()
            scene.sendPointerEvent(PointerEventType.Release, Offset(8f, 8f), button = PointerButton.Primary)
            frames()
        }
        assertEquals("terraform apply reset.tfplan", CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))
    }
}
