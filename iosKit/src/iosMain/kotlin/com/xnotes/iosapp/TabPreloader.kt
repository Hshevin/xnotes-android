package com.xnotes.iosapp

import com.xnotes.nativelibs.availableProcessMemory
import com.xnotes.storage.TabCacheBudget
import com.xnotes.storage.lite.LiteStore
import com.xnotes.storage.lite.LiteTab
import kotlinx.coroutines.*
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSProcessInfo
import platform.UIKit.UIApplicationDidReceiveMemoryWarningNotification

/** Slots belong to the window thread. A background read owns its assets until accepted here. */
internal class TabPreloader(
    private val scope: CoroutineScope,
    private val store: LiteStore,
    private val budget: () -> Long = {
        TabCacheBudget.limitBytes(0, NSProcessInfo.processInfo.physicalMemory.toLong(), availableProcessMemory())
    },
) : AutoCloseable {
    private class Slot(var job: Job? = null, var tab: LiteTab? = null)
    private val slots = mutableMapOf<FileTab, Slot>()
    private val worker = Dispatchers.Default.limitedParallelism(1)
    private val warning = NSNotificationCenter.defaultCenter.addObserverForName(
        UIApplicationDidReceiveMemoryWarningNotification, null, NSOperationQueue.mainQueue,
    ) { clear() }

    private fun FileTab.key() = copy(page = 0)

    fun take(file: FileTab): LiteTab? {
        val slot = slots.remove(file.key()) ?: return null
        slot.job?.cancel()
        return slot.tab
    }

    private fun discard(file: FileTab) {
        val value = take(file) ?: return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable + Dispatchers.Default) { value.close() }
        }
    }

    fun clear() = slots.keys.toList().forEach(::discard)

    fun update(recent: List<FileTab>) {
        val wanted = recent.map { it.key() }.distinct().take(2)
        (slots.keys - wanted.toSet()).forEach(::discard)
        for (file in wanted) {
            if (file in slots) continue
            val slot = Slot()
            slots[file] = slot
            slot.job = scope.launch {
                var read: LiteTab? = null
                try {
                    withContext(worker) {
                        val limit = budget()
                        if (limit > 0 && store.pendingRecoveries().none { it.original == file.path }) {
                            ensureActive()
                            read = store.preload(file.path, file.id, limit)
                        }
                    }
                    if (slots[file] === slot) {
                        slot.tab = read
                        read = null
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Speculation must not prevent an ordinary open.
                } finally {
                    if (slots[file] === slot && slot.tab == null) slots.remove(file)
                    read?.let { withContext(NonCancellable + Dispatchers.Default) { it.close() } }
                }
            }
        }
    }

    override fun close() {
        NSNotificationCenter.defaultCenter.removeObserver(warning)
        clear()
    }
}
