package ie.klatt.vesta

import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response

internal fun interface HestiaEventSource {
    /**
     * Emits once when the stream connects and again after live events, with the devices whose state they report.
     * Events that arrive while the consumer is busy come together, and no device among them is lost.
     */
    fun updates(origin: HestiaOrigin, bearerToken: String?): Flow<Set<String>>
}

/** `alarm` live events from `/api/events`, negotiated with [HestiaAlarmEventsContract]. */
internal fun interface HestiaAlarmEventSource {
    /** Emits once when the stream connects and again for each `alarm` frame. */
    fun alarms(origin: HestiaOrigin, bearerToken: String): Flow<Unit>
}

internal class HttpsHestiaEventSource(
    private val callFactory: Call.Factory = streamClient,
) : HestiaEventSource, HestiaAlarmEventSource {
    override fun updates(origin: HestiaOrigin, bearerToken: String?): Flow<Set<String>> = flow {
        // The stream only keeps its latest signal, so the devices are collected beside it.
        val changed = AtomicReference(emptySet<String>())
        stream(origin, bearerToken, null) { data ->
            changedDevice(data)?.let { node -> changed.updateAndGet { it + node } }
            true
        }.collect { emit(changed.getAndSet(emptySet())) }
    }

    override fun alarms(origin: HestiaOrigin, bearerToken: String): Flow<Unit> =
        stream(origin, bearerToken, HestiaAlarmEventsContract, ::isAlarmLiveEvent)

    private fun stream(
        origin: HestiaOrigin,
        bearerToken: String?,
        contractVersion: String?,
        accept: (String) -> Boolean,
    ): Flow<Unit> = callbackFlow {
        val request = Request.Builder()
            .url(origin.url("/api/events"))
            .header("Accept", "text/event-stream")
        bearerToken?.let { request.header("Authorization", "Bearer $it") }
        contractVersion?.let { request.header("X-Hestia-Contract-Version", it) }
        val call = callFactory.newCall(request.build())
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                close(HestiaFailure(HestiaFailureKind.Network))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        it.requireEventStream()
                        // The live connection queues events while the consumer reads discovery.
                        trySend(Unit)
                        val frames = HestiaEventFrames(it.body.byteStream())
                        while (true) {
                            val data = frames.nextData() ?: break
                            if (accept(data) && trySend(Unit).isClosed) break
                        }
                    }
                    close()
                } catch (_: IOException) {
                    close(HestiaFailure(HestiaFailureKind.Network))
                } catch (failure: HestiaFailure) {
                    close(failure)
                }
            }
        })
        awaitClose { call.cancel() }
    }.buffer(Channel.CONFLATED)

    private fun Response.requireEventStream() {
        when (code) {
            HttpURLConnection.HTTP_OK -> Unit
            HttpURLConnection.HTTP_UNAUTHORIZED -> throw HestiaFailure(HestiaFailureKind.Unauthorized)
            HttpURLConnection.HTTP_FORBIDDEN -> throw HestiaFailure(HestiaFailureKind.Forbidden)
            in 300..399 -> throw HestiaFailure(HestiaFailureKind.Redirect)
            else -> throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        }
        val contentType = body.contentType()
        if (contentType?.type != "text" || contentType.subtype != "event-stream") {
            throw HestiaFailure(HestiaFailureKind.InvalidResponse)
        }
    }

    private companion object {
        val streamClient = HttpsHestiaTransport.defaultClient.newBuilder()
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }
}

/** The device that a `state` live event is about, keyed as in discovery, or null for any other data frame. */
internal fun changedDevice(data: String): String? {
    val event = try {
        Json.parseToJsonElement(data) as? JsonObject
    } catch (_: SerializationException) {
        null
    } ?: return null
    val type = event["type"] as? JsonPrimitive
    val node = event["node"] as? JsonPrimitive
    if (type?.isString != true || type.content != "state" || node == null || node.isString) return null
    return node.intOrNull?.toString()
}
