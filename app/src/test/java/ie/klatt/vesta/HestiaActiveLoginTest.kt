package ie.klatt.vesta

import ie.klatt.vesta.HestiaActiveLoginChange.Failed
import ie.klatt.vesta.HestiaActiveLoginChange.Stored
import ie.klatt.vesta.HestiaActiveLoginChange.Superseded
import ie.klatt.vesta.HestiaLegacyLogin.Session
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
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
        accounts: Set<String> = emptySet(),
        records: Boolean = accounts.isNotEmpty(),
        signOutPending: Boolean = false,
        tagged: Boolean = false,
    ) = HestiaLegacyLogin(signOutPending, session, records, accounts, tagged)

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
        assertEquals(Superseded, store().verifyLegacy(held, "digest-a", "account-a"))
        assertEquals(held, store().state())

        assertEquals(Stored, store().verifyLegacy(held, "digest-c", "account-c"))
        val owner = store().login()
        assertEquals(HestiaActiveLogin.Owner(unverified.id, "account-c", adoptsLegacy = true), owner)
        assertFalse(owner.owns(loginId = null, account = "account-a"))
        assertEquals(Superseded, store().verifyLegacy(held, "digest-c", "account-c"))
        assertEquals(Superseded, store().verifyLegacy(store().state(), "digest-c", "account-c"))
    }

    @Test
    fun afterA401TheRecordsCarryOnForTheOneAccountTheyName() {
        val owner = store().migrate(legacy(accounts = setOf("account-a"))).login
        assertTrue(owner.owns(loginId = null, account = "account-a"))
        assertFalse(owner.owns(loginId = null, account = null))
    }

    @Test
    fun recordsThatNameNoAccountOrSeveralStayInertForEveryLaterLogin() {
        for (ambiguous in listOf(legacy(records = true), legacy(accounts = setOf("account-a", "account-b")))) {
            folder.root.listFiles().orEmpty().forEach { it.delete() }
            val store = store()
            val held = store.migrate(ambiguous)
            assertNull((held.login as HestiaActiveLogin.Unverified).savedLogin)
            assertEquals(Superseded, store.verifyLegacy(held, "digest-a", "account-a"))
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

    @Test
    fun tagsWithoutARecordAreALossThatASignInRepairs() {
        val legacy = legacy(Session.Saved("account-a"), setOf("account-a"), tagged = true)
        // The loss can't be noted here; this process remembers it all the same.
        assertTrue(recorded.mkdir())
        val store = store()
        assertEquals(HestiaActiveLogin.Unreadable, store.migrate(legacy).login)
        assertEquals(HestiaActiveLogin.Unreadable, store.login())
        assertEquals(Stored, store.signIn("account-a"))
        assertFalse(store().login().owns(loginId = null, account = "account-a"))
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
        )) {
            file.writeText(damaged)
            assertEquals(damaged, HestiaActiveLogin.Unreadable, store().login())
            assertEquals(damaged, HestiaActiveLogin.Unreadable, store().migrate(legacy()).login)
            assertEquals(damaged, file.readText())
        }
        val store = store()
        val late = checkNotNull(store.candidate())
        assertEquals(Stored, store.signIn("account-a"))
        assertEquals(Superseded, store.signIn(late, "account-b"))
        assertEquals("account-a", (store().login() as HestiaActiveLogin.Owner).account)
    }

    @Test
    fun aRecordThatCannotBeReadNowIsReadLater() {
        assertTrue(file.mkdir())
        val store = store()
        assertEquals(HestiaActiveLogin.Unreadable, store.login())
        assertTrue(file.delete())
        file.writeText("""{"state":"none","revision":"r"}""")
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
    fun aSignInGivenUpBeforeItTakesEffectChangesNothing() {
        val store = store()
        val before = store.migrate(legacy(Session.Saved("account-a")))
        var wanted = true
        store.beforeCommit = { wanted = false }
        assertEquals(Superseded, store.signIn(checkNotNull(store.candidate()), "account-c") { wanted })
        assertEquals(before, store.state())
        assertEquals(before, store().state())
        assertFalse(staging.exists())
    }

    @Test
    fun aFailedChangeLeavesTheActiveLogin() {
        val store = store()
        val before = store.migrate(legacy(Session.Saved("account-a")))
        assertTrue(File(staging, "blocked").mkdirs())
        assertEquals(Failed, store.signIn("account-c"))
        assertEquals(before, store.state())
        assertTrue(staging.deleteRecursively())

        // Staged, but it cannot replace the record.
        store.beforeCommit = {
            assertTrue(file.delete())
            assertTrue(File(file, "blocked").mkdirs())
        }
        assertEquals(Failed, store.signIn("account-c"))
        assertEquals(before, store.state())
        assertFalse(staging.exists())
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
        val store = store().apply { forceDirectory = failing }
        store.migrate(legacy())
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
        assertEquals("sent", store().whileActive(a) { "sent" })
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
            staged.countDown()
            commit.await()
        }
        store.forceDirectory = {
            flushing.countDown()
            finish.await()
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
    fun aRepairUnderWayIsNotWaitedFor() {
        file.writeText("damaged")
        val store = store()
        val staged = CountDownLatch(1)
        val commit = CountDownLatch(1)
        store.beforeCommit = {
            staged.countDown()
            commit.await()
        }
        val change = thread { store.signIn("account-a") }
        try {
            assertTrue(staged.await(10, TimeUnit.SECONDS))
            assertEquals(HestiaActiveLogin.Unreadable, store.login())
        } finally {
            commit.countDown()
            change.join()
        }
        assertEquals("account-a", (store.login() as HestiaActiveLogin.Owner).account)
    }
}
