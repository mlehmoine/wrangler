package demo

import com.intellij.remoterobot.RemoteRobot
import com.intellij.remoterobot.fixtures.ComponentFixture
import com.intellij.remoterobot.search.locators.byXpath
import java.time.Duration

// Low-level robot helpers. Everything here acts from inside the IDE (the robot's JavaScript bridge), never through
// macOS synthetic input: no Accessibility or Screen Recording permission is needed, the real pointer never moves, and
// you can keep using the mouse while a take runs.

/** A JavaScript string literal for [s]. */
fun jsString(s: String): String =
    "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n").replace("\r", "") + "'"

/** The one component [xpath] matches, waiting up to [timeout] for it to appear. */
fun RemoteRobot.component(xpath: String, timeout: Duration = Duration.ofSeconds(10)): ComponentFixture =
    find(byXpath(xpath), timeout)

/** Whether [xpath] matches a component right now. */
fun RemoteRobot.exists(xpath: String): Boolean = findAll<ComponentFixture>(byXpath(xpath)).isNotEmpty()

/** Every distinct visible text in the IDE's showing windows, for finding what to press or wait for. */
fun RemoteRobot.visibleTexts(): List<String> =
    findAll<ComponentFixture>(byXpath("//div[@visible_text and string-length(@visible_text) > 0]"))
        .mapNotNull { runCatching { it.callJs<String>("component.isShowing() ? '' + component.getText() : null", true) }.getOrNull() }
        .distinct()

/**
 * Clicks a button or toolbar action. Scheduled with ModalityState.any(): a plain invokeLater from the robot's thread
 * would wait until every open dialog closes, so buttons inside dialogs would never respond.
 */
fun ComponentFixture.press() {
    runJs(
        """
        importClass(com.intellij.openapi.application.ApplicationManager)
        importClass(com.intellij.openapi.application.ModalityState)
        ApplicationManager.getApplication().invokeLater(new java.lang.Runnable({ run: function () {
            // instanceof doesn't work across the IDE's class loaders, so test by method.
            if (typeof component.click === 'function') component.click()
            else if (typeof component.doClick === 'function') component.doClick()
            else throw 'not a button: ' + component.getClass().getName()
        } }), ModalityState.any())
        """.trimIndent(),
        runInEdt = false,
    )
}

/**
 * Types into a Swing text field a character at a time, so it looks typed on camera. Each character goes through the
 * field's document, so its listeners (Wrangler's name and branch preview) react as they would to typing.
 */
fun ComponentFixture.typeText(text: String, millisPerChar: Long = 35) {
    runJs("component.requestFocusInWindow(); component.setText('')", runInEdt = true)
    for (ch in text) {
        runJs("var d = component.getDocument(); d.insertString(d.getLength(), ${jsString("$ch")}, null)", runInEdt = true)
        Thread.sleep(millisPerChar)
    }
}
