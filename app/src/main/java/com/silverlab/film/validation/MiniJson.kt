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
    fun parse(text: String): Any? {
        val p = Parser(text)
        val value = p.value()
        p.skipWs()
        require(p.pos == text.length) { "Trailing content at offset ${p.pos}" }
        return value
    }

    private class Parser(private val s: String) {
        var pos = 0

        fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun value(): Any? {
            skipWs()
            require(pos < s.length) { "Unexpected end of JSON" }
            return when (val ch = s[pos]) {
                '{' -> obj()
                '[' -> arr()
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

        private fun obj(): Map<String, Any?> {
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
                out[key] = value()
                skipWs()
                when (val ch = next()) {
                    ',' -> continue
                    '}' -> return out
                    else -> throw IllegalArgumentException("Expected ',' or '}' at ${pos - 1}, got '$ch'")
                }
            }
        }

        private fun arr(): List<Any?> {
            expect('[')
            val out = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') {
                pos++
                return out
            }
            while (true) {
                out.add(value())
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
                    else -> sb.append(ch)
                }
            }
        }

        private fun num(): Double {
            val start = pos
            if (peek() == '-') pos++
            while (pos < s.length && (s[pos].isDigit() || s[pos] in ".eE+-")) pos++
            return s.substring(start, pos).toDouble()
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
