package com.xnotes.platform.ios

import platform.Foundation.NSCondition
import platform.Foundation.NSDate
import platform.Foundation.NSRecursiveLock
import platform.Foundation.NSThread
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * Work that only the main thread may do, asked for from any thread. A main thread waiting for a lock
 * a worker holds does that worker's work meanwhile, so neither can be left waiting for the other.
 */
object MainWork {
    private class Job(val work: () -> Unit) { var done = false }
    private val gate = NSCondition()
    private val jobs = ArrayDeque<Job>()

    fun <T> run(work: () -> T): T {
        if (NSThread.isMainThread) return work()
        var result: Result<T>? = null
        val job = Job { result = runCatching(work) }
        gate.lock(); jobs.addLast(job); gate.unlock()
        dispatch_async(dispatch_get_main_queue()) { serve() }
        gate.lock()
        while (!job.done) gate.wait()
        gate.unlock()
        return checkNotNull(result).getOrThrow()
    }

    /** Main thread only. */
    fun serve() {
        while (true) {
            gate.lock()
            val job = jobs.removeFirstOrNull()
            gate.unlock()
            job?.work?.invoke() ?: return
            gate.lock(); job.done = true; gate.broadcast(); gate.unlock()
        }
    }

    /** Takes [lock], which a worker may hold while it asks for main work. */
    fun take(lock: NSRecursiveLock) {
        if (!NSThread.isMainThread) return lock.lock()
        while (!lock.lockBeforeDate(NSDate.dateWithTimeIntervalSinceNow(0.002))) serve()
    }
}
