package io.github.mlehmoine.wrangler.git

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Where task worktrees live (DESIGN §3.2). */
object WorktreePaths {
    /** `{repoParent}/{repoName}.wrangler` */
    fun siblingRoot(mainCheckout: Path): Path {
        val abs = mainCheckout.toAbsolutePath().normalize()
        val parent = abs.parent ?: return fallbackRoot(abs)
        return parent.resolve("${abs.fileName}.wrangler")
    }

    /** `~/.wrangler/worktrees/{repoName}-{shortHash(repoPath)}` */
    fun fallbackRoot(mainCheckout: Path, home: Path = Path.of(System.getProperty("user.home"))): Path {
        val abs = mainCheckout.toAbsolutePath().normalize()
        val name = abs.fileName?.toString() ?: "repo"
        return home.resolve(".wrangler").resolve("worktrees").resolve("$name-${shortHash(abs.toString())}")
    }

    /** Picks the sibling root if its parent is writable, else the fallback. Returns (root, usedFallback). */
    fun chooseRoot(mainCheckout: Path): Pair<Path, Boolean> {
        val sibling = siblingRoot(mainCheckout)
        val parent = sibling.parent
        val writable = parent != null && Files.isDirectory(parent) && Files.isWritable(parent) && mainCheckout.toAbsolutePath().parent != null
        return if (writable) sibling to false else fallbackRoot(mainCheckout) to true
    }

    /** `root/slug`, with `-2`, `-3`, … on collision with an existing path or a taken name. */
    fun uniqueDir(root: Path, slug: String, taken: Set<Path> = emptySet()): Path {
        val base = slug.ifEmpty { "task" }
        var candidate = root.resolve(base)
        var n = 2
        while (Files.exists(candidate) || candidate.normalize() in taken) {
            candidate = root.resolve("$base-$n")
            n++
        }
        return candidate
    }

    fun shortHash(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(4).joinToString("") { "%02x".format(it) }
}
