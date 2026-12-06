package me.gegenbauer.catspy.log.datasource

import me.gegenbauer.catspy.file.IndexedLogStore
import me.gegenbauer.catspy.log.filter.LogFilter
import java.util.concurrent.atomic.AtomicReference

/**
 * Marker interface for a lazy log list backed by an index, so consumers avoid materialising it
 * When [isLive] is true, size grows with appended lines and readers handle increments
 */
interface LazyLogItemList : List<LogItem>, AutoCloseable {

    val isLive: Boolean
        get() = false

    fun findMatchIndex(
        startIndex: Int,
        endIndex: Int,
        isNext: Boolean,
        predicate: (LogItem) -> Boolean,
        isActive: () -> Boolean = { true },
    ): Int {
        val from = startIndex.coerceAtLeast(0)
        val to = endIndex.coerceAtMost(size)
        if (isNext) {
            for (index in from until to) {
                if (!isActive()) return -1
                if (predicate(this[index])) return index
            }
        } else {
            for (index in (to - 1) downTo from) {
                if (!isActive()) return -1
                if (predicate(this[index])) return index
            }
        }
        return -1
    }
}

/** Thread-safe growable line numbers appended by filters for views sharing the same index. */
class LogLineNumbers(initial: IntArray = IntArray(0)) {
    private var values = initial
    private var count = initial.size

    @Synchronized
    fun size(): Int = count

    @Synchronized
    operator fun get(index: Int): Int = values[index]

    @Synchronized
    fun append(line: Int) {
        if (count == values.size) {
            values = values.copyOf(if (values.isEmpty()) INITIAL_CAPACITY else values.size * 2)
        }
        values[count++] = line
    }

    private companion object {
        const val INITIAL_CAPACITY = 1024
    }
}

/**
 * Read-only [LogItem] view backed by [IndexedLogStore], parsing lines only in [get].
 * Resident memory is O(line offsets + window cache), independent of log line count.
 *
 * [store] must be indexed with skipBlankLines = true so line numbers match LogItem.num.
 *
 * @param lineNumbers line mapping, null for identity; filtered views share the same index
 * @param ownsStore whether this view closes [store]; false for derived views
 * @param isLive whether size grows as [store] is appended to
 */
class IndexedLogItemList(
    private val store: IndexedLogStore,
    private val parse: (String) -> List<String>,
    private val lineNumbers: LogLineNumbers? = null,
    private val ownsStore: Boolean = true,
    private val linePreCheck: Boolean = true,
    override val isLive: Boolean = false,
) : AbstractList<LogItem>(), LazyLogItemList, AutoCloseable {

    constructor(store: IndexedLogStore, parse: (String) -> List<String>) : this(store, parse, null, true)

    override val size: Int
        get() = lineNumbers?.size() ?: store.lineCount

    @Synchronized
    override fun get(index: Int): LogItem {
        require(index in 0 until size) { "index $index out of bounds, size=$size" }
        return cache[index] ?: parseLine(index).also { item ->
            if (cache.size >= CACHE_SIZE) {
                cache.remove(cache.keys.first())
            }
            cache[index] = item
        }
    }

    private fun lineNumber(index: Int): Int = lineNumbers?.get(index) ?: index

    private fun parseLine(index: Int): LogItem {
        val line = lineNumber(index)
        return LogItem(line, parse(store.readLine(line)))
    }

    /**
     * Scan [from, to) in batches and collect source line numbers matching [filter].
     * Each batch uses one seek and a contiguous read; raw lines are pre-checked before parsing
     */
    fun collectMatchingLines(
        filter: LogFilter,
        isActive: () -> Boolean = { true },
        batchSize: Int = DEFAULT_SCAN_BATCH_SIZE,
        parallelism: Int = defaultParallelism(),
        from: Int = 0,
        to: Int = size,
    ): IntArray {
        val total = to.coerceAtMost(size)
        if (total <= from) return IntArray(0)
        if (lineNumbers != null) {
            val matched = IntArray(total - from)
            var matchedCount = 0
            for (index in from until total) {
                if (!isActive()) break
                if (filter.match(get(index))) matched[matchedCount++] = lineNumber(index)
            }
            return matched.copyOf(matchedCount)
        }

        val workers = parallelism.coerceAtMost(MAX_PARALLELISM).coerceAtMost(total - from)
        if (workers <= 1) {
            return scanRange(from, total, filter, isActive, batchSize, store::readPage)
        }
        return scanInParallel(workers, filter, isActive, batchSize, from, total)
    }

    private fun scanInParallel(
        workers: Int,
        filter: LogFilter,
        isActive: () -> Boolean,
        batchSize: Int,
        from: Int,
        to: Int,
    ): IntArray {
        val total = to
        val results = arrayOfNulls<IntArray>(workers)
        val failure = AtomicReference<Throwable>()
        val chunkSize = (total - from + workers - 1) / workers
        val threads = ArrayList<Thread>(workers)

        for (workerIndex in 0 until workers) {
            val chunkFrom = from + workerIndex * chunkSize
            val to = minOf(total, chunkFrom + chunkSize)
            if (chunkFrom >= to) {
                results[workerIndex] = IntArray(0)
                continue
            }
            val thread = Thread({
                try {
                    store.openReader().use { reader ->
                        results[workerIndex] = scanRange(chunkFrom, to, filter, isActive, batchSize, reader::readPage)
                    }
                } catch (throwable: Throwable) {
                    failure.compareAndSet(null, throwable)
                }
            }, "$THREAD_NAME_PREFIX$workerIndex")
            thread.isDaemon = true
            threads.add(thread)
            thread.start()
        }
        for (thread in threads) {
            thread.join()
        }
        failure.get()?.let { throw it }

        val matchedSize = results.sumOf { it?.size ?: 0 }
        val merged = IntArray(matchedSize)
        var cursor = 0
        for (result in results) {
            if (result == null) continue
            result.copyInto(merged, cursor)
            cursor += result.size
        }
        return merged
    }

    private fun scanRange(
        from: Int,
        to: Int,
        filter: LogFilter,
        isActive: () -> Boolean,
        batchSize: Int,
        readPage: (Int, Int) -> List<String>,
    ): IntArray {
        var matched = IntArray(INITIAL_MATCH_CAPACITY)
        var matchedCount = 0
        val effectiveBatch = batchSize.coerceAtLeast(1)
        var index = from
        while (index < to) {
            if (!isActive()) break
            val lines = readPage(index, minOf(effectiveBatch, to - index))
            if (lines.isEmpty()) break
            for (offset in lines.indices) {
                val current = index + offset
                if (current >= to) break
                val line = lines[offset]
                if (linePreCheck && !filter.mayMatch(line)) continue
                if (filter.match(LogItem(current, parse(line)))) {
                    if (matchedCount == matched.size) {
                        matched = matched.copyOf(matched.size * 2)
                    }
                    matched[matchedCount++] = current
                }
            }
            index += lines.size
        }
        return matched.copyOf(matchedCount)
    }

    override fun findMatchIndex(
        startIndex: Int,
        endIndex: Int,
        isNext: Boolean,
        predicate: (LogItem) -> Boolean,
        isActive: () -> Boolean,
    ): Int {
        val from = startIndex.coerceAtLeast(0)
        val to = endIndex.coerceAtMost(size)
        if (lineNumbers != null) {
            if (isNext) {
                for (index in from until to) {
                    if (!isActive()) return -1
                    if (predicate(get(index))) return index
                }
            } else {
                for (index in (to - 1) downTo from) {
                    if (!isActive()) return -1
                    if (predicate(get(index))) return index
                }
            }
            return -1
        }
        if (from >= to) return -1
        val batchSize = DEFAULT_SCAN_BATCH_SIZE.coerceAtMost(to - from)
        if (isNext) {
            var index = from
            while (index < to) {
                if (!isActive()) return -1
                val lines = store.readPage(index, batchSize)
                if (lines.isEmpty()) return -1
                for (offset in lines.indices) {
                    val current = index + offset
                    if (current >= to) return -1
                    if (predicate(LogItem(current, parse(lines[offset])))) return current
                }
                index += lines.size
            }
        } else {
            var index = to - 1
            while (index >= from) {
                if (!isActive()) return -1
                val batchStart = maxOf(from, index - batchSize + 1)
                val lines = store.readPage(batchStart, index - batchStart + 1)
                if (lines.isEmpty()) return -1
                for (offset in lines.indices.reversed()) {
                    val current = batchStart + offset
                    if (predicate(LogItem(current, parse(lines[offset])))) return current
                }
                index = batchStart - 1
            }
        }
        return -1
    }

    /** Create a view from matching line numbers, sharing the index without copying data. */
    fun mapped(hitLines: LogLineNumbers): IndexedLogItemList =
        IndexedLogItemList(store, parse, hitLines, false, linePreCheck, isLive)

    fun mapped(hitLines: IntArray): IndexedLogItemList = mapped(LogLineNumbers(hitLines))

    override fun close() {
        if (ownsStore) store.close()
    }

    // Compare views by reference; content comparison would parse the whole log
    override fun equals(other: Any?): Boolean = this === other

    override fun hashCode(): Int = System.identityHashCode(this)

    private val cache = LinkedHashMap<Int, LogItem>(CACHE_SIZE, LOAD_FACTOR, true)

    companion object {
        private const val CACHE_SIZE = 512
        private const val LOAD_FACTOR = 0.75f
        private const val DEFAULT_SCAN_BATCH_SIZE = 2000
        private const val INITIAL_MATCH_CAPACITY = 4096
        private const val MAX_PARALLELISM = 8
        private const val THREAD_NAME_PREFIX = "catspy-filter-"

        /** Parallel scan thread count, based on available cores and capped by [MAX_PARALLELISM]. */
        fun defaultParallelism(): Int = Runtime.getRuntime().availableProcessors().coerceIn(1, MAX_PARALLELISM)
    }
}
