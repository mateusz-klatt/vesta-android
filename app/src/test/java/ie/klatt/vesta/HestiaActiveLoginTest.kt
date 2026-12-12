package ie.klatt.vesta

import ie.klatt.vesta.HestiaActiveLoginChange.Failed
import ie.klatt.vesta.HestiaActiveLoginChange.NotDurable
import ie.klatt.vesta.HestiaActiveLoginChange.Stored
import ie.klatt.vesta.HestiaActiveLoginChange.Superseded
import ie.klatt.vesta.HestiaLegacyLogin.Session
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HestiaActiveLoginTest {
    @get:Rule val folder = TemporaryFolder()

    private val file get() = File(folder.root, "hestia-active-login.v1")
    private val staging get() = File(folder.root, "hestia-active-login.v1.tmp")
    private var ids = 0

    /** A store as a new process would open it. */
    private fun store() = HestiaActiveLoginStore(folder.root) { "login-${++ids}" }

    private fun legacy(
        session: Session = Session.Missing,
        records: Boolean = false,
        signOutPending: Boolean = false,
        tagged: Boolean = false,
    ) = HestiaLegacyLogin(signOutPending, session, records, tagged)

    @Test
    fun aFreshInstallationHasNobodySignedIn() {
        assertNull(store().read())
        assertEquals(HestiaActiveLogin.None, store().migrate(legacy()))
        assertEquals(HestiaActiveLogin.None, store().read())
    }

    @Test
    fun aReadableSavedLoginAdoptsOnlyItsOwnOlderRecords() {
        val owner = store().migrate(legacy(Session.Saved("account-a"), records = true))
        assertEquals(HestiaActiveLogin.Owner("login-1", "account-a", adoptsLegacy = true), owner)
        assertEquals(owner, store().read())
        assertTrue(owner.owns(loginId = null, account = "account-a"))
        assertFalse(owner.owns(loginId = null, account = "account-b"))
        assertFalse(owner.owns(loginId = null, account = null))
        assertTrue(owner.owns(loginId = "login-1", account = null))
        assertFalse(owner.owns(loginId = "login-0", account = "account-a"))
    }

    /** Locked, the records may be another account's than the saved login's, so nothing acts until one is proven. */
    @Test
    fun anOlderLoginThatCannotBeReadIsHeldUntilItIsVerified() {
        for (legacy in listOf(legacy(Session.Locked), legacy(records = true))) {
            file.delete()
            val unverified = store().migrate(legacy) as HestiaActiveLogin.Unverified
            assertFalse(unverified.owns(loginId = null, account = "account-a"))
            assertFalse(unverified.owns(loginId = unverified.id, account = null))
            // A later start, still locked, keeps the id.
            assertEquals(unverified, store().migrate(legacy))

            assertEquals(Stored, store().verifyLegacy(unverified, "account-a"))
            val owner = checkNotNull(store().read())
            assertEquals(HestiaActiveLogin.Owner(unverified.id, "account-a", adoptsLegacy = true), owner)
            assertEquals(Superseded, store().verifyLegacy(unverified, "account-b"))
        }
    }

    @Test
    fun aLaterLoginNeverAdoptsOlderRecords() {
        val store = store()
        val first = store.migrate(legacy(Session.Saved("account-a"), records = true))
        assertEquals(Stored, store.signOut(first))
        assertEquals(Stored, store.signIn(HestiaActiveLogin.None, "login-new", "account-a"))
        val again = checkNotNull(store().read())
        assertEquals(HestiaActiveLogin.Owner("login-new", "account-a"), again)
        assertFalse(again.owns(loginId = null, account = "account-a"))
    }

    @Test
    fun anUnfinishedSignOutStaysASignOut() {
        val legacy = legacy(Session.Saved("account-a"), records = true, signOutPending = true)
        assertEquals(HestiaActiveLogin.None, store().migrate(legacy))
        assertFalse(HestiaActiveLogin.None.owns(loginId = null, account = "account-a"))
    }

    @Test
    fun aLostOrDamagedRecordIsNotTakenForSignedOut() {
        val legacy = legacy(Session.Saved("account-a"), records = true, tagged = true)
        assertEquals(HestiaActiveLogin.Unreadable, store().migrate(legacy))
        assertFalse(file.exists())

        for (damaged in listOf(
            "", "[]", "{}", """{"state":"later"}""", """{"state":"unverified"}""", """{"state":"unverified","login":" "}""",
            """{"state":"owner","account":"a","legacy":false}""", """{"state":"owner","login":"l","legacy":false}""",
            """{"state":"owner","login":"l","account":"a"}""", """{"state":"owner","login":7,"account":"a","legacy":true}""",
        )) {
            file.writeText(damaged)
            assertEquals(damaged, HestiaActiveLogin.Unreadable, store().read())
            assertEquals(damaged, HestiaActiveLogin.Unreadable, store().migrate(legacy()))
            assertEquals(damaged, file.readText())
        }
        // A verified sign-in repairs it.
        assertEquals(Stored, store().signIn(HestiaActiveLogin.Unreadable, "login-new", "account-a"))
        assertEquals(HestiaActiveLogin.Owner("login-new", "account-a"), store().read())
    }

    @Test
    fun aRecordThatCannotBeReadNowIsReadLater() {
        assertTrue(file.mkdir())
        val store = store()
        assertEquals(HestiaActiveLogin.Unreadable, store.read())
        assertTrue(file.delete())
        file.writeText("""{"state":"none"}""")
        assertEquals(HestiaActiveLogin.None, store.read())
    }

    @Test
    fun aChangeComparesWithTheLoginItWasDecidedOn() {
        val store = store()
        store.migrate(legacy())
        assertEquals(Stored, store.signIn(HestiaActiveLogin.None, "login-a", "account-a"))
        val a = checkNotNull(store.read())
        assertEquals(Stored, store.signIn(a, "login-c", "account-c"))
        // Late: a sign-out of A, and a sign-in that started beside A.
        assertEquals(Superseded, store.signOut(a))
        assertEquals(Superseded, store.signIn(a, "login-b", "account-b"))
        assertEquals(HestiaActiveLogin.Owner("login-c", "account-c"), store().read())
    }

    @Test
    fun aFailedChangeLeavesTheActiveLogin() {
        val store = store()
        store.migrate(legacy(Session.Saved("account-a")))
        val a = checkNotNull(store.read())
        assertTrue(File(staging, "blocked").mkdirs())
        assertEquals(Failed, store.signIn(a, "login-c", "account-c"))
        assertEquals(a, store.read())
        assertEquals(a, store().read())
        assertTrue(staging.deleteRecursively())
        assertEquals(Stored, store.signIn(a, "login-c", "account-c"))
    }

    @Test
    fun aMigrationThatCannotBeRecordedLetsNothingActAndRunsAgain() {
        assertTrue(File(staging, "blocked").mkdirs())
        val store = store()
        assertEquals(HestiaActiveLogin.Unreadable, store.migrate(legacy(Session.Saved("account-a"))))
        assertNull(store.read())
        assertTrue(staging.deleteRecursively())
        assertTrue(store.migrate(legacy(Session.Saved("account-a"))) is HestiaActiveLogin.Owner)
    }

    @Test
    fun aChangeWhoseFolderCannotBeFlushedIsInForceAndSettledLater() {
        val store = store()
        assertTrue(store.settle())
        var fails = true
        val flushed = mutableListOf<File>()
        store.forceDirectory = { if (fails) throw IOException("Synthetic failure") else flushed += it }
        store.migrate(legacy())
        assertEquals(NotDurable, store.signIn(HestiaActiveLogin.None, "login-a", "account-a"))
        assertEquals(HestiaActiveLogin.Owner("login-a", "account-a"), store.read())
        assertEquals(store.read(), store().read())
        assertFalse(store.settle())
        fails = false
        assertTrue(store.settle())
        assertTrue(store.settle())
        assertEquals(listOf(folder.root), flushed)
    }

    @Test
    fun onlyTheActiveLoginActs() {
        val store = store()
        store.migrate(legacy(Session.Saved("account-a")))
        val a = store.read() as HestiaActiveLogin.Owner
        assertEquals("sent", store.whileActive(a) { "sent" })
        assertEquals(Stored, store.signIn(a, "login-c", "account-c"))
        var acted = false
        assertNull(store.whileActive(a) { acted = true })
        assertEquals(Stored, store.signOut(checkNotNull(store.read())))
        assertNull(store.whileActive(a) { acted = true })
        assertFalse(acted)
    }
}
