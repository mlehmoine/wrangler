package io.github.mlehmoine.wrangler.util

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path

/**
 * Reading logs and transcripts that others write: decoded leniently (a stray non-UTF-8 byte becomes �, never an
 * error that hides the whole file), and in whole lines only.
 */
object TextFiles {
    fun read(file: Path): String = String(Files.readAllBytes(file), Charsets.UTF_8)

    /** Replaces [file] with [text] in one step: whoever reads it meanwhile sees the old file or the new one, never half. */
    fun writeAtomically(file: Path, text: String) {
        Files.createDirectories(file.parent)
        val tmp = Files.createTempFile(file.parent, ".${file.fileName}", ".tmp")
        try {
            Files.writeString(tmp, text)
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    /** The end of [file], at most [maxBytes], starting at a whole line. */
    fun tail(file: Path, maxBytes: Long): String {
        Files.newByteChannel(file).use { ch ->
            val size = ch.size()
            val start = (size - maxBytes).coerceAtLeast(0)
            if (start == 0L) return String(readFrom(ch, 0, size), Charsets.UTF_8)
            // From the byte before: if that ends a line, the tail starts with a whole one and keeps it.
            return String(readFrom(ch, start - 1, size), Charsets.UTF_8).substringAfter('\n')
        }
    }

    /** The first line of [file] (at most [maxBytes] of it). */
    fun firstLine(file: Path, maxBytes: Int = 4096): String =
        Files.newInputStream(file).use { String(it.readNBytes(maxBytes), Charsets.UTF_8) }.substringBefore('\n')

    /**
     * Complete lines added to [file] after [offset], and the offset after the last of them; a line still being written
     * is left for next time. With [skipPartial], the first line is dropped: [offset] may be in the middle of one.
     */
    fun newLines(file: Path, offset: Long, skipPartial: Boolean = false): Pair<List<String>, Long> {
        val bytes = Files.newByteChannel(file).use { ch -> if (ch.size() <= offset) return emptyList<String>() to offset else readFrom(ch, offset, ch.size()) }
        val end = bytes.lastIndexOf('\n'.code.toByte())
        if (end < 0) return emptyList<String>() to offset
        var lines = String(bytes, 0, end + 1, Charsets.UTF_8).lines().dropLast(1)
        if (skipPartial) lines = lines.drop(1)
        return lines.filter { it.isNotBlank() } to offset + end + 1
    }

    private fun readFrom(ch: java.nio.channels.SeekableByteChannel, from: Long, to: Long): ByteArray {
        ch.position(from)
        val buf = ByteBuffer.allocate((to - from).toInt())
        while (buf.hasRemaining() && ch.read(buf) > 0) {}
        return buf.array().copyOf(buf.position())
    }
}
