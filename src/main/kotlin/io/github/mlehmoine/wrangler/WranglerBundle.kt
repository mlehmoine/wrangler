package io.github.mlehmoine.wrangler

import com.intellij.DynamicBundle
import org.jetbrains.annotations.Nls
import org.jetbrains.annotations.NonNls
import org.jetbrains.annotations.PropertyKey

@NonNls private const val BUNDLE = "messages.WranglerBundle"

/**
 * Wrangler's UI text (`messages/WranglerBundle.properties`), so it can be translated.
 *
 * A message with parameters goes through `java.text.MessageFormat`: its single quotes must be doubled (`''{0}''`).
 * One without parameters is used as written. `BundleTest` checks both.
 */
object WranglerBundle : DynamicBundle(BUNDLE) {
    @JvmStatic @Nls
    fun message(@PropertyKey(resourceBundle = BUNDLE) key: String, vararg params: Any): String = getMessage(key, *params)
}
