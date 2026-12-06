package me.gegenbauer.catspy.log.datasource

import me.gegenbauer.catspy.file.IndexedLogStore
import me.gegenbauer.catspy.log.filter.LogFilter
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Verify the indexed view of a live log: growth, line alignment and incremental filter results
 */
class LiveIndexedLogTest {

    private val workDir = File(System.getProperty("java.io.tmpdir"), "catspy-live-test").apply { mkdirs() }

    private fun openStore(name: String): IndexedLogStore {
        val file = File(workDir, name).apply { delete() }
        return IndexedLogStore(file.absolutePath, skipBlankLines = true).apply { openForAppend() }
    }

    @Test
    fun `live view grows with appended lines`() {
        val store = openStore("grow.log")
        val list = IndexedLogItemList(store, { it.split(" ") }, null, false, false, isLive = true)

        assertEquals(0, list.size)
        store.append("0 W Tag: a")
        assertEquals(1, list.size)
        assertEquals(0, list[0].num)

        store.append("1 I Tag: b")
        assertEquals(2, list.size)
        assertEquals(1, list[1].num)
        assertEquals("b", list[1].getPart(3))
        list.close()
        store.close()
    }

    @Test
    fun `filter result extends as new lines arrive`() {
        val store = openStore("extend.log")
        val list = IndexedLogItemList(store, { it.split(" ") }, null, false, false, isLive = true)
        val filter = LogFilter { item -> item.getPart(1) == "W" }

        store.append("0 W Tag: a")
        store.append("1 I Tag: b")
        val lines = LogLineNumbers(list.collectMatchingLines(filter, from = 0, to = 2))
        val mapped = list.mapped(lines)
        assertEquals(1, mapped.size)
        assertEquals(0, mapped[0].num)

        store.append("2 W Tag: c")
        list.collectMatchingLines(filter, from = 2, to = 3).forEach { lines.append(it) }
        assertEquals(2, mapped.size)
        assertEquals(0, mapped[0].num)
        assertEquals(2, mapped[1].num)
        assertEquals("W", mapped[1].getPart(1))

        mapped.close()
        store.close()
    }

    @Test
    fun `incremental scan does not reread earlier lines`() {
        val store = openStore("incremental.log")
        val list = IndexedLogItemList(store, { it.split(" ") }, null, false, false, isLive = true)
        repeat(10) { index -> store.append("$index I Tag: line$index") }

        val filter = LogFilter { item -> item.getPart(1) == "W" }
        assertEquals(0, list.collectMatchingLines(filter, from = 0, to = 10).size)
        store.append("10 W Tag: hit")
        assertEquals(intArrayOf(10).toList(), list.collectMatchingLines(filter, from = 10, to = 11).toList())
        list.close()
        store.close()
    }

    @Test
    fun `concurrent append and read keep line numbers aligned`() {
        val store = openStore("concurrent.log")
        val list = IndexedLogItemList(store, { it.split(" ") }, null, false, false, isLive = true)
        val failures = java.util.concurrent.atomic.AtomicReference<Throwable>()

        val writer = Thread {
            repeat(2000) { index -> store.append("$index I Tag: message$index") }
        }
        val reader = Thread {
            try {
                var checked = 0
                while (checked < 2000) {
                    val size = list.size
                    if (size == 0) continue
                    val item = list[size - 1]
                    assertEquals(item.getPart(0).toInt(), item.num, "line number should match content")
                    checked++
                }
            } catch (error: Throwable) {
                failures.compareAndSet(null, error)
            }
        }
        writer.start()
        reader.start()
        writer.join()
        reader.join()
        failures.get()?.let { throw it }
        assertEquals(2000, list.size)
        list.close()
        store.close()
    }
}
