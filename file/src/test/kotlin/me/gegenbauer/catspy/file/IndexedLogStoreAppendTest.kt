package me.gegenbauer.catspy.file

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verify live appends: offsets stay stable when reads and writes interleave, and clearing keeps the file
 */
class IndexedLogStoreAppendTest {

    private val workDir = File(System.getProperty("java.io.tmpdir"), "catspy-append-test").apply { mkdirs() }

    private fun newFile(name: String): File = File(workDir, name).apply { delete() }

    @Test
    fun `interleaved read and append keep offsets aligned`() {
        val file = newFile("interleaved.log")
        IndexedLogStore(file.absolutePath, skipBlankLines = true).use { store ->
            store.openForAppend()
            store.append("line-0")
            store.append("line-1")
            assertEquals(listOf("line-0", "line-1"), store.readPage(0, 2))

            store.append("line-2")
            assertEquals(listOf("line-1", "line-2"), store.readPage(1, 2))
            assertEquals(listOf("line-0", "line-1", "line-2"), store.readPage(0, 3))
            assertEquals(3, store.lineCount)
        }
        file.delete()
    }

    @Test
    fun `blank lines are written but not indexed`() {
        val file = newFile("blank.log")
        IndexedLogStore(file.absolutePath, skipBlankLines = true).use { store ->
            store.openForAppend()
            store.append("a")
            assertEquals(null, store.append("   "))
            store.append("b")
            assertEquals(2, store.lineCount)
            assertEquals(listOf("a", "b"), store.readPage(0, 2))
        }
        file.delete()
    }

    @Test
    fun `reset drops index and keeps file content`() {
        val file = newFile("reset.log")
        IndexedLogStore(file.absolutePath, skipBlankLines = true).use { store ->
            store.openForAppend()
            store.append("old-0")
            store.append("old-1")
            store.reset()
            assertEquals(0, store.lineCount)

            store.append("new-0")
            assertEquals(1, store.lineCount)
            assertEquals(listOf("new-0"), store.readPage(0, 1))
        }
        assertTrue(file.readText().contains("old-0"), "file content should be preserved")
        file.delete()
    }
}
