package me.manga.kira.sources.engine

/**
 * Static, KMP-portable ReDoS and dialect safety analyzer for untrusted external source regexes.
 *
 * Mirrors `kira-source-engine`'s `RegexSafety` with zero regex literals inside the analyzer itself,
 * rejecting catastrophic backtracking (nested quantifiers, ambiguous quantified alternations,
 * excessive repetition bounds > 100) and non-portable constructs (lookarounds, atomic groups,
 * backreferences, possessive quantifiers, `\p{...}`, `\Q...\E`, `\A`, `\Z`, `\z`, `\G`, `\X`).
 */
@Suppress("TooManyFunctions")
internal object ExternalRegexSafety {
    private const val MAX_GROUP_DEPTH = 16
    private const val MAX_QUANTIFIER_BOUND = 100
    private const val GROUP_MODIFIER_STEP = 3
    private const val SHORTHAND_CLASSES = "dDwWsSbB"
    private const val NON_PORTABLE_ESCAPES = "QEGAZzX"

    @Suppress("TooGenericExceptionCaught")
    fun isSafePortableRegex(
        pattern: String,
        maxLength: Int = ExternalSourceConfigValidator.MAX_REGEX_LENGTH,
    ): Boolean {
        if (pattern.length > maxLength) return false
        val compiles =
            try {
                Regex(pattern)
                true
            } catch (_: Exception) {
                false
            }
        return compiles && checkPortableRegex(pattern) == null
    }

    @Suppress(
        "CyclomaticComplexMethod",
        "LongMethod",
        "LoopWithTooManyJumpStatements",
        "NestedBlockDepth",
        "ReturnCount",
    )
    fun checkPortableRegex(pattern: String): String? {
        if (pattern.isEmpty()) return null
        val len = pattern.length
        val groupStack = mutableListOf(GroupFrame(branchStartIndex = 0))
        var inCharClass = false
        var lastAtom = AtomKind.NONE
        var lastClosedGroup: GroupFrame? = null
        var i = 0

        while (i < len) {
            val c = pattern[i]
            if (inCharClass) {
                val classStep = stepCharClass(pattern, i, len)
                if (classStep.error != null) return classStep.error
                if (classStep.closed) {
                    inCharClass = false
                    lastAtom = AtomKind.SIMPLE
                    lastClosedGroup = null
                }
                i = classStep.nextIndex
                continue
            }

            when (c) {
                '\\' -> {
                    val escError = validateEscape(pattern, i, len)
                    if (escError != null) return escError
                    lastAtom = AtomKind.SIMPLE
                    lastClosedGroup = null
                    i += 2
                }
                '[' -> {
                    inCharClass = true
                    i++
                    if (i < len && pattern[i] == '^') i++
                    if (i < len && pattern[i] == ']') i++
                }
                '(' -> {
                    val openStep = stepOpenGroup(pattern, i, len, groupStack)
                    if (openStep.error != null) return openStep.error
                    i = openStep.nextIndex
                    lastAtom = AtomKind.NONE
                    lastClosedGroup = null
                }
                ')' -> {
                    if (groupStack.size <= 1) return "unmatched closing parenthesis"
                    val closed = groupStack.removeAt(groupStack.lastIndex)
                    closed.branches.add(pattern.substring(closed.branchStartIndex, i))
                    if (closed.hasQuantifier) {
                        groupStack.last().hasQuantifier = true
                    }
                    lastAtom = AtomKind.GROUP_CLOSED
                    lastClosedGroup = closed
                    i++
                }
                '|' -> {
                    val top = groupStack.last()
                    top.branches.add(pattern.substring(top.branchStartIndex, i))
                    top.hasAlternation = true
                    top.branchStartIndex = i + 1
                    lastAtom = AtomKind.NONE
                    lastClosedGroup = null
                    i++
                }
                '*', '+', '?', '{' -> {
                    val parsed = parseQuantifier(pattern, i)
                    if (parsed == null) {
                        lastAtom = AtomKind.SIMPLE
                        lastClosedGroup = null
                        i++
                        continue
                    }
                    val quantError =
                        applyQuantifier(
                            pattern = pattern,
                            parsed = parsed,
                            len = len,
                            lastAtom = lastAtom,
                            lastClosedGroup = lastClosedGroup,
                            groupStack = groupStack,
                        )
                    if (quantError.error != null) return quantError.error
                    lastAtom = AtomKind.QUANTIFIED
                    lastClosedGroup = null
                    i = quantError.nextIndex
                }
                else -> {
                    lastAtom = AtomKind.SIMPLE
                    lastClosedGroup = null
                    i++
                }
            }
        }

        return if (inCharClass || groupStack.size != 1) {
            "unterminated group or character class"
        } else {
            null
        }
    }

    @Suppress("ReturnCount")
    private fun stepCharClass(
        pattern: String,
        i: Int,
        len: Int,
    ): CharClassStep {
        val c = pattern[i]
        if (c == '\\') {
            if (i + 1 >= len) return CharClassStep(i + 1, closed = false, error = "unterminated escape")
            val next = pattern[i + 1]
            if (next == 'p' || next == 'P') {
                return CharClassStep(i + 2, closed = false, error = "non-portable unicode property class")
            }
            if (next == 'Q' || next == 'E') {
                return CharClassStep(i + 2, closed = false, error = "non-portable quote escape")
            }
            return CharClassStep(i + 2, closed = false)
        }
        return CharClassStep(i + 1, closed = c == ']')
    }

    @Suppress("ReturnCount")
    private fun validateEscape(
        pattern: String,
        i: Int,
        len: Int,
    ): String? {
        if (i + 1 >= len) return "unterminated escape"
        val next = pattern[i + 1]
        return when {
            next in '1'..'9' || next == 'k' || next == 'g' -> "backreferences are not allowed"
            next == 'p' || next == 'P' -> "non-portable unicode property class"
            next in NON_PORTABLE_ESCAPES -> "non-portable escape sequence"
            else -> null
        }
    }

    @Suppress("ReturnCount")
    private fun stepOpenGroup(
        pattern: String,
        i: Int,
        len: Int,
        groupStack: MutableList<GroupFrame>,
    ): StepResult {
        if (groupStack.size >= MAX_GROUP_DEPTH) {
            return StepResult(i + 1, error = "excessive group nesting")
        }
        if (i + 1 < len && pattern[i + 1] == '?') {
            if (i + 2 >= len) return StepResult(i + 2, error = "invalid group syntax")
            return when (pattern[i + 2]) {
                ':' -> {
                    val next = i + GROUP_MODIFIER_STEP
                    groupStack.add(GroupFrame(branchStartIndex = next))
                    StepResult(next)
                }
                '=', '!' -> StepResult(i + GROUP_MODIFIER_STEP, error = "lookahead is not allowed")
                '<' -> StepResult(i + GROUP_MODIFIER_STEP, error = "lookbehind or named group is not allowed")
                '>' -> StepResult(i + GROUP_MODIFIER_STEP, error = "atomic groups are not allowed")
                else -> StepResult(i + GROUP_MODIFIER_STEP, error = "non-portable inline group modifier")
            }
        }
        val next = i + 1
        groupStack.add(GroupFrame(branchStartIndex = next))
        return StepResult(next)
    }

    @Suppress("CyclomaticComplexMethod", "LongParameterList", "ReturnCount")
    private fun applyQuantifier(
        pattern: String,
        parsed: ParsedQuantifier,
        len: Int,
        lastAtom: AtomKind,
        lastClosedGroup: GroupFrame?,
        groupStack: MutableList<GroupFrame>,
    ): StepResult {
        if (parsed.error != null) return StepResult(parsed.nextIndex, error = parsed.error)
        if (lastAtom == AtomKind.NONE) return StepResult(parsed.nextIndex, error = "quantifier has no target atom")
        if (lastAtom == AtomKind.QUANTIFIED) {
            return StepResult(parsed.nextIndex, error = "nested quantifiers are not allowed")
        }
        var afterQ = parsed.nextIndex
        if (afterQ < len) {
            when (pattern[afterQ]) {
                '+' -> return StepResult(afterQ + 1, error = "possessive quantifiers are not allowed")
                '*' -> return StepResult(afterQ + 1, error = "nested quantifiers are not allowed")
                '?' -> {
                    afterQ++
                    if (afterQ < len && pattern[afterQ] in "+*?") {
                        return StepResult(afterQ + 1, error = "chained quantifiers are not allowed")
                    }
                }
            }
        }
        if (parsed.isRepeating) {
            if (lastAtom == AtomKind.GROUP_CLOSED && lastClosedGroup != null) {
                if (lastClosedGroup.hasQuantifier) {
                    return StepResult(afterQ, error = "nested quantifiers are not allowed")
                }
                if (lastClosedGroup.hasAlternation && hasAmbiguousAlternation(lastClosedGroup.branches)) {
                    return StepResult(afterQ, error = "ambiguous quantified alternation is not allowed")
                }
            }
            groupStack.last().hasQuantifier = true
        }
        return StepResult(afterQ)
    }

    @Suppress("ReturnCount")
    private fun parseQuantifier(
        pattern: String,
        start: Int,
    ): ParsedQuantifier? =
        when (pattern[start]) {
            '*', '+' -> ParsedQuantifier(nextIndex = start + 1, isRepeating = true)
            '?' -> ParsedQuantifier(nextIndex = start + 1, isRepeating = false)
            '{' -> parseBraceQuantifier(pattern, start)
            else -> null
        }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private fun parseBraceQuantifier(
        pattern: String,
        start: Int,
    ): ParsedQuantifier? {
        val close = pattern.indexOf('}', startIndex = start + 1)
        if (close < 0) return null
        val body = pattern.substring(start + 1, close)
        if (body.isEmpty()) return null
        val comma = body.indexOf(',')
        return if (comma < 0) {
            parseExactBrace(body, close)
        } else {
            parseRangeBrace(body, comma, close)
        }
    }

    @Suppress("ReturnCount")
    private fun parseExactBrace(
        body: String,
        close: Int,
    ): ParsedQuantifier? {
        if (body.any { it !in '0'..'9' }) return null
        val exact =
            body.toIntOrNull()
                ?: return ParsedQuantifier(close + 1, isRepeating = true, error = "quantifier bound out of range")
        if (exact > MAX_QUANTIFIER_BOUND) {
            return ParsedQuantifier(close + 1, isRepeating = true, error = "quantifier bound exceeds maximum")
        }
        return ParsedQuantifier(nextIndex = close + 1, isRepeating = exact > 1)
    }

    @Suppress("ReturnCount")
    private fun parseRangeBrace(
        body: String,
        comma: Int,
        close: Int,
    ): ParsedQuantifier? {
        val minStr = body.substring(0, comma)
        val maxStr = body.substring(comma + 1)
        if (minStr.isEmpty() || minStr.any { it !in '0'..'9' }) return null
        if (maxStr.isNotEmpty() && maxStr.any { it !in '0'..'9' }) return null
        val min =
            minStr.toIntOrNull()
                ?: return ParsedQuantifier(close + 1, isRepeating = true, error = "quantifier bound out of range")
        if (min > MAX_QUANTIFIER_BOUND) {
            return ParsedQuantifier(close + 1, isRepeating = true, error = "quantifier bound exceeds maximum")
        }
        if (maxStr.isEmpty()) {
            return ParsedQuantifier(nextIndex = close + 1, isRepeating = true)
        }
        val max =
            maxStr.toIntOrNull()
                ?: return ParsedQuantifier(close + 1, isRepeating = true, error = "quantifier bound out of range")
        if (max < min || max > MAX_QUANTIFIER_BOUND) {
            return ParsedQuantifier(close + 1, isRepeating = true, error = "quantifier bound out of range")
        }
        return ParsedQuantifier(nextIndex = close + 1, isRepeating = max > 1)
    }

    @Suppress("ReturnCount")
    private fun hasAmbiguousAlternation(branches: List<String>): Boolean {
        val seenLeadingChars = HashSet<Char>(branches.size)
        for (branch in branches) {
            if (branch.isEmpty()) return true
            val first = branch[0]
            if (first in ".[^(\$") return true
            val leadChar =
                if (first == '\\') {
                    if (branch.length < 2 || branch[1] in SHORTHAND_CLASSES) return true
                    branch[1]
                } else {
                    first
                }
            if (!seenLeadingChars.add(leadChar)) return true
        }
        return false
    }

    private enum class AtomKind { NONE, SIMPLE, GROUP_CLOSED, QUANTIFIED }

    private class GroupFrame(
        var branchStartIndex: Int,
        var hasQuantifier: Boolean = false,
        var hasAlternation: Boolean = false,
        val branches: MutableList<String> = mutableListOf(),
    )

    private data class CharClassStep(
        val nextIndex: Int,
        val closed: Boolean,
        val error: String? = null,
    )

    private data class StepResult(
        val nextIndex: Int,
        val error: String? = null,
    )

    private data class ParsedQuantifier(
        val nextIndex: Int,
        val isRepeating: Boolean,
        val error: String? = null,
    )
}
