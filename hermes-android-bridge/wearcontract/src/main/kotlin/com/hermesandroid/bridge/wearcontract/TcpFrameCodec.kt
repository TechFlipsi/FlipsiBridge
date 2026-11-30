package com.hermesandroid.bridge.wearcontract

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * TCP-Drill-Binär-Frames (Design-SSOT §3): LÄNGEN-PRÄFIXIERT je Frame
 *
 *     [idLen: int32 BE][fileId (UTF-8)][payloadLen: int32 BE][payload]
 *
 * Die Spec definiert die Feldfolge, NICHT die Int-Breite — hier ist sie
 * festgenagelt: 4 Byte, Big-Endian, Semantik immer >= 0 (Spiegel-Wert mit
 * gesetztem Vorzeichen-Bit ist ein klarer Fehler). Beide Seiten nutzen
 * :wearcontract, die Konvention gilt für Handy + Uhr gleichermaßen;
 * Fremd-Implementierungen müssen dieses Format nachbauen (offener Punkt im
 * M1-Bericht).
 *
 * Chunk 64 KB: große Nutzlast wird je Socket-Schreiben in Stücke von
 * maximal [CHUNK_BYTES] geteilt ("chunk ~64 KB") — das ist NUR Schreib-
 * Fragmentierung des Bytestroms, keine Protokoll-Erweiterung: der Empfänger
 * reassembliert den Strom via [TcpFrameCodec.FrameAssembler] bis zum
 * vollständig gelesenen Frame.
 */
object TcpFrameCodec {

    /** Socket-Schreib-Stückgrenze ~64 KB (§3). */
    const val CHUNK_BYTES = 64 * 1024

    /** Defensiv-Grenze fileId (msgId-Längen liegen weit drunter). */
    const val MAX_FILE_ID_BYTES = 256

    /** Defensiv-Grenze Nutzlast je Frame (16 MB — AAC-Diktate weit drunter). */
    const val MAX_FILE_BYTES = 16 * 1024 * 1024

    private const val HEADER_INT_BYTES = 4
    private const val MAX_FRAME_TOTAL = 2 * HEADER_INT_BYTES + MAX_FILE_ID_BYTES + MAX_FILE_BYTES

    /**
     * Klarer Fehler je verletzter Frame-Regel; die Message beginnt mit einem
     * stabilen Code-Prefix (TRUNCATED_*, *_OVER_MAX, *_TOO_LONG, *_INVALID,
     * *_EMPTY, TRAILING_BYTES, FILE_ID_NOT_UTF8, ASSEMBLER_BUFFER_OVER_CAP).
     */
    class WearFrameFormatException(message: String) : IllegalArgumentException(message)

    /**
     * Ergebnis je dekodiertem Frame: fileId (UTF-8; = clientMsgId bzw.
     * serverMsgId) + Nutzlast. ByteArray-Vergleich läuft über contentEquals
     * (Kotlin-Notiz zu Arrays in data classes).
     */
    data class DecodedVoiceFrame(
        val fileId: String,
        val payload: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean =
            other is DecodedVoiceFrame && other.fileId == fileId && other.payload.contentEquals(payload)

        override fun hashCode(): Int = 31 * fileId.hashCode() + java.util.Arrays.hashCode(payload)
    }

    /**
     * Seriellisiert EINEN Frame (§3): [idLen][fileId als UTF-8][payloadLen]
     * [payload], beide Längen als 4-Byte-Big-Endian (>= 0). Defensiv:
     * leerer/zu langer fileId und zu große Nutzlast sind klare Fehler.
     */
    fun encode(fileId: String, payload: ByteArray): ByteArray {
        if (fileId.isEmpty()) throw WearFrameFormatException("FILE_ID_EMPTY")
        val idBytes = fileId.toByteArray(Charsets.UTF_8)
        if (idBytes.size > MAX_FILE_ID_BYTES) {
            throw WearFrameFormatException("FILE_ID_TOO_LONG: ${idBytes.size} > $MAX_FILE_ID_BYTES Bytes")
        }
        if (payload.size > MAX_FILE_BYTES) {
            throw WearFrameFormatException("PAYLOAD_TOO_LARGE: ${payload.size} > $MAX_FILE_BYTES Bytes")
        }
        val frame = ByteArray(2 * HEADER_INT_BYTES + idBytes.size + payload.size)
        writeIntBe(frame, 0, idBytes.size)
        idBytes.copyInto(frame, HEADER_INT_BYTES)
        val payloadLenAt = HEADER_INT_BYTES + idBytes.size
        writeIntBe(frame, payloadLenAt, payload.size)
        payload.copyInto(frame, payloadLenAt + HEADER_INT_BYTES)
        return frame
    }

    /**
     * Zerlegt ein Frame in Socket-Schreib-Stücke von maximal [chunkBytes]
     * Byte (letztes Stück kleiner). Rein: Reihenfolge bleibt, der Empfänger
     * liest einen naiven Bytestrom.
     */
    fun chunkForSocketWrite(frame: ByteArray, chunkBytes: Int = CHUNK_BYTES): List<ByteArray> {
        if (chunkBytes <= 0) throw WearFrameFormatException("CHUNK_INVALID: $chunkBytes <= 0")
        if (frame.isEmpty()) throw WearFrameFormatException("FRAME_EMPTY")
        val pieces = ArrayList<ByteArray>(frame.size / chunkBytes + 1)
        var from = 0
        while (from < frame.size) {
            val to = minOf(from + chunkBytes, frame.size)
            pieces.add(frame.copyOfRange(from, to))
            from = to
        }
        return pieces
    }

    /**
     * Dekodiert EINEN GANZEN Frame (kein Strom) und verlangt die EXAKTE
     * Länge: Bytes nach dem Frame-Ende sind ein klarer Fehler
     * (TRAILING_BYTES) — der Strom-Pfad nutzt [FrameAssembler].
     */
    fun decode(frame: ByteArray): DecodedVoiceFrame {
        val extracted = extractOne(frame)
            ?: throw WearFrameFormatException("TRUNCATED_FRAME: nur ${frame.size} Bytes — Frame unvollständig")
        if (extracted.second.isNotEmpty()) {
            throw WearFrameFormatException("TRAILING_BYTES: ${extracted.second.size} Bytes nach Frame-Ende")
        }
        return extracted.first
    }

    /**
     * Stream-Reassembler für den TCP-Drill: nimmt beliebig kleine/große
     * Socket-Stücke und spricht fertige Frames aus, sobald ein Frame
     * vollständig im Strom liegt. Defensive Grenze: der gepufferte Rest
     * darf [MAX_FRAME_TOTAL] nie überschreiten (klarer Fehler statt
     * ungebremstem Füllen). Nach einem [WearFrameFormatException] ist die
     * Strom-Position verworfen — erst [reset], dann wieder füttern.
     */
    class FrameAssembler {

        private var buffer: ByteArray = ByteArray(0)

        /** Neue Socket-Bytes füttern → fertige Frames (0..n, Strom-Reihenfolge). */
        fun feed(chunk: ByteArray): List<DecodedVoiceFrame> {
            if (chunk.isEmpty()) return emptyList()
            val merged = if (buffer.isEmpty()) chunk.copyOf() else buffer + chunk
            if (merged.size > MAX_FRAME_TOTAL) {
                reset()
                throw WearFrameFormatException("ASSEMBLER_BUFFER_OVER_CAP: ${merged.size} > $MAX_FRAME_TOTAL Bytes")
            }
            buffer = merged
            val frames = ArrayList<DecodedVoiceFrame>()
            while (true) {
                val extracted = extractOne(buffer) ?: break
                frames.add(extracted.first)
                buffer = extracted.second
            }
            return frames
        }

        /** true, solange Bytes auf fehlende Frame-Rest-Bytes warten. */
        fun hasPending(): Boolean = buffer.isNotEmpty()

        /** Verwirft alle gepufferten Bytes (nach Fehler / Neu-Verbindung). */
        fun reset() {
            buffer = ByteArray(0)
        }
    }

    /**
     * Versucht, EINEN Frame vom Kopf des Puffers zu lesen: null = noch
     * unvollständig (wartet), DecodedVoiceFrame + Restpuffer = gelesen.
     * Längen-Verletzungen werfen sofort [WearFrameFormatException].
     */
    private fun extractOne(data: ByteArray): Pair<DecodedVoiceFrame, ByteArray>? {
        if (data.size < HEADER_INT_BYTES) return null
        val idLen = readIntBe(data, 0)
        if (idLen < 0) {
            throw WearFrameFormatException("ID_LENGTH_INVALID: kein gültiges Längen-Präfix (Spiegel-Wert negativ)")
        }
        if (idLen > MAX_FILE_ID_BYTES) {
            throw WearFrameFormatException("ID_LENGTH_OVER_MAX: $idLen > $MAX_FILE_ID_BYTES Bytes")
        }
        val payloadLenAt = HEADER_INT_BYTES + idLen
        if (data.size < payloadLenAt + HEADER_INT_BYTES) return null
        val payloadLen = readIntBe(data, payloadLenAt)
        if (payloadLen < 0) {
            throw WearFrameFormatException("PAYLOAD_LENGTH_INVALID: kein gültiges Längen-Präfix (Spiegel-Wert negativ)")
        }
        if (payloadLen > MAX_FILE_BYTES) {
            throw WearFrameFormatException("PAYLOAD_LENGTH_OVER_MAX: $payloadLen > $MAX_FILE_BYTES Bytes")
        }
        val total = payloadLenAt + HEADER_INT_BYTES + payloadLen
        if (data.size < total) return null
        val fileId = decodeFileId(data, HEADER_INT_BYTES, idLen)
        val payload = data.copyOfRange(payloadLenAt + HEADER_INT_BYTES, total)
        return DecodedVoiceFrame(fileId, payload) to data.copyOfRange(total, data.size)
    }

    private fun writeIntBe(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }

    /** 4-Byte-Big-Endian lesen; Grenze defensiv geprüft (Aufrufer rechnet trotzdem). */
    private fun readIntBe(data: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + HEADER_INT_BYTES > data.size) {
            throw WearFrameFormatException("LENGTH_HEADER_OUT_OF_RANGE: offset=$offset, size=${data.size}")
        }
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }

    /** fileId-Bytes strikt als UTF-8 decodieren (Report statt Ersetzungs-Zeichen). */
    private fun decodeFileId(data: ByteArray, offset: Int, length: Int): String =
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data, offset, length))
                .toString()
        } catch (e: CharacterCodingException) {
            throw WearFrameFormatException("FILE_ID_NOT_UTF8: $length Bytes ab $offset sind kein gültiges UTF-8")
        }
}
