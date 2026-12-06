package io.github.mlehmoine.wrangler

import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Wrangler's UI text lives in WranglerBundle.properties; these catch the mistakes the compiler doesn't. */
class BundleTest {
    private val bundle = Properties().apply {
        BundleTest::class.java.getResourceAsStream("/messages/WranglerBundle.properties")!!.reader(Charsets.UTF_8).use { load(it) }
    }
    private val sources = Files.walk(Path.of("src/main/kotlin")).use { s -> s.filter { it.extension == "kt" }.toList() }

    @Test fun everyKeyTheCodeUsesExists() {
        val used = sources.flatMap { f -> KEY.findAll(f.readText()).map { f.fileName.toString() + ": " + it.groupValues[1] }.toList() }
        assertTrue(used.isNotEmpty())
        assertEquals(emptyList(), used.filter { bundle.getProperty(it.substringAfter(": ")) == null })
    }

    @Test fun everyMessageIsUsed() {
        val text = sources.joinToString("\n") { it.readText() } + Path.of("src/main/resources/META-INF/plugin.xml").readText()
        val unused = bundle.stringPropertyNames().filter { k ->
            "\"$k\"" !in text && !(k.startsWith("action.") && k.split('.').getOrNull(2)?.let { id -> "\"Wrangler.$id\"" in text } == true)
        }
        assertEquals(emptyList(), unused.sorted())
    }

    /** With parameters, MessageFormat eats a lone single quote: `'{0}'` would show as `{0}`, `it's` as `its`. */
    @Test fun quotesAreDoubledInMessagesWithParameters() {
        val bad = bundle.stringPropertyNames().filter { k -> bundle.getProperty(k).let { PARAM.containsMatchIn(it) && LONE_QUOTE.containsMatchIn(it.replace(QUOTED_BRACE, "")) } }
        assertEquals(emptyList(), bad.sorted())
    }

    /** Without parameters, the text is used as written: a doubled quote would show doubled. */
    @Test fun quotesAreSingleInMessagesWithoutParameters() {
        val bad = bundle.stringPropertyNames().filter { k -> bundle.getProperty(k).let { !PARAM.containsMatchIn(it) && "''" in it } }
        assertEquals(emptyList(), bad.sorted())
    }

    private companion object {
        val KEY = Regex("""WranglerBundle\.message\(\s*"([^"]+)"""")
        val PARAM = Regex("""\{\d""")
        val LONE_QUOTE = Regex("""(?<!')'(?!')""")
        /** `'{'` and `'}'`: a literal brace, as MessageFormat writes it. */
        val QUOTED_BRACE = Regex("""'[{}]'""")
    }
}
