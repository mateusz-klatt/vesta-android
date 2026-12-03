package ie.klatt.vesta

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.CharacterCodingException
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class HestiaRequest(
    val origin: HestiaOrigin,
    val method: String,
    val path: String,
    val bearerToken: String? = null,
    val body: String? = null,
)

internal class HestiaResponse(val status: Int, val body: String = "")

internal fun interface HestiaTransport {
    suspend fun execute(request: HestiaRequest): HestiaResponse
}

internal class HttpsHestiaTransport(
    private val openConnection: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
) : HestiaTransport {
    override suspend fun execute(request: HestiaRequest): HestiaResponse = withContext(Dispatchers.IO) {
        try {
            executeBlocking(request)
        } catch (_: CharacterCodingException) {
            throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        } catch (_: IOException) {
            throw HestiaFailure(HestiaFailureKind.Network)
        }
    }

    private fun executeBlocking(request: HestiaRequest): HestiaResponse {
        val connection = openConnection(request.origin.url(request.path))
        try {
            connection.requestMethod = request.method
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = TimeoutMillis
            connection.readTimeout = TimeoutMillis
            connection.setRequestProperty("Accept", "application/json")
            request.bearerToken?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            request.body?.encodeToByteArray()?.let { bytes ->
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) return HestiaResponse(status)

            val bytes = connection.inputStream.use { it.readNBytes(MaxResponseBytes + 1) }
            if (bytes.size > MaxResponseBytes) {
                throw HestiaFailure(HestiaFailureKind.InvalidResponse)
            }
            return HestiaResponse(status, bytes.decodeToString(throwOnInvalidSequence = true))
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val TimeoutMillis = 10_000
        const val MaxResponseBytes = 2 * 1024 * 1024
    }
}
