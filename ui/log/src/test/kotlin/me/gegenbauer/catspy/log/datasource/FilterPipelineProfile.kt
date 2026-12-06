package me.gegenbauer.catspy.log.datasource

import me.gegenbauer.catspy.file.IndexedLogStore
import me.gegenbauer.catspy.log.TestLogData
import me.gegenbauer.catspy.log.filter.ColumnFilterInfo
import me.gegenbauer.catspy.log.filter.ContentFilter
import me.gegenbauer.catspy.log.filter.DefaultLogFilter
import me.gegenbauer.catspy.log.filter.LevelFilter
import me.gegenbauer.catspy.log.filter.LogFilter
import me.gegenbauer.catspy.log.metadata.Column
import me.gegenbauer.catspy.log.metadata.toParseMetadata
import me.gegenbauer.catspy.log.serialize.LogMetadataSerializer
import me.gegenbauer.catspy.view.filter.FilterItem
import java.io.RandomAccessFile
import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import java.util.regex.Pattern
import kotlin.system.measureTimeMillis
import kotlin.test.Test

/**
 * Profile filter stages with a real metadata parser: IO/decode, splitting, parsing and matching
 *
 * Run: ./gradlew :ui:log:test --tests '*FilterPipelineProfile*'
 */
class FilterPipelineProfile {

    private val logFile = TestLogData.largeLog

    @Test
    fun profileFilterPipeline() {
        val metadataText = TestLogData.standardLogcatMetadataText
        if (!logFile.exists() || metadataText == null) {
            println("SKIP: test data or metadata not found")
            return
        }

        val metadata = LogMetadataSerializer().deserialize(metadataText)
        val parseMetadata = metadata.toParseMetadata()
        val parse: (String) -> List<String> = { metadata.parser.parse(it, parseMetadata) }

        val store = IndexedLogStore(logFile.absolutePath, skipBlankLines = true)
        val indexMs = store.buildIndex()
        val size = store.lineCount
        val mb = logFile.length() / 1024.0 / 1024.0
        println("\n===== Filter pipeline profile (${"%.0f".format(mb)} MB, $size lines, " +
            "parser=${metadata.parser.javaClass.simpleName}) =====")
        println("Index build: $indexMs ms")
        println("parseMetadata: columnCount=${parseMetadata.columnCount}, message=${parseMetadata.messageColumn}, level=${parseMetadata.levelColumn}")

        // Warm up so JIT compilation does not skew the first stage
        repeat(3) { store.readPage(it * 1000, 2000).forEach { line -> parse(line) } }

        val gc = ManagementFactory.getGarbageCollectorMXBeans()

        // Stage A: sequential read and decode, no line splitting
        val gcA = gc.sumOf { it.collectionCount }
        val stageA = measureTimeMillis {
            RandomAccessFile(logFile, "r").use { raf ->
                val buffer = ByteArray(1 shl 20)
                var total = 0L
                while (true) {
                    val read = raf.read(buffer)
                    if (read < 0) break
                    total += String(buffer, 0, read, StandardCharsets.UTF_8).length
                }
                check(total > 0)
            }
        }
        println("[A] read + UTF8 decode: $stageA ms (GC ${gc.sumOf { it.collectionCount } - gcA} collections)")

        // Stage B: full readPage, seek + decode + substring per line
        val gcB = gc.sumOf { it.collectionCount }
        var lineChars = 0L
        val stageB = measureTimeMillis {
            var i = 0
            while (i < size) {
                val lines = store.readPage(i, BATCH)
                if (lines.isEmpty()) break
                for (line in lines) lineChars += line.length
                i += lines.size
            }
        }
        println("[B] + line splitting: $stageB ms (GC ${gc.sumOf { it.collectionCount } - gcB} collections, " +
            "chars=$lineChars)")

        // Stage C: + real parser parse(line)
        val gcC = gc.sumOf { it.collectionCount }
        var partsTotal = 0L
        val stageC = measureTimeMillis {
            var i = 0
            while (i < size) {
                val lines = store.readPage(i, BATCH)
                if (lines.isEmpty()) break
                for (line in lines) partsTotal += parse(line).size
                i += lines.size
            }
        }
        println("[C] + real parse: $stageC ms (GC ${gc.sumOf { it.collectionCount } - gcC} collections, " +
            "parts=$partsTotal)")
        println("    => parse cost ~${stageC - stageB} ms, " +
            "${"%.2f".format((stageC - stageB) * 1000.0 / size)} us per line")

        // Stage D: + keyword filtering with regex on the message column
        val keyword = Pattern.compile("WifiService")
        val messageIndex = parseMetadata.messageColumn
        val gcD = gc.sumOf { it.collectionCount }
        var matchedD = 0
        val stageD = measureTimeMillis {
            var i = 0
            while (i < size) {
                val lines = store.readPage(i, BATCH)
                if (lines.isEmpty()) break
                for (line in lines) {
                    val item = LogItem(i, parse(line))
                    val part = item.getPart(messageIndex)
                    if (keyword.matcher(part).find()) matchedD++
                }
                i += lines.size
            }
        }
        println("[D] + message keyword match: $stageD ms (GC ${gc.sumOf { it.collectionCount } - gcD} collections, " +
            "matched=$matchedD)")

        // Stage E: level filtering on the third part
        val gcE = gc.sumOf { it.collectionCount }
        var matchedE = 0
        val stageE = measureTimeMillis {
            var i = 0
            while (i < size) {
                val lines = store.readPage(i, BATCH)
                if (lines.isEmpty()) break
                for (line in lines) {
                    if (LogItem(i, parse(line)).getPart(LEVEL_PART_INDEX) == "E") matchedE++
                }
                i += lines.size
            }
        }
        println("[E] + level filter: $stageE ms (GC ${gc.sumOf { it.collectionCount } - gcE} collections, " +
            "matched=$matchedE)")

        // Stage F: raw substring pre-check only, to estimate the savings from skipping parsing
        val literal = "WifiService"
        var matchedF = 0
        val stageF = measureTimeMillis {
            var i = 0
            while (i < size) {
                val lines = store.readPage(i, BATCH)
                if (lines.isEmpty()) break
                for (line in lines) {
                    if (line.contains(literal)) matchedF++
                }
                i += lines.size
            }
        }
        println("[F] raw pre-check, no parse: $stageF ms (matched=$matchedF)")

        // New pipeline: fast parse + raw pre-check + parallel shards
        val messageColumn = metadata.columns.first { it is Column.MessageColumn }
        val levelColumn = metadata.columns.first { it is Column.LevelColumn }
        val keywordItem = FilterItem(Pattern.compile("WifiService"), Pattern.compile(""), "")
        val keywordFilter = DefaultLogFilter(
            listOf(ColumnFilterInfo(messageColumn, keywordItem, ContentFilter(keywordItem))),
            metadata.columns
        )
        val levelValues = metadata.levels.associate { it.level.keyword to it.level.value }
        val levelOnlyFilter = DefaultLogFilter(
            listOf(
                ColumnFilterInfo(
                    levelColumn,
                    FilterItem.EMPTY_ITEM,
                    LevelFilter(4) { text -> levelValues[text] ?: Int.MAX_VALUE }
                )
            ),
            metadata.columns
        )
        val fastList = IndexedLogItemList(store, parse)
        println("[H] new keyword pipeline (pre-check + ${IndexedLogItemList.defaultParallelism()} threads): "
                + "${measureTimeMillis { println("    matched ${fastList.collectMatchingLines(keywordFilter).size} lines") }} ms")
        println("[I] new keyword pipeline (pre-check + single thread): "
                + "${measureTimeMillis { println("    matched ${fastList.collectMatchingLines(keywordFilter, parallelism = 1).size} lines") }} ms")
        println("[J] new level-only pipeline (parallel): "
                + "${measureTimeMillis { println("    matched ${fastList.collectMatchingLines(levelOnlyFilter).size} lines") }} ms")
        println("[K] new level-only pipeline (single thread): "
                + "${measureTimeMillis { println("    matched ${fastList.collectMatchingLines(levelOnlyFilter, parallelism = 1).size} lines") }} ms")

        // Single thread vs two shards, to check whether IO can be parallelised
        val half = size / 2
        val parallelMs = measureTimeMillis {
            val threads = listOf(0 to half, half to size).map { (from, to) ->
                Thread {
                    var i = from
                    while (i < to) {
                        val lines = store.readPage(i, BATCH)
                        if (lines.isEmpty()) break
                        for (line in lines) parse(line)
                        i += lines.size
                    }
                    if (i >= to) Unit
                }.apply { start() }
            }
            threads.forEach { it.join() }
        }
        println("[G] parse + split with 2 shards: $parallelMs ms (single-thread baseline ${stageC} ms)")

        store.close()
        println("===== Profile complete =====\n")
    }

    private companion object {
        private const val BATCH = 2000
        private const val LEVEL_PART_INDEX = 3
    }
}
