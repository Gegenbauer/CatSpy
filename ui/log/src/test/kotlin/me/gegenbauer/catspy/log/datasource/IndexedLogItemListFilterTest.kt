package me.gegenbauer.catspy.log.datasource

import me.gegenbauer.catspy.file.IndexedLogStore
import me.gegenbauer.catspy.log.filter.LogFilter
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Verify batch filtering and search preserve line-number alignment in index mode
 */
class IndexedLogItemListFilterTest {

    private val workDir = File(System.getProperty("java.io.tmpdir"), "catspy-lazy-filter-test").apply { mkdirs() }

    @Test
    fun `collect matching lines and mapped view keep numbers aligned`() {
        val file = File(workDir, "filter.log")
        file.writeText((0 until 1000).joinToString("\n") { i ->
            "$i ${if (i % 3 == 0) "W" else "I"} Tag: message $i"
        })

        val store = IndexedLogStore(file.absolutePath, skipBlankLines = true)
        store.buildIndex()
        val list = IndexedLogItemList(store) { it.split(" ") }

        val matched = list.collectMatchingLines(LogFilter { it.getPart(1) == "W" }, batchSize = 64)
        assertEquals(334, matched.size)
        assertEquals(0, matched.first())
        assertEquals(999, matched.last())

        val mapped = list.mapped(matched)
        assertEquals(matched.size, mapped.size)
        assertEquals(0, mapped[0].num)
        assertEquals("W", mapped[0].getPart(1))
        assertEquals(999, mapped[mapped.lastIndex].num)

        list.close()
        file.delete()
    }

    @Test
    fun `find match index scans forward and backward`() {
        val file = File(workDir, "search.log")
        file.writeText((0 until 500).joinToString("\n") { i ->
            "$i ${if (i == 100 || i == 300) "W" else "I"} Tag: msg $i"
        })

        val store = IndexedLogStore(file.absolutePath, skipBlankLines = true)
        store.buildIndex()
        val list = IndexedLogItemList(store) { it.split(" ") }

        val predicate = { item: LogItem -> item.getPart(1) == "W" }
        assertEquals(100, list.findMatchIndex(0, 500, true, predicate))
        assertEquals(300, list.findMatchIndex(101, 500, true, predicate))
        assertEquals(300, list.findMatchIndex(0, 400, false, predicate))
        assertEquals(100, list.findMatchIndex(0, 200, false, predicate))
        assertEquals(-1, list.findMatchIndex(301, 500, true, predicate))

        list.close()
        file.delete()
    }
}
