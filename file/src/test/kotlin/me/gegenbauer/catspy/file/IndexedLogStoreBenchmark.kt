package me.gegenbauer.catspy.file

import kotlin.test.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Benchmark the index approach: 1M simulated logcat lines, full load vs on-demand indexed reads
 *
 * Run: ./gradlew :file:test --tests '*IndexedLogStoreBenchmark*' -i
 */
class IndexedLogStoreBenchmark {

    private val workDir = File(System.getProperty("java.io.tmpdir"), "catspy-index-benchmark").apply { mkdirs() }
    private val logFile = File(workDir, "sample_1m.log")

    @Test
    fun benchmark() {
        println("\n========== CatSpy index benchmark ==========")

        if (!logFile.exists() || logFile.length() < 10_000_000) {
            println("[1/4] Generating 1M sample log lines...")
            generateSampleLog(LINE_COUNT)
        }
        println("[1/4] Sample: ${"%.1f".format(logFile.length() / 1024.0 / 1024.0)} MB, $LINE_COUNT lines")

        gcAndMeasure("baseline heap")

        // 2. Full load, simulating the current LogItem behaviour
        println("\n[2/4] Full load, simulating the LogItem object tree...")
        val fullResult = loadAllItems()
        println("  Load time: ${fullResult.ms} ms")
        println("  Resident heap: ${"%.1f".format(fullResult.memMB)} MB")
        println("  Objects: ${fullResult.count} lines x (1 List + 8 String)")

        gcAndMeasure("after releasing the full list")

        // 3. Build the index and measure its memory
        println("\n[3/4] Building the line-offset index...")
        val store = IndexedLogStore(logFile.absolutePath)
        val indexMs = store.buildIndex()
        val indexMem = store.indexMemoryBytes / 1024.0 / 1024.0
        println("  Index build: $indexMs ms")
        println("  Indexed lines: ${store.lineCount}")
        println("  Index memory: ${"%.2f".format(indexMem)} MB")

        gcAndMeasure("with the index resident")

        // 4. Page latency: shallow vs deep pages, per-line seek vs batch read
        println("\n[4/4] Page latency, $PAGE_SIZE lines per page, 20 samples each...")
        val oldAccessor = RandomFileAccessor(logFile.absolutePath)
        val oldParseMs = measureMs { oldAccessor.parseFile() }
        println("  Legacy parseFile indexing: $oldParseMs ms")

        val maxStart = LINE_COUNT - PAGE_SIZE
        for (startLine in listOf(0, maxStart / 2, maxStart)) {
            val oldAvg = measureAvgMs(20) {
                oldAccessor.getLines(startLine, PAGE_SIZE)
            }
            val newAvg = measureAvgMs(20) {
                store.readPage(startLine, PAGE_SIZE)
            }

            val speedup = if (newAvg > 0) oldAvg / newAvg else 0.0
            println("  Line $startLine: legacy seek ${"%.2f".format(oldAvg)} ms | " +
                "new batch read ${"%.2f".format(newAvg)} ms | speedup ${"%.1f".format(speedup)}x")
        }

        // Verify reads against the source file line by line
        val checkLine = 500_000
        val expected = logFile.bufferedReader().useLines { it.elementAt(checkLine) }
        val newLine = store.readLine(checkLine)
        val oldLine = oldAccessor.getLine(checkLine)
        println("\n  Correctness check, line $checkLine:")
        println("    new vs source: ${if (newLine == expected) "OK" else "DIFF"}")
        println("    old vs source: ${if (oldLine == expected) "OK" else "DIFF (known legacy bug)"}")

        // 5. Live append scenario
        println("\n[5/5] Verifying live append indexing...")
        val liveFile = File(workDir, "live_1m.log")
        val liveStore = IndexedLogStore(liveFile.absolutePath)
        liveStore.openForAppend(append = true)
        val appendStart = System.nanoTime()
        repeat(LINE_COUNT) { i ->
            liveStore.append("12-06 10:00:00.${i % 1000}  1000  2000 I Tag: message number $i")
        }
        val appendMs = elapsedMs(appendStart)
        println("  Appended $LINE_COUNT lines: $appendMs ms")
        println("  Indexed lines: ${liveStore.lineCount}, index memory: " +
            "${"%.2f".format(liveStore.indexMemoryBytes / 1024.0 / 1024.0)} MB")
        val liveLine = liveStore.readLine(999_999)
        println("  Random read of line 999999: ${liveLine.take(60)}...")
        liveStore.close()
        oldAccessor.dispose()
        store.close()

        println("\n========== Benchmark complete ==========\n")
    }

    private fun generateSampleLog(lines: Int) {
        logFile.printWriter().use { out ->
            repeat(lines) { i ->
                out.println("12-06 10:${"%02d".format(i / 60000 % 60)}:${"%02d".format(i / 1000 % 60)}.${"%03d".format(i % 1000)}  ${1000 + i % 500}  ${2000 + i % 800} I ActivityTaskManager: START u0 {act=android.intent.action.MAIN cmp=com.example/.MainActivity session=$i} from uid ${10000 + i % 100}")
            }
        }
    }

    private data class LoadResult(val ms: Long, val memMB: Double, val count: Int)

    private fun loadAllItems(): LoadResult {
        val items = mutableListOf<List<String>>()
        val start = System.nanoTime()
        logFile.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                items.add(line.split(SPACE, limit = 8))
            }
        }
        val ms = elapsedMs(start)
        val mem = usedMemoryMB()
        val count = items.size
        // items goes out of scope after return and can be collected
        return LoadResult(ms, mem, count)
    }

    private fun gcAndMeasure(label: String) {
        System.gc()
        Thread.sleep(100)
        println("  $label: ${"%.1f".format(usedMemoryMB())} MB")
    }

    private fun usedMemoryMB(): Double {
        val runtime = Runtime.getRuntime()
        return (runtime.totalMemory() - runtime.freeMemory()) / 1024.0 / 1024.0
    }

    private fun elapsedMs(start: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

    private inline fun measureMs(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return elapsedMs(start)
    }

    private inline fun measureAvgMs(times: Int, block: () -> Unit): Double {
        var total = 0L
        repeat(times) {
            val start = System.nanoTime()
            block()
            total += elapsedMs(start)
        }
        return total / times.toDouble()
    }

    companion object {
        private const val LINE_COUNT = 1_000_000
        private const val PAGE_SIZE = 20_000
        private const val SPACE = " "
    }
}
