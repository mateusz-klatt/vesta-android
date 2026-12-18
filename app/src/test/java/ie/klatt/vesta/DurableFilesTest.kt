package ie.klatt.vesta

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DurableFilesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun onlyAnAbsentFileIsMissing() {
        val absent = File(folder.root, "absent")
        assertEquals(DurableRead.Missing, DurableFiles.read(absent, 8))
        assertEquals(DurableRead.Missing, DurableFiles.exists(absent))
        assertEquals(DurableRead.Missing, DurableFiles.list(absent))

        // A file where a directory should be proves nothing about what the directory held.
        val file = File(folder.root, "file").apply { writeText("synthetic") }
        val inside = File(file, "inside")
        assertEquals(DurableRead.Unavailable, DurableFiles.read(inside, 8))
        // The JDK alone does not tell these two from an absent file in every version.
        assertEquals(DurableRead.Unavailable, DurableFiles.exists(inside))
        assertEquals(DurableRead.Unavailable, DurableFiles.exists(File(inside, "deeper")))
        assertEquals(DurableRead.Missing, DurableFiles.exists(File(absent, "deeper")))
        assertEquals(DurableRead.Unavailable, DurableFiles.list(file))
        assertThrows(IOException::class.java) { DurableFiles.write(File(inside, "deeper"), ByteArray(1)) }
        assertEquals("synthetic", file.readText())
    }

    @Test
    fun removingIsDoneWhenNothingIsThere() {
        DurableFiles.remove(File(folder.root, "absent"))
        DurableFiles.remove(File(folder.root, "absent-directory/absent"))
        assertFalse(File(folder.root, "absent-directory").exists())
    }

    @Test
    fun anArchiveIsNeverReplaced() {
        val source = File(folder.root, "source").apply { writeText("second") }
        val archive = File(folder.root, "archive").apply { writeText("first") }
        assertThrows(IOException::class.java) { DurableFiles.moveAside(source, archive) }
        assertEquals("first", archive.readText())
        assertEquals("second", source.readText())
        val free = File(folder.root, "free")
        DurableFiles.moveAside(source, free)
        assertFalse(source.exists())
        assertTrue(free.readText() == "second")
    }
}
