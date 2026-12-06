package me.gegenbauer.catspy.log.datasource

import me.gegenbauer.catspy.file.IndexedLogStore
import me.gegenbauer.catspy.log.TestLogData
import me.gegenbauer.catspy.log.filter.LogFilter
import kotlin.system.measureTimeMillis
import kotlin.test.Test

/**
 * Index-mode filtering benchmark: batch scan vs per-line reads on 3M real log lines
 *
 * Run: ./gradlew :ui:log:test --tests '*IndexedFilterBenchmark*' -i
 */
class IndexedFilterBenchmark {

    private val logFile = TestLogData.largeLog

    @Test
    fun benchmarkFilterOnLargeLog() {
        if (!logFile.exists()) {
            println("SKIP: ${logFile.absolutePath} not found")
            return
        }

        val store = IndexedLogStore(logFile.absolutePath, skipBlankLines = true)
        val indexMs = store.buildIndex()
        println("\n===== Filter benchmark (${"%.0f".format(logFile.length() / 1024.0 / 1024.0)} MB, " +
            "${store.lineCount} lines) =====")
        println("Index build: $indexMs ms, index memory: " +
            "${"%.2f".format(store.indexMemoryBytes / 1024.0 / 1024.0)} MB")

        val list = IndexedLogItemList(store) { it.split(" ") }
        val filter = LogFilter { it.toString().contains("WifiService") }

        val batchMs = measureTimeMillis {
            val matched = list.collectMatchingLines(filter, batchSize = 2000)
            println("Batch scan matched: ${matched.size} lines")
        }
        println("New path (batch readPage): ${batchMs} ms")

        val sampleSize = 50_000
        val sampleMs = measureTimeMillis {
            var matched = 0
            repeat(sampleSize) { index ->
                if (filter.match(list[index])) matched++
            }
            println("Sample matched: $matched / $sampleSize")
        }
        val extrapolated = sampleMs.toDouble() * store.lineCount / sampleSize
        println("Old path (per-line get) $sampleSize lines: ${sampleMs} ms, extrapolated: " +
            "${extrapolated.toLong()} ms")

        val matched = list.collectMatchingLines(filter)
        val mapped = list.mapped(matched)
        val randomReadMs = measureTimeMillis {
            repeat(1000) { mapped[it % mapped.size] }
        }
        println("Mapped view 1000 random reads: ${randomReadMs} ms")

        list.close()
        println("===== Benchmark complete =====\n")
    }
}
