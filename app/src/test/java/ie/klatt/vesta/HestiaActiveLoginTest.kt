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
    private var ids = 0

    /** A store as a new process would open it. */
    private fun store() = HestiaActiveLoginStore(folder.root) { "id-${++ids}" }

    private fun legacy(
        session: Session = Session.Missing,
        accounts: Set<String>? = emptySet(),
        records: Boolean = accounts.isNullOrEmpty().not(),
        signOutPending: Boolean = false,
        tagged: Boolean = false,
    ) = HestiaLegacyLogin(signOutPending, session, records, accounts, tagged)

    /** A record with a checksum that fits, so only [record] itself can be refused. */
    private fun writeRecord(record: String) =
        file.writeBytes(MessageDigest.getInstance("SHA-256").digest(record.toByteArray()) + record.toByteArray())

    private fun HestiaActiveLoginStore.state() = checkNotNull(read())
    private fun HestiaActiveLoginStore.login() = state().login
    private fun HestiaActiveLoginStore.signIn(account: String) = signIn(checkNotNull(candidate()), account)

    @Test
    fun aFreshInstallationHasNobodySignedIn() {
        assertNull(store().read())
        assertNull(store().candidate())
        assertEquals(HestiaActiveLogin.None, store().migrate(legacy()).login)
        assertEquals(HestiaActiveLogin.None, store().login())
    }

    @Test
    fun aReadableSavedLoginAdoptsOnlyItsOwnOlderRecords() {
        val owner = store().migrate(legacy(Session.Saved("account-c"), setOf("account-a", "account-c"))).login
        assertEquals("account-c", (owner as HestiaActiveLogin.Owner).account)
        assertEquals(owner, store().login())
        assertTrue(owner.owns(loginId = null, account = "account-c"))
        assertFalse(owner.owns(loginId = null, account = "account-a"))
        assertFalse(owner.owns(loginId = null, account = null))
        assertTrue(owner.owns(loginId = owner.id, account = null))
        assertFalse(owner.owns(loginId = "another", account = "account-c"))
    }

    /** On a locked phone, saved C may stand beside A's records. */
    @Test
    fun onlyTheSavedLoginOfTheUpdateProvesWhoseOlderRecordsAre() {
        val held = store().migrate(legacy(Session.Locked("digest-c"), setOf("account-a")))
        val unverified = held.login as HestiaActiveLogin.Unverified
        assertFalse(unverified.owns(loginId = null, account = "account-a"))
        assertFalse(unverified.owns(loginId = unverified.id, account = null))
        // A later start, still locked, keeps the id.
        assertEquals(held, store().migrate(legacy(Session.Locked("digest-c"), setOf("account-a"))))

        // A signed in again meanwhile: its saved login is another record.
        val newer = legacy(Session.Saved("account-a", "digest-a"))
        val unlocked = legacy(Session.Saved("account-c", "digest-c"))
        assertEquals(Superseded, store().resolveLegacy(held, newer))
        assertEquals(held, store().state())

        assertEquals(Stored, store().resolveLegacy(held, unlocked))
        val owner = store().login()
        assertEquals(HestiaActiveLogin.Owner(unverified.id, "account-c", adoptsLegacy = true), owner)
        assertFalse(owner.owns(loginId = null, account = "account-a"))
        assertEquals(Superseded, store().resolveLegacy(held, unlocked))
        assertEquals(Superseded, store().resolveLegacy(store().state(), unlocked))
    }

    @Test
    fun aSupersededSessionFileResolvesAfterUnlocking() {
        val held = store().migrate(legacy(Session.Locked("digest-s"), setOf("account-a")))
        val unverified = held.login as HestiaActiveLogin.Unverified
        assertEquals(HestiaLegacyProof.SavedLogin("digest-s"), unverified.proof)

        // Another superseded file does not satisfy the locked proof.
        assertEquals(Superseded, store().resolveLegacy(held, legacy(Session.Superseded("digest-other"), setOf("account-a"))))
        assertEquals(held, store().state())

        // If records are still locked when the session unlocks, the proof advances to Records and resolves later.
        val stillLockedRecords = legacy(Session.Superseded("digest-s"), accounts = null, records = true)
        assertEquals(Stored, store().resolveLegacy(held, stillLockedRecords))
        val waitingForRecords = store().state()
        assertEquals(HestiaActiveLogin.Unverified(unverified.id, HestiaLegacyProof.Records), waitingForRecords.login)

        val unlocked = legacy(Session.Superseded("digest-s"), setOf("account-a"))
        assertEquals(Stored, store().resolveLegacy(waitingForRecords, unlocked))
        assertEquals(HestiaActiveLogin.Owner(unverified.id, "account-a", adoptsLegacy = true), store().login())

        // Without live records, a superseded session resolves as signed out.
        folder.root.listFiles().orEmpty().forEach { it.delete() }
        val heldEmpty = store().migrate(legacy(Session.Locked("digest-s")))
        assertEquals(Stored, store().resolveLegacy(heldEmpty, legacy(Session.Superseded("digest-s"))))
        assertEquals(HestiaActiveLogin.None, store().login())
    }

    @Test
    fun afterA401TheRecordsCarryOnForTheOneAccountTheyName() {
        val owner = store().migrate(legacy(accounts = setOf("account-a"))).login
        assertTrue(owner.owns(loginId = null, account = "account-a"))
        assertFalse(owner.owns(loginId = null, account = null))
    }

    /** A's alerts can be read on a locked phone; C's device token beside them cannot. */
    @Test
    fun afterA401NothingIsDecidedUntilEveryRecordCanBeRead() {
        for ((accounts, acts) in listOf(setOf("account-a", "account-c") to false, setOf("account-a") to true)) {
            folder.root.listFiles().orEmpty().forEach { it.delete() }
            val locked = legacy(accounts = null, records = true)
            val held = store().migrate(locked)
            assertEquals(HestiaLegacyProof.Records, (held.login as HestiaActiveLogin.Unverified).proof)
            assertFalse(held.login.owns(loginId = null, account = "account-a"))
            assertEquals(held, store().migrate(locked))
            assertEquals(Superseded, store().resolveLegacy(held, legacy(Session.Saved("account-a", "digest-a"))))

            val unlocked = legacy(accounts = accounts)
            assertEquals(Stored, store().resolveLegacy(held, unlocked))
            assertEquals(acts, store().login().owns(loginId = null, account = "account-a"))
            assertEquals(Superseded, store().resolveLegacy(held, unlocked))
        }
    }

    @Test
    fun recordsThatNameNoAccountOrSeveralStayInertForEveryLaterLogin() {
        for (ambiguous in listOf(legacy(records = true), legacy(accounts = setOf("account-a", "account-b")))) {
            folder.root.listFiles().orEmpty().forEach { it.delete() }
            val store = store()
            val held = store.migrate(ambiguous)
            assertEquals(HestiaLegacyProof.Nothing, (held.login as HestiaActiveLogin.Unverified).proof)
            assertEquals(held, store().state())
            assertEquals(Superseded, store.resolveLegacy(held, legacy(Session.Saved("account-a", "digest-a"))))
            assertEquals(Superseded, store.resolveLegacy(held, legacy(accounts = setOf("account-a"))))
            assertEquals(Stored, store.signIn("account-a"))
            assertFalse(store().login().owns(loginId = null, account = "account-a"))
        }
    }

    @Test
    fun aLaterLoginNeverAdoptsOlderRecords() {
        val store = store()
        val first = store.migrate(legacy(Session.Saved("account-a"), setOf("account-a")))
        assertEquals(Stored, store.signOut(first))
        assertEquals(Stored, store.signIn("account-a"))
        val again = store().login() as HestiaActiveLogin.Owner
        assertNotEquals((first.login as HestiaActiveLogin.Owner).id, again.id)
        assertFalse(again.owns(loginId = null, account = "account-a"))
    }

    @Test
    fun anUnfinishedSignOutStaysASignOut() {
        val legacy = legacy(Session.Saved("account-a"), setOf("account-a"), signOutPending = true)
        assertEquals(HestiaActiveLogin.None, store().migrate(legacy).login)
        assertFalse(HestiaActiveLogin.None.owns(loginId = null, account = "account-a"))
    }

    /** A's untagged records still wait for cleanup when the record of the sign-out is lost. */
    @Test
    fun aLostRecordNeverBringsASignedOutLoginBack() {
        val legacy = legacy(Session.Saved("account-a"), setOf("account-a"))
        val store = store()
        assertEquals(Stored, store.signOut(store.migrate(legacy)))
        assertTrue(file.delete())
        assertEquals(HestiaActiveLogin.Unreadable, store().login())
        assertEquals(HestiaActiveLogin.Unreadable, store().migrate(legacy).login)
        assertFalse(store().settle())

        assertEquals(Stored, store().signIn("account-b"))
        assertEquals("account-b", (store().login() as HestiaActiveLogin.Owner).account)
    }

    /** Otherwise the loss above could not be told from an update. */
    @Test
    fun noChangeTakesEffectUnlessALaterLossWouldBeNoticed() {
        val store = store()
        val before = store.migrate(legacy(Session.Saved("account-a"), setOf("account-a")))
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
        assertEquals(HestiaActiveLogin.Unreadable, store.migrate(legacy).login)
        assertEquals(HestiaActiveLogin.Unreadable, store().login())
        // This process remembers the loss even if it could not be noted.
        assertTrue(recorded.delete())
        assertEquals(HestiaActiveLogin.Unreadable, store.login())
        assertEquals(Stored, store.signIn("account-a"))
        assertFalse(store().login().owns(loginId = null, account = "account-a"))
    }

    @Test
    fun aLostRecordWhoseTaggedEvidenceWasLockedBecomesUnreadableAfterUnlocking() {
        val store = store()
        val held = store.migrate(legacy(Session.Locked("digest-a"), setOf("account-a")))
        assertTrue(held.login is HestiaActiveLogin.Unverified)
        assertFalse(store.settle())
        assertFalse(store.isRetired("prior-login"))
        assertFalse(store().isRetired("prior-login"))

        // A tagged session written by a newer candidate does not match the locked proof.
        assertEquals(Superseded, store.resolveLegacy(held, legacy(Session.Saved("account-c", "digest-c"), tagged = true)))
        assertEquals(held, store.state())

        // Without [recorded] in place, removing the active record fails closed rather than losing the proof.
        assertTrue(recorded.delete())
        assertTrue(recorded.mkdir())
        assertEquals(Failed, store.resolveLegacy(held, legacy(Session.Saved("account-a", "digest-a"), tagged = true)))
        assertEquals(held, store.state())
        assertFalse(store.settle())
        assertFalse(store.isRetired("prior-login"))
        assertFalse(store().isRetired("prior-login"))
        assertTrue(recorded.delete())

        // If the sentinel writes but unlinking the active record fails, prior logins still cannot be retired.
        val savedRecord = file.readBytes()
        assertTrue(file.delete())
        assertTrue(File(file, "blocked").mkdirs())
        assertEquals(Failed, store.resolveLegacy(held, legacy(Session.Saved("account-a", "digest-a"), tagged = true)))
        assertEquals(held, store.state())
        assertFalse(store.settle())
        assertFalse(store.isRetired("prior-login"))
        assertTrue(file.deleteRecursively())
        file.writeBytes(savedRecord)

        assertEquals(Stored, store.resolveLegacy(held, legacy(Session.Saved("account-a", "digest-a"), tagged = true)))
        assertEquals(HestiaActiveLogin.Unreadable, store.login())
        assertEquals(HestiaActiveLogin.Unreadable, store().login())
        assertFalse(store.isRetired("prior-login"))
        assertFalse(store().isRetired("prior-login"))
        assertEquals(Superseded, store.resolveLegacy(held, legacy(Session.Saved("account-a", "digest-a"), tagged = true)))
        assertEquals(Stored, store.signIn("account-a"))
        assertFalse(store().login().owns(loginId = null, account = "account-a"))

        // Same when no session exists and only a locked alarm record carried a tag.
        folder.root.listFiles().orEmpty().forEach { it.delete() }
        val recordsStore = store()
        val heldRecords = recordsStore.migrate(legacy(accounts = null, records = true))
        assertEquals(HestiaLegacyProof.Records, (heldRecords.login as HestiaActiveLogin.Unverified).proof)
        assertFalse(recordsStore.settle())
        assertFalse(recordsStore.isRetired("prior-login"))
        assertFalse(store().isRetired("prior-login"))
        assertEquals(
            Superseded,
            recordsStore.resolveLegacy(heldRecords, legacy(Session.Saved("account-c", "digest-c"), tagged = true)),
        )
        assertEquals(heldRecords, recordsStore.state())

        assertEquals(Stored, recordsStore.resolveLegacy(heldRecords, legacy(accounts = setOf("account-a"), tagged = true)))
        assertEquals(HestiaActiveLogin.Unreadable, recordsStore.login())
        assertEquals(HestiaActiveLogin.Unreadable, store().login())
        assertFalse(recordsStore.isRetired("prior-login"))
    }

    @Test
    fun partialUnlockDefersOwnershipUntilUnavailableRecordsCanBeInspected() {
        val store = store()
        val held = store.migrate(legacy(Session.Locked("digest-a"), accounts = null, records = true))
        val unverified = held.login as HestiaActiveLogin.Unverified
        assertEquals(HestiaLegacyProof.SavedLogin("digest-a"), unverified.proof)

        // Session unlocks untagged while another record is still unavailable: stay Unverified.
        val partial = legacy(Session.Saved("account-a", "digest-a"), accounts = null, records = true)
        assertEquals(Superseded, store.resolveLegacy(held, partial))
        assertEquals(held, store.state())

        // Once the unavailable record unlocks with a tag, mark lost instead of adopting.
        assertEquals(Stored, store.resolveLegacy(held, legacy(Session.Saved("account-a", "digest-a"), setOf("account-a"), tagged = true)))
        assertEquals(HestiaActiveLogin.Unreadable, store.login())
        assertEquals(HestiaActiveLogin.Unreadable, store().login())

        // Same when first start already has the session unlocked and a record unavailable, then untagged record unlocks.
        folder.root.listFiles().orEmpty().forEach { it.delete() }
        val directPartial = store()
        val heldPartial = directPartial.migrate(partial)
        val partialId = (heldPartial.login as HestiaActiveLogin.Unverified).id
        assertEquals(HestiaLegacyProof.SavedLogin("digest-a"), (heldPartial.login as HestiaActiveLogin.Unverified).proof)
        assertEquals(Stored, directPartial.resolveLegacy(heldPartial, legacy(Session.Saved("account-a", "digest-a"), setOf("account-a"))))
        assertEquals(HestiaActiveLogin.Owner(partialId, "account-a", adoptsLegacy = true), directPartial.login())

        // A corrupt session or pending sign-out also defers while records or session remain unavailable.
        folder.root.listFiles().orEmpty().forEach { it.delete() }
        val corruptStore = store()
        val heldCorrupt = corruptStore.migrate(legacy(Session.Corrupt("digest-c"), accounts = null, records = true))
        assertEquals(HestiaLegacyProof.SavedLogin("digest-c"), (heldCorrupt.login as HestiaActiveLogin.Unverified).proof)
        assertEquals(Stored, corruptStore.resolveLegacy(heldCorrupt, legacy(Session.Corrupt("digest-c"), setOf("account-a"), tagged = true)))
        assertEquals(HestiaActiveLogin.Unreadable, corruptStore.login())

        folder.root.listFiles().orEmpty().forEach { it.delete() }
        val signOutStore = store()
        val heldSignOut = signOutStore.migrate(legacy(Session.Locked("digest-s"), accounts = null, records = true, signOutPending = true))
        assertEquals(HestiaLegacyProof.SavedLogin("digest-s"), (heldSignOut.login as HestiaActiveLogin.Unverified).proof)
        assertEquals(Stored, signOutStore.resolveLegacy(heldSignOut, legacy(Session.Saved("account-a", "digest-s"), setOf("account-a"), signOutPending = true, tagged = true)))
        assertEquals(HestiaActiveLogin.Unreadable, signOutStore.login())
    }

    @Test
    fun aDamagedRecordIsNotTakenForSignedOut() {
        for (damaged in listOf(
            "", "[]", "{}", """{"state":"none"}""", """{"state":"later","revision":"r"}""",
            """{"state":"unverified","revision":"r"}""", """{"state":"unverified","login":" ","revision":"r"}""",
            """{"state":"owner","account":"a","legacy":false,"revision":"r"}""",
            """{"state":"owner","login":"l","legacy":false,"revision":"r"}""",
            """{"state":"owner","login":"l","account":"a","revision":"r"}""",
            """{"state":"owner","login":7,"account":"a","legacy":true,"revision":"r"}""",
            """{"state":"none","revision":"r","login":"l","account":"a","legacy":false}""",
            """{"state":"unverified","login":"l","saved":7,"revision":"r"}""",
            """{"state":"unverified","login":"l","saved":"d","records":true,"revision":"r"}""",
            """{"state":"unverified","login":"l","records":false,"revision":"r"}""",
        )) {
            writeRecord(damaged)
            val stored = file.readBytes()
            assertEquals(damaged, HestiaActiveLogin.Unreadable, store().login())
            assertEquals(damaged, HestiaActiveLogin.Unreadable, store().migrate(legacy()).login)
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
        val owner = store().migrate(legacy(Session.Saved("account-a"))).login as HestiaActiveLogin.Owner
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
        store().migrate(legacy())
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
        store.migrate(legacy())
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
        val before = store.migrate(legacy(Session.Saved("account-a")))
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
        store.migrate(legacy(Session.Saved("account-a")))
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
        store.migrate(legacy())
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
        val a = (store.migrate(legacy(Session.Saved("account-a"))).login as HestiaActiveLogin.Owner).id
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
        file.delete()
        recorded.delete()
        val held = store().migrate(legacy(Session.Locked("digest-a"), setOf("account-a"))).login
        assertFalse(store().isRetired((held as HestiaActiveLogin.Unverified).id))
        assertFalse(store().isRetired(a))

        file.delete()
        recorded.delete()
        val unresolvableStore = store()
        val unresolvable = unresolvableStore.migrate(legacy(accounts = setOf("account-a", "account-b"))).login as HestiaActiveLogin.Unverified
        assertEquals(HestiaLegacyProof.Nothing, unresolvable.proof)
        assertFalse(unresolvableStore.isRetired(unresolvable.id))
        assertTrue(unresolvableStore.isRetired(a))
    }

    @Test
    fun aFailedChangeLeavesTheActiveLogin() {
        val store = store()
        val before = store.migrate(legacy(Session.Saved("account-a")))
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
    fun aMigrationThatCannotBeRecordedLetsNothingActAndRunsAgain() {
        assertTrue(File(staging, "blocked").mkdirs())
        val store = store()
        assertEquals(HestiaActiveLogin.Unreadable, store.migrate(legacy(Session.Saved("account-a"))).login)
        assertNull(store.read())
        assertFalse(store.settle())
        assertTrue(staging.deleteRecursively())
        assertTrue(store.migrate(legacy(Session.Saved("account-a"))).login is HestiaActiveLogin.Owner)
    }

    /** Until then a power loss could bring the earlier login back, with its enrollment revoked. */
    @Test
    fun aChangeIsSettledOnlyOnceItIsFlushedAlsoInALaterProcess() {
        val failing: (File) -> Unit = { throw IOException("Synthetic failure") }
        val store = store()
        store.migrate(legacy())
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
        store.migrate(legacy(Session.Saved("account-a")))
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
        store.migrate(legacy(Session.Saved("account-a")))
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
        store.migrate(legacy(Session.Saved("account-a")))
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
