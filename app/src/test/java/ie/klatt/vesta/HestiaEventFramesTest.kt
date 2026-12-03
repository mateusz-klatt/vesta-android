package ie.klatt.vesta

import java.io.IOException
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class HestiaEventFramesTest {
    @Test
    fun readsHestiaEventsAndSkipsKeepalives() {
        val state = """{"type":"state","node":7,"fields":{"switch":true}}"""
        val discovery = """{"type":"discovery_changed"}"""
        val frames = frames(":keepalive\n\ndata: $state\n\n:keepalive\n\ndata: $discovery\n\n")

        assertEquals(state, frames.nextData())
        assertEquals(discovery, frames.nextData())
        assertNull(frames.nextData())
    }

    @Test
    fun joinsCrlfDataLinesAndIgnoresOtherFields() {
        val frames = frames(
            "id: old\r\nretry: 1000\r\n\r\n" +
                "event: ignored\r\ndata: Zażółć\r\n:keepalive\r\ndata:  second\r\nData: ignored\r\n\r\n" +
                "data:\r\n\r\n",
        )

        assertEquals("Zażółć\n second", frames.nextData())
        assertEquals("", frames.nextData())
        assertNull(frames.nextData())
    }

    @Test
    fun discardsAnUnterminatedFrameAtEof() {
        for (incomplete in listOf("data: missing blank line\n", "data: missing newline", "data: missing LF\r")) {
            val frames = frames("data: complete\n\n$incomplete")
            assertEquals("complete", frames.nextData())
            assertNull(frames.nextData())
        }
    }

    @Test
    fun boundsLineBytesForLfAndCrlf() {
        val prefix = "data: "
        val data = "é".repeat((16 * 1024 - prefix.length) / 2)
        for (newline in listOf("\n", "\r\n")) {
            assertEquals(data, frames("$prefix$data$newline$newline").nextData())
            assertThrows(IOException::class.java) { frames("$prefix${data}a$newline$newline").nextData() }
        }
        assertThrows(IOException::class.java) { frames(":" + "a".repeat(16 * 1024 + 1)).nextData() }
    }

    @Test
    fun boundsTheWholeFrameAndResetsBetweenFrames() {
        val prefix = "data: "
        val newline = "\n"
        val data = "a".repeat(16 * 1024 - prefix.length - newline.length)
        val line = "$prefix$data$newline"
        val fullFrame = line.repeat(4) + newline
        val frames = frames(fullFrame + fullFrame)

        assertEquals(List(4) { data }.joinToString(newline), frames.nextData())
        assertEquals(List(4) { data }.joinToString(newline), frames.nextData())
        assertNull(frames.nextData())
        assertThrows(IOException::class.java) { frames(line.repeat(4) + ":\n\n").nextData() }
        assertThrows(IOException::class.java) { frames(line.replace("\n", "\r\n").repeat(4) + "\r\n").nextData() }
    }

    @Test
    fun reportsInvalidUtf8() {
        val input = "data: ".encodeToByteArray() + byteArrayOf(0xC3.toByte(), 0x28) + "\n\n".encodeToByteArray()
        val frames = HestiaEventFrames(input.inputStream())

        assertThrows(CharacterCodingException::class.java) { frames.nextData() }
    }

    @Test
    fun propagatesAClosedSourceReadFailure() {
        val input = object : InputStream() {
            private var closed = false

            override fun close() {
                closed = true
            }

            override fun read(): Int {
                if (closed) throw IOException("Input closed")
                return -1
            }
        }
        val frames = HestiaEventFrames(input)

        input.close()

        assertThrows(IOException::class.java) { frames.nextData() }
    }

    private fun frames(text: String): HestiaEventFrames = HestiaEventFrames(text.byteInputStream())
}
