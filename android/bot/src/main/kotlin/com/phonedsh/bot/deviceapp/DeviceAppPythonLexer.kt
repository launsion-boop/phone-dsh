// SPDX-License-Identifier: MIT
package com.phonedsh.bot.deviceapp

import java.util.Locale

internal data class DeviceAppToken(
    val kind: Kind,
    val text: String,
    val line: Int,
    val isFString: Boolean = false,
) {
    enum class Kind { NAME, NUMBER, STRING, OP, NEWLINE, INDENT, DEDENT }
}

internal data class DeviceAppLexResult(
    val tokens: List<DeviceAppToken>,
    val errorLine: Int?,
)

/**
 * Token-level Python 3 lexer for `device-app.md` §9 static check.
 * Produces NAME, NUMBER, STRING, OP, NEWLINE, INDENT, DEDENT and stops at the
 * first lexical error (returning tokens before it).
 */
internal object DeviceAppPythonLexer {
    private val STRING_PREFIXES: Set<String> = setOf("r", "u", "b", "br", "rb", "f", "fr", "rf")
    private val OPERATORS: List<String> = listOf(
        "**=", "//=", ">>=", "<<=", "...",
        "->", ":=", "!=", "==", "<=", ">=", "+=", "-=", "*=", "/=", "%=", "@=", "&=", "|=", "^=", "**", "//", "<<", ">>", "<>",
        "+", "-", "*", "/", "%", "@", "&", "|", "^", "~", "<", ">", "(", ")", "[", "]", "{", "}", ",", ":", ".", ";", "=",
    )
    private val OPERATOR_CPS: List<IntArray> = OPERATORS.map { codePointsArray(it) }

    fun tokenize(source: String): DeviceAppLexResult {
        val lexer = Lexer(codePointsArray(source))
        lexer.run()
        return DeviceAppLexResult(lexer.tokens, lexer.errorLine)
    }

    private fun codePointsArray(text: String): IntArray {
        val list = ArrayList<Int>(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            list.add(cp)
            i += Character.charCount(cp)
        }
        return IntArray(list.size) { list[it] }
    }

    private class Lexer(private val chars: IntArray) {
        var pos: Int = 0
        var line: Int = 1
        val tokens = ArrayList<DeviceAppToken>()
        var errorLine: Int? = null
        private val indents = ArrayList<Int>().apply { add(0) }
        private val altIndents = ArrayList<Int>().apply { add(0) }
        private val brackets = ArrayList<Pair<Int, Int>>()
        private var lineHasTokens = false

        private fun peek(offset: Int = 0): Int? =
            if (pos + offset < chars.size) chars[pos + offset] else null

        private fun fail(errLine: Int) {
            errorLine = errLine
        }

        private fun emit(kind: DeviceAppToken.Kind, text: String, tokLine: Int, isFString: Boolean = false) {
            tokens.add(DeviceAppToken(kind, text, tokLine, isFString))
        }

        private fun consumeNewline(): Boolean {
            if (peek() == '\n'.code) {
                pos += 1
                return true
            }
            if (peek() == '\r'.code && peek(1) == '\n'.code) {
                pos += 2
                return true
            }
            return false
        }

        fun run() {
            var atLineStart = true
            while (true) {
                if (atLineStart && brackets.isEmpty()) {
                    var col = 0
                    var alt = 0
                    while (true) {
                        val c = peek() ?: break
                        when (c) {
                            ' '.code -> {
                                col += 1
                                alt += 1
                            }
                            '\t'.code -> {
                                col = (col / 8 + 1) * 8
                                alt += 1
                            }
                            0x0C -> {
                                col = 0
                                alt = 0
                            }
                            else -> break
                        }
                        pos += 1
                    }
                    val c = peek() ?: break
                    if (c == '#'.code) {
                        while (true) {
                            val d = peek() ?: break
                            if (d == '\n'.code || (d == '\r'.code && peek(1) == '\n'.code)) break
                            pos += 1
                        }
                        if (consumeNewline()) {
                            line += 1
                            continue
                        }
                        break
                    }
                    if (consumeNewline()) {
                        line += 1
                        continue
                    }
                    if (!adjustIndentation(col, alt)) return
                    atLineStart = false
                    lineHasTokens = false
                }
                val c = peek() ?: break
                if (c == ' '.code || c == '\t'.code || c == 0x0C) {
                    pos += 1
                    continue
                }
                if (c == '#'.code) {
                    while (true) {
                        val d = peek() ?: break
                        if (d == '\n'.code || (d == '\r'.code && peek(1) == '\n'.code)) break
                        pos += 1
                    }
                    continue
                }
                if (consumeNewline()) {
                    if (brackets.isEmpty()) {
                        if (lineHasTokens) emit(DeviceAppToken.Kind.NEWLINE, "\n", line)
                        atLineStart = true
                        lineHasTokens = false
                    }
                    line += 1
                    continue
                }
                if (c == '\r'.code) {
                    fail(line)
                    return
                }
                if (c == '\\'.code) {
                    pos += 1
                    if (!consumeNewline()) {
                        fail(line)
                        return
                    }
                    line += 1
                    continue
                }
                lineHasTokens = true
                if (!lexToken(c)) return
            }
            if (brackets.isNotEmpty()) {
                fail(brackets.last().second)
                return
            }
            if (lineHasTokens && !atLineStart) emit(DeviceAppToken.Kind.NEWLINE, "", line)
            for (i in 1 until indents.size) emit(DeviceAppToken.Kind.DEDENT, "", line)
        }

        private fun adjustIndentation(col: Int, alt: Int): Boolean {
            if (col == indents.last()) {
                if (alt != altIndents.last()) {
                    fail(line)
                    return false
                }
            } else if (col > indents.last()) {
                if (alt <= altIndents.last()) {
                    fail(line)
                    return false
                }
                indents.add(col)
                altIndents.add(alt)
                emit(DeviceAppToken.Kind.INDENT, "", line)
            } else {
                while (col < indents.last()) {
                    indents.removeAt(indents.lastIndex)
                    altIndents.removeAt(altIndents.lastIndex)
                    emit(DeviceAppToken.Kind.DEDENT, "", line)
                }
                if (col != indents.last() || alt != altIndents.last()) {
                    fail(line)
                    return false
                }
            }
            return true
        }

        private fun lexToken(c: Int): Boolean {
            val startLine = line
            if (isDigit(c) || (c == '.'.code && isDigit(peek(1)))) {
                val start = pos
                lexNumber()
                emit(DeviceAppToken.Kind.NUMBER, slice(start, pos), startLine)
                return true
            }
            if (isIdentifierStart(c)) {
                val start = pos
                while (true) {
                    val d = peek() ?: break
                    if (!isIdentifierPart(d)) break
                    pos += 1
                }
                val word = slice(start, pos)
                val q = peek()
                if ((q == '\''.code || q == '"'.code) &&
                    word.all { it.code < 0x80 } &&
                    word.lowercase(Locale.ROOT) in STRING_PREFIXES
                ) {
                    return lexString(prefix = word, start = start, startLine = startLine)
                }
                emit(DeviceAppToken.Kind.NAME, word, startLine)
                return true
            }
            if (c == '\''.code || c == '"'.code) {
                return lexString(prefix = "", start = pos, startLine = startLine)
            }
            for (index in OPERATOR_CPS.indices) {
                val op = OPERATOR_CPS[index]
                if (matches(op)) {
                    val text = OPERATORS[index]
                    pos += op.size
                    if (text == "(" || text == "[" || text == "{") {
                        brackets.add(op[0] to startLine)
                    } else if (text == ")" || text == "]" || text == "}") {
                        val open = when (text) {
                            ")" -> '('.code
                            "]" -> '['.code
                            else -> '{'.code
                        }
                        if (brackets.isEmpty() || brackets.last().first != open) {
                            fail(startLine)
                            return false
                        }
                        brackets.removeAt(brackets.lastIndex)
                    }
                    emit(DeviceAppToken.Kind.OP, text, startLine)
                    return true
                }
            }
            fail(startLine)
            return false
        }

        private fun matches(op: IntArray): Boolean {
            for (i in op.indices) {
                if (peek(i) != op[i]) return false
            }
            return true
        }

        private fun lexNumber() {
            fun digitsOrUnderscore(allowed: (Int) -> Boolean) {
                while (true) {
                    val d = peek() ?: break
                    if (allowed(d) || d == '_'.code) pos += 1 else break
                }
            }
            if (peek() == '0'.code) {
                val p = peek(1)
                if (p == 'x'.code || p == 'X'.code || p == 'o'.code || p == 'O'.code || p == 'b'.code || p == 'B'.code) {
                    pos += 2
                    val hex = p == 'x'.code || p == 'X'.code
                    digitsOrUnderscore { d ->
                        isDigit(d) || (hex && (d in 0x41..0x46 || d in 0x61..0x66))
                    }
                    return
                }
            }
            digitsOrUnderscore(::isDigit)
            if (peek() == '.'.code) {
                pos += 1
                digitsOrUnderscore(::isDigit)
            }
            val e = peek()
            if (e == 'e'.code || e == 'E'.code) {
                var look = 1
                val s = peek(look)
                if (s == '+'.code || s == '-'.code) look += 1
                if (isDigit(peek(look))) {
                    pos += look
                    digitsOrUnderscore(::isDigit)
                }
            }
            val j = peek()
            if (j == 'j'.code || j == 'J'.code) pos += 1
        }

        private fun lexString(prefix: String, start: Int, startLine: Int): Boolean {
            val quote = peek() ?: return false
            val isF = prefix.lowercase(Locale.ROOT).contains('f')
            val triple = peek(1) == quote && peek(2) == quote
            pos += if (triple) 3 else 1
            while (true) {
                val c = peek()
                if (c == null) {
                    fail(startLine)
                    return false
                }
                if (c == '\\'.code) {
                    pos += 1
                    if (peek() == null) {
                        fail(startLine)
                        return false
                    }
                    if (consumeNewline()) line += 1 else pos += 1
                    continue
                }
                if (c == quote) {
                    if (!triple) {
                        pos += 1
                        break
                    }
                    if (peek(1) == quote && peek(2) == quote) {
                        pos += 3
                        break
                    }
                    pos += 1
                    continue
                }
                if (c == '\n'.code || (c == '\r'.code && peek(1) == '\n'.code)) {
                    if (!triple) {
                        fail(startLine)
                        return false
                    }
                    consumeNewline()
                    line += 1
                    continue
                }
                pos += 1
            }
            emit(DeviceAppToken.Kind.STRING, slice(start, pos), startLine, isFString = isF)
            return true
        }

        private fun slice(start: Int, end: Int): String {
            val sb = StringBuilder(end - start)
            for (i in start until end) sb.appendCodePoint(chars[i])
            return sb.toString()
        }

        private fun isDigit(c: Int?): Boolean = c != null && c in 0x30..0x39

        private fun isIdentifierStart(c: Int): Boolean {
            if (c < 0x80) return c in 0x41..0x5A || c in 0x61..0x7A || c == '_'.code
            if (c == 0x1885 || c == 0x1886 || c == 0x2118 || c == 0x212E || c == 0x309B || c == 0x309C) return true
            return when (Character.getType(c).toByte()) {
                Character.UPPERCASE_LETTER,
                Character.LOWERCASE_LETTER,
                Character.TITLECASE_LETTER,
                Character.MODIFIER_LETTER,
                Character.OTHER_LETTER,
                Character.LETTER_NUMBER,
                -> true
                else -> false
            }
        }

        private fun isIdentifierPart(c: Int): Boolean {
            if (c < 0x80) return isIdentifierStart(c) || c in 0x30..0x39
            if (isIdentifierStart(c)) return true
            if (c == 0x00B7 || c == 0x0387 || c in 0x1369..0x1371 || c == 0x19DA) return true
            return when (Character.getType(c).toByte()) {
                Character.NON_SPACING_MARK,
                Character.COMBINING_SPACING_MARK,
                Character.DECIMAL_DIGIT_NUMBER,
                Character.CONNECTOR_PUNCTUATION,
                -> true
                else -> false
            }
        }
    }
}
