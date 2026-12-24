package id.walt.scim.filter

import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.path.AttributePath
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** Bounds that protect the server from expensive filters (design §7.7). */
data class FilterLimits(
    val maxLength: Int = 4096,
    val maxDepth: Int = 8,
    val maxComparisons: Int = 32,
)

/**
 * A hand-written recursive-descent parser for the full RFC 7644 §3.4.2.2 filter grammar.
 *
 * Precedence, highest first: grouping and `not`, then `and`, then `or`. Operators and the literals
 * `true`, `false` and `null` are case-insensitive. Every failure is a 400 `invalidFilter`.
 */
class FilterParser(
    private val knownSchemaUrns: Collection<String> = emptyList(),
    private val limits: FilterLimits = FilterLimits(),
) {

    fun parse(text: String): Filter {
        if (text.length > limits.maxLength) fail("Filter is longer than ${limits.maxLength} characters")
        if (text.isBlank()) fail("Filter is empty")
        val state = State(Lexer(text).tokens())
        val filter = state.parseOr(depth = 0)
        if (!state.atEnd()) fail("Unexpected '${state.peek().text}' at position ${state.peek().position}")
        return filter
    }

    private inner class State(private val tokens: List<Token>) {
        private var index = 0
        private var comparisons = 0

        fun atEnd() = peek().kind == Kind.END
        fun peek(): Token = tokens[index]
        private fun next(): Token = tokens[index++]

        private fun peekWord(word: String) = peek().kind == Kind.WORD && peek().text.equals(word, ignoreCase = true)

        private fun expect(kind: Kind, what: String): Token {
            val token = next()
            if (token.kind != kind) fail("Expected $what at position ${token.position}, found '${token.text}'")
            return token
        }

        private fun checkDepth(depth: Int) {
            if (depth > limits.maxDepth) fail("Filter is nested deeper than ${limits.maxDepth} levels")
        }

        fun parseOr(depth: Int): Filter {
            checkDepth(depth)
            var left = parseAnd(depth)
            while (peekWord("or")) {
                next()
                left = Filter.Or(left, parseAnd(depth))
            }
            return left
        }

        private fun parseAnd(depth: Int): Filter {
            var left = parseUnary(depth)
            while (peekWord("and")) {
                next()
                left = Filter.And(left, parseUnary(depth))
            }
            return left
        }

        private fun parseUnary(depth: Int): Filter {
            if (peekWord("not")) {
                next()
                expect(Kind.LPAREN, "'(' after 'not'")
                val inner = parseOr(depth + 1)
                expect(Kind.RPAREN, "')'")
                return Filter.Not(inner)
            }
            if (peek().kind == Kind.LPAREN) {
                next()
                val inner = parseOr(depth + 1)
                expect(Kind.RPAREN, "')'")
                return inner
            }
            return parseAttributeExpression(depth)
        }

        private fun parseAttributeExpression(depth: Int): Filter {
            val pathToken = expect(Kind.WORD, "an attribute path")
            val path = parsePath(pathToken)

            if (peek().kind == Kind.LBRACKET) {
                if (path.subAttribute != null) fail("A value filter cannot follow a sub-attribute: ${pathToken.text}")
                next()
                checkDepth(depth + 1)
                val inner = parseOr(depth + 1)
                expect(Kind.RBRACKET, "']'")
                return Filter.ValuePath(path, inner)
            }

            val opToken = expect(Kind.WORD, "an operator after '${pathToken.text}'")
            countComparison()
            if (opToken.text.equals("pr", ignoreCase = true)) return Filter.Present(path)
            val op = CompareOp.parse(opToken.text) ?: fail("Unknown operator '${opToken.text}'")
            return Filter.Compare(path, op, parseValue())
        }

        private fun parseValue(): JsonPrimitive {
            val token = next()
            return when (token.kind) {
                Kind.STRING -> token.value!!
                Kind.NUMBER -> token.value!!
                Kind.WORD -> when (token.text.lowercase()) {
                    "true" -> JsonPrimitive(true)
                    "false" -> JsonPrimitive(false)
                    "null" -> JsonNull
                    else -> fail("Expected a value at position ${token.position}, found '${token.text}'")
                }
                else -> fail("Expected a value at position ${token.position}")
            }
        }

        private fun parsePath(token: Token): AttributePath = try {
            AttributePath.parse(token.text, knownSchemaUrns)
        } catch (e: IllegalArgumentException) {
            fail("Invalid attribute path '${token.text}'")
        }

        private fun countComparison() {
            comparisons++
            if (comparisons > limits.maxComparisons) fail("Filter has more than ${limits.maxComparisons} comparisons")
        }
    }

    private enum class Kind { WORD, STRING, NUMBER, LPAREN, RPAREN, LBRACKET, RBRACKET, END }

    private class Token(val kind: Kind, val text: String, val position: Int, val value: JsonPrimitive? = null)

    private class Lexer(private val text: String) {
        private var pos = 0

        fun tokens(): List<Token> {
            val out = ArrayList<Token>()
            while (true) {
                while (pos < text.length && text[pos].isWhitespace()) pos++
                if (pos >= text.length) {
                    out += Token(Kind.END, "end of filter", pos)
                    return out
                }
                val c = text[pos]
                out += when {
                    c == '(' -> single(Kind.LPAREN)
                    c == ')' -> single(Kind.RPAREN)
                    c == '[' -> single(Kind.LBRACKET)
                    c == ']' -> single(Kind.RBRACKET)
                    c == '"' -> string()
                    c == '-' || c.isDigit() -> number()
                    isWordChar(c) -> word()
                    else -> fail("Unexpected character '$c' at position $pos")
                }
            }
        }

        private fun single(kind: Kind): Token = Token(kind, text[pos].toString(), pos).also { pos++ }

        private fun isWordChar(c: Char) = c.isLetterOrDigit() || c in "_-:.\$"

        private fun word(): Token {
            val start = pos
            while (pos < text.length && isWordChar(text[pos])) pos++
            return Token(Kind.WORD, text.substring(start, pos), start)
        }

        /** A JSON string literal; escapes are decoded by the JSON parser. */
        private fun string(): Token {
            val start = pos
            pos++ // opening quote
            while (pos < text.length && text[pos] != '"') {
                if (text[pos] == '\\') pos++
                pos++
            }
            if (pos >= text.length) fail("Unterminated string starting at position $start")
            pos++ // closing quote
            val literal = text.substring(start, pos)
            val decoded = try {
                Json.parseToJsonElement(literal) as JsonPrimitive
            } catch (e: Exception) {
                fail("Invalid string literal at position $start")
            }
            return Token(Kind.STRING, literal, start, decoded)
        }

        private fun number(): Token {
            val start = pos
            if (text[pos] == '-') pos++
            while (pos < text.length && (text[pos].isDigit() || text[pos] in ".eE+-")) pos++
            val literal = text.substring(start, pos)
            val value = literal.toLongOrNull()?.let { JsonPrimitive(it) }
                ?: literal.toDoubleOrNull()?.let { JsonPrimitive(it) }
                ?: fail("Invalid number '$literal' at position $start")
            return Token(Kind.NUMBER, literal, start, value)
        }
    }

    private companion object {
        fun fail(detail: String): Nothing = throw ScimException.badRequest(ScimType.INVALID_FILTER, detail)
    }
}
