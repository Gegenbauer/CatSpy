package me.gegenbauer.catspy.file

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Verify paged reads match the index, covering blank lines and CRLF inputs that shift line numbers
 */
class IndexedLogStorePageTest {

    private val createdFiles = mutableListOf<File>()

    @AfterTest
    fun cleanUp() {
        createdFiles.forEach { it.delete() }
        createdFiles.clear()
    }

    private fun store(content: String, skipBlankLines: Boolean = true): IndexedLogStore {
        val file = File.createTempFile("indexed-log-store", ".log").apply {
            writeText(content)
            deleteOnExit()
        }
        createdFiles.add(file)
        return IndexedLogStore(file.absolutePath, skipBlankLines = skipBlankLines).apply { buildIndex() }
    }

    @Test
    fun readPageSkipsBlankLinesWithoutShiftingContent() {
        store("a\n\nb\nc\n").use { store ->
            assertEquals(3, store.lineCount, "blank lines should not be counted")
            assertEquals(listOf("a", "b", "c"), store.readPage(0, 3))
            assertEquals(listOf("b", "c"), store.readPage(1, 2))
            assertEquals("c", store.readLine(2))
        }
    }

    @Test
    fun readPageKeepsContentWhenBlankLinesAreIndexed() {
        store("a\n\nb\n", skipBlankLines = false).use { store ->
            assertEquals(3, store.lineCount)
            assertEquals(listOf("a", "", "b"), store.readPage(0, 3))
        }
    }

    @Test
    fun readPageDropsWhitespaceOnlyLinesWhenSkippingBlanks() {
        store("a\n   \n\t\nb\n").use { store ->
            assertEquals(2, store.lineCount, "whitespace-only lines should match FileLogProducer.isBlank")
            assertEquals(listOf("a", "b"), store.readPage(0, 2))
        }
    }

    @Test
    fun readPageHandlesCrlfAndMissingTrailingNewline() {
        store("a\r\n\r\nb\r\nc").use { store ->
            assertEquals(3, store.lineCount)
            assertEquals(listOf("a", "b", "c"), store.readPage(0, 3))
        }
    }

    @Test
    fun readPageClampsRangeToAvailableLines() {
        store("a\nb\n").use { store ->
            assertEquals(listOf("b"), store.readPage(1, 10))
            assertEquals(emptyList(), store.readPage(2, 5))
            assertEquals(emptyList(), store.readPage(-1, 2))
        }
    }

    @Test
    fun readPageStaysConsistentAfterAppend() {
        val file = File.createTempFile("indexed-log-store-append", ".log").apply {
            deleteOnExit()
        }
        createdFiles.add(file)
        IndexedLogStore(file.absolutePath, skipBlankLines = true).use { store ->
            store.openForAppend()
            store.append("a")
            store.append("")
            store.append("b")
            assertEquals(2, store.lineCount, "appended blank lines should not be counted")
            assertEquals(listOf("a", "b"), store.readPage(0, 2))
        }
    }
}
