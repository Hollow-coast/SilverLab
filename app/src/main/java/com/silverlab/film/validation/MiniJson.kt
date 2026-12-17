package com.silverlab.film.validation

import java.util.Locale

/**
 * Minimal dependency-free JSON reader/writer for the validation report and golden files.
 *
 * Android unit tests stub `org.json`, so the harness cannot rely on it. Supports only the JSON
 * subset the harness emits: objects, arrays, strings, numbers, booleans and null.
 */
object MiniJson {
    fun stringify(value: Any?, indent: Int = 2, level: Int = 0): String {
        val pad = " ".repeat(indent * level)
        val childPad = " ".repeat(indent * (level + 1))
        return when (value) {
            null -> "null"
            is Boolean -> value.toString()
            is Int -> value.toString()
            is Long -> value.toString()
            is Double -> number(value)
            is Float -> number(value.toDouble())
            is String -> quote(value)
            is Map<*, *> -> {
                if (value.isEmpty()) return "{}"
                val entries = value.entries.joinToString(",\n") { (k, v) ->
                    "$childPad${quote(k.toString())}: ${stringify(v, indent, level + 1)}"
                }
                "{\n$entries\n$pad}"
            }
            is Iterable<*> -> {
                val items = value.toList()
                if (items.isEmpty()) return "[]"
                val body = items.joinToString(",\n") { "$childPad${stringify(it, indent, level + 1)}" }
                "[\n$body\n$pad]"
            }
            else -> throw IllegalArgumentException("Unsupported JSON value: ${value::class}")
        }
    }

    private fun number(v: Double): String {
        require(v.isFinite()) { "JSON cannot encode non-finite number $v" }
        return if (v == Math.rint(v) && kotlin.math.abs(v) < 1e15) v.toLong().toString()
        else String.format(Locale.US, "%.12g", v)
    }

    private fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch < ' ') sb.append(String.format(Locale.US, "\\u%04x", ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /** Parses a JSON document into Map / List / String / Double / Boolean / null. */
    fun parse(text: String, maxDepth: Int = 64): Any? {
        val p = Parser(text, maxDepth)
        val value = p.value()
        p.skipWs()
        require(p.pos == text.length) { "Trailing content at offset ${p.pos}" }
        return value
    }

    private val jsonNumber = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?""")
    private class Parser(private val s: String, private val maxDepth: Int) {
        var pos = 0

        fun skipWs() {
            while (pos < s.length && s[pos] in " \t\r\n") pos++
        }

        fun value(depth: Int = 0): Any? {
            require(depth <= maxDepth) { "JSON nesting exceeds limit" }
            skipWs()
            require(pos < s.length) { "Unexpected end of JSON" }
            return when (val ch = s[pos]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (ch == '-' || ch.isDigit()) num() else throw IllegalArgumentException("Unexpected '$ch' at $pos")
            }
        }

        private fun literal(word: String, result: Any?): Any? {
            require(s.startsWith(word, pos)) { "Expected $word at $pos" }
            pos += word.length
            return result
        }

        private fun obj(depth: Int): Map<String, Any?> {
            expect('{')
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') {
                pos++
                return out
            }
            while (true) {
                skipWs()
                val key = str()
                skipWs()
                expect(':')
                require(!out.containsKey(key)) { "Duplicate JSON key" }
                out[key] = value(depth + 1)
                skipWs()
                when (val ch = next()) {
                    ',' -> continue
                    '}' -> return out
                    else -> throw IllegalArgumentException("Expected ',' or '}' at ${pos - 1}, got '$ch'")
                }
            }
        }

        private fun arr(depth: Int): List<Any?> {
            expect('[')
            val out = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') {
                pos++
                return out
            }
            while (true) {
                out.add(value(depth + 1))
                skipWs()
                when (val ch = next()) {
                    ',' -> continue
                    ']' -> return out
                    else -> throw IllegalArgumentException("Expected ',' or ']' at ${pos - 1}, got '$ch'")
                }
            }
        }

        private fun str(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                val ch = next()
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        val esc = next()
                        when (esc) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'u' -> {
                                require(pos + 4 <= s.length) { "Bad unicode escape" }
                                sb.append(s.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Bad escape '\\$esc'")
                        }
                    }
                    else -> { require(ch >= ' ') { "Unescaped control character" }; sb.append(ch) }
                }
            }
        }

        private fun num(): Double {
            val start = pos
            if (peek() == '-') pos++
            while (pos < s.length && (s[pos].isDigit() || s[pos] in ".eE+-")) pos++
            val token = s.substring(start, pos)
            require(token.length <= 64 && jsonNumber.matches(token)) { "Invalid JSON number" }
            return token.toDouble().also { require(it.isFinite()) { "Non-finite number" } }
        }

        private fun peek(): Char? = if (pos < s.length) s[pos] else null
        private fun next(): Char {
            require(pos < s.length) { "Unexpected end of JSON" }
            return s[pos++]
        }
        private fun expect(ch: Char) {
            val got = next()
            require(got == ch) { "Expected '$ch' at ${pos - 1}, got '$got'" }
        }
    }
}
