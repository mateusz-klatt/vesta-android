package ie.klatt.vesta

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The import of the `alarm_presence` preferences that version 2.2 kept. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class AlarmPresenceStateTest {
    @get:Rule val folder = TemporaryFolder()

    private lateinit var directory: File
    private val disk = FaultyDisk()
    private val markers get() = listOf(File(directory, "marker"), File(directory, "independent/intent"))
    private val state get() = File(directory, "state/state")
    private val primary get() = File(directory, "shared_prefs/alarm_presence.xml")
    private val backup get() = File(directory, "shared_prefs/alarm_presence.xml.bak")

    @Before
    fun newPhone() {
        directory = folder.newFolder()
        File(directory, "shared_prefs").mkdir()
        disk.heal()
    }

    /** Each one is the next process. */
    private fun gate(clearRecord: () -> Boolean = { false }) =
        PersistentAlarmClearGate(markers[0], markers[1], state, primary, clearRecord, disk)

    @Test
    fun aPhoneWithoutPreferencesStartsClear() {
        val gate = gate()
        assertFalse(gate.pending)
        assertNull(gate.intent())
        assertNull(gate.lostFence)
        assertTrue(gate.recordLostFence("synthetic-fence"))
        gate.unrecognizedToken = "synthetic-marker"
        assertEquals("synthetic-fence", gate().lostFence)
        assertEquals("synthetic-marker", gate().unrecognizedToken)
        assertTrue(gate.recordLostFence(null))
        assertNull(gate().lostFence)
        assertEquals("synthetic-marker", gate().unrecognizedToken)
    }

    @Test
    fun aBackupIsTheOneToImportWhateverThePrimarySays() {
        primary.writeText(preferences("""<string name="lost_fence">primary</string>"""))
        backup.writeText(
            preferences(
                """<boolean name="clear_pending" value="true" /><string name="lost_fence">backup</string>
                   <string name="unrecognized_token">synthetic-token</string>""",
            ),
        )
        // It cannot be read yet: the primary is no substitute, and nothing may be written meanwhile.
        for (step in listOf(DiskStep.Read)) {
            disk.refuse(step) { it == backup }
            val blocked = gate()
            assertTrue(blocked.pending)
            assertNull(blocked.intent())
            assertNull(blocked.lostFence)
            assertFalse(blocked.recordLostFence("synthetic-other"))
            assertFalse(blocked.record(false))
            assertFalse(state.exists())
            assertTrue(primary.exists() && backup.exists())
        }
        // Nor does it need a primary that can be read.
        disk.refuse(DiskStep.Read) { it == primary }
        val gate = gate()
        assertTrue(gate.pending)
        assertEquals(AlarmClearIntent.Clear, gate.intent())
        assertEquals("backup", gate.lostFence)
        assertEquals("synthetic-token", gate.unrecognizedToken)
        assertFalse(primary.exists() || backup.exists())
        assertTrue(gate.record(false))
        assertFalse(gate().pending)
    }

    @Test
    fun aPrimaryIsImportedOnlyWhenNoBackupIsThere() {
        primary.writeText(preferences("""<string name="lost_fence">primary</string>"""))
        disk.refuse(DiskStep.Read) { it == primary }
        assertTrue(gate().pending)
        assertTrue(primary.exists())
        disk.heal()
        assertFalse(gate().pending)
        assertEquals("primary", gate().lostFence)
    }

    @Test
    fun whatCannotBeUnderstoodIsLeftAloneAndKeepsReportingMasked() {
        val invalid = listOf(
            "", "not xml", "<map>", "<list />", """<map version="1" />""", """<map /><map />""",
            preferences("""<string name="clear_pending">true</string>"""),
            preferences("""<boolean name="clear_pending" value="1" />"""),
            preferences("""<boolean name="clear_pending" />"""),
            preferences("""<boolean value="true" />"""),
            preferences("""<int name="count" value="x" />"""),
            preferences("""<double name="count" value="1" />"""),
            preferences("""<string name="twice">a</string><string name="twice">b</string>"""),
            preferences("""<string name="extra" value="x">a</string>"""),
            preferences("""<set name="set"><int name="count" value="1" /></set>"""),
            preferences("stray text"),
            preferences("""<set name="set" extra="x"><string>a</string></set>"""),
            preferences("""<set name="set"><string name="x">a</string></set>"""),
            preferences("""<set name="set"><string>a</string><string>a</string></set>"""),
            preferences("""<long name="long" value="x" />"""),
            preferences("""<float name="float" value="x" />"""),
            preferences("""<int name="int" value="1"><string>a</string></int>"""),
            preferences("""<string name="long">${"a".repeat(1024 * 1024)}</string>"""),
            """<!DOCTYPE map [<!ENTITY synthetic "x">]><map><string name="lost_fence">&synthetic;</string></map>""",
        )
        for (body in invalid) {
            primary.writeText(body)
            val gate = gate()
            assertTrue(body, gate.pending)
            assertFalse(body, gate.recordLostFence("synthetic-fence"))
            assertEquals(body, primary.readText())
            assertFalse(body, state.exists())
        }
    }

    @Test
    fun everyOtherPreferenceKeepsItsValueAndType() {
        primary.writeText(
            preferences(
                """<string name="lost_fence">synthetic &amp; fence</string><int name="int" value="-3" />
                   <long name="long" value="9007199254740993" /><float name="float" value="1.5" />
                   <boolean name="flag" value="false" /><set name="set"><string>a</string><string>b</string></set>
                   <boolean name="clear_pending" value="false" />""",
            ),
        )
        assertFalse(gate().pending)
        assertEquals("synthetic & fence", gate().lostFence)
        assertTrue(gate().recordLostFence(null))
        assertEquals(
            Json.parseToJsonElement(
                """{"int":{"type":"int","value":"-3"},"long":{"type":"long","value":"9007199254740993"},
                    "float":{"type":"float","value":"1.5"},"flag":false,"set":{"type":"set","value":["a","b"]}}""",
            ),
            (Json.parseToJsonElement(state.readText()) as JsonObject)["siblings"],
        )
    }

    @Test
    fun commentsMeanNothingAndAPreferenceOfAnotherTypeIsNotTakenForAFence() {
        primary.writeText(
            preferences("""<!-- synthetic --><int name="lost_fence" value="1" /><string name="unrecognized_token">kept</string>"""),
        )
        assertFalse(gate().pending)
        assertNull(gate().lostFence)
        assertEquals("kept", gate().unrecognizedToken)
    }

    @Test
    fun anInterruptedImportNeverLosesTheOwedClearOrTheRest() {
        val steps = listOf<Pair<DiskStep, (File) -> Boolean>>(
            DiskStep.Write to { it == markers[0] },
            DiskStep.Write to { it == markers[1] },
            DiskStep.Write to { it == state },
            DiskStep.Remove to { it == primary },
            DiskStep.Remove to { it == backup },
            DiskStep.Verify to { it == state },
        )
        for ((step, target) in steps) for (fault in DiskFault.entries) {
            newPhone()
            backup.writeText(
                preferences("""<boolean name="clear_pending" value="true" /><string name="lost_fence">backup</string>"""),
            )
            primary.writeText(preferences(""))
            disk.once(fault, step, target)
            repeat(2) {
                try {
                    assertTrue(gate().pending)
                } catch (_: ProcessDeath) {
                    // The next process goes on from there.
                }
            }
            val next = gate()
            assertTrue("$step $fault", next.pending)
            assertEquals("$step $fault", AlarmClearIntent.Clear, next.intent())
            assertEquals("$step $fault", "backup", next.lostFence)
            assertFalse(primary.exists() || backup.exists())
            assertTrue(state.readText().contains("Complete"))
        }
    }

    @Test
    fun preferencesThatComeBackAfterTheImportAreIgnored() {
        primary.writeText(preferences("""<string name="lost_fence">first</string>"""))
        assertFalse(gate().pending)
        primary.writeText(preferences("""<boolean name="clear_pending" value="true" />"""))
        assertFalse(gate().pending)
        assertEquals("first", gate().lostFence)
    }

    @Test
    fun anOwedClearNeedsANoteOrAClearedRecordBeforeThePreferencesGo() {
        primary.writeText(preferences("""<boolean name="clear_pending" value="true" />"""))
        disk.refuse(DiskStep.Write) { it in markers }
        var cleared = false
        var asked = 0
        val clear = { asked++; cleared }
        assertTrue(gate(clear).pending)
        assertEquals(1, asked)
        assertTrue(primary.exists())
        cleared = true
        assertFalse(gate(clear).pending)
        assertFalse(primary.exists())
    }

    @Test
    fun aDamagedStateFileIsNotStartedOver() {
        for (body in listOf("not json", "[]", """{"phase":"Complete"}""", """{"phase":"Other","siblings":{}}""")) {
            checkNotNull(state.parentFile).mkdirs()
            state.writeText(body)
            assertTrue(gate().pending)
            assertFalse(gate().recordLostFence("synthetic-fence"))
            assertFalse(gate().record(false))
            assertEquals(body, state.readText())
        }
        state.writeBytes(byteArrayOf(0xC3.toByte(), 0x28))
        assertTrue(gate().pending)
        state.writeText("""{"phase":"Complete","siblings":{"lost_fence":"${"a".repeat(1024 * 1024)}"}}""")
        assertTrue(gate().pending)
        disk.refuse(DiskStep.Read) { it == state }
        assertTrue(gate().pending)
    }

    @Test
    fun aMarkerOfAnEarlierVersionOwesAClearWhateverItHolds() {
        for (body in listOf("", "unknown")) {
            markers[0].writeText(body)
            assertTrue(gate().pending)
            assertEquals(AlarmClearIntent.Clear, gate().intent())
        }
        assertTrue(gate().record(AlarmClearIntent.DisableAndWithdraw))
        assertEquals(AlarmClearIntent.DisableAndWithdraw, gate().intent())
        // One that cannot be removed keeps it owed.
        disk.refuse(DiskStep.Remove) { it == markers[1] }
        val gate = gate()
        assertFalse(gate.record(false))
        assertTrue(gate.pending)
        disk.heal()
        assertTrue(gate.record(false))
        assertFalse(gate.pending)
    }

    @Test
    fun aSignOutCountsMoreThanAnEarlierOptOutEvenIfOnlyOneNoteOfItIsWritten() {
        for (refused in markers) for (earlier in AlarmClearIntent.entries - AlarmClearIntent.Clear) {
            assertTrue(gate().record(earlier))
            disk.refuse(DiskStep.Write) { it == refused }
            assertTrue(gate().record(AlarmClearIntent.Clear))
            disk.heal()
            assertEquals("$earlier", AlarmClearIntent.Clear, gate().intent())
        }
    }

    @Test
    fun anUnconfirmedChangeIsReadAgain() {
        val gate = gate()
        assertFalse(gate.pending)
        disk.once(DiskFault.Unconfirmed, DiskStep.Write) { it == state }
        assertFalse(gate.recordLostFence("synthetic-fence"))
        assertEquals("synthetic-fence", gate.lostFence)
    }

    private fun preferences(body: String) = """<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>$body</map>"""
}
