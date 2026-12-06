package me.gegenbauer.catspy.file

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Random-access log store backed by a line-offset index.
 *
 * Differences from [RandomFileAccessor]:
 * - RandomFileAccessor uses the default [FileAccessor.getLines], calling getLine per line:
 *   reading N lines costs N seeks and N reads. This class overrides [getLines] to
 *   merge consecutive lines into one seek and one contiguous read; [append] records offsets.
 *
 * The index uses primitive arrays (LongArray + IntArray) to avoid boxing: ~12 MB per 1M lines,
 * independent of log size. [parseFile] returns a one-shot snapshot; do not retain it,
 * and use [getLines] or [readPage] for random access.
 */
class IndexedLogStore(
    override val path: String,
    private val charset: Charset = StandardCharsets.UTF_8,
    private val skipBlankLines: Boolean = false,
) : FileAccessor, Closeable {

    private val lock = ReentrantReadWriteLock()

    private var offsets = LongArray(INITIAL_CAPACITY)
    private var lengths = IntArray(INITIAL_CAPACITY)
    private var size = 0

    private var raf: RandomAccessFile? = null
    private var appendRaf: RandomAccessFile? = null
    private var appendOffset = 0L

    @Volatile
    private var canceled = false

    override val linesCount: Int
        get() = lock.read { size }

    val lineCount: Int
        get() = linesCount

    val indexMemoryBytes: Long
        get() = lock.read { offsets.size * LONG_BYTES + lengths.size * INT_BYTES }

    /** Build an index from a file by scanning newlines only; returns elapsed milliseconds. */
    fun buildIndex(): Long = lock.write {
        canceled = false
        resetIndex()
        val file = File(path)
        if (!file.exists()) return@write 0L

        val start = System.nanoTime()
        file.inputStream().use { stream ->
            val buffer = ByteArray(BUFFER_SIZE)
            var offset = 0L
            var lineStart = 0L
            var lineHasContent = false
            var bytesRead: Int
            while (stream.read(buffer).also { bytesRead = it } != -1) {
                if (canceled) return@write CANCELED
                for (i in 0 until bytesRead) {
                    val byte = buffer[i]
                    if (byte == NEWLINE) {
                        val length = (offset - lineStart).toInt()
                        if (!skipBlankLines || lineHasContent) {
                            addIndex(lineStart, length)
                        }
                        lineStart = offset + 1
                        lineHasContent = false
                    } else if (byte > SPACE) {
                        lineHasContent = true
                    }
                    offset++
                }
            }
            if (lineStart < offset) {
                val length = (offset - lineStart).toInt()
                if (!skipBlankLines || lineHasContent) {
                    addIndex(lineStart, length)
                }
            }
        }
        trimToSize()
        raf?.close()
        raf = RandomAccessFile(file, "r")
        (System.nanoTime() - start) / MILLIS_PER_NANO
    }

    override fun parseFile(): List<FileAccessor.Line> {
        buildIndex()
        return lock.read { List(size) { i -> FileAccessor.Line(offsets[i], lengths[i]) } }
    }

    /**
     * Read a page of consecutive lines with one seek and a contiguous read.
     * The shared handle is held exclusively to avoid concurrent seek races.
     */
    fun readPage(startLine: Int, count: Int): List<String> = lock.write {
        val source = raf ?: appendRaf ?: return@write emptyList()
        readPageLocked(source, startLine, count)
    }

    override fun getLines(start: Int, count: Int): List<String> = readPage(start, count)

    /**
     * Open an independent read-only handle. Give one to each parallel scan thread to avoid
     * sharing the seek position of [RandomAccessFile]. [IndexedLogStore] still owns the index.
     */
    fun openReader(): LineReader = lock.read {
        LineReader(RandomAccessFile(File(path), "r"))
    }

    internal fun readPageWith(source: RandomAccessFile, startLine: Int, count: Int): List<String> = lock.read {
        readPageLocked(source, startLine, count)
    }

    private fun readPageLocked(source: RandomAccessFile, startLine: Int, count: Int): List<String> {
        if (startLine < 0 || startLine >= size || count <= 0) return emptyList()
        val endLine = minOf(startLine + count, size)
        val begin = offsets[startLine]
        val end = offsets[endLine - 1] + lengths[endLine - 1]

        val bytes = ByteArray((end - begin).toInt())
        source.seek(begin)
        source.readFully(bytes)

        // Decode the page once; drop blank lines skipped by the index so later lines keep their positions
        val text = String(bytes, charset)
        val expected = endLine - startLine
        val result = ArrayList<String>(expected)
        var cursor = 0
        while (result.size < expected) {
            val newline = text.indexOf('\n', cursor)
            val lineEnd = if (newline < 0) text.length else newline
            val contentEnd = if (lineEnd > cursor && text[lineEnd - 1] == '\r') lineEnd - 1 else lineEnd
            if (!skipBlankLines || hasContent(text, cursor, contentEnd)) {
                result.add(text.substring(cursor, contentEnd))
            }
            if (newline < 0) break
            cursor = newline + 1
        }
        return result
    }

    /** Check for non-whitespace characters using the same condition as [buildIndex]. */
    private fun hasContent(text: String, from: Int, to: Int): Boolean {
        for (index in from until to) {
            if (text[index] > SPACE_CHAR) return true
        }
        return false
    }

    override fun getLine(line: Int): String = readLine(line)

    /** Read a single line. */
    fun readLine(line: Int): String = readPage(line, 1).firstOrNull().orEmpty()

    /** Enable append mode for live logs, recording the offset for each written line. */
    fun openForAppend(append: Boolean = true) {
        lock.write {
            appendRaf?.close()
            appendRaf = null
            val file = File(path).apply {
                parentFile?.mkdirs()
                if (!exists()) createNewFile()
            }
            val target = RandomAccessFile(file, if (append) "rw" else "r")
            appendRaf = target
            if (append) {
                appendOffset = file.length()
                target.seek(appendOffset)
                size = 0
            }
        }
    }

    /** Append a line and index it, returning its line number or null if the line was skipped. */
    fun append(line: String): Int? = lock.write {
        val target = appendRaf ?: error("openForAppend() must be called first")
        val bytes = (line + "\n").toByteArray(charset)
        // Reposition the shared handle before writing because readPage moves its pointer
        target.seek(appendOffset)
        target.write(bytes)
        appendOffset += bytes.size
        if (skipBlankLines && line.isBlank()) return@write null
        val lineNo = size
        addIndex(appendOffset - bytes.size, bytes.size - 1)
        lineNo
    }

    /** Drop the index but keep file content and write pointer for subsequent appends. */
    fun reset() = lock.write {
        size = 0
    }

    fun flush() {
        lock.read { appendRaf?.fd?.sync() }
    }

    override fun close() = lock.write {
        raf?.close()
        appendRaf?.close()
        raf = null
        appendRaf = null
    }

    override fun dispose() = close()

    override fun cancel() {
        canceled = true
    }

    private fun addIndex(offset: Long, length: Int) {
        if (size >= offsets.size) grow()
        offsets[size] = offset
        lengths[size] = length
        size++
    }

    private fun grow() {
        val newCapacity = offsets.size * 2
        offsets = offsets.copyOf(newCapacity)
        lengths = lengths.copyOf(newCapacity)
    }

    private fun trimToSize() {
        if (offsets.size <= size) return
        val capacity = size.coerceAtLeast(INITIAL_CAPACITY)
        offsets = offsets.copyOf(capacity)
        lengths = lengths.copyOf(capacity)
    }

    private fun resetIndex() {
        size = 0
        appendOffset = 0L
    }

    /** Independent line reader handle, see [openReader]. */
    inner class LineReader internal constructor(
        private val source: RandomAccessFile,
    ) : Closeable {

        /** Read a page of lines with the same semantics as [IndexedLogStore.readPage]. */
        fun readPage(startLine: Int, count: Int): List<String> = readPageWith(source, startLine, count)

        override fun close() {
            source.close()
        }
    }

    companion object {
        private const val INITIAL_CAPACITY = 1024
        private const val BUFFER_SIZE = 64 * 1024
        private const val NEWLINE: Byte = '\n'.code.toByte()
        private const val SPACE: Byte = ' '.code.toByte()
        private const val SPACE_CHAR: Char = ' '
        private const val LONG_BYTES = 8L
        private const val INT_BYTES = 4L
        private const val MILLIS_PER_NANO = 1_000_000L
        private const val CANCELED = -1L
    }
}
