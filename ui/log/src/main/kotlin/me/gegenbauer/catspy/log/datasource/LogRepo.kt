package me.gegenbauer.catspy.log.datasource

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import me.gegenbauer.catspy.concurrency.EmptyEvent
import me.gegenbauer.catspy.concurrency.Event
import me.gegenbauer.catspy.log.filter.LogFilter
import me.gegenbauer.catspy.view.state.ListState
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal interface LogRepo {

    val logObservables: LogProducerManager.LogObservables

    fun <T> readLogItems(readAction: (List<LogItem>) -> T): T

    fun <T> writeLogItems(writeAction: (MutableList<LogItem>) -> T): T

    /** Replace full data with an index-backed lazy list; non-indexed implementations ignore this. */
    fun submitLazyItems(items: LazyLogItemList) = Unit

    fun clear()

    fun submitLogItems(force: Boolean)

    fun submitLogItems()

    fun onLoadingStart()

    fun onLoadingEnd()

    fun getLogItemCount(): Int

    fun onReceiveLogItem(logItem: LogItem, logFilter: LogFilter)
}

abstract class BaseLogRepo : LogRepo {
    override val logObservables: LogProducerManager.LogObservables
        get() = _logObservables

    private var logItems: MutableList<LogItem> = mutableListOf()
    private var lazyItems: LazyLogItemList? = null

    abstract val name: String

    private val _logItemsFlow = MutableStateFlow(emptyList<LogItem>())
    private val _listState = MutableStateFlow(ListState.EMPTY)
    private val _logRepaintEventFlow = MutableSharedFlow<Event>(extraBufferCapacity = 1)
    private val _logObservables = LogProducerManager.LogObservables(_logItemsFlow, _listState, _logRepaintEventFlow)
    private val logItemsAccessLock = ReentrantReadWriteLock()

    override fun <T> readLogItems(readAction: (List<LogItem>) -> T): T {
        return logItemsAccessLock.read { readAction(lazyItems ?: logItems) }
    }

    override fun <T> writeLogItems(writeAction: (MutableList<LogItem>) -> T): T {
        return logItemsAccessLock.write {
            // Materialise before writes in lazy mode so reads and writes target the same data
            lazyItems?.let {
                logItems = it.toMutableList()
                lazyItems = null
            }
            writeAction(logItems)
        }
    }

    override fun submitLazyItems(items: LazyLogItemList) {
        logItemsAccessLock.write {
            lazyItems = items
            logItems = mutableListOf()
            _logItemsFlow.value = items
        }
    }

    override fun clear() {
        logItemsAccessLock.write {
            lazyItems?.close()
            lazyItems = null
            logItems = mutableListOf()
            _logItemsFlow.value = emptyList()
        }
    }

    override fun submitLogItems(force: Boolean) {
        readLogItems { items ->
            if (items is LazyLogItemList) {
                // A live view grows on its own, so notify the UI to check appended rows instead of comparing elements
                if (_logItemsFlow.value !== items) {
                    _logItemsFlow.value = items
                }
                if (items.isNotEmpty()) {
                    _logRepaintEventFlow.tryEmit(EmptyEvent)
                }
                return@readLogItems
            }
            if (logItemsChanged() || force) {
                _logItemsFlow.value = items.toList()
                if (items.isNotEmpty()) {
                    _logRepaintEventFlow.tryEmit(EmptyEvent)
                }
            }
        }
    }

    override fun submitLogItems() {
        submitLogItems(false)
    }

    override fun onLoadingStart() {
        _listState.value = ListState.LOADING
    }

    override fun onLoadingEnd() {
        _listState.value = ListState.NORMAL
    }

    override fun getLogItemCount(): Int {
        return readLogItems { it.size }
    }

    private fun logItemsChanged(): Boolean {
        return readLogItems { items ->
            val current = _logItemsFlow.value
            if (current === items) return@readLogItems false
            current.count() != items.count()
                    || (items !is LazyLogItemList && current.lastOrNull()?.num != items.lastOrNull()?.num)
        }
    }
}

class FilteredLogRepo : BaseLogRepo() {

    override val name: String = "FilteredLogRepo"

    override fun onReceiveLogItem(logItem: LogItem, logFilter: LogFilter) {
        if (logFilter.match(logItem)) {
            writeLogItems {
                it.add(logItem)
            }
        }
    }

}

class FullLogRepo : BaseLogRepo() {

    override val name: String = "FullLogRepo"

    override fun onReceiveLogItem(logItem: LogItem, logFilter: LogFilter) {
        writeLogItems { it.add(logItem) }
    }

}