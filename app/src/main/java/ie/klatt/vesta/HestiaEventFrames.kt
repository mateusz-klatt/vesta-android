package ie.klatt.vesta

import java.io.IOException
import java.io.InputStream

/**
 * Reads the data in Hestia's blank-line-delimited SSE frames.
 * The caller owns the source and closes it to stop a pending read.
 */
internal class HestiaEventFrames(private val input: InputStream) {
    private val line = ByteArray(MaxLineBytes + 1) // Extra space for CR in CRLF.

    /** Returns null at EOF, discarding any frame that did not end with a blank line. */
    fun nextData(): String? {
        val data = StringBuilder()
        var hasData = false
        var frameBytes = 0
        while (true) {
            val wireLength = readLine() ?: return null
            val length = when {
                wireLength > 0 && line[wireLength - 1] == '\r'.code.toByte() -> wireLength - 1
                else -> wireLength
            }
            if (length == 0) {
                if (hasData) return data.toString()
                frameBytes = 0
                continue
            }
            frameBytes += wireLength + 1
            if (frameBytes > MaxFrameBytes) throw IOException("Hestia event frame exceeds its size limit")

            val field = line.decodeToString(endIndex = length, throwOnInvalidSequence = true)
            if (field.substringBefore(':') == "data") {
                if (hasData) data.append('\n')
                data.append(field.substringAfter(':', "").removePrefix(" "))
                hasData = true
            }
        }
    }

    private fun readLine(): Int? {
        var length = 0
        while (true) {
            val byte = input.read()
            if (byte == -1) return null
            if (byte == '\n'.code) return length
            val limit = if (byte == '\r'.code) line.size else MaxLineBytes
            if (length >= limit) throw IOException("Hestia event line exceeds its size limit")
            line[length++] = byte.toByte()
        }
    }

    private companion object {
        const val MaxLineBytes = 16 * 1024
        const val MaxFrameBytes = 64 * 1024
    }
}
