package ie.klatt.vesta

import ie.klatt.vesta.HestiaActiveLoginChange.Failed
import ie.klatt.vesta.HestiaActiveLoginChange.Stored
import ie.klatt.vesta.HestiaActiveLoginChange.Superseded
import ie.klatt.vesta.HestiaLegacyLogin.Session
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HestiaActiveLoginTest {
    @get:Rule val folder = TemporaryFolder()

    private val file get() = File(folder.root, "hestia-active-login.v1")
    private val staging get() = File(folder.root, "hestia-active-login.v1.tmp")
    private val recorded get() = File(folder.root, "hestia-active-login.v1.recorded")
    private val migrating get() = File(folder.root, "hestia-active-login.v1.migrating")
    private var ids = 0

    /** A store as a new process would open it. */
    private fun store() = HestiaActiveLoginStore(folder.root) { "id-${++ids}" }

    private fun legacy(
        session: Session = Session.Missing,
        accounts: Set<String>? = emptySet(),
        signOutPending: Boolean = false,
        tagged: Boolean = false,
        adoptsLegacy: Boolean = true,
    ) = HestiaLegacyLogin(signOutPending, session, accounts, tagged, adoptsLegacy)

    /** A record with a checksum that fits, so only [record] itself can be refused. */
    private fun writeRecord(record: String) =
        file.writeBytes(MessageDigest.getInstance("SHA-256").digest(record.toByteArray()) + record.toByteArray())

    private fun HestiaActiveLoginStore.state() = checkNotNull(read())
    private fun HestiaActiveLoginStore.login() = state().login
    private fun HestiaActiveLoginStore.signIn(account: String) = signIn(checkNotNull(candidate()), account)
    private fun HestiaActiveLoginStore.migrateUnlocked(legacy: HestiaLegacyLogin) =
        checkNotNull(migrate(legacy, unlocked = true))

    @Test
    fun aFreshInstallationHasNobodySignedIn() {
        assertNull(store().read())
        assertNull(store().candidate())
        assertEquals(HestiaActiveLogin.None, store().migrateUnlocked(legacy()).login)
        assertEquals(HestiaActiveLogin.None, store().login())
    }

    @Test
    fun aCleanSavedLoginAdoptsItsOlderRecordsWhileANonCleanOneDoesNot() {
        val cleanStore = store()
        val owner = cleanStore.migrateUnlocked(legacy(Session.Saved("account-c"), setOf("account-c"))).login
        assertEquals("account-c", (owner as HestiaActiveLogin.Owner).account)
        assertTrue(owner.adoptsLegacy)
        assertEquals(owner, store().login())
        assertTrue(owner.owns(loginId = null, account = "account-c"))
        assertFalse(owner.owns(loginId = null, account = "account-a"))
        assertFalse(owner.owns(loginId = null, account = null))
        assertTrue(owner.owns(loginId = owner.id, account = null))
        assertFalse(owner.owns(loginId = "another", account = "account-c"))
        assertFalse(cleanStore.isRetired(loginId = null, account = "account-c"))
        assertTrue(cleanStore.isRetired(loginId = null, account = "account-a"))

        // Mixed accounts, another account, unavailable/damaged records, or a targeted sign-out are not clean.
        for (nonClean in listOf(
            legacy(Session.Saved("account-c"), setOf("account-a", "account-c")),
            legacy(Session.Saved("account-c"), setOf("account-a")),
            legacy(Session.Saved("account-c"), accounts = null),
            legacy(Session.Saved("account-c"), setOf("account-c"), adoptsLegacy = false),
        )) {
            folder.root.listFiles().orEmpty().forEach { it.delete() }
            val store = store()
            val nonAdopting = store.migrateUnlocked(nonClean).login as HestiaActiveLogin.Owner
            assertEquals("account-c", nonAdopting.account)
            assertFalse(nonAdopting.adoptsLegacy)
            assertFalse(nonAdopting.owns(loginId = null, account = "account-c"))
            assertFalse(nonAdopting.owns(loginId = null, account = "account-a"))
            assertTrue(nonAdopting.owns(loginId = nonAdopting.id, account = null))
            assertTrue(store.isRetired(loginId = null, account = "account-c"))
            assertTrue(store.isRetired(loginId = null, account = "account-a"))
            assertFalse(store.isRetired(nonAdopting.id))
        }
    }

    @Test
    fun contradictoryLoginIdAndAccountAreNeverOwned() {
        val owner = HestiaActiveLogin.Owner("login-a", "account-a", adoptsLegacy = true)
        assertTrue(owner.owns(loginId = "login-a", account = "account-a"))
        assertTrue(owner.owns(loginId = "login-a", account = null))
        assertFalse(owner.owns(loginId = "login-a", account = "account-b"))
        assertFalse(owner.owns(loginId = "login-b", account = "account-a"))
    }

    @Test
    fun aLockedFirstStartWritesNothingAndDefersDecisionUntilUnlocked() {
        val store = store()
        for (input in listOf(
            legacy(Session.Saved("account-a"), setOf("account-a")),
            legacy(Session.Missing, setOf("account-a")),
            legacy(Session.Unavailable, accounts = null),
            legacy(Session.Saved("account-a"), setOf("account-a"), tagged = true),
        )) {
            assertNull(store.migrate(input, unlocked = false))
            assertNull(store.read())
            assertNull(store.peek())
            assertNull(store.candidate())
            assertFalse(store.settle())
            assertFalse(store.isRetired(loginId = null, account = "account-a"))
            assertFalse(store.isRetired("prior-login"))
            assertTrue(folder.root.listFiles().orEmpty().isEmpty())
        }

        val decided = checkNotNull(store.migrate(legacy(Session.Saved("account-a"), setOf("account-a")), unlocked = true))
        val owner = decided.login as HestiaActiveLogin.Owner
        assertEquals("account-a", owner.account)
        assertTrue(owner.adoptsLegacy)
        assertEquals(decided, store().migrate(legacy(Session.Unavailable, accounts = null), unlocked = false))
    }

    @Test
    fun anUnavailableUnlockedFirstStartIsFinalAndRetiresLegacyRecords() {
        val store = store()
        val first = store.migrateUnlocked(legacy(Session.Unavailable, accounts = null))
        assertEquals(HestiaActiveLogin.None, first.login)
        assertEquals(first, store().state())
        assertFalse(first.login.owns(loginId = null, account = "account-a"))
        assertTrue(store.settle())
        assertTrue(store.isRetired(loginId = null, account = "account-a"))
        assertTrue(store.isRetired("prior-login"))

        // A later start does not re-run migration or adopt the legacy records.
        assertEquals(first, store().migrateUnlocked(legacy(Session.Saved("account-a"), setOf("account-a"))))
        assertEquals(Stored, store.signIn("account-a"))
        val signedIn = store().login() as HestiaActiveLogin.Owner
        assertFalse(signedIn.adoptsLegacy)
        assertFalse(signedIn.owns(loginId = null, account = "account-a"))
        assertTrue(store.isRetired(loginId = null, account = "account-a"))
    }

    @Test
    fun anUntaggedSupersededSessionAdoptsCleanRecordsWhileATaggedOneIsLost() {
        val clean = store().migrateUnlocked(legacy(Session.Superseded(), setOf("account-a"))).login as HestiaActiveLogin.Owner
        assertEquals("account-a", clean.account)
        assertTrue(clean.adoptsLegacy)

        folder.root.listFiles().orEmpty().forEach { it.delete() }
        assertEquals(HestiaActiveLogin.None, store().migrateUnlocked(legacy(Session.Superseded(), emptySet())).login)

        folder.root.listFiles().orEmpty().forEach { it.delete() }
        val lostStore = store()
        assertEquals(
            HestiaActiveLogin.Unreadable,
            lostStore.migrateUnlocked(legacy(Session.Superseded("prior-id"), setOf("account-a"), tagged = true)).login,
        )
        assertFalse(lostStore.settle())
        assertFalse(lostStore.isRetired("prior-id"))
        assertFalse(lostStore.isRetired(loginId = null, account = "account-a"))
    }

    @Test
    fun afterA401TheRecordsCarryOnForTheOneAccountTheyName() {
        val owner = store().migrateUnlocked(legacy(accounts = setOf("account-a"))).login
        assertTrue(owner.owns(loginId = null, account = "account-a"))
        assertFalse(owner.owns(loginId = null, account = null))
    }

    @Test
    fun recordsThatAreUnavailableDamagedOrAmbiguousBecomeNoneAndRetirable() {
        for (unclean in listOf(
            legacy(accounts = null),
            legacy(accounts = setOf("account-a", "account-b")),
            legacy(session = Session.Corrupt, accounts = setOf("account-a")),
        )) {
            folder.root.listFiles().orEmpty().forEach { it.delete() }
            val store = store()
            val first = store.migrateUnlocked(unclean)
            assertEquals(HestiaActiveLogin.None, first.login)
            assertEquals(first, store().state())
            assertTrue(store.isRetired(loginId = null, account = "account-a"))
            assertTrue(store.isRetired(loginId = null, account = "account-b"))
            assertEquals(Stored, store.signIn("account-a"))
            assertFalse(store().login().owns(loginId = null, account = "account-a"))
        }
    }

    @Test
    fun aLaterLoginNeverAdoptsOlderRecords() {
        val store = store()
        val first = store.migrateUnlocked(legacy(Session.Saved("account-a"), setOf("account-a")))
        assertEquals(Stored, store.signOut(first))
        assertEquals(Stored, store.signIn("account-a"))
        val again = store().login() as HestiaActiveLogin.Owner
        assertNotEquals((first.login as HestiaActiveLogin.Owner).id, again.id)
        assertFalse(again.owns(loginId = null, account = "account-a"))
    }

    @Test
    fun anUnfinishedSignOutStaysASignOut() {
        val legacy = legacy(Session.Saved("account-a"), setOf("account-a"), signOutPending = true)
        val store = store()
        assertEquals(HestiaActiveLogin.None, store.migrateUnlocked(legacy).login)
        assertFalse(HestiaActiveLogin.None.owns(loginId = null, account = "account-a"))
        assertTrue(store.isRetired(loginId = null, account = "account-a"))
    }

    /** A's untagged records still wait for cleanup when the record of the sign-out is lost. */
    @Test
    fun aLostRecordNeverBringsASignedOutLoginBack() {
        val legacy = legacy(Session.Saved("account-a"), setOf("account-a"))
        val store = store()
        assertEquals(Stored, store.signOut(store.migrateUnlocked(legacy)))
        assertTrue(file.delete())
        assertEquals(HestiaActiveLogin.Unreadable, store().login())
        assertEquals(HestiaActiveLogin.Unreadable, store().migrateUnlocked(legacy).login)
        assertFalse(store().settle())

        assertEquals(Stored, store().signIn("account-b"))
        assertEquals("account-b", (store().login() as HestiaActiveLogin.Owner).account)
    }

    /** Otherwise the loss above could not be told from an update. */
    @Test
    fun noChangeTakesEffectUnlessALaterLossWouldBeNoticed() {
        val store = store()
        val before = store.migrateUnlocked(legacy(Session.Saved("account-a"), setOf("account-a")))
        // Nothing can be written there.
        assertTrue(recorded.delete())
        assertTrue(recorded.mkdir())
        assertTrue(before.login is HestiaActiveLogin.Owner)
        assertEquals(Failed, store.signOut(before))
        assertEquals(Failed, store.signIn("account-c"))
        assertEquals(before, store().state())
        assertTrue(recorded.delete())
        assertEquals(Stored, store.signOut(before))
    }

    @Test
    fun tagsWithoutARecordAreALossThatASignInRepairs() {
        val legacy = legacy(Session.Saved("account-a"), setOf("account-a"), tagged = true)
        val store = store()
        assertEquals(HestiaActiveLogin.Unreadable, store.migrateUnlocked(legacy).login)
        assertEquals(HestiaActiveLogin.Unreadable, store().login())
        assertFalse(store.isRetired(loginId = null, account = "account-a"))
        // This process remembers the loss even if it could not be noted.
        assertTrue(recorded.delete())
        assertTrue(migrating.delete())
        assertEquals(HestiaActiveLogin.Unreadable, store.login())
        assertEquals(Stored, store.signIn("account-a"))
        assertFalse(store().login().owns(loginId = null, account = "account-a"))
    }

    @Test
    fun aDamagedOrUnknownStateRecordIsNotTakenForSignedOut() {
        for (damaged in listOf(
            "", "[]", "{}", """{"state":"none"}""", """{"state":"later","revision":"r"}""",
            """{"state":"unverified","login":"l","revision":"r"}""",
            """{"state":"unverified","login":"l","saved":"d","revision":"r"}""",
            """{"state":"unverified","login":"l","records":true,"revision":"r"}""",
            """{"state":"owner","account":"a","legacy":false,"revision":"r"}""",
            """{"state":"owner","login":"l","legacy":false,"revision":"r"}""",
            """{"state":"owner","login":"l","account":"a","revision":"r"}""",
            """{"state":"owner","login":7,"account":"a","legacy":true,"revision":"r"}""",
            """{"state":"none","revision":"r","login":"l","account":"a","legacy":false}""",
        )) {
            writeRecord(damaged)
            val stored = file.readBytes()
            assertEquals(damaged, HestiaActiveLogin.Unreadable, store().login())
            assertEquals(damaged, HestiaActiveLogin.Unreadable, store().migrateUnlocked(legacy()).login)
            assertArrayEquals(damaged, stored, file.readBytes())
        }
        val store = store()
        val late = checkNotNull(store.candidate())
        assertEquals(Stored, store.signIn("account-a"))
        assertEquals(Superseded, store.signIn(late, "account-b"))
        assertEquals("account-a", (store().login() as HestiaActiveLogin.Owner).account)
    }

    /** An altered id would make the active login look retired, and its device token would be revoked. */
    @Test
    fun noDamagedByteIsReadAsAnotherLogin() {
        val owner = store().migrateUnlocked(legacy(Session.Saved("account-a"))).login as HestiaActiveLogin.Owner
        val stored = file.readBytes()
        for (position in stored.indices) {
            // Another letter or digit, and a byte that is no text at all.
            for (flipped in listOf(1, 0x80)) {
                file.writeBytes(stored.copyOf().also { it[position] = (it[position].toInt() xor flipped).toByte() })
                assertEquals("byte $position", HestiaActiveLogin.Unreadable, store().login())
                assertFalse(store().isRetired(owner.id))
            }
        }
        file.writeBytes(stored.copyOf(stored.size - 1))
        assertEquals(HestiaActiveLogin.Unreadable, store().login())
        file.writeBytes(stored)
        assertEquals(owner, store().login())
    }

    @Test
    fun aRecordTooLargeForMemoryCanStillBeRepaired() {
        store().migrateUnlocked(legacy())
        // Sparse, so it takes no space.
        RandomAccessFile(file, "rw").use { it.setLength(3L shl 30) }
        val store = store()
        assertEquals(HestiaActiveLogin.Unreadable, store.login())
        assertEquals(Stored, store.signIn("account-a"))
        assertEquals("account-a", (store().login() as HestiaActiveLogin.Owner).account)
    }

    @Test
    fun aRecordThatCannotBeReadNowIsReadLater() {
        assertTrue(file.mkdir())
        val store = store()
        assertEquals(HestiaActiveLogin.Unreadable, store.login())
        assertTrue(file.delete())
        writeRecord("""{"state":"none","revision":"r"}""")
        assertEquals(HestiaActiveLogin.None, store.login())
    }

    @Test
    fun aSignInIsLateOnceAnythingChangedEvenIfNobodyIsSignedInAgain() {
        val store = store()
        store.migrateUnlocked(legacy())
        val b = checkNotNull(store.candidate())
        val c = checkNotNull(store.candidate())
        assertNotEquals(b.id, c.id)
        assertEquals(Stored, store.signIn(c, "account-c"))
        val signedIn = store.state()
        assertEquals(Stored, store.signOut(signedIn))
        assertEquals(HestiaActiveLogin.None, store.login())

        assertEquals(Superseded, store.signIn(b, "account-b"))
        assertEquals(Superseded, store.signIn(c, "account-c"))
        assertEquals(Superseded, store.signOut(signedIn))
        assertEquals(HestiaActiveLogin.None, store().login())
    }

    @Test
    fun aSignInIsEitherAbandonedOrTakesEffect() {
        val store = store()
        val before = store.migrateUnlocked(legacy(Session.Saved("account-a")))
        val early = checkNotNull(store.candidate())
        store.beforeCommit = { assertTrue(store.abandon(early)) }
        assertEquals(Superseded, store.signIn(early, "account-c"))
        assertFalse(store.abandon(early))
        assertEquals(before, store.state())
        assertEquals(before, store().state())
        assertFalse(staging.exists())

        store.beforeCommit = {}
        val late = checkNotNull(store.candidate())
        assertEquals(Stored, store.signIn(late, "account-c"))
        assertFalse(store.abandon(late))
        assertEquals("account-c", (store().login() as HestiaActiveLogin.Owner).account)
    }

    /** The decision has been made, but what A was admitted to do still holds up the change. */
    @Test(timeout = 30_000)
    fun abandoningASignInBetweenItsDecisionAndItsEffectIsTooLate() {
        val store = store()
        store.migrateUnlocked(legacy(Session.Saved("account-a")))
        val a = store.login() as HestiaActiveLogin.Owner
        val candidate = checkNotNull(store.candidate())
        val decided = CountDownLatch(1)
        val acting = CountDownLatch(1)
        val done = CountDownLatch(1)
        store.beforeCommit = {
            thread {
                store.whileActive(a) {
                    acting.countDown()
                    done.await()
                }
            }
            acting.await()
            decided.countDown()
        }
        val change = thread { store.signIn(candidate, "account-c") }
        try {
            assertTrue(decided.await(10, TimeUnit.SECONDS))
            while (candidate.stage.get() == HestiaLoginCandidate.Stage.Open) Thread.sleep(5)
            assertFalse(store.abandon(candidate))
        } finally {
            done.countDown()
            change.join()
        }
        assertEquals(candidate.id, (store.login() as HestiaActiveLogin.Owner).id)
    }

    @Test(timeout = 30_000)
    fun aSecondAttemptWaitsUntilTheFirstIsOver() {
        val store = store()
        store.migrateUnlocked(legacy())
        val candidate = checkNotNull(store.candidate())
        val changes = java.util.concurrent.LinkedBlockingQueue<HestiaActiveLoginChange>()
        val staged = CountDownLatch(1)
        val fail = CountDownLatch(1)
        store.beforeCommit = {
            staged.countDown()
            fail.await()
            assertTrue(staging.delete())
            store.beforeCommit = { assertEquals(HestiaLoginCandidate.Stage.Open, candidate.stage.get()) }
        }
        val first = thread { changes += store.signIn(candidate, "account-a") }
        assertTrue(staged.await(10, TimeUnit.SECONDS))
        val second = thread { changes += store.signIn(candidate, "account-a") }
        fail.countDown()
        first.join()
        second.join()
        assertEquals(setOf(Failed, Stored), changes.toSet())
        assertFalse(store.abandon(candidate))
        assertEquals(candidate.id, (store.login() as HestiaActiveLogin.Owner).id)
    }

    @Test
    fun onlyALoginThatCannotComeBackIsRetired() {
        val store = store()
        val a = (store.migrateUnlocked(legacy(Session.Saved("account-a"))).login as HestiaActiveLogin.Owner).id
        assertFalse(store.isRetired(a))
        val c = checkNotNull(store.candidate())
        val given = checkNotNull(store.candidate())
        // Their sessions are stored already.
        assertFalse(store.isRetired(c.id))
        assertFalse(store.isRetired(given.id))
        assertTrue(store.abandon(given))
        assertTrue(store.isRetired(given.id))

        store.forceDirectory = { if (!staging.exists() && file.readText().contains(c.id)) throw IOException("Synthetic failure") }
        assertEquals(Stored, store.signIn(c, "account-c"))
        assertFalse(store.isRetired(a))
        store.forceDirectory = {}
        assertTrue(store.isRetired(a))
        assertFalse(store.isRetired(c.id))

        // A candidate of a process that died.
        val orphan = checkNotNull(store.candidate())
        assertFalse(store.isRetired(orphan.id))
        assertTrue(store().isRetired(orphan.id))

        file.writeText("damaged")
        assertFalse(store().isRetired(a))
        assertFalse(store().isRetired(loginId = null, account = "account-a"))
        file.delete()
        recorded.delete()
        migrating.delete()
        val lockedStore = store()
        assertEquals(HestiaActiveLogin.None, lockedStore.migrateUnlocked(legacy(Session.Unavailable, setOf("account-a"))).login)
        assertTrue(lockedStore.isRetired(a))
        assertTrue(lockedStore.isRetired(loginId = null, account = "account-a"))

        file.delete()
        recorded.delete()
        migrating.delete()
        val nonAdoptingStore = store()
        val nonAdopting = nonAdoptingStore.migrateUnlocked(legacy(Session.Saved("account-a"), accounts = null)).login as HestiaActiveLogin.Owner
        assertFalse(nonAdopting.adoptsLegacy)
        assertFalse(nonAdoptingStore.isRetired(nonAdopting.id))
        assertTrue(nonAdoptingStore.isRetired(a))
        assertTrue(nonAdoptingStore.isRetired(loginId = null, account = "account-a"))
    }

    @Test
    fun aFailedChangeLeavesTheActiveLogin() {
        val store = store()
        val before = store.migrateUnlocked(legacy(Session.Saved("account-a")))
        assertTrue(File(staging, "blocked").mkdirs())
        assertEquals(Failed, store.signIn("account-c"))
        assertEquals(before, store.state())
        assertTrue(staging.deleteRecursively())

        // The same sign-in may be tried again.
        val candidate = checkNotNull(store.candidate())
        assertTrue(File(staging, "blocked").mkdirs())
        assertEquals(Failed, store.signIn(candidate, "account-c"))
        assertFalse(store.isRetired(candidate.id))
        assertTrue(staging.deleteRecursively())

        // Staged, but it cannot replace the record.
        store.beforeCommit = {
            assertTrue(file.delete())
            assertTrue(File(file, "blocked").mkdirs())
        }
        assertEquals(Failed, store.signIn(candidate, "account-c"))
        assertEquals(before, store.state())
        assertFalse(staging.exists())
        store.beforeCommit = {}
        assertTrue(file.deleteRecursively())
        assertEquals(Stored, store.signIn(candidate, "account-c"))
    }

    @Test
    fun aFailedFirstMigrationWriteNeverLeadsToAMorePermissiveRetry() {
        val clean = legacy(Session.Saved("account-a"), setOf("account-a"))

        // 1. Write failure on an unavailable or sign-out-pending migration, then retry with cleaner evidence + fresh store.
        for (initial in listOf(
            legacy(Session.Unavailable, accounts = null),
            legacy(Session.Saved("account-a"), setOf("account-a"), signOutPending = true),
        )) {
            folder.root.listFiles().orEmpty().forEach { it.deleteRecursively() }
            assertTrue(File(staging, "blocked").mkdirs())
            val store = store()
            assertEquals(HestiaActiveLogin.Unreadable, store.migrateUnlocked(initial).login)
            assertTrue(migrating.exists())
            assertEquals(HestiaActiveLogin.Unreadable, store.read()?.login)
            assertFalse(store.settle())
            assertFalse(store.isRetired(loginId = null, account = "account-a"))

            assertTrue(staging.deleteRecursively())
            assertEquals(HestiaActiveLogin.Unreadable, store.migrateUnlocked(clean).login)
            val fresh = store()
            assertEquals(HestiaActiveLogin.Unreadable, fresh.read()?.login)
            assertEquals(HestiaActiveLogin.Unreadable, fresh.migrateUnlocked(clean).login)
            assertFalse(fresh.isRetired(loginId = null, account = "account-a"))

            // Signing in again repairs the unreadable state without adopting legacy records.
            assertEquals(Stored, fresh.signIn("account-a"))
            val signedIn = store().login() as HestiaActiveLogin.Owner
            assertFalse(signedIn.adoptsLegacy)
            assertFalse(signedIn.owns(loginId = null, account = "account-a"))
        }

        // 2. Tagged (lost) path when noting .recorded fails, then last tag removed and fresh store opened.
        folder.root.listFiles().orEmpty().forEach { it.deleteRecursively() }
        var flushes = 0
        val taggedStore = store().apply {
            forceDirectory = {
                if (++flushes > 1) throw IOException("Synthetic .recorded flush failure")
            }
        }
        assertEquals(
            HestiaActiveLogin.Unreadable,
            taggedStore.migrateUnlocked(legacy(Session.Saved("account-a"), setOf("account-a"), tagged = true)).login,
        )
        assertTrue(migrating.exists())
        recorded.delete()
        assertEquals(HestiaActiveLogin.Unreadable, store().read()?.login)
        assertEquals(HestiaActiveLogin.Unreadable, store().migrateUnlocked(clean).login)

        // 3. Failing to durably flush the migration sentinel returns Unreadable for this process and decides nothing.
        folder.root.listFiles().orEmpty().forEach { it.deleteRecursively() }
        val failingDirStore = store().apply { forceDirectory = { throw IOException("Synthetic failure") } }
        assertEquals(HestiaActiveLogin.Unreadable, failingDirStore.migrateUnlocked(clean).login)
        assertFalse(file.exists())
        failingDirStore.forceDirectory = {}
        assertEquals(HestiaActiveLogin.Unreadable, failingDirStore.read()?.login)
        assertEquals(HestiaActiveLogin.Unreadable, failingDirStore.migrateUnlocked(clean).login)

        // 4. Even when the sentinel file itself cannot be created (e.g. read-only directory), this process stays Unreadable.
        folder.root.listFiles().orEmpty().forEach { it.deleteRecursively() }
        val readOnlyDir = folder.newFolder("readonly-dir")
        assertTrue(readOnlyDir.setWritable(false))
        try {
            val readOnlyStore = HestiaActiveLoginStore(readOnlyDir) { "id-${++ids}" }
            assertEquals(HestiaActiveLogin.Unreadable, readOnlyStore.migrateUnlocked(clean).login)
            assertTrue(readOnlyDir.listFiles().orEmpty().isEmpty())
            assertTrue(readOnlyDir.setWritable(true))
            assertEquals(HestiaActiveLogin.Unreadable, readOnlyStore.read()?.login)
            assertEquals(HestiaActiveLogin.Unreadable, readOnlyStore.migrateUnlocked(clean).login)
        } finally {
            readOnlyDir.setWritable(true)
        }
    }

    /** Until then a power loss could bring the earlier login back, with its enrollment revoked. */
    @Test
    fun aChangeIsSettledOnlyOnceItIsFlushedAlsoInALaterProcess() {
        val failing: (File) -> Unit = { throw IOException("Synthetic failure") }
        val store = store()
        store.migrateUnlocked(legacy())
        store.beforeCommit = { store.forceDirectory = failing }
        assertEquals(Stored, store.signIn("account-a"))
        assertFalse(store.settle())

        val next = store().apply { forceDirectory = failing }
        assertEquals(store.state(), next.state())
        assertFalse(next.settle())
        val flushed = mutableListOf<File>()
        next.forceDirectory = { flushed += it }
        assertTrue(next.settle())
        assertTrue(next.settle())
        assertEquals(listOf(folder.root), flushed)
        assertTrue(recorded.exists())
    }

    @Test
    fun onlyTheActiveLoginActs() {
        val store = store()
        store.migrateUnlocked(legacy(Session.Saved("account-a")))
        val a = store.login() as HestiaActiveLogin.Owner
        assertEquals("sent", store.whileActive(a) { "sent" })
        assertEquals(Stored, store.signIn("account-a"))
        var acted = false
        assertNull(store.whileActive(a) { acted = true })
        assertEquals(Stored, store.signOut(store.state()))
        assertNull(store.whileActive(a) { acted = true })
        assertFalse(acted)
    }

    @Test(timeout = 30_000)
    fun slowStorageHoldsUpNeitherAnAlertNorARead() {
        val store = store()
        store.migrateUnlocked(legacy(Session.Saved("account-a")))
        val a = store.login() as HestiaActiveLogin.Owner
        val staged = CountDownLatch(1)
        val flushing = CountDownLatch(1)
        val commit = CountDownLatch(1)
        val finish = CountDownLatch(1)
        store.beforeCommit = {
            store.forceDirectory = {
                flushing.countDown()
                finish.await()
            }
            staged.countDown()
            commit.await()
        }
        val change = thread { store.signIn("account-c") }
        try {
            assertTrue(staged.await(10, TimeUnit.SECONDS))
            assertEquals(a, store.login())
            assertEquals("shown", store.whileActive(a) { "shown" })
            commit.countDown()
            assertTrue(flushing.await(10, TimeUnit.SECONDS))
            assertNull(store.whileActive(a) { "shown" })
            assertEquals("account-c", (store.login() as HestiaActiveLogin.Owner).account)
        } finally {
            commit.countDown()
            finish.countDown()
            change.join()
        }
    }

    @Test(timeout = 30_000)
    fun aChangeWaitsForWhatWasAdmittedBeforeIt() {
        val store = store()
        store.migrateUnlocked(legacy(Session.Saved("account-a")))
        val a = store.login() as HestiaActiveLogin.Owner
        var change: Thread? = null
        val stillActive = store.whileActive(a) {
            change = thread { store.signIn("account-c") }
            Thread.sleep(200)
            store.login() == a && checkNotNull(change).isAlive
        }
        assertEquals(true, stillActive)
        checkNotNull(change).join()
        assertEquals("account-c", (store.login() as HestiaActiveLogin.Owner).account)
    }

    @Test(timeout = 30_000)
    fun theMainThreadNeverWaitsForStorage() {
        file.writeText("damaged")
        val store = store()
        assertNull(store.peek())
        val staged = CountDownLatch(1)
        val commit = CountDownLatch(1)
        store.beforeCommit = {
            staged.countDown()
            commit.await()
        }
        val change = thread { store.signIn("account-a") }
        try {
            assertTrue(staged.await(10, TimeUnit.SECONDS))
            assertNull(store.peek())
            assertNull(store.whileActive(HestiaActiveLogin.Owner("another", "account-a")) { "shown" })
        } finally {
            commit.countDown()
            change.join()
        }
        assertEquals("account-a", (store.peek()?.login as HestiaActiveLogin.Owner).account)
    }
}
