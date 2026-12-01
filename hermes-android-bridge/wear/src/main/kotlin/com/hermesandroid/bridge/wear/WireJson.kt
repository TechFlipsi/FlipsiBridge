package com.hermesandroid.bridge.wear

/**
 * W30 M1 (Lane W): MINIMAL JSON-Spiegel für die Wear-Frames — bewusst ohne Gson.
 *
 * Warum kein Gson auf der Uhr: Spec §1 sieht Gson je App vor („app hat Gson;
 * wear bekommt gson dep"), aber der Lane-Brief (FARBVERBOT: alle Gradle-Dateien)
 * verbietet Lane W die Dep-Anlage in wear/build.gradle.kts. Die Uhr trägt den
 * Draht-Spiegel deshalb selbst ([WireJson] + [WearFrameCodec]); beide Enden
 * sprechen exakt kompatibles JSON:
 * - Schreiben: Felder in Vertrags-Reihenfolge, NULL-Werte WEGGELASSEN (Gson-
 *   Standardverhalten), Strings ESCAPET (\", \\, \n, \r, \t, Control < 0x20),
 *   Zahlen als Long/Int-Darstellung, booleans literal.
 * - Lesen: GSON-KONVENTIONEN GETOLERT — fehlende Felder = Default (null/false/
 *   leer), unbekannte Felder ignoriert, `null`
 *   als Literale akzeptiert, Zahlen (auch 1e3-Form — defensiv) über
 *   Number-Coercion; kaputtes JSON → null (fail-soft, nie Crash).
 *
 * KEINE allgemeine JSON-Library: der Parser deckt nur die Frame-Formen ab
 * (Objekte/Arrays/Strings/Zahlen/Booleans/null), die beide Seiten je erzeugen.
 */
internal object WireJson {

    /** Objektschicht des Spiegels (Reihenfolge-erhaltend, Nulls weggelassen). */
    fun obj(vararg pairs: Pair<String, Any?>): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        for ((key, value) in pairs) {
            if (value != null) map[key] = value
        }
        return map
    }

    /**
     * Serialisiert die [obj]-Schicht (inkl. verschachtelter Map/List-Werte) zu
     * kompaktem JSON — kompatibel zu Gson-Output der Handy-Seite.
     */
    fun write(map: Map<String, Any?>): String {
        val sb = StringBuilder()
        writeValue(sb, map)
        return sb.toString()
    }

    /**
     * Parst EIN JSON-Objekt (Top-Ebene) → Map; alles andere (Array am Kopf,
     * kaputte Bytes, Nachlauf-Zeichen) → null. Fail-soft: dieser Aufrufer
     * behandelt null als ungültigen Frame.
     */
    fun parseObject(text: String): Map<String, Any?>? = try {
        val parser = Parser(text)
        val value = parser.readValue()
        parser.skipWhitespace()
        if (value is Map<*, *> && parser.done()) {
            @Suppress("UNCHECKED_CAST")
            value as Map<String, Any?>
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    // ── Schreiben ───────────────────────────────────────────────────────────

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    writeValue(sb, v)
                }
                sb.append('}')
            }
            is List<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, item)
                }
                sb.append(']')
            }
            is Boolean -> sb.append(value)
            is Long, is Int -> sb.append(value)
            is String -> writeString(sb, value)
            else -> writeString(sb, value.toString())
        }
    }

    private fun writeString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (ch in value) {
            when {
                ch == '"' -> sb.append("\\\"")
                ch == '\\' -> sb.append("\\\\")
                ch == '\n' -> sb.append("\\n")
                ch == '\r' -> sb.append("\\r")
                ch == '\t' -> sb.append("\\t")
                ch < ' ' -> sb.append("\\u").append(String.format("%04x", ch.code))
                else -> sb.append(ch)
            }
        }
        sb.append('"')
    }

    // ── Lesen ───────────────────────────────────────────────────────────────

    private class Parser(private val text: String) {
        private var pos = 0

        fun done(): Boolean = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length && text[pos].let { it == ' ' || it == '\n' || it == '\r' || it == '\t' }) pos++
        }

        fun readValue(): Any? {
            skipWhitespace()
            if (pos >= text.length) throw WireJsonException("EOF")
            return when (val c = text[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> readKeyword("true", true)
                'f' -> readKeyword("false", false)
                'n' -> readKeyword("null", null)
                '-' -> readNumber()
                else -> {
                    if (c.isDigit()) readNumber() else throw WireJsonException("unexpected '$c'@$pos")
                }
            }
        }

        private fun readObject(): LinkedHashMap<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') throw WireJsonException("key expected@$pos")
                val key = readString()
                skipWhitespace()
                if (peek() != ':') throw WireJsonException("':' expected@$pos")
                pos++
                map[key] = readValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw WireJsonException("',' or '}' expected@$pos")
                }
            }
        }

        private fun readArray(): ArrayList<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(readValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw WireJsonException("',' or ']' expected@$pos")
                }
            }
        }

        private fun readString(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= text.length) throw WireJsonException("unterminated string")
                val c = text[pos]
                if (c == '"') {
                    pos++
                    return sb.toString()
                }
                if (c == '\\') {
                    pos++
                    if (pos >= text.length) throw WireJsonException("broken escape")
                    val esc = text[pos]
                    when (esc) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 >= text.length) throw WireJsonException("broken \\u escape")
                            val hex = text.substring(pos + 1, pos + 5)
                            sb.append(hex.toInt(16).toChar())
                            pos += 4
                        }
                        else -> sb.append(esc) // tolerante Gson-Anlehnung: unbekanntes Escape → Zeichen selbst
                    }
                    pos++
                    continue
                }
                sb.append(c)
                pos++
            }
        }

        private fun readNumber(): Any {
            val start = pos
            pos++ // Ziffern-/Minus-Kopf
            while (pos < text.length) {
                val c = text[pos]
                if (c.isDigit() || c == '.' || c == 'e' || c == 'E' || c == '-' || c == '+') pos++ else break
            }
            val raw = text.substring(start, pos)
            return if (raw.any { it == '.' || it == 'e' || it == 'E' }) {
                raw.toDouble()
            } else {
                raw.toLong()
            }
        }

        private fun readKeyword(word: String, value: Any?): Any? {
            if (text.regionMatches(pos, word, 0, word.length)) {
                pos += word.length
                return value
            }
            throw WireJsonException("literal expected@$pos")
        }

        private fun peek(): Char {
            if (pos >= text.length) throw WireJsonException("EOF@$pos")
            return text[pos]
        }
    }

    /** Klarer Parse-Fehler (intern — [parseObject] wird zu null). */
    private class WireJsonException(message: String) : RuntimeException(message)
}

/** Hex-Norm der Identity-Ablage (kleingeschrieben, wie /key_publish-Hex). */
internal object WireHex {
    fun encode(raw: ByteArray): String =
        raw.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun decode(hex: String): ByteArray? {
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        if (hex.any { !(it.isDigit() || it in 'a'..'f' || it in 'A'..'F') }) return null
        return ByteArray(hex.length / 2) { i ->
            hex.substring(2 * i, 2 * i + 2).toInt(16).toByte()
        }
    }
}
