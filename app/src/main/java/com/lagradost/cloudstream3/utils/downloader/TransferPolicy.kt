package com.lagradost.cloudstream3.utils.downloader

internal object TransferPolicy {
    fun mediaResponse(type: String?): Boolean {
        val mime = type?.substringBefore(';')?.trim()?.lowercase()
        return mime !in setOf("text/html", "application/xhtml+xml", "application/json", "application/problem+json")
    }

    fun range(start: Long, end: Long?) = "bytes=$start-" + (end?.minus(1)?.toString() ?: "")

    /** HTTP 200 is valid for an initial sequential request, never for a later chunk. */
    fun accepts(start: Long, status: Int, contentRange: String?): Boolean {
        if (status == 200) return start == 0L
        if (status != 206) return false
        val firstByte = contentRange?.trim()?.substringAfter(' ')?.substringBefore('-')?.toLongOrNull()
        return firstByte == start
    }

    fun <T> matching(values: List<T>, requested: Int?, quality: (T) -> Int): List<T> =
        if (requested == null) values else values.filter { quality(it) == requested }

    fun percent(done: Long, total: Long): Int =
        if (total <= 0) 0 else (100.0 * done / total).toInt().coerceIn(0, 100)

    fun fileName(title: String): String = title.replace(Regex("""[\p{Cntrl}/\\:*?"<>|]+"""), "_")
        .trim(' ', '.').take(54).ifBlank { "CloudStream" }
}
