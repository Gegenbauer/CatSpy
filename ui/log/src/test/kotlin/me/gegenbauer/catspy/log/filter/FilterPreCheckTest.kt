package me.gegenbauer.catspy.log.filter

import me.gegenbauer.catspy.file.IndexedLogStore
import me.gegenbauer.catspy.log.TestLogData
import me.gegenbauer.catspy.log.datasource.LogItem
import me.gegenbauer.catspy.log.metadata.Column
import me.gegenbauer.catspy.log.metadata.toParseMetadata
import me.gegenbauer.catspy.log.serialize.LogMetadataSerializer
import me.gegenbauer.catspy.view.filter.FilterItem
import me.gegenbauer.catspy.view.filter.mayMatchLine
import java.util.regex.Pattern
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pre-checks may only reject lines that definitely cannot match, never block a matching line,
 * or filtered results silently lose rows.
 */
class FilterPreCheckTest {

    private val logFile = TestLogData.largeLog

    @Test
    fun preCheckNeverRejectsMatchedLine() {
        val metadataText = TestLogData.standardLogcatMetadataText
        if (metadataText == null) {
            println("SKIP: metadata not found")
            return
        }
        val metadata = LogMetadataSerializer().deserialize(metadataText)
        val parseMetadata = metadata.toParseMetadata()
        val parse: (String) -> List<String> = { metadata.parser.parse(it, parseMetadata) }
        val messageColumn = metadata.columns.first { it is Column.MessageColumn }

        val keywords = listOf(
            "WifiService",
            "Exception",
            "D",
            "a.*b",
            "foo|bar",
            "Wifi",
            "中文消息",
            "CompatibilityChangeReporter",
        )

        val lines = ArrayList<String>(EDGE_CASES)
        if (logFile.exists()) {
            val store = IndexedLogStore(logFile.absolutePath, skipBlankLines = true)
            store.buildIndex()
            val stride = (store.lineCount / 20_000).coerceAtLeast(1)
            var index = 0
            while (index < store.lineCount) {
                lines.add(store.readLine(index))
                index += stride
            }
            store.close()
        }

        var checked = 0
        for (keyword in keywords) {
            val item = FilterItem(Pattern.compile(keyword), Pattern.compile(""), "")
            val filter = DefaultLogFilter(
                listOf(ColumnFilterInfo(messageColumn, item, ContentFilter(item))),
                metadata.columns
            )
            var rejected = 0
            for (line in lines) {
                checked++
                val matched = filter.match(LogItem(0, parse(line)))
                if (matched) {
                    assertTrue(filter.mayMatch(line), "pre-check rejected a match: keyword=$keyword, line=$line")
                } else if (!filter.mayMatch(line)) {
                    rejected++
                }
            }
            println("keyword=$keyword skipped parsing ${rejected}/${lines.size} lines")
        }

        // Case-insensitive pre-checks must not reject matching lines either
        val ignoreCaseItem = FilterItem(
            Pattern.compile("wifiservice", Pattern.CASE_INSENSITIVE),
            Pattern.compile(""),
            ""
        )
        val ignoreCaseFilter = DefaultLogFilter(
            listOf(ColumnFilterInfo(messageColumn, ignoreCaseItem, ContentFilter(ignoreCaseItem))),
            metadata.columns
        )
        for (line in lines) {
            if (ignoreCaseFilter.match(LogItem(0, parse(line)))) {
                assertTrue(ignoreCaseFilter.mayMatch(line), "case-insensitive pre-check rejected a match: $line")
            }
        }

        assertTrue(checked > 0, "no checks were executed")
        println("pre-check conservatism: $checked comparisons passed")
    }

    @Test
    fun mayMatchIsAlwaysTrueWhenCannotJudge() {
        val cannotJudge = listOf("\\d+", "(foo|bar)", "a?b", "[abc]")
        for (pattern in cannotJudge) {
            val item = FilterItem(Pattern.compile(pattern), Pattern.compile(""), "")
            assertTrue(item.mayMatchLine("nothing related"), "should return true when undecidable: $pattern")
        }
        val emptyItem = FilterItem(Pattern.compile(""), Pattern.compile(""), "")
        assertTrue(emptyItem.mayMatchLine("anything"))
    }

    private companion object {
        private val EDGE_CASES = listOf(
            "06-05 17:36:15.905  2083  4016 D CompatibilityChangeReporter: Compat change id reported: 161252188",
            "06-05 17:36:15.905  2083  4016 I WifiService: start scan",
            "06-05 17:36:15.905  2083  4016 E WifiService: java.lang.Exception occurred",
            "06-05 17:36:15.905  2083  4016 W 中文标签: 中文消息 内容",
            "  06-05 17:36:15.905  2083  4016 E LeadingSpaces: msg",
            "not a logcat line with WifiService inside",
        )
    }
}
