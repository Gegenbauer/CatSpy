package me.gegenbauer.catspy.view.filter

import me.gegenbauer.catspy.cache.PatternProvider
import me.gegenbauer.catspy.cache.PatternProvider.Companion.toPatternKey
import me.gegenbauer.catspy.cache.isEmpty
import me.gegenbauer.catspy.context.ServiceManager
import me.gegenbauer.catspy.java.ext.EMPTY_STRING
import java.util.*
import java.util.regex.Pattern

data class FilterItem(
    val positiveFilter: Pattern,
    val negativeFilter: Pattern,
    val errorMessage: String,
) {

    override fun hashCode(): Int {
        return Objects.hash(positiveFilter, negativeFilter, errorMessage)
    }

    override fun equals(other: Any?): Boolean {
        if (other !is FilterItem) {
            return false
        }
        return this.positiveFilter.pattern() == other.positiveFilter.pattern() &&
                this.negativeFilter.pattern() == other.negativeFilter.pattern() &&
                this.positiveFilter.flags() == other.positiveFilter.flags() &&
                this.negativeFilter.flags() == other.negativeFilter.flags() &&
                this.errorMessage == other.errorMessage
    }

    override fun toString(): String {
        if (this.isEmpty()) {
            return STR_PATTERN_EMPTY
        }
        return "positive: ${positiveFilter.pattern()}, negative: ${negativeFilter.pattern()}, error: $errorMessage"
    }

    companion object {
        val EMPTY_ITEM = FilterItem(PatternProvider.EMPTY_PATTERN, PatternProvider.EMPTY_PATTERN, EMPTY_STRING)
        private const val STR_PATTERN_EMPTY = "Empty"

        fun FilterItem.isEmpty(): Boolean {
            return this == EMPTY_ITEM
        }

        fun FilterItem.rebuild(matchCase: Boolean): FilterItem {
            if (EMPTY_ITEM == this) return this
            return FilterItem(
                positiveFilter = ServiceManager.getContextService(PatternProvider::class.java)
                    [this.positiveFilter.pattern().toPatternKey(matchCase)] ?: PatternProvider.EMPTY_PATTERN,
                negativeFilter = ServiceManager.getContextService(PatternProvider::class.java)
                    [this.negativeFilter.pattern().toPatternKey(matchCase)] ?: PatternProvider.EMPTY_PATTERN,
                errorMessage = this.errorMessage
            )
        }

        fun Pattern.str(): String {
            if (this == PatternProvider.EMPTY_PATTERN) return STR_PATTERN_EMPTY
            return this.pattern()
        }

        fun FilterItem.isError(): Boolean {
            return this.errorMessage.isNotEmpty()
        }

        fun FilterItem.isNotEmpty(): Boolean {
            return this != EMPTY_ITEM
        }

        fun FilterItem.getMatchedList(text: String): List<Pair<Int, Int>> {
            if (positiveFilter.pattern().isEmpty()) {
                return emptyList()
            }
            val positiveMatcher = this.positiveFilter.matcher(text)
            val matchedList = mutableListOf<Pair<Int, Int>>()
            while (positiveMatcher.find()) {
                matchedList.add(Pair(positiveMatcher.start(), positiveMatcher.end() - 1))
            }
            return matchedList
        }
    }
}

private const val PATTERN_SPLITTER = "|"
private const val NEGATIVE_PATTERN_PREFIX = '-'

private val filterCache by lazy {
    ServiceManager.getContextService(FilterCache::class.java)
}

fun String.getOrCreateFilterItem(matchCase: Boolean = false): FilterItem {
    if (this.isEmpty()) {
        return FilterItem.EMPTY_ITEM
    }
    return filterCache[toFilterKey(matchCase)] ?: FilterItem.EMPTY_ITEM
}

private val patternProvider by lazy {
    ServiceManager.getContextService(PatternProvider::class.java)
}

internal fun String.toFilterItem(matchCase: Boolean = false): FilterItem {
    if (this.isEmpty()) {
        return FilterItem.EMPTY_ITEM
    }
    val patterns = parsePattern(this)
    var errorMessage = EMPTY_STRING
    val positiveFilter = runCatching {
        patternProvider[patterns.first.toPatternKey(matchCase)] ?: PatternProvider.EMPTY_PATTERN
    }.onFailure {
        errorMessage = it.message ?: EMPTY_STRING
    }.getOrDefault(PatternProvider.EMPTY_PATTERN)
    val negativeFilter = runCatching {
        patternProvider[patterns.second.toPatternKey(matchCase)] ?: PatternProvider.EMPTY_PATTERN
    }.onFailure {
        errorMessage += ", ${it.message ?: EMPTY_STRING}"
    }.getOrDefault(PatternProvider.EMPTY_PATTERN)
    return FilterItem(positiveFilter, negativeFilter, errorMessage)
}

internal fun parsePattern(pattern: String): Pair<String, String> {
    val positivePattern = StringBuilder()
    val negativePattern = StringBuilder()
    val splitStrings = pattern.split(PATTERN_SPLITTER)
    for (item in splitStrings) {
        val trimmedItem = item.trim()
        if (trimmedItem.isEmpty()) {
            continue
        }
        if (trimmedItem[0] != NEGATIVE_PATTERN_PREFIX) {
            positivePattern.appendPattern(trimmedItem)
        } else {
            negativePattern.appendPattern(trimmedItem.substring(1))
        }
    }

    return Pair(positivePattern.toString(), negativePattern.toString())
}

private fun StringBuilder.appendPattern(pattern: String) {
    if (pattern.isNotEmpty()) {
        if (this.isNotEmpty()) {
            this.append(PATTERN_SPLITTER)
        }
        this.append(pattern)
    }
}

fun FilterItem.matches(text: String): Boolean {
    return this.positiveFilter.matcher(text).find() && if (negativeFilter.isEmpty.not()) {
        this.negativeFilter.matcher(text).find().not()
    } else {
        true
    }
}

/** Regex metacharacters that prevent literal pre-checking; `|` becomes OR branches. */
private const val REGEX_META_CHARS = "\\^$.?*+()[]{}"

/**
 * Check from raw text whether this item may pass; false means parsing can be skipped.
 *
 * Parsed columns come from splitting the raw line, so regex-matched text is present in that line.
 * Positive regexes are reduced to literal branches; a full token match in one branch means a possible hit.
 * Return true when undecidable so the caller parses fully and never misses a match.
 */
fun FilterItem.mayMatchLine(line: String): Boolean {
    val alternatives = positiveFilter.literalAlternatives() ?: return true
    if (alternatives.isEmpty()) return true
    val ignoreCase = positiveFilter.flags() and Pattern.CASE_INSENSITIVE != 0
    return alternatives.any { tokens -> tokens.all { line.contains(it, ignoreCase) } }
}

private fun Pattern.literalAlternatives(): List<List<String>>? {
    val source = pattern()
    if (source.isEmpty()) return null
    if (source.any { it in REGEX_META_CHARS }) return null
    return source.split('|').map { alternative ->
        alternative.trim().split(' ').filter { it.isNotEmpty() }
    }
}
