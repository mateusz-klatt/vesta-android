package ie.klatt.vesta

import android.content.Context
import android.util.Xml
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

internal enum class AlarmClearIntent {
    Clear, Disable, DisableAndWithdraw,
}

/** The state checkpoint owns the old SharedPreferences files until the import completes. */
internal class PersistentAlarmClearGate(
    private val marker: File,
    private val independentMarker: File,
    private val state: File,
    private val legacy: File,
    private val safeLegacyClear: () -> Boolean = { false },
) : AlarmClearGate {
    constructor(context: Context, safeLegacyClear: () -> Boolean = { false }) : this(
        File(context.noBackupFilesDir, "vesta-alarm-home-clear.v1"),
        File(context.filesDir, "alarm-presence-clear/intent.v1"),
        File(context.filesDir, "alarm-presence-state/state.v1"),
        File(context.applicationInfo.dataDir, "shared_prefs/alarm_presence.xml"),
        safeLegacyClear,
    )

    private val backup = File(legacy.parentFile, "${legacy.name}.bak")
    override val lock get() = StateLock

    override val pending: Boolean get() = synchronized(lock) {
        val initialized = initialize() != null
        !initialized || markers.any { DurableFiles.exists(it) != DurableRead.Missing }
    }

    override val lostFence: String? get() = sibling("lost_fence")

    override var unrecognizedToken: String?
        get() = sibling("unrecognized_token")
        set(value) { updateSibling("unrecognized_token", value) }

    override fun recordLostFence(id: String?): Boolean = updateSibling("lost_fence", id)

    override fun intent(): AlarmClearIntent? = synchronized(lock) {
        markers.mapNotNull { file ->
            when (val input = DurableFiles.read(file, MarkerLimit)) {
                is DurableRead.Ok -> AlarmClearIntent.entries.firstOrNull { it.name == input.value.decodeToString() }
                    ?: AlarmClearIntent.Clear
                else -> null
            }
        }.maxByOrNull(AlarmClearIntent::ordinal)
    }

    override fun record(intent: AlarmClearIntent): Boolean = synchronized(lock) { writeIntent(intent) }

    override fun record(pending: Boolean): Boolean = synchronized(lock) {
        if (pending) return@synchronized writeIntent(AlarmClearIntent.Clear)
        if (initialize() == null) return@synchronized false
        markers.map { file -> attempt { DurableFiles.remove(file) } }.all { it }
    }

    private val markers get() = listOf(marker, independentMarker)

    private fun writeIntent(intent: AlarmClearIntent): Boolean = markers.map { file ->
        val bytes = intent.name.encodeToByteArray()
        attempt {
            when (val current = DurableFiles.read(file, MarkerLimit)) {
                is DurableRead.Ok -> if (current.value.contentEquals(bytes)) {
                    DurableFiles.verify(file)
                    return@attempt
                }
                else -> Unit
            }
            DurableFiles.write(file, bytes)
        }
    }.any { it }

    private fun sibling(name: String): String? = synchronized(lock) {
        val value = initialize()?.get(name) as? JsonPrimitive
        value?.takeIf(JsonPrimitive::isString)?.content
    }

    private fun updateSibling(name: String, value: String?): Boolean = synchronized(lock) {
        val siblings = initialize() ?: return@synchronized false
        val updated = siblings.toMutableMap()
        if (value == null) updated.remove(name) else updated[name] = JsonPrimitive(value)
        checkpoint("Complete", updated)
    }

    private fun initialize(): Map<String, JsonElement>? {
        val siblings = when (val input = DurableFiles.read(state, StateLimit)) {
            is DurableRead.Ok -> {
                val root = decodeState(input.value) ?: return null
                val imported = root["siblings"] as? JsonObject ?: return null
                if (!attempt { DurableFiles.verify(state) }) return null
                when (root["phase"]) {
                    JsonPrimitive("Complete") -> return imported
                    JsonPrimitive("Imported") -> imported
                    else -> return null
                }
            }
            DurableRead.Missing -> {
                val authoritative = when (val candidate = DurableFiles.read(backup, StateLimit)) {
                    DurableRead.Missing -> DurableFiles.read(legacy, StateLimit)
                    else -> candidate
                }
                val data = when (authoritative) {
                    DurableRead.Missing -> emptyMap()
                    is DurableRead.Ok -> decodeLegacy(authoritative.value) ?: return null
                    else -> return null
                }
                when (data["clear_pending"]) {
                    null, JsonPrimitive(false) -> Unit
                    JsonPrimitive(true) -> if (!writeIntent(AlarmClearIntent.Clear) && !safeLegacyClear()) return null
                    else -> return null
                }
                val imported = data - "clear_pending"
                if (!checkpoint("Imported", imported)) return null
                imported
            }
            else -> return null
        }
        if (!attempt {
            DurableFiles.remove(legacy)
            DurableFiles.remove(backup)
        }) return null
        return siblings.takeIf { checkpoint("Complete", it) }
    }

    private fun checkpoint(phase: String, siblings: Map<String, JsonElement>): Boolean = attempt {
        val body = buildJsonObject {
            put("phase", phase)
            put("siblings", JsonObject(siblings))
        }
        DurableFiles.write(state, body.toString().encodeToByteArray())
    }

    private fun decodeState(bytes: ByteArray): JsonObject? = try {
        if (bytes.size > StateLimit) null else Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
    } catch (_: SerializationException) {
        null
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }

    private fun decodeLegacy(bytes: ByteArray): Map<String, JsonElement>? {
        if (bytes.size > StateLimit) return null
        return try {
            val parser = Xml.newPullParser().apply { setInput(ByteArrayInputStream(bytes), null) }
            parser.nextContent()
            parser.require(XmlPullParser.START_TAG, "", "map")
            if (parser.attributeCount != 0) return null
            val result = linkedMapOf<String, JsonElement>()
            while (parser.nextContent() == XmlPullParser.START_TAG) {
                val name = parser.getAttributeValue("", "name") ?: return null
                val type = parser.name
                val value = parser.readValue(type, "name") ?: return null
                if (result.put(name, value) != null) return null
            }
            parser.require(XmlPullParser.END_TAG, "", "map")
            if (parser.nextContent() != XmlPullParser.END_DOCUMENT) return null
            result
        } catch (_: XmlPullParserException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun XmlPullParser.nextContent(): Int {
        while (true) {
            when (val event = nextToken()) {
                XmlPullParser.DOCDECL -> throw XmlPullParserException("Unexpected document declaration")
                XmlPullParser.COMMENT, XmlPullParser.PROCESSING_INSTRUCTION, XmlPullParser.IGNORABLE_WHITESPACE -> Unit
                XmlPullParser.TEXT -> if (!isWhitespace) return event
                else -> return event
            }
        }
    }

    private fun XmlPullParser.readValue(type: String, nameAttribute: String?): JsonElement? {
        val expectedAttributes = listOfNotNull(nameAttribute)
        fun attributes(expected: List<String>) =
            (0 until attributeCount).map { getAttributeName(it) }.sorted() == expected.sorted()
        return when (type) {
            "string" -> {
                if (!attributes(expectedAttributes)) return null
                typed(type, nextText())
            }
            "set" -> {
                if (!attributes(expectedAttributes)) return null
                val items = mutableListOf<JsonElement>()
                while (nextContent() == XmlPullParser.START_TAG) {
                    if (name != "string") return null
                    items += readValue("string", null) ?: return null
                }
                require(XmlPullParser.END_TAG, "", type)
                if (items.distinct().size != items.size) return null
                buildJsonObject {
                    put("type", type)
                    put("value", kotlinx.serialization.json.JsonArray(items))
                }
            }
            "int", "long", "float", "boolean" -> {
                if (!attributes(expectedAttributes + "value")) return null
                val raw = getAttributeValue("", "value") ?: return null
                if (nextContent() != XmlPullParser.END_TAG) return null
                require(XmlPullParser.END_TAG, "", type)
                when (type) {
                    "int" -> raw.toIntOrNull()?.let { typed(type, raw) }
                    "long" -> raw.toLongOrNull()?.let { typed(type, raw) }
                    "float" -> raw.toFloatOrNull()?.let { typed(type, raw) }
                    else -> raw.toBooleanStrictOrNull()?.let(::JsonPrimitive)
                }
            }
            else -> null
        }
    }

    private fun typed(type: String, value: String): JsonElement = if (type == "string") JsonPrimitive(value) else {
        buildJsonObject {
            put("type", type)
            put("value", value)
        }
    }

    private fun attempt(action: () -> Unit): Boolean = try {
        action()
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private companion object {
        const val StateLimit = 1024 * 1024
        const val MarkerLimit = 64
        val StateLock = Any()
    }
}
