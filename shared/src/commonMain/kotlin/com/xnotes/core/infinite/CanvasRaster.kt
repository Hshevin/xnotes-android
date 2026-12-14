package com.xnotes.core.infinite

import com.xnotes.core.model.ImageData

object CanvasRaster {
    const val BUDGET_BYTES = 96L * 1024 * 1024
    const val MAX_EDGE = 4096

    fun edge(pixels: Double): Int {
        var size = 1
        while (size < pixels && size < MAX_EDGE) size *= 2
        return size
    }

    fun sourceEdge(image: ImageData, width: Double, height: Double): Double {
        val w = image.width.coerceAtLeast(1)
        val h = image.height.coerceAtLeast(1)
        return maxOf(w, h) * maxOf(width / w, height / h).coerceAtMost(1.0)
    }

    // A previously zoomed thumbnail must not cost the main picture its detail.
    fun <T> fit(targets: MutableMap<T, Int>, bytes: Long = BUDGET_BYTES, cached: (T) -> Int) {
        val cap = limit(targets.values, bytes)
        var spare = bytes / 4
        for (entry in targets.entries) {
            val size = minOf(entry.value, cap)
            if (entry.value != size) entry.setValue(size)
            spare -= size.toLong() * size
        }
        for (entry in targets.entries) {
            val previous = cached(entry.key)
            if (previous <= entry.value) continue
            val extra = previous.toLong() * previous - entry.value.toLong() * entry.value
            if (extra <= spare) {
                spare -= extra
                entry.setValue(previous)
            }
        }
    }

    // Cap only large pictures. Counting each as a square bounds RGBA storage for any aspect ratio.
    fun limit(edges: Collection<Int>, bytes: Long = BUDGET_BYTES): Int {
        var cap = MAX_EDGE
        while (cap > 1) {
            var remaining = bytes / 4
            for (edge in edges) {
                val size = minOf(edge, cap)
                remaining -= size.toLong() * size
                if (remaining < 0) break
            }
            if (remaining >= 0) break
            cap /= 2
        }
        return cap
    }
}
