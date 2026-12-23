package ie.klatt.vesta

import android.content.Context
import android.util.Xml
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.charset.CharacterCodingException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

/** What a clear still owes. Each also covers what the ones before it owe, so of two the later one here counts. */
internal enum class AlarmClearIntent {
    /** Toggle off: whether hestia refused this token stays known. */
    Disable,
    /** Toggle off with a token that carries presence, which hestia still has to unenroll. */
    DisableAndWithdraw,
    /** Sign-out, or the token is gone, and with it everything there was to withdraw or to know about it. */
    Clear,
}

/**
 * Two files, either of which alone says that a clear is owed, whatever it contains, and a third for the rest. Until 2.2
 * all of it was in the `alarm_presence` preferences. Those are never opened again: their loader would replace them with a
 * backup, or with nothing, before this could read them. They are imported once, and deleted only after the import is on disk.
 */
internal class PersistentAlarmClearGate(
    private val marker: File,
    private val independentMarker: File,
    private val state: File,
    private val legacy: File,
    /** Clears the record itself, for a clear owed by the preferences when neither file can be written. */
    private val clearRecord: () -> Boolean = { false },
    private val disk: DurableFiles = DurableFiles,
) : AlarmClearGate {
    constructor(context: Context, clearRecord: () -> Boolean = { false }) : this(
        File(context.noBackupFilesDir, "vesta-alarm-home-clear.v1"),
        File(context.filesDir, "alarm-presence-clear/intent.v1"),
        File(context.filesDir, "alarm-presence-state/state.v1"),
        File(context.applicationInfo.dataDir, "shared_prefs/alarm_presence.xml"),
        clearRecord,
    )

    private val backup = File(legacy.parentFile, "${legacy.name}.bak")
    private val markers = listOf(marker, independentMarker)

    /** Known to be on disk and complete, so that ordinary reads stay off it. */
    private var siblings: Map<String, JsonElement>? = null
    /** Neither marker is on disk. */
    private var unmarked = false
    override val lock get() = StateLock

    override val pending: Boolean get() = synchronized(lock) {
        if (loadSiblings() == null) return@synchronized true
        if (!unmarked) unmarked = markers.all { disk.exists(it) == DurableRead.Missing }
        !unmarked
    }

    override val lostFence: String? get() = sibling("lost_fence")

    override var unrecognizedToken: String?
        get() = sibling("unrecognized_token")
        set(value) { updateSibling("unrecognized_token", value) }

    override fun recordLostFence(id: String?): Boolean = updateSibling("lost_fence", id)

    override fun intent(): AlarmClearIntent? = synchronized(lock) {
        markers.mapNotNull { file ->
            when (val input = disk.read(file, MarkerLimit)) {
                is DurableRead.Ok -> AlarmClearIntent.entries.firstOrNull { it.name == input.value.decodeToString() }
                    ?: AlarmClearIntent.Clear
                else -> null
            }
        }.maxByOrNull(AlarmClearIntent::ordinal)
    }

    override fun record(intent: AlarmClearIntent): Boolean = synchronized(lock) { writeIntent(intent) }

    override fun record(pending: Boolean): Boolean = synchronized(lock) {
        if (pending) return@synchronized writeIntent(AlarmClearIntent.Clear)
        // The preferences may owe a clear of their own.
        if (loadSiblings() == null) return@synchronized false
        unmarked = markers.map { file -> attempt { disk.remove(file) } }.all { it }
        unmarked
    }

    private fun writeIntent(intent: AlarmClearIntent): Boolean {
        unmarked = false
        val bytes = intent.name.encodeToByteArray()
        return markers.map { file -> attempt { disk.write(file, bytes) } }.any { it }
    }

    private fun sibling(name: String): String? = synchronized(lock) {
        (loadSiblings()?.get(name) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
    }

    private fun updateSibling(name: String, value: String?): Boolean = synchronized(lock) {
        val stored = loadSiblings() ?: return@synchronized false
        val updated = if (value == null) stored - name else stored + (name to JsonPrimitive(value))
        if (updated == stored) return@synchronized true
        // Read again after a failure, which may have stored either one.
        siblings = updated.takeIf { checkpoint(Complete, it) }
        siblings != null
    }

    /** @return null while the state cannot be read or the import cannot finish. Nothing is written over either. */
    private fun loadSiblings(): Map<String, JsonElement>? = siblings ?: readState().also { siblings = it }

    private fun readState(): Map<String, JsonElement>? {
        val imported = when (val input = disk.read(state, StateLimit)) {
            is DurableRead.Ok -> {
                val root = decodeState(input.value) ?: return null
                val stored = root["siblings"] as? JsonObject ?: return null
                if (!attempt { disk.verify(state) }) return null
                when (root["phase"]) {
                    JsonPrimitive(Complete) -> return stored
                    JsonPrimitive(Imported) -> stored
                    else -> return null
                }
            }
            DurableRead.Missing -> importPreferences() ?: return null
            else -> return null
        }
        val removed = attempt {
            disk.remove(legacy)
            disk.remove(backup)
        }
        return imported.takeIf { removed && checkpoint(Complete, it) }
    }

    private fun importPreferences(): Map<String, JsonElement>? {
        // A backup is there only while a write of the preferences is unfinished, and then it is the valid one.
        val source = when (val candidate = disk.read(backup, StateLimit)) {
            DurableRead.Missing -> disk.read(legacy, StateLimit)
            else -> candidate
        }
        val data = when (source) {
            DurableRead.Missing -> emptyMap()
            is DurableRead.Ok -> decodeLegacy(source.value) ?: return null
            else -> return null
        }
        when (data[ClearPending]) {
            null, JsonPrimitive(false) -> Unit
            JsonPrimitive(true) -> if (!writeIntent(AlarmClearIntent.Clear) && !clearRecord()) return null
            else -> return null
        }
        return (data - ClearPending).takeIf { checkpoint(Imported, it) }
    }

    private fun checkpoint(phase: String, siblings: Map<String, JsonElement>): Boolean = attempt {
        val body = buildJsonObject {
            put("phase", phase)
            put("siblings", JsonObject(siblings))
        }
        disk.write(state, body.toString().encodeToByteArray())
    }

    private fun decodeState(bytes: ByteArray): JsonObject? = try {
        if (bytes.size > StateLimit) null else Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
    } catch (_: SerializationException) {
        null
    } catch (_: CharacterCodingException) {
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
                    put("value", JsonArray(items))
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

    private fun typed(type: String, value: String): JsonElement =
        if (type == "string") {
            JsonPrimitive(value)
        } else {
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
        const val ClearPending = "clear_pending"
        const val Imported = "Imported"
        const val Complete = "Complete"
        const val StateLimit = 1024 * 1024
        const val MarkerLimit = 64
        val StateLock = Any()
    }
}
