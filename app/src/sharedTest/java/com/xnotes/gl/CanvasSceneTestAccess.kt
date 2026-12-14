package com.xnotes.gl

import android.os.SharedMemory
import java.nio.ByteBuffer

internal fun CanvasScene.drainForTest(through: Long = Long.MAX_VALUE) {
    CanvasScene::class.java.getDeclaredMethod("drainEdits", Long::class.javaPrimitiveType)
        .apply { isAccessible = true }.invoke(this, through)
}

internal fun CanvasScene.releaseGeometryForTest() {
    val mapped = GeometryStore::class.java.getDeclaredField("mapped").apply { isAccessible = true }
    for (name in listOf("store", "wetStore", "tailStore")) {
        val store = CanvasScene::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this) as GeometryStore
        store.release()
        val buffers = mapped.get(store) as MutableSet<*>
        buffers.forEach { SharedMemory.unmap(it as ByteBuffer) }
        buffers.clear()
    }
}
