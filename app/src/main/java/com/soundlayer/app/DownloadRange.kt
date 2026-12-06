package com.soundlayer.app

private val contentRangePattern = Regex("""bytes ([0-9]+)-([0-9]+)/([0-9]+)""", RegexOption.IGNORE_CASE)

internal data class DownloadRange(val start: Long, val end: Long, val total: Long) {
    val length: Long get() = end - start + 1

    companion object {
        fun parse(value: String?, start: Long, requested: Long?, contentLength: Long?): DownloadRange? {
            val match = contentRangePattern.matchEntire(value.orEmpty().trim()) ?: return null
            val (first, last, size) = match.destructured
            if (first.toLongOrNull() != start) return null
            val end = last.toLongOrNull() ?: return null
            val total = size.toLongOrNull() ?: return null
            if (start < 0 || end !in start until total) return null
            val expected = requested?.coerceAtMost(total - start) ?: (total - start)
            val range = DownloadRange(start, end, total)
            return range.takeIf { it.length == expected && (contentLength == null || contentLength == it.length) }
        }
    }
}
