package me.gegenbauer.catspy.log.datasource

import me.gegenbauer.catspy.file.IndexedLogStore
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verify read, submit and filter materialisation flows after wiring a lazy list into FullLogRepo
 */
class LazyLogRepoIntegrationTest {

    private val workDir = File(System.getProperty("java.io.tmpdir"), "catspy-lazy-repo-test").apply { mkdirs() }

    @Test
    fun `full repo reads lazy list without materializing and filter triggers safe materialization`() {
        val file = File(workDir, "sample.log")
        val lineCount = 5000
        file.writeText((0 until lineCount).joinToString("\n") { idx -> "$idx I Tag: message $idx" })

        val store = IndexedLogStore(file.absolutePath, skipBlankLines = true)
        store.buildIndex()
        val lazyList = IndexedLogItemList(store) { it.split(" ") }
        val repo = FullLogRepo()

        // 1. readLogItems should return the same lazy instance after submission, not materialised
        repo.submitLazyItems(lazyList)
        var observed: List<LogItem>? = null
        repo.readLogItems { observed = it }
        assertTrue(observed is LazyLogItemList, "readLogItems should keep lazy list")
        assertEquals(lineCount, repo.getLogItemCount())

        // 2. Random access returns the right items
        repo.readLogItems {
            assertEquals("4999", it[4999].getPart(0))
            assertEquals("I", it[2500].getPart(1))
        }

        // 3. A filter-triggered write materialises safely with correct results
        repo.writeLogItems { items ->
            items.clear()
            items.addAll(lazyList.filter { it.getPart(1) == "I" })
        }
        repo.readLogItems {
            assertTrue(it !is LazyLogItemList, "after write should be materialized")
            assertEquals(lineCount, it.size)
        }

        repo.clear()
        assertEquals(0, repo.getLogItemCount())
        file.delete()
    }
}
