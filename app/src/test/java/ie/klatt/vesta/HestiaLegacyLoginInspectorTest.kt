package ie.klatt.vesta

import android.app.Application
import android.content.Context
import android.security.keystore.UserNotAuthenticatedException
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class HestiaLegacyLoginInspectorTest {
    @get:Rule val folder = TemporaryFolder()

    private val origin = checkNotNull(HestiaOrigin.parse("https://home.example.test"))
    private val actor = "fixture-user"
    private val other = "other-user"
    private val account = alarmAccountKey(origin, actor)
    private val otherAccount = alarmAccountKey(origin, other)
    private val loginId = "94d0a31f-20e7-4a0f-bcd2-5076e30600a1"
    private val noBackup by lazy { folder.newFolder("no_backup") }
    private val files by lazy { folder.newFolder("files") }
    private val prefs by lazy { folder.newFolder("shared_prefs") }
    private val sessionFile get() = File(noBackup, "hestia-installation-session.v1")
    private val homeFile get() = File(noBackup, "vesta-alarm-home.v1")
    private val deviceFile get() = File(noBackup, "hestia-device-credential.v1")
    private val alertsFile get() = File(prefs, "alarm_push.xml")
    private val presenceFile get() = File(prefs, "alarm_presence.xml")
    private val currentMarker get() = File(noBackup, "hestia-installation-sign-out.v1")
    private val filesMarker get() = File(files, currentMarker.name)
    private val sessionKey = fixtureKey(1)
    private val homeKey = fixtureKey(2)
    private val deviceKey = fixtureKey(3)
    private val oldDeviceKey = fixtureKey(4)
    private var sessionLocked = false
    private var homeLocked = false
    private var deviceLocked = false
    private var locked: Boolean
        get() = sessionLocked && homeLocked && deviceLocked
        set(value) {
            sessionLocked = value
            homeLocked = value
            deviceLocked = value
        }
    @Volatile private var inspecting = false
    private val sessions by lazy {
        HestiaInstallationSessionStore(noBackup, object : HestiaInstallationSessionKeys {
            override fun current(): SecretKey {
                if (sessionLocked) throw UserNotAuthenticatedException()
                return sessionKey
            }

            override fun getOrCreate(): SecretKey {
                check(!inspecting)
                return sessionKey
            }
            override fun delete() = error("The session key must never be repaired in this fixture")
        }, legacySignOutDirectory = files)
    }
    private val devices by lazy {
        HestiaDeviceCredentialStore(noBackup, object : HestiaDeviceCredentialKeys {
            override fun current(): SecretKey = deviceKey
            override fun getOrCreate(): SecretKey {
                check(!inspecting)
                return deviceKey
            }
            override fun unlockedOnly(): SecretKey {
                if (deviceLocked) throw UserNotAuthenticatedException()
                return oldDeviceKey
            }
        })
    }
    private val inspector by lazy {
        HestiaLegacyLoginInspector(sessions, devices, homeFile, {
            if (homeLocked) throw UserNotAuthenticatedException()
            homeKey
        }, alertsFile)
    }

    @Test
    fun readsThePublished210AndMasterFormatsWithoutChangingAnyBytes() = runTest {
        for (old in listOf(true, false)) {
            writeInstall(old)
            File(noBackup, "${sessionFile.name}.tmp").writeText("fixture staging")
            File(noBackup, "hestia-device-revocations.v1").mkdirs()
            File(noBackup, "hestia-device-revocations.v1/fixture.retire").writeBytes(deviceFile.readBytes())
            File(prefs, "alarm_presence.xml").writeText(
                """<map><boolean name="clear_pending" value="false"/><string name="lost_fence">fixture-fence</string></map>""",
            )
            val read = inspectUnchanged()
            assertEquals(HestiaLegacyLogin.Session.Saved(account), read.login.session)
            assertEquals(setOf(account), read.login.accounts)
            assertEquals(HestiaLegacyRead.Found(HestiaLegacyRecordOwner(account, null)), read.home)
            assertEquals(read.home, read.device)
            assertEquals(read.home, read.alerts)
            assertEquals(HestiaLegacyRead.Found(HestiaLegacyHomeDebts(false, "fixture-fence")), read.homeDebts)
            assertEquals(HestiaLegacyRead.Missing, read.installation.noBackupMarker)
            assertEquals(HestiaLegacyRead.Missing, read.installation.filesMarker)
            assertFalse(read.login.tagged)
        }
    }

    @Test
    fun distinguishesMissingCorruptAndAnotherAccountForEveryRecord() = runTest {
        val paths = listOf(sessionFile, homeFile, alertsFile, deviceFile)
        fun HestiaLegacyLoginInspection.records() = listOf(installation.session, home, alerts, device)
        for ((index, path) in paths.withIndex()) {
            writeInstall()
            val original = path.readBytes()
            assertTrue(path.delete())
            val missing = inspectUnchanged()
            assertEquals(if (index == 0) HestiaLegacyLogin.Session.Missing else HestiaLegacyRead.Missing, missing.records()[index])

            if (path == alertsFile) {
                path.writeText("""<map><string name="account">$account</string><string name="enabled">true</string></map>""")
            } else {
                original[original.lastIndex] = (original.last().toInt() xor 1).toByte()
                path.writeBytes(original)
            }
            val corrupt = inspectUnchanged()
            val expected = if (index == 0) HestiaLegacyLogin.Session.Corrupt else HestiaLegacyRead.Corrupt
            assertEquals(expected, corrupt.records()[index])

            writeInstall(otherAt = index)
            val foreign = inspectUnchanged()
            if (index == 0) {
                assertEquals(otherAccount, (foreign.login.session as HestiaLegacyLogin.Session.Saved).account)
                assertEquals(setOf(account), foreign.login.accounts)
            } else {
                assertEquals(HestiaLegacyRead.Found(HestiaLegacyRecordOwner(otherAccount, null)), foreign.records()[index])
                assertEquals(setOf(account, otherAccount), foreign.login.accounts)
            }
        }
        paths.forEach { assertTrue(it.delete()) }
        assertEquals(emptySet<String>(), inspectUnchanged().login.accounts)
    }

    @Test
    fun lockedFirstStartWritesNothingAndDefersDecisionUntilUnlocked() = runTest {
        writeInstall(old = true)
        locked = true
        val read = inspectUnchanged()
        assertEquals(HestiaLegacyLogin.Session.Unavailable, read.login.session)
        assertEquals(HestiaLegacyRead.Unavailable, read.device)
        assertEquals(HestiaLegacyRead.Unavailable, read.home)
        assertNull(read.login.accounts)

        val activeDir = folder.newFolder()
        val active = HestiaActiveLoginStore(activeDir)
        assertNull(active.migrate(read.login, unlocked = false))
        assertNull(active.read())
        assertFalse(active.settle())
        assertFalse(active.isRetired(loginId = null, account = account))
        assertTrue(activeDir.listFiles().orEmpty().isEmpty())

        // Once unlocked, migration decides as before and adopts clean legacy records.
        locked = false
        val unlocked = inspectUnchanged()
        val decided = checkNotNull(active.migrate(unlocked.login, unlocked = true))
        val owner = decided.login as HestiaActiveLogin.Owner
        assertEquals(account, owner.account)
        assertTrue(owner.adoptsLegacy)
        assertEquals(decided, HestiaActiveLoginStore(activeDir).read())
        assertTrue(owner.owns(loginId = null, account = account))

        // Even after a 401 when Home and the v2 device key stay readable on a locked phone, a locked start writes nothing.
        writeInstall(old = false)
        assertTrue(sessionFile.delete())
        sessionLocked = true
        val post401Dir = folder.newFolder()
        val post401 = HestiaActiveLoginStore(post401Dir)
        val post401Read = inspectUnchanged()
        assertEquals(setOf(account), post401Read.login.accounts)
        assertNull(post401.migrate(post401Read.login, unlocked = false))
        assertNull(post401.read())
        assertTrue(post401Dir.listFiles().orEmpty().isEmpty())
        sessionLocked = false
        val post401Owner = checkNotNull(post401.migrate(inspectUnchanged().login, unlocked = true)).login as HestiaActiveLogin.Owner
        assertEquals(account, post401Owner.account)
        assertTrue(post401Owner.adoptsLegacy)

        // Session readable while an old device key is still unavailable on an unlocked start: non-adopting Owner, final.
        writeInstall(old = true)
        deviceLocked = true
        val partialDir = folder.newFolder()
        val partialActive = HestiaActiveLoginStore(partialDir)
        val partialOwner = partialActive.migrateUnlocked(inspectUnchanged().login).login as HestiaActiveLogin.Owner
        assertEquals(account, partialOwner.account)
        assertFalse(partialOwner.adoptsLegacy)
        assertFalse(partialOwner.owns(loginId = null, account = account))
        assertTrue(partialActive.isRetired(loginId = null, account = account))
        deviceLocked = false
        assertEquals(partialOwner, partialActive.migrateUnlocked(inspectUnchanged().login).login)
    }

    @Test
    fun readsBothMarkerLocationsAndComparesTargetedSignOutToTheSavedSession() = runTest {
        writeInstall()
        filesMarker.writeBytes(byteArrayOf())
        val damaged = inspectUnchanged()
        assertEquals(HestiaLegacyRead.Corrupt, damaged.installation.filesMarker)
        assertTrue(damaged.login.signOutPending)
        for ((path, flag) in listOf(filesMarker to 1, currentMarker to 2)) {
            path.writeBytes(byteArrayOf(flag.toByte()))
            val read = inspectUnchanged()
            assertTrue(read.login.signOutPending)
            val marker = if (flag == 1) read.installation.filesMarker else read.installation.noBackupMarker
            val destination = if (flag == 1) HestiaSignOutDestination.SignIn else HestiaSignOutDestination.Address
            assertEquals(HestiaLegacyRead.Found(HestiaLegacySignOut(destination, null, true)), marker)
        }
        val target = digest("${origin.address}\u0000fixture-session".encodeToByteArray())
        currentMarker.writeBytes(byteArrayOf(2) + target)
        assertTrue(inspectUnchanged().login.signOutPending)

        // While locked, migration does nothing; on an unlocked start where the session stays unavailable it fails closed.
        locked = true
        val lockedStore = HestiaActiveLoginStore(folder.newFolder())
        val lockedLogin = inspectUnchanged().login
        assertTrue(lockedLogin.signOutPending)
        assertNull(lockedStore.migrate(lockedLogin, unlocked = false))
        assertFalse(lockedStore.isRetired(loginId = null, account = account))
        assertEquals(HestiaActiveLogin.None, lockedStore.migrateUnlocked(lockedLogin).login)
        assertTrue(lockedStore.isRetired(loginId = null, account = account))

        locked = false
        sessionFile.writeBytes(sessionBytes(actor, token = "new-fixture-session"))
        val newer = inspectUnchanged()
        assertEquals(
            HestiaLegacyRead.Found(HestiaLegacySignOut(HestiaSignOutDestination.Address, target.toHexDigest(), false)),
            newer.installation.noBackupMarker,
        )
        assertFalse(newer.login.signOutPending)
        val active = HestiaActiveLoginStore(noBackup)
        val owner = active.migrateUnlocked(newer.login).login as HestiaActiveLogin.Owner
        assertEquals(account, owner.account)
        assertFalse(owner.adoptsLegacy)
        assertFalse(owner.owns(loginId = null, account = account))
        assertTrue(active.isRetired(loginId = null, account = account))
    }

    @Test
    fun readsAnAlertPreferenceBackupWithoutRestoringIt() = runTest {
        writeInstall()
        File(alertsFile.path + ".bak").writeText(alertsXml(otherAccount, loginId))
        val read = inspectUnchanged()
        assertEquals(HestiaLegacyRead.Found(HestiaLegacyRecordOwner(otherAccount, loginId)), read.alerts)
        assertTrue(read.login.tagged)
    }

    @Test
    fun anOffAlertBindingCannotBringBackACompletedSignOut() = runTest {
        alertsFile.writeText("""<map><boolean name="enabled" value="false"/><string name="account">$account</string></map>""")
        val read = inspectUnchanged()
        assertEquals(HestiaLegacyRead.Inactive(HestiaLegacyRecordOwner(account, null)), read.alerts)
        assertEquals(HestiaLegacyRead.Found(HestiaLegacyAlertDebts(false, null)), read.alertDebts)
        assertEquals(HestiaActiveLogin.None, HestiaActiveLoginStore(noBackup).migrateUnlocked(read.login).login)

        alertsFile.writeText(alertsXml(account, null, enabled = false))
        val withDebt = inspectUnchanged()
        assertEquals(read.alerts, withDebt.alerts)
        assertEquals(HestiaLegacyRead.Found(HestiaLegacyAlertDebts(true, account)), withDebt.alertDebts)
        assertEquals(emptySet<String>(), withDebt.login.accounts)
    }

    @Test
    fun anInstalledCredentialOwedRevocationCannotBringBackASignedOutLogin() = runTest {
        writeInstall()
        listOf(sessionFile, homeFile, alertsFile).forEach { assertTrue(it.delete()) }
        val device = (devices.readInstalled() as HestiaDeviceCredentialRead.Found).credential
        assertTrue(devices.queueRevocation(device))
        assertEquals(HestiaDeviceCredentialRead.Missing, devices.readInstalled())
        val read = inspectUnchanged()
        assertEquals(HestiaLegacyRead.Inactive(HestiaLegacyRecordOwner(account, null)), read.device)
        assertEquals(HestiaActiveLogin.None, HestiaActiveLoginStore(noBackup).migrateUnlocked(read.login).login)
    }

    @Test
    fun taggedDeviceRecordsOutsideInstalledSlotMarkLoginLostWithoutNamingALiveAccount() = runTest {
        val revocationsDir = File(noBackup, "hestia-device-revocations.v1")
        val expiredDir = File(noBackup, "hestia-device-expired-slots.v1")
        fun deviceBytes(actorName: String, tag: String?, old: Boolean = false) = seal(
            """{"origin":"${origin.address}","actor":"$actorName","owner":"fixture-ledger","owner_key":"${"a".repeat(43)}","scope":"device","token_id":"fixture-slot","expires_at":"2030-04-04T09:30:45Z","issued_permissions":["budget.view","presence.report"],"token":"fixture-device"${tagField(tag)}}""",
            if (old) oldDeviceKey else deviceKey,
            if (old) 1 else 2,
            "Vesta Hestia device credential v1",
        )
        val locations = listOf(
            File(revocationsDir, "fixture.retire"),
            File(revocationsDir, "fixture.revoke"),
            File(expiredDir, "fixture.slot"),
        )
        for (target in locations) {
            listOf(sessionFile, homeFile, deviceFile, alertsFile, presenceFile).forEach { it.delete() }
            revocationsDir.deleteRecursively()
            expiredDir.deleteRecursively()
            alertsFile.writeText(alertsXml(account, null))
            assertTrue(checkNotNull(target.parentFile).mkdirs())

            // Tagged auxiliary record (even under the older v1 key) is read-only tag evidence and never names a live account.
            target.writeBytes(deviceBytes(other, loginId, old = true))
            val tagged = inspectUnchanged()
            assertEquals(target.name, HestiaLegacyRead.Missing, tagged.device)
            assertEquals(target.name, setOf(account), tagged.login.accounts)
            assertTrue(target.name, tagged.login.tagged)
            assertEquals(
                target.name,
                HestiaActiveLogin.Unreadable,
                HestiaActiveLoginStore(folder.newFolder()).migrateUnlocked(tagged.login).login,
            )

            // An untagged auxiliary record for another account neither marks tagged nor names a live account.
            target.writeBytes(deviceBytes(other, tag = null, old = true))
            val untagged = inspectUnchanged()
            assertFalse(target.name, untagged.login.tagged)
            assertEquals(target.name, setOf(account), untagged.login.accounts)
            val owner = HestiaActiveLoginStore(folder.newFolder()).migrateUnlocked(untagged.login).login as HestiaActiveLogin.Owner
            assertEquals(account, owner.account)
            assertTrue(owner.adoptsLegacy)

            // A corrupt auxiliary record fails closed without quarantining or mutating files on disk.
            target.writeText("damaged fixture")
            val corrupt = inspectUnchanged()
            assertFalse(target.name, corrupt.login.tagged)
            assertNull(target.name, corrupt.login.accounts)
            assertEquals(
                target.name,
                HestiaActiveLogin.None,
                HestiaActiveLoginStore(folder.newFolder()).migrateUnlocked(corrupt.login).login,
            )
        }
    }

    @Test
    fun aTaggedSupersededSessionMarksTheActiveLoginLostInsteadOfAdoptingUntaggedAlerts() = runTest {
        sessionFile.writeBytes(sessionBytes(actor, tag = loginId))
        val marker = File(noBackup, "hestia-installation-session.v1.superseded/fixture-write")
        assertTrue(checkNotNull(marker.parentFile).mkdirs())
        marker.writeBytes(ByteArray(0))
        alertsFile.writeText(alertsXml(account, null))

        assertEquals(HestiaInstallationSessionRead.Missing, sessions.read())

        val directRead = inspectUnchanged()
        assertEquals(HestiaLegacyLogin.Session.Superseded(loginId), directRead.login.session)
        assertTrue(directRead.login.tagged)
        val directStore = HestiaActiveLoginStore(folder.newFolder())
        assertEquals(HestiaActiveLogin.Unreadable, directStore.migrateUnlocked(directRead.login).login)
        assertFalse(directStore.isRetired(loginId))
        assertFalse(directStore.isRetired(loginId = null, account = account))

        // An untagged superseded session still counts as clean when the remaining records are clean.
        sessionFile.writeBytes(sessionBytes(actor, tag = null))
        val untaggedRead = inspectUnchanged()
        assertEquals(HestiaLegacyLogin.Session.Superseded(null), untaggedRead.login.session)
        assertFalse(untaggedRead.login.tagged)
        val cleanOwner = HestiaActiveLoginStore(folder.newFolder()).migrateUnlocked(untaggedRead.login).login as HestiaActiveLogin.Owner
        assertEquals(account, cleanOwner.account)
        assertTrue(cleanOwner.adoptsLegacy)
    }

    @Test
    fun homePairingStateSurvivingSignOutIsInactiveButKeepsItsTag() = runTest {
        val pairingState = """"reporting":false,"replaced":"fixture-previous-token","enroll_unsettled":true,"unpairing":true"""
        homeFile.writeBytes(seal("{$pairingState}", homeKey))
        val read = inspectUnchanged()
        assertEquals(HestiaActiveLogin.None, HestiaActiveLoginStore(noBackup).migrateUnlocked(read.login).login)
        assertEquals(HestiaLegacyRead.Inactive(HestiaLegacyRecordOwner(null, null)), read.home)

        homeFile.writeBytes(seal("{$pairingState${tagField(loginId)}}", homeKey))
        val tagged = inspectUnchanged()
        assertEquals(HestiaLegacyRead.Inactive(HestiaLegacyRecordOwner(null, loginId)), tagged.home)
        assertTrue(tagged.login.tagged)
        assertEquals(emptySet<String>(), tagged.login.accounts)
        assertEquals(HestiaActiveLogin.Unreadable, HestiaActiveLoginStore(folder.newFolder()).migrateUnlocked(tagged.login).login)

        homeFile.writeBytes(seal("""{$pairingState,"pairing_login_id":"$loginId"}""", homeKey))
        val pairingTagged = inspectUnchanged()
        assertEquals(HestiaLegacyRead.Inactive(HestiaLegacyRecordOwner(null, null)), pairingTagged.home)
        assertEquals(loginId, pairingTagged.homePairingLoginId)
        assertTrue(pairingTagged.login.tagged)
        assertEquals(emptySet<String>(), pairingTagged.login.accounts)
        assertEquals(HestiaActiveLogin.Unreadable, HestiaActiveLoginStore(folder.newFolder()).migrateUnlocked(pairingTagged.login).login)
    }

    @Test
    fun aHomeOwedClearingCannotBringBackASignedOutLogin() = runTest {
        writeInstall()
        listOf(sessionFile, deviceFile, alertsFile).forEach { assertTrue(it.delete()) }
        File(prefs, "alarm_presence.xml").writeText(
            """<map><boolean name="clear_pending" value="true"/><string name="lost_fence">fixture-fence</string></map>""",
        )
        val read = inspectUnchanged()
        assertEquals(HestiaLegacyRead.Inactive(), read.home)
        assertEquals(HestiaLegacyRead.Found(HestiaLegacyHomeDebts(true, "fixture-fence")), read.homeDebts)
        assertEquals(HestiaActiveLogin.None, HestiaActiveLoginStore(noBackup).migrateUnlocked(read.login).login)
    }

    @Test
    fun aPendingHomeClearStillChecksHomeTagsAndLockState() = runTest {
        val pairingState = """"reporting":false,"replaced":"fixture-previous-token","pairing_login_id":"$loginId""""
        homeFile.writeBytes(seal("{$pairingState}", homeKey))
        alertsFile.writeText(alertsXml(account, null))
        presenceFile.writeText("""<map><boolean name="clear_pending" value="true"/></map>""")

        val tagged = inspectUnchanged()
        assertTrue(tagged.login.tagged)
        assertEquals(HestiaActiveLogin.Unreadable, HestiaActiveLoginStore(folder.newFolder()).migrateUnlocked(tagged.login).login)

        homeLocked = true
        val lockedRead = inspectUnchanged()
        assertEquals(HestiaLegacyRead.Unavailable, lockedRead.home)
        val lockedStore = HestiaActiveLoginStore(folder.newFolder())
        assertEquals(HestiaActiveLogin.None, lockedStore.migrateUnlocked(lockedRead.login).login)
        assertTrue(lockedStore.isRetired(loginId = null, account = account))
    }

    @Test
    fun mixedReportingOwnerAndRetainedPairingTagAreNotMerged() = runTest {
        val ownerA = HestiaActiveLogin.Owner(loginId, account, adoptsLegacy = true)
        val ownerB = HestiaActiveLogin.Owner("other-login-id", otherAccount, adoptsLegacy = true)

        // Reporting enrollment for B plus retained pairing state for A must not merge into (B, A).
        homeFile.writeBytes(seal(
            """{"reporting":true,"latitude":47.5,"longitude":19.0,"home_id":"fixture-home","account":"$otherAccount","fence_boot":4,"replaced":"fixture-previous-token","pairing_login_id":"$loginId"}""",
            homeKey,
        ))
        val mixed = inspectUnchanged()
        assertEquals(HestiaLegacyRead.Found(HestiaLegacyRecordOwner(otherAccount, null)), mixed.home)
        assertEquals(loginId, mixed.homePairingLoginId)
        assertTrue(mixed.login.tagged)
        assertEquals(HestiaActiveLogin.Unreadable, HestiaActiveLoginStore(folder.newFolder()).migrateUnlocked(mixed.login).login)
        val mixedOwner = (mixed.home as HestiaLegacyRead.Found).value
        assertFalse(ownerA.owns(mixedOwner.loginId, mixedOwner.account))

        // An old file with reporting=true, account=B, and login_id=A is not clean and owned by neither A nor B.
        homeFile.writeBytes(seal(
            """{"reporting":true,"latitude":47.5,"longitude":19.0,"home_id":"fixture-home","account":"$otherAccount","fence_boot":4${tagField(loginId)}}""",
            homeKey,
        ))
        val contradictory = inspectUnchanged()
        assertTrue(contradictory.login.tagged)
        assertEquals(HestiaActiveLogin.Unreadable, HestiaActiveLoginStore(folder.newFolder()).migrateUnlocked(contradictory.login).login)
        val contradictoryOwner = (contradictory.home as HestiaLegacyRead.Found).value
        assertFalse(ownerA.owns(contradictoryOwner.loginId, contradictoryOwner.account))
        assertFalse(ownerB.owns(contradictoryOwner.loginId, contradictoryOwner.account))
    }

    @Test
    fun missingDeviceKeyDuringInspectionIsUnavailableAndNotClean() = runTest {
        val missingKeyDevices = HestiaDeviceCredentialStore(noBackup, object : HestiaDeviceCredentialKeys {
            override fun current(): SecretKey? = null
            override fun getOrCreate(): SecretKey = error("Inspection must not create a device key")
            override fun unlockedOnly(): SecretKey? = null
        })
        val missingKeyInspector = HestiaLegacyLoginInspector(sessions, missingKeyDevices, homeFile, { homeKey }, alertsFile)

        for (old in listOf(true, false)) {
            writeInstall(old = old)
            val withSession = missingKeyInspector.inspect()
            assertEquals(HestiaLegacyRead.Unavailable, withSession.device)
            assertNull(withSession.login.accounts)
            val sessionStore = HestiaActiveLoginStore(folder.newFolder())
            val owner = sessionStore.migrateUnlocked(withSession.login).login as HestiaActiveLogin.Owner
            assertEquals(account, owner.account)
            assertFalse(owner.adoptsLegacy)
            assertTrue(sessionStore.isRetired(loginId = null, account = account))

            assertTrue(sessionFile.delete())
            val withoutSession = missingKeyInspector.inspect()
            assertEquals(HestiaLegacyRead.Unavailable, withoutSession.device)
            val noSessionStore = HestiaActiveLoginStore(folder.newFolder())
            assertEquals(HestiaActiveLogin.None, noSessionStore.migrateUnlocked(withoutSession.login).login)
            assertTrue(noSessionStore.isRetired(loginId = null, account = account))
        }
    }

    @Test
    fun aPreferenceRenameBetweenOpensStillFindsTheBackup() = runTest {
        alertsFile.writeText(alertsXml(account, null))
        val backup = File(alertsFile.path + ".bak")
        inspector.openPreferences = { file ->
            if (file == alertsFile) Files.move(alertsFile.toPath(), backup.toPath(), ATOMIC_MOVE)
            Files.newInputStream(file.toPath())
        }
        assertEquals(HestiaLegacyRead.Found(HestiaLegacyRecordOwner(account, null)), inspector.inspect().alerts)
        assertFalse(alertsFile.exists())
        assertEquals(alertsXml(account, null), backup.readText())
    }

    @Test
    fun anIncompleteAlertWriteRetriesFromTheBackup() = runTest {
        simulatePreferenceWrite(alertsFile, alertsXml(account, null))
        assertEquals(HestiaLegacyRead.Found(HestiaLegacyRecordOwner(account, null)), inspectUnchanged().alerts)
    }

    @Test
    fun anIncompletePresenceWriteRetriesFromTheBackup() = runTest {
        simulatePreferenceWrite(
            presenceFile,
            """<map><boolean name="clear_pending" value="true"/><string name="lost_fence">fixture-fence</string></map>""",
        )
        val read = inspectUnchanged()
        assertEquals(HestiaLegacyRead.Found(HestiaLegacyHomeDebts(true, "fixture-fence")), read.homeDebts)
        assertEquals(HestiaLegacyRead.Inactive(), read.home)
    }

    private fun simulatePreferenceWrite(file: File, committed: String) {
        file.writeText("<map><string")
        val backup = File(file.path + ".bak").apply { writeText(committed) }
        var firstMainOpen = false
        inspector.openPreferences = {
            if (it == backup && !firstMainOpen) throw NoSuchFileException(it.path)
            if (it == file) firstMainOpen = true
            Files.newInputStream(it.toPath())
        }
    }

    @Test
    fun corruptHomeOrDeviceMarksLegacyRecordsForeignAndRetirable() = runTest {
        for (index in 0..1) {
            writeInstall()
            val damaged = listOf(homeFile, deviceFile)[index]
            damaged.writeText("damaged fixture")

            val withSession = inspectUnchanged()
            val sessionStore = HestiaActiveLoginStore(folder.newFolder())
            val owner = sessionStore.migrateUnlocked(withSession.login).login as HestiaActiveLogin.Owner
            assertEquals(account, owner.account)
            assertFalse(owner.adoptsLegacy)
            assertTrue(sessionStore.isRetired(loginId = null, account = account))

            assertTrue(sessionFile.delete())
            val withoutSession = inspectUnchanged()
            val active = HestiaActiveLoginStore(folder.newFolder())
            assertEquals(HestiaActiveLogin.None, active.migrateUnlocked(withoutSession.login).login)
            assertTrue(active.isRetired(loginId = null, account = account))
        }
    }

    @Test
    fun malformedOwnershipFieldsAreReadAsCorruptAfterReopeningStores() = runTest {
        val malformedJsonValues = listOf("123", "true", "null", "\"\"", "\"   \"", "[]", "{}")

        // 1. Home vault: malformed account, login_id, or pairing_login_id in a validly sealed record.
        for (field in listOf("account", "login_id", "pairing_login_id")) {
            for (bad in malformedJsonValues) {
                writeInstall()
                val baseAccount = if (field == "account") "" else ""","account":"$account""""
                val body = """{"reporting":true,"latitude":47.5,"longitude":19.0,"home_id":"fixture-home","fence_boot":4$baseAccount,"$field":$bad}"""
                homeFile.writeBytes(seal(body, homeKey))
                val reopenedVault = AlarmHomeVault(homeFile, File(noBackup, "home.tmp"), KeystoreAlarmHomeCipher { homeKey })
                assertEquals("vault $field=$bad", AlarmEnrollment(), reopenedVault.read())
                val freshInspector = HestiaLegacyLoginInspector(sessions, devices, homeFile, { homeKey }, alertsFile)
                assertEquals("inspector home $field=$bad", HestiaLegacyRead.Corrupt, freshInspector.inspect().home)
            }
        }

        // 2. Device credential store: malformed login_id in a validly sealed record.
        for (bad in malformedJsonValues) {
            writeInstall()
            val body = """{"origin":"${origin.address}","actor":"$actor","owner":"fixture-ledger","owner_key":"${"a".repeat(43)}","scope":"device","token_id":"fixture-slot","expires_at":"2030-04-04T09:30:45Z","issued_permissions":["budget.view","presence.report"],"token":"fixture-device","login_id":$bad}"""
            deviceFile.writeBytes(seal(body, deviceKey, 2, "Vesta Hestia device credential v1"))
            val reopenedDevices = HestiaDeviceCredentialStore(noBackup, object : HestiaDeviceCredentialKeys {
                override fun current(): SecretKey = deviceKey
                override fun getOrCreate(): SecretKey = error("Must not create key")
            })
            assertEquals("device read $bad", HestiaDeviceCredentialRead.Corrupt, reopenedDevices.readInstalled())
            assertEquals("device inspect $bad", HestiaLegacyRead.Corrupt, reopenedDevices.inspectInstalled())
            val freshInspector = HestiaLegacyLoginInspector(sessions, reopenedDevices, homeFile, { homeKey }, alertsFile)
            assertEquals("inspector device $bad", HestiaLegacyRead.Corrupt, freshInspector.inspect().device)
        }

        // 3. Session store: malformed login_id in a validly sealed record.
        for (bad in malformedJsonValues) {
            writeInstall()
            val body = """{"origin":"${origin.address}","actor":"$actor","token":"fixture-session","write":"fixture-write","login_id":$bad}"""
            sessionFile.writeBytes(seal(body, sessionKey, 1, "Vesta Hestia installation session v1"))
            val reopenedSessions = HestiaInstallationSessionStore(noBackup, object : HestiaInstallationSessionKeys {
                override fun current(): SecretKey = sessionKey
                override fun getOrCreate(): SecretKey = error("Must not create key")
                override fun delete() = error("Must not delete key")
            }, legacySignOutDirectory = files)
            assertEquals("session inspect $bad", HestiaLegacyLogin.Session.Corrupt, reopenedSessions.inspectLegacy().session)
            assertEquals("session read $bad", HestiaInstallationSessionRead.Corrupt, reopenedSessions.read())
        }

        // 4. Alerts preferences: blank account or blank/non-string login_id is Corrupt.
        for (xml in listOf(
            """<map><boolean name="enabled" value="true"/><string name="account"></string></map>""",
            """<map><boolean name="enabled" value="true"/><string name="account">   </string></map>""",
            """<map><boolean name="enabled" value="false"/><string name="account"></string></map>""",
            """<map><boolean name="enabled" value="true"/><string name="account">$account</string><string name="login_id"></string></map>""",
            """<map><boolean name="enabled" value="true"/><string name="account">$account</string><string name="login_id">   </string></map>""",
            """<map><boolean name="enabled" value="true"/><string name="account">$account</string><int name="login_id" value="7"/></map>""",
        )) {
            listOf(sessionFile, homeFile, deviceFile, presenceFile).forEach { it.delete() }
            alertsFile.writeText(xml)
            val freshInspector = HestiaLegacyLoginInspector(sessions, devices, homeFile, { homeKey }, alertsFile)
            val read = freshInspector.inspect()
            assertEquals("alerts $xml", HestiaLegacyRead.Corrupt, read.alerts)
            assertNull("accounts $xml", read.login.accounts)
            assertEquals(HestiaActiveLogin.None, HestiaActiveLoginStore(folder.newFolder()).migrateUnlocked(read.login).login)
        }
    }

    @Test
    fun anOversizedHomeFileIsReadAsCorruptWithoutExhaustingMemory() = runTest {
        writeInstall()
        assertTrue(homeFile.delete())
        // Sparse, so it takes no disk space and fails any unbounded read with OutOfMemoryError.
        RandomAccessFile(homeFile, "rw").use { it.setLength(3L shl 30) }
        val sparseRead = inspector.inspect()
        assertEquals(HestiaLegacyRead.Corrupt, sparseRead.home)
        assertNull(sparseRead.login.accounts)
        val reopenedVault = AlarmHomeVault(homeFile, File(noBackup, "home.tmp"), KeystoreAlarmHomeCipher { homeKey })
        assertEquals(AlarmEnrollment(), reopenedVault.read())

        // Even a single byte over the maximum envelope size is Corrupt.
        assertTrue(homeFile.delete())
        RandomAccessFile(homeFile, "rw").use { it.setLength(16L * 1024 + 1) }
        assertEquals(HestiaLegacyRead.Corrupt, inspector.inspect().home)
    }

    @Test
    fun migrationMatrixForSessionsMarkersAndAlarmRecords() {
        val directory = folder.newFolder()
        val id = "fixture-active"
        fun freshStore(): HestiaActiveLoginStore {
            directory.listFiles().orEmpty().forEach { Files.delete(it.toPath()) }
            return HestiaActiveLoginStore(directory) { id }
        }
        val none = HestiaActiveLogin.None
        val ownerA = HestiaActiveLogin.Owner(id, account, adoptsLegacy = true)
        val ownerANoAdopt = HestiaActiveLogin.Owner(id, account, adoptsLegacy = false)
        val ownerB = HestiaActiveLogin.Owner(id, otherAccount, adoptsLegacy = true)
        val missing = HestiaLegacyRead.Missing
        val liveA = HestiaLegacyRead.Found(HestiaLegacyRecordOwner(account, null))
        val liveB = HestiaLegacyRead.Found(HestiaLegacyRecordOwner(otherAccount, null))
        val unnamed = HestiaLegacyRead.Found(HestiaLegacyRecordOwner(null, null))
        val lockedRecord = HestiaLegacyRead.Unavailable
        val corrupt = HestiaLegacyRead.Corrupt
        val records = listOf(missing, liveA, liveB, unnamed, HestiaLegacyRead.Inactive(liveB.value), lockedRecord, corrupt)
        fun whileLocked(record: HestiaLegacyRead<HestiaLegacyRecordOwner>) = if (record == missing) missing else lockedRecord

        // Columns: no marker, 1-byte sign-out, matching target, other target, corrupt marker, unavailable marker.
        // Null defers to the clean-case check on the alarm records.
        val rows = listOf(
            HestiaLegacyLogin.Session.Missing to listOf(null, none, none, none, none, none),
            HestiaLegacyLogin.Session.Superseded() to listOf(null, none, none, none, none, none),
            HestiaLegacyLogin.Session.Saved(account) to listOf(null, none, none, ownerANoAdopt, none, none),
            HestiaLegacyLogin.Session.Unavailable to listOf(none, none, none, none, none, none),
            HestiaLegacyLogin.Session.Corrupt to listOf(none, none, none, none, none, none),
        )
        for ((session, outcomes) in rows) {
            val saved = session is HestiaLegacyLogin.Session.Saved
            val lockedSession = when (session) {
                HestiaLegacyLogin.Session.Missing -> HestiaLegacyLogin.Session.Missing
                else -> HestiaLegacyLogin.Session.Unavailable
            }
            fun marker(target: String?, matches: Boolean?) =
                HestiaLegacyRead.Found(HestiaLegacySignOut(HestiaSignOutDestination.SignIn, target, matches))
            val markers = listOf(
                missing,
                marker(null, true.takeIf { saved }),
                marker("current", true.takeIf { saved }),
                marker("other", false.takeIf { saved }),
                corrupt,
                lockedRecord,
            )
            for ((signOut, fixedOutcome) in markers.zip(outcomes)) {
                val lockedMarker = (signOut as? HestiaLegacyRead.Found)?.let {
                    HestiaLegacyRead.Found(it.value.copy(matchesSession = null))
                } ?: signOut
                for (home in records) for (alerts in records) for (device in records) {
                    val alarmRecords = listOf(home, alerts, device)
                    val allReadableAndNamed = lockedRecord !in alarmRecords && corrupt !in alarmRecords && unnamed !in alarmRecords
                    val expected = when {
                        fixedOutcome != null -> fixedOutcome
                        saved -> if (allReadableAndNamed && liveB !in alarmRecords) ownerA else ownerANoAdopt
                        !allReadableAndNamed || liveA in alarmRecords && liveB in alarmRecords -> none
                        liveA in alarmRecords -> ownerA
                        liveB in alarmRecords -> ownerB
                        else -> none
                    }
                    val inspection = HestiaLegacyLoginInspection(
                        HestiaLegacySessionInspection(session, signOut, missing), home, alerts, device,
                    )
                    val row = "$session / $signOut / $alarmRecords"
                    val directStore = freshStore()
                    val direct = directStore.migrateUnlocked(inspection.login).login
                    assertEquals(row, expected, direct)
                    assertEquals("Retire A: $row", !direct.owns(null, account), directStore.isRetired(null, account))
                    assertEquals("Retire B: $row", !direct.owns(null, otherAccount), directStore.isRetired(null, otherAccount))

                    // A locked first start writes nothing and retires nothing; the next unlocked start decides as before.
                    val lockedInspection = inspection.copy(
                        installation = HestiaLegacySessionInspection(lockedSession, lockedMarker, missing),
                        home = whileLocked(home),
                        device = whileLocked(device),
                    )
                    val active = freshStore()
                    assertNull("Locked first: $row", active.migrate(lockedInspection.login, unlocked = false))
                    assertNull("Unread while locked: $row", active.read())
                    assertFalse("No retire A while locked: $row", active.isRetired(null, account))
                    assertFalse("No retire B while locked: $row", active.isRetired(null, otherAccount))
                    assertEquals("Decides on unlock: $row", direct, active.migrateUnlocked(inspection.login).login)
                    assertEquals("Stable on later lock: $row", direct, active.migrate(lockedInspection.login, unlocked = false)?.login)
                }
            }
        }
    }

    @Test
    fun taggedRecordsSurviveOrdinaryRewritesIncludingCredentialJournalAndQueue() = runTest {
        writeInstall(old = true, tag = loginId)
        assertTrue(inspectUnchanged().login.tagged)
        val session = (sessions.read() as HestiaInstallationSessionRead.Found).session
        assertEquals(loginId, session.loginId)
        assertTrue(sessions.save(session, writeId = "fixture-rewrite"))
        assertEquals(loginId, (sessions.read() as HestiaInstallationSessionRead.Found).session.loginId)

        val home = AlarmHomeVault(homeFile, File(noBackup, "home.tmp"), KeystoreAlarmHomeCipher { homeKey })
        assertTrue(home.update { it.copy(lastPlace = AlarmPlace.Away) })
        assertEquals(HestiaLegacyRead.Found(HestiaLegacyRecordOwner(account, loginId)), inspectUnchanged().home)

        val device = (devices.readInstalled() as HestiaDeviceCredentialRead.Found).credential
        assertEquals(2.toByte(), deviceFile.readBytes()[0])
        assertEquals(loginId, device.loginId)
        assertEquals(loginId, device.asExpired().loginId)
        assertTrue(devices.queueRevocation(device))
        assertEquals(loginId, devices.readRevocations().credentials.single().loginId)
        assertTrue(devices.clear())
        assertTrue(devices.queueRevocation(device))
        assertEquals(loginId, devices.readRevocations().credentials.single().loginId)
        assertTrue(devices.dropRevocation(device))
        assertTrue(devices.journalRetirement(device))
        devices.settleRetirements()
        assertEquals(loginId, devices.readRevocations().credentials.single().loginId)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val alerts = SharedAlarmPushPreferences(context)
        alerts.setOwner(account, loginId)
        alerts.turnOff(invalidate = true)
        assertEquals(loginId, SharedAlarmPushPreferences(context).loginId)
        val alertInspection = HestiaLegacyLoginInspector.open(context).inspect()
        assertEquals(
            HestiaLegacyRead.Inactive(HestiaLegacyRecordOwner(account, loginId)),
            alertInspection.alerts,
        )
        assertEquals(HestiaLegacyRead.Found(HestiaLegacyAlertDebts(true, null)), alertInspection.alertDebts)
    }

    private fun HestiaActiveLoginStore.migrateUnlocked(legacy: HestiaLegacyLogin) =
        checkNotNull(migrate(legacy, unlocked = true))

    private suspend fun inspectUnchanged(): HestiaLegacyLoginInspection {
        val ready = inspector
        val before = filesOnDisk()
        val read = try {
            inspecting = true
            ready.inspect()
        } finally {
            inspecting = false
        }
        val after = filesOnDisk()
        assertEquals(before.keys, after.keys)
        before.forEach { (path, bytes) -> assertArrayEquals(path, bytes, after[path]) }
        return read
    }

    private fun filesOnDisk() = folder.root.walkTopDown().associate {
        it.relativeTo(folder.root).path to if (it.isFile) it.readBytes() else null
    }

    private fun writeInstall(old: Boolean = false, otherAt: Int = -1, tag: String? = null, revoking: Boolean = false) {
        sessionFile.writeBytes(sessionBytes(if (otherAt == 0) other else actor, tag = tag))
        val homeAccount = if (otherAt == 1) otherAccount else account
        val homeFields = if (old) "" else ""","undelivered":true,"enroll_asked":true"""
        homeFile.writeBytes(seal(
            """{"reporting":true,"latitude":47.5,"longitude":19.0,"home_id":"fixture-home","account":"$homeAccount","fence_boot":4$homeFields${tagField(tag)}}""",
            homeKey,
        ))
        alertsFile.writeText(alertsXml(if (otherAt == 2) otherAccount else account, tag))
        val deviceActor = if (otherAt == 3) other else actor
        val deviceFields = if (revoking) ""","revoking":true""" else ""
        deviceFile.writeBytes(seal(
            """{"origin":"${origin.address}","actor":"$deviceActor","owner":"fixture-ledger","owner_key":"${"a".repeat(43)}","scope":"device","token_id":"fixture-slot","expires_at":"2030-04-04T09:30:45Z","issued_permissions":["budget.view","presence.report"],"token":"fixture-device"$deviceFields${tagField(tag)}}""",
            if (old) oldDeviceKey else deviceKey,
            if (old) 1 else 2,
            "Vesta Hestia device credential v1",
        ))
    }

    private fun sessionBytes(actor: String, token: String = "fixture-session", tag: String? = null): ByteArray = seal(
        """{"origin":"${origin.address}","actor":"$actor","token":"$token","write":"fixture-write"${tagField(tag)}}""",
        sessionKey, 1, "Vesta Hestia installation session v1",
    )

    private fun alertsXml(account: String, tag: String?, enabled: Boolean = true) = """
        <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
        <map>
            <boolean name="enabled" value="$enabled" />
            <string name="account">$account</string>
            <string name="fingerprint">fixture-fingerprint</string>
            <string name="install_id">fixture-install</string>
            <boolean name="invalidation_pending" value="true" />
            <string name="unregister_owed">$account</string>
            ${tag?.let { """<string name="login_id">$it</string>""" }.orEmpty()}
        </map>
    """.trimIndent()

    private fun tagField(tag: String?) = tag?.let { ""","login_id":"$it"""" }.orEmpty()

    private fun seal(body: String, key: SecretKey, version: Byte? = null, aad: String? = null): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key)
            aad?.let { updateAAD(it.encodeToByteArray()) }
        }
        return byteArrayOf(version ?: cipher.iv.size.toByte()) + cipher.iv + cipher.doFinal(body.encodeToByteArray())
    }

    private fun fixtureKey(value: Byte): SecretKey = SecretKeySpec(ByteArray(32) { value }, "AES")
    private fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
