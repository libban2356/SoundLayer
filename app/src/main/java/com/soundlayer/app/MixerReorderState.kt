
package com.soundlayer.app

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlin.math.abs

internal class MixerReorderState(
    private val list: LazyListState,
    private val move: (Long, Long) -> Unit,
    private val save: () -> Unit,
) {
    var draggedId by mutableStateOf<Long?>(null)
        private set
    private var top by mutableFloatStateOf(0f)
    private var lastOffset = 0
    private var height = 0
    private var awaitingIndex: Int? = null
    private var direction = 0f
    private val item get() = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == draggedId }
    val translation get() = top - (item?.offset ?: lastOffset)

    fun start(id: Long) {
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return
        top = item.offset.toFloat()
        lastOffset = item.offset
        height = item.size
        direction = 0f
        draggedId = id
    }

    fun dragBy(delta: Float) {
        if (draggedId == null) return
        top += delta
        if (delta != 0f) direction = delta
        reorder()
    }

    suspend fun autoScroll(edge: Float) {
        var lastFrame = withFrameNanos { it }
        while (draggedId != null) {
            val frame = withFrameNanos { it }
            val seconds = ((frame - lastFrame) / 1_000_000_000f).coerceAtMost(0.05f)
            lastFrame = frame
            val layout = list.layoutInfo
            val topInset = (layout.viewportStartOffset + edge - top).coerceIn(0f, edge)
            val bottomInset = (top + height - layout.viewportEndOffset + edge).coerceIn(0f, edge)
            val proximity = when {
                direction > 0f -> bottomInset
                direction < 0f -> -topInset
                else -> 0f
            }
            if (proximity != 0f) {
                // Scroll speed scales with proximity to the edge and device density.
                list.scrollBy(proximity * 12 * seconds)
            }
            reorder()
        }
    }

    private fun reorder() {
        val id = draggedId ?: return
        val current = item ?: return
        lastOffset = current.offset
        if (awaitingIndex == current.index || direction == 0f) return
        awaitingIndex = null
        val candidates = list.layoutInfo.visibleItemsInfo
        val target = if (direction > 0f) {
            candidates.lastOrNull { it.index > current.index && it.midpoint < top + height }
        } else {
            candidates.firstOrNull { it.index < current.index && it.midpoint > top }
        }
        val targetId = target?.key as? Long ?: return
        awaitingIndex = current.index
        move(id, targetId)
    }

    fun finish() {
        if (draggedId == null) return
        draggedId = null
        awaitingIndex = null
        save()
    }

    fun moveAndSave(id: Long, targetId: Long) {
        move(id, targetId)
        save()
    }

    private val LazyListItemInfo.midpoint get() = offset + size / 2f
}
