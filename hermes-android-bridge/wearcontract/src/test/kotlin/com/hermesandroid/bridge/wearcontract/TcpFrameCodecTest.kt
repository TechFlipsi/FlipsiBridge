package com.hermesandroid.bridge.wearcontract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * TCP-Frame-Regeln (Design-SSOT §3/§6): Frame-Roundtrip, Split-Chunk-
 * Reassembly über den Stream-Assembler, kaputte Längen → klarer Fehler.
 * Drahtformat: [idLen int32 BE][fileId UTF-8][payloadLen int32 BE][payload].
 */
class TcpFrameCodecTest {

    private fun beInt(value: Int) = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte(),
    )

    private fun rawFrame(id: ByteArray, payload: ByteArray) = beInt(id.size) + id + beInt(payload.size) + payload

    private fun expectFrameFailure(contains: String, code: () -> Unit) {
        try {
            code()
            fail("erwartete WearFrameFormatException fehlt ($contains)")
        } catch (e: TcpFrameCodec.WearFrameFormatException) {
            assertTrue("message '${e.message}' enthaelt nicht '$contains'", e.message!!.contains(contains))
        }
    }

    @Test
    fun `roundtrip leere payload`() {
        val frame = TcpFrameCodec.encode("s-1", ByteArray(0))
        val decoded = TcpFrameCodec.decode(frame)
        assertEquals("s-1", decoded.fileId)
        assertTrue(decoded.payload.isEmpty())
    }

    @Test
    fun `roundtrip grosse payload ueber chunk-grenze`() {
        val payload = ByteArray(200_000) { (it % 251).toByte() }
        val decoded = TcpFrameCodec.decode(TcpFrameCodec.encode("s-2", payload))
        assertEquals("s-2", decoded.fileId)
        assertTrue(decoded.payload.contentEquals(payload))
    }

    @Test
    fun `chunks bleiben unter grenze und ergeben zusammengesetzt das frame`() {
        val frame = TcpFrameCodec.encode("s-3", ByteArray(150_000) { (it % 251).toByte() })
        val pieces = TcpFrameCodec.chunkForSocketWrite(frame)
        assertTrue("mindestens 3 Stuecke", pieces.size >= 3)
        for (piece in pieces) {
            assertTrue(piece.size <= TcpFrameCodec.CHUNK_BYTES)
        }
        val joined = pieces.reduce { acc, cur -> acc + cur }
        assertTrue(joined.contentEquals(frame))
    }

    @Test
    fun `assembler reassembliert 1-byte-gefuetterte fragmente`() {
        val frame = TcpFrameCodec.encode("s-4", ByteArray(70_000) { (it % 113).toByte() })
        val payloadFrom = 2 * 4 + "s-4".toByteArray(Charsets.UTF_8).size
        val assembler = TcpFrameCodec.FrameAssembler()
        var pos = 0
        var step = 0
        val decoded = ArrayList<TcpFrameCodec.DecodedVoiceFrame>()
        while (pos < frame.size) {
            val n = 1 + (step % 13)
            val to = minOf(pos + n, frame.size)
            decoded.addAll(assembler.feed(frame.copyOfRange(pos, to)))
            pos = to
            step++
        }
        assertEquals(1, decoded.size)
        assertEquals("s-4", decoded.first().fileId)
        assertTrue(decoded.first().payload.contentEquals(frame.copyOfRange(payloadFrom, frame.size)))
        assertFalse(assembler.hasPending())
    }

    @Test
    fun `assembler spricht mehrere frames im strom aus`() {
        val f1 = TcpFrameCodec.encode("s-5", "hallo".toByteArray())
        val f2 = TcpFrameCodec.encode("s-6", ByteArray(100) { (it % 7).toByte() })
        val assembler = TcpFrameCodec.FrameAssembler()
        val decoded = assembler.feed(f1 + f2)
        assertEquals(2, decoded.size)
        assertEquals("s-5", decoded[0].fileId)
        assertEquals("s-6", decoded[1].fileId)
        assertEquals(5, decoded[0].payload.size)
        assertEquals(100, decoded[1].payload.size)
    }

    @Test
    fun `verkuerzter frame wartet im assembler ohne voreilige ausgabe`() {
        val full = TcpFrameCodec.encode("s-7", "x".toByteArray())
        val assembler = TcpFrameCodec.FrameAssembler()
        assertTrue(assembler.feed(full.copyOfRange(0, full.size - 3)).isEmpty())
        assertTrue(assembler.hasPending())
        val decoded = assembler.feed(full.copyOfRange(full.size - 3, full.size))
        assertEquals(1, decoded.size)
        assertEquals("s-7", decoded.first().fileId)
        assertFalse(assembler.hasPending())
    }

    @Test
    fun `assembler erkennt mehrere frames nach fragmentierung in strom-reihenfolge`() {
        val f1 = TcpFrameCodec.encode("s-8", ByteArray(65_000) { (it % 11).toByte() })
        val f2 = TcpFrameCodec.encode("s-9", ByteArray(0))
        val stream = f1 + f2
        val assembler = TcpFrameCodec.FrameAssembler()
        var emitted = 0
        var pos = 0
        var step = 0
        var last: TcpFrameCodec.DecodedVoiceFrame? = null
        while (pos < stream.size) {
            val n = if (step % 2 == 0) 33_333 else 65_536
            val to = minOf(pos + n, stream.size)
            val frames = assembler.feed(stream.copyOfRange(pos, to))
            emitted += frames.size
            if (frames.isNotEmpty()) last = frames.last()
            pos = to
            step++
        }
        assertEquals(2, emitted)
        assertEquals("s-9", last?.fileId)
    }

    @Test
    fun `id-laenge ueber maximum wirft klarer fehler`() {
        val frame = TcpFrameCodec.encode("s-10", ByteArray(0))
        frame[0] = 0x00
        frame[1] = 0x00
        frame[2] = ((TcpFrameCodec.MAX_FILE_ID_BYTES + 1) ushr 8).toByte()
        frame[3] = ((TcpFrameCodec.MAX_FILE_ID_BYTES + 1) and 0xFF).toByte()
        val assembler = TcpFrameCodec.FrameAssembler()
        expectFrameFailure("ID_LENGTH_OVER_MAX") {
            assembler.feed(frame)
        }
        assembler.reset()
    }

    @Test
    fun `payload-laenge ueber maximum wirft klarer fehler`() {
        val bad = rawFrame("ab".toByteArray(), ByteArray(0)).let {
            byteArrayOf(
                it[0], it[1], it[2], it[3],
                it[4], it[5],
                ((TcpFrameCodec.MAX_FILE_BYTES + 1) ushr 24).toByte(),
                ((TcpFrameCodec.MAX_FILE_BYTES + 1) ushr 16).toByte(),
                ((TcpFrameCodec.MAX_FILE_BYTES + 1) ushr 8).toByte(),
                ((TcpFrameCodec.MAX_FILE_BYTES + 1) and 0xFF).toByte(),
            )
        }
        expectFrameFailure("PAYLOAD_LENGTH_OVER_MAX") {
            TcpFrameCodec.FrameAssembler().feed(bad)
        }
    }

    @Test
    fun `negatives laengen-praefix wirft klarer fehler`() {
        val bad = byteArrayOf(
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0x00, 0x00, 0x00, 0x00,
        )
        expectFrameFailure("ID_LENGTH_INVALID") {
            TcpFrameCodec.FrameAssembler().feed(bad)
        }
    }

    @Test
    fun `decode verhaengt trailing bytes fehler`() {
        val frame = TcpFrameCodec.encode("s-11", "abc".toByteArray())
        expectFrameFailure("TRAILING_BYTES") {
            TcpFrameCodec.decode(frame + 0x00)
        }
    }

    @Test
    fun `nicht-utf8 fileid wirft klarer fehler`() {
        val bad = rawFrame(byteArrayOf(0xFF.toByte(), 0xFF.toByte()), ByteArray(0))
        expectFrameFailure("FILE_ID_NOT_UTF8") {
            TcpFrameCodec.decode(bad)
        }
    }

    @Test
    fun `encode verweigert leere und zu lange fileid`() {
        expectFrameFailure("FILE_ID_EMPTY") {
            TcpFrameCodec.encode("", ByteArray(1))
        }
        expectFrameFailure("FILE_ID_TOO_LONG") {
            TcpFrameCodec.encode("a".repeat(300), ByteArray(1))
        }
    }

    @Test
    fun `decodiertes equals ist inhalts-fair`() {
        val a = TcpFrameCodec.encode("s-12", byteArrayOf(1, 2, 3))
        val b = TcpFrameCodec.encode("s-12", byteArrayOf(1, 2, 3))
        assertEquals(TcpFrameCodec.decode(a), TcpFrameCodec.decode(b))
    }
}
