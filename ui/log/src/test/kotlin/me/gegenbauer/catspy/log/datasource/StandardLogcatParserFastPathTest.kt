package me.gegenbauer.catspy.log.datasource

import me.gegenbauer.catspy.file.IndexedLogStore
import me.gegenbauer.catspy.java.ext.EMPTY_STRING
import me.gegenbauer.catspy.log.TestLogData
import me.gegenbauer.catspy.log.metadata.toParseMetadata
import me.gegenbauer.catspy.log.parse.LogParser
import me.gegenbauer.catspy.log.serialize.LogMetadataSerializer
import me.gegenbauer.catspy.log.serialize.SerializableLogParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Consistency check between the fast splitting path and the generic parsing pipeline.
 *
 * The fast path uses a character scan instead of regex split and Sequence pipelines,
 * and must produce identical parts or filter results silently break. Real lines and edge formats are compared.
 */
class StandardLogcatParserFastPathTest {

    private val logFile = TestLogData.largeLog

    @Test
    fun fastPathMatchesGenericPipeline() {
        val metadataText = TestLogData.standardLogcatMetadataText
        if (metadataText == null) {
            println("SKIP: metadata not found")
            return
        }
        val metadata = LogMetadataSerializer().deserialize(metadataText)
        val parser = metadata.parser
        assertTrue(parser is SerializableLogParser, "built-in metadata should use SerializableLogParser")
        val parseMetadata = metadata.toParseMetadata()
        val columnCount = metadata.columns.count { it.isParsed }
        val levelKeywords = metadata.levels.map { it.level.keyword }.toSet()

        var compared = 0
        var mismatched = 0
        var validLogs = 0

        fun verify(line: String) {
            compared++
            val expected = genericParse(parser, line, parseMetadata, columnCount, levelKeywords)
            val actual = parser.parse(line, parseMetadata)
            if (expected != actual) {
                mismatched++
                if (mismatched <= 5) {
                    println("MISMATCH\n  line=$line\n  expected=$expected\n  actual  =$actual")
                }
            }
            if (expected != defaultParse(line, parseMetadata, columnCount)) validLogs++
        }

        EDGE_CASES.forEach(::verify)

        if (logFile.exists()) {
            val store = IndexedLogStore(logFile.absolutePath, skipBlankLines = true)
            store.buildIndex()
            val total = store.lineCount
            val sampleSize = if (System.getenv("CATSPY_TEST_FULL") == "true") total else 300_000
            val stride = (total / sampleSize).coerceAtLeast(1)
            var index = 0
            while (index < total && compared < sampleSize) {
                verify(store.readLine(index))
                index += stride
            }
            store.close()
        }

        println("Fast-path consistency: compared $compared lines, $validLogs valid, $mismatched mismatched")
        assertEquals(0, mismatched, "fast splitting path differs from the generic pipeline")
        assertTrue(validLogs > compared / 2, "too few valid logs in the sample for a meaningful check")
    }

    private fun genericParse(
        parser: SerializableLogParser,
        line: String,
        parseMetadata: LogParser.ParseMetadata,
        columnCount: Int,
        levelKeywords: Set<String>,
    ): List<String> {
        val parts = parser.splitToPartsOp.process(sequenceOf(line), parseMetadata).toList()
        val isValidLog = parseMetadata.levelColumn > 0 &&
                parts.size > parseMetadata.levelColumn &&
                levelKeywords.contains(parts[parseMetadata.levelColumn])
        return if (isValidLog) parts else defaultParse(line, parseMetadata, columnCount)
    }

    private fun defaultParse(
        line: String,
        parseMetadata: LogParser.ParseMetadata,
        columnCount: Int,
    ): List<String> {
        val result = Array(columnCount) { EMPTY_STRING }
        if (parseMetadata.levelColumn in 1 until columnCount) {
            result[parseMetadata.levelColumn] = parseMetadata.defaultLevelTag
        }
        if (columnCount > 0) {
            result[columnCount - 1] = line
        }
        return result.toList()
    }

    private companion object {
        private val EDGE_CASES = listOf(
            "06-05 17:36:15.905  2083  4016 D CompatibilityChangeReporter: Compat change id reported: 161252188",
            "06-05 17:36:15.905  2083  4016 D Tag: message",
            "06-05 17:36:15.905  2083  4016 D Tag:",
            "06-05 17:36:15.905  2083  4016 D Tag",
            "06-05 17:36:15.905 2083 4016 D Tag:no-space-after-colon",
            "  06-05 17:36:15.905  2083  4016 E LeadingSpaces: msg",
            "06-05\t17:36:15.905\t2083\t4016\tW\tTabbed: msg",
            "06-05 17:36:15.905  2083  4016 I  :  empty tag",
            "06-05 17:36:15.905  2083  4016 V 中文标签: 中文消息 内容",
            "06-05 17:36:15.905  2083  4016 Q UnknownLevel: unknown level tag",
            "not a logcat line at all",
            "part1 part2",
            "",
            "   ",
            "a:b:c:d:e:f:g",
            "06-05 17:36:15.905 2083 4016 D Trailing: ends with spaces   ",
        )
    }
}
