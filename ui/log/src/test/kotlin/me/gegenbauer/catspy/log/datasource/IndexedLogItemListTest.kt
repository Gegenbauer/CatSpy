package me.gegenbauer.catspy.log.datasource

import me.gegenbauer.catspy.file.IndexedLogStore
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IndexedLogItemListTest {

    private val workDir = File(System.getProperty("java.io.tmpdir"), "catspy-lazy-list-test").apply { mkdirs() }

    @Test
    fun `lazy list matches full list including blank line skip`() {
        val file = File(workDir, "sample.log")
        val rawLines = (0 until 1000).flatMap { i ->
            listOf("$i I Tag: message $i", "", "$i V Tag: verbose $i")
        }
        file.writeText(rawLines.joinToString("\n"))

        val expected = rawLines.filter { it.isNotBlank() }
            .mapIndexed { index, line -> LogItem(index, line.split(" ")) }

        val store = IndexedLogStore(file.absolutePath, skipBlankLines = true)
        store.buildIndex()
        val lazyList = IndexedLogItemList(store) { it.split(" ") }

        assertEquals(expected.size, lazyList.size, "size should skip blank lines")
        expected.forEachIndexed { index, item ->
            assertEquals(item.num, lazyList[index].num, "num at $index")
            assertEquals(item.toString(), lazyList[index].toString(), "content at $index")
        }
        assertTrue(lazyList is LazyLogItemList)

        lazyList.close()
        file.delete()
    }
}
