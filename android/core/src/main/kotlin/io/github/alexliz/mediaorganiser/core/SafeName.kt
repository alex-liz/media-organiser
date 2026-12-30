package io.github.alexliz.mediaorganiser.core

import java.util.Locale

/** Splits a name into stem and extension; the extension includes its dot. A leading dot is not an extension. */
internal fun splitExtension(name: String): Pair<String, String> {
    val dot = name.lastIndexOf('.')
    return if (dot <= 0) name to "" else name.substring(0, dot) to name.substring(dot)
}

/** For comparing names the way FAT32, exFAT and Windows do. */
internal fun String.ignoringCase(): String = lowercase(Locale.ROOT)

/** Makes names valid on FAT32, exFAT and Windows. */
object SafeName {
    private const val MAX_BYTES = 200
    private const val FORBIDDEN = "\"*/:<>?\\|"
    private val RESERVED = setOf("CON", "PRN", "AUX", "NUL") +
        (1..9).flatMap { listOf("COM$it", "LPT$it") }

    fun of(original: String): String {
        var name = replaceForbidden(original).trimEnd('.', ' ')
        if (name.isEmpty()) name = "file"
        if (name.startsWith(".") || name.substringBefore('.').trimEnd(' ').uppercase(Locale.ROOT) in RESERVED) {
            name = "_$name"
        }
        return shorten(name)
    }

    /** The name to try after [attempt] conflicts: `name.jpg`, `name_1.jpg`, `name_2.jpg`... */
    fun withSuffix(name: String, attempt: Int): String {
        if (attempt == 0) return name
        val (stem, extension) = splitExtension(name)
        return "${stem}_$attempt$extension"
    }

    private fun replaceForbidden(text: String) = buildString {
        text.forEachIndexed { i, c ->
            val unpaired = (c.isHighSurrogate() && text.getOrNull(i + 1)?.isLowSurrogate() != true) ||
                (c.isLowSurrogate() && text.getOrNull(i - 1)?.isHighSurrogate() != true)
            append(if (c < ' ' || c == '\u007F' || c in FORBIDDEN || unpaired) '_' else c)
        }
    }

    private fun shorten(name: String): String {
        if (name.utf8Size() <= MAX_BYTES) return name
        val (stem, extension) = splitExtension(name)
        // An "extension" this long is really part of the name.
        val keep = if (extension.utf8Size() <= MAX_BYTES / 2) extension else ""
        val start = if (keep.isEmpty()) name else stem
        return (start.takeUtf8(MAX_BYTES - keep.utf8Size()) + keep).trimEnd('.', ' ')
    }

    private fun String.utf8Size() = toByteArray().size

    private fun String.takeUtf8(maxBytes: Int): String {
        var bytes = 0
        var end = 0
        while (end < length) {
            val codePoint = codePointAt(end)
            bytes += String(Character.toChars(codePoint)).utf8Size()
            if (bytes > maxBytes) break
            end += Character.charCount(codePoint)
        }
        return substring(0, end)
    }
}
