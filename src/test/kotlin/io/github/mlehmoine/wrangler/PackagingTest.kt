package io.github.mlehmoine.wrangler

import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * DESIGN §6.3: the platform modules Wrangler compiles against (`bundledModule` in build.gradle) must also be declared in
 * plugin.xml's `<dependencies>`. Tests can't catch a missing one (their classpath is flat), but the IDE then fails at
 * runtime with NoClassDefFoundError, as the chat tab once did.
 */
class PackagingTest {
    private val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }.first { Files.exists(it.resolve("build.gradle")) }

    /** Reached only through `<depends optional="true">com.intellij.modules.json`, in wrangler-json.xml; works at runtime (DESIGN §6.3). */
    private val throughOptionalDepends = setOf("intellij.json.backend")

    @Test fun everyBundledModuleIsDeclaredInPluginXml() {
        val gradle = Files.readString(root.resolve("build.gradle"))
        val bundled = Regex("""bundledModule\s+'([^']+)'""").findAll(gradle).map { it.groupValues[1] }.toSet()
        val pluginXml = Files.readString(root.resolve("src/main/resources/META-INF/plugin.xml"))
        val declared = Regex("""<module\s+name="([^"]+)"\s*/>""").findAll(pluginXml).map { it.groupValues[1] }.toSet()
        assertTrue(bundled.isNotEmpty() && declared.isNotEmpty())
        assertEquals(emptySet(), bundled - throughOptionalDepends - declared, "bundledModule in build.gradle but not in plugin.xml <dependencies>")
        assertEquals(emptySet(), declared - bundled, "in plugin.xml <dependencies> but not compiled against in build.gradle")
        // Compose itself: composeUI() in Gradle, the compose module in plugin.xml.
        assertTrue("composeUI()" in gradle && "<depends>com.intellij.modules.compose</depends>" in pluginXml)
    }
}
