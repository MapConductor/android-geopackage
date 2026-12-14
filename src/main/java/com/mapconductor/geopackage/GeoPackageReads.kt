package com.mapconductor.geopackage

import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reads that are independent of each other, run together.
 *
 * A remote file answers a read in a round trip, and the rows a tile needs, or
 * the nodes of one level of an R-tree, do not depend on each other: asking for
 * them one after another would cost a round trip each. The pager reads a block
 * that two of them share once.
 */
internal object GeoPackageReads {
    /** Reads in flight at once, across every caller. */
    private const val THREADS = 16

    private val pool =
        Executors.newFixedThreadPool(
            THREADS,
            object : ThreadFactory {
                private val count = AtomicInteger()

                override fun newThread(task: Runnable): Thread =
                    Thread(task, "geopackage-read-${count.incrementAndGet()}").apply { isDaemon = true }
            },
        )

    /**
     * [read] of every item, in order. The first failure is thrown once every
     * read has finished or failed.
     */
    fun <T, R> all(
        items: List<T>,
        read: (T) -> R,
    ): List<R> {
        if (items.size <= 1) return items.map(read)
        val futures: List<Future<R>> = items.map { item -> pool.submit<R> { read(item) } }
        var failure: Throwable? = null
        val results =
            futures.map { future ->
                try {
                    future.get()
                } catch (e: ExecutionException) {
                    if (failure == null) failure = e.cause ?: e
                    null
                } catch (e: InterruptedException) {
                    futures.forEach { it.cancel(true) }
                    Thread.currentThread().interrupt()
                    throw e
                }
            }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return results as List<R>
    }
}
