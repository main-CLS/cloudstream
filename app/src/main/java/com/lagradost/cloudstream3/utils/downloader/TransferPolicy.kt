package com.lagradost.cloudstream3.utils.downloader

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/** Shared across workers. A cancelled waiter never consumes a slot. */
internal class UploadSlots {
    private data class State(val limit: Int = 50, val active: Int = 0)
    private val state = MutableStateFlow(State())
    val active get() = state.value.active

    fun resize(limit: Int) = state.update { it.copy(limit = limit.coerceIn(1, 50)) }

    suspend fun <T> run(block: suspend () -> T): T {
        while (true) {
            val before = state.first { it.active < it.limit }
            if (state.compareAndSet(before, before.copy(active = before.active + 1))) break
        }
        return try { block() } finally { state.update { it.copy(active = it.active - 1) } }
    }
}

internal object TransferPolicy {
    val uploadSlots = UploadSlots()

    // Bound each new transfer's reorder buffers, file descriptors and HTTP fan-out.
    fun connections(requested: Int, active: Int) =
        requested.coerceIn(1, 10).coerceAtMost((48 / active.coerceAtLeast(1)).coerceAtLeast(1))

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
