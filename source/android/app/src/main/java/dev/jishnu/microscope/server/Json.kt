package dev.jishnu.microscope.server

/**
 * Tiny JSON reader/writer with no dependencies, so the server package runs on a
 * plain JVM (for tests and the desktop mock) as well as on Android.
 * Objects become LinkedHashMap<String, Any?>, arrays List<Any?>, numbers Double/Long.
 */
object Json {
    fun parse(text: String): Any? = Parser(text).run { val v = value(); skipWs(); if (i != s.length) err("trailing data"); v }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?> = parse(text) as? Map<String, Any?> ?: emptyMap()

    fun stringify(v: Any?): String = StringBuilder().also { write(it, v) }.toString()

    private fun write(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> quote(sb, v)
            is Boolean -> sb.append(v)
            is Double -> if (v.isFinite()) { if (v == Math.floor(v) && Math.abs(v) < 1e15) sb.append(v.toLong()) else sb.append(v) } else sb.append("null")
            is Float -> write(sb, v.toDouble())
            is Number -> sb.append(v.toString())
            is Map<*, *> -> {
                sb.append('{'); var first = true
                for ((k, value) in v) { if (!first) sb.append(','); first = false; quote(sb, k.toString()); sb.append(':'); write(sb, value) }
                sb.append('}')
            }
            is Iterable<*> -> { sb.append('['); var first = true; for (x in v) { if (!first) sb.append(','); first = false; write(sb, x) }; sb.append(']') }
            is Array<*> -> write(sb, v.asList())
            is IntArray -> write(sb, v.asList())
            is FloatArray -> write(sb, v.asList())
            else -> quote(sb, v.toString())
        }
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) when (c) {
            '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\"); '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t")
            else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
        }
        sb.append('"')
    }

    private class Parser(val s: String) {
        var i = 0
        fun err(m: String): Nothing = throw IllegalArgumentException("JSON: $m at $i")
        fun skipWs() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            skipWs(); if (i >= s.length) err("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj(); '[' -> arr(); '"' -> str()
                't' -> lit("true", true); 'f' -> lit("false", false); 'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else err("unexpected '$c'")
            }
        }
        fun lit(w: String, v: Any?): Any? { if (!s.startsWith(w, i)) err("bad literal"); i += w.length; return v }
        fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>(); i++; skipWs()
            if (i < s.length && s[i] == '}') { i++; return m }
            while (true) {
                skipWs(); if (i >= s.length || s[i] != '"') err("expected key")
                val k = str(); skipWs(); if (i >= s.length || s[i] != ':') err("expected ':'"); i++
                m[k] = value(); skipWs()
                if (i >= s.length) err("unterminated object")
                if (s[i] == ',') { i++; continue }; if (s[i] == '}') { i++; return m }; err("expected ',' or '}'")
            }
        }
        fun arr(): List<Any?> {
            val l = ArrayList<Any?>(); i++; skipWs()
            if (i < s.length && s[i] == ']') { i++; return l }
            while (true) {
                l.add(value()); skipWs()
                if (i >= s.length) err("unterminated array")
                if (s[i] == ',') { i++; continue }; if (s[i] == ']') { i++; return l }; err("expected ',' or ']'")
            }
        }
        fun str(): String {
            val sb = StringBuilder(); i++
            while (i < s.length) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) err("bad escape")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000C'); 'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'u' -> { if (i + 4 > s.length) err("bad unicode"); sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> err("bad escape '$e'")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            err("unterminated string")
        }
        fun num(): Number {
            val st = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            val t = s.substring(st, i)
            return if (t.any { it in ".eE" }) t.toDouble() else t.toLongOrNull() ?: t.toDouble()
        }
    }
}

/** Helpers for reading loosely typed JSON values. */
fun Any?.asDouble(def: Double = 0.0): Double = when (this) { is Number -> toDouble(); is String -> toDoubleOrNull() ?: def; is Boolean -> if (this) 1.0 else 0.0; else -> def }
fun Any?.asBool(def: Boolean = false): Boolean = when (this) { is Boolean -> this; is Number -> toDouble() != 0.0; is String -> this == "true" || this == "1"; else -> def }
fun Any?.asStr(def: String = ""): String = this?.toString() ?: def
