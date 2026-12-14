package ie.klatt.vesta

import android.app.Application
import android.content.Context
import android.security.keystore.UserNotAuthenticatedException
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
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
    private var sessionKeyRead: () -> Unit = {}
    private val sessions by lazy {
        HestiaInstallationSessionStore(noBackup, object : HestiaInstallationSessionKeys {
            override fun current(): SecretKey {
                sessionKeyRead()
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
            assertEquals(HestiaLegacyLogin.Session.Saved(account, digest(sessionFile.readBytes()).toHexDigest()), read.login.session)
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
            val expected = if (index == 0) HestiaLegacyLogin.Session.Corrupt(digest(original).toHexDigest()) else HestiaLegacyRead.Corrupt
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
        assertFalse(inspectUnchanged().login.records)
    }

    @Test
    fun lockedLegacyKeysYieldRetryableEvidenceAndUnlockCanResolveTheRecords() = runTest {
        writeInstall(old = true)
        val digest = digest(sessionFile.readBytes()).toHexDigest()
        locked = true
        val read = inspectUnchanged()
        assertEquals(HestiaLegacyLogin.Session.Locked(digest), read.login.session)
        assertEquals(HestiaLegacyRead.Unavailable, read.device)
        assertEquals(HestiaLegacyRead.Unavailable, read.home)
        assertTrue(read.login.records)
        assertNull(read.login.accounts)

        assertTrue(sessionFile.delete())
        val active = HestiaActiveLoginStore(noBackup)
        val held = active.migrate(inspectUnchanged().login)
        assertEquals(HestiaLegacyProof.Records, (held.login as HestiaActiveLogin.Unverified).proof)
        locked = false
        val unlocked = inspectUnchanged()
        assertEquals(HestiaActiveLoginChange.Stored, active.resolveLegacy(held, unlocked.login))
        assertTrue(checkNotNull(active.read()).login.owns(loginId = null, account = account))
    }

    @Test
    fun sessionAccountAndDigestComeFromTheSameEnvelopeEvenDuringReplacement() = runTest {
        writeInstall()
        val firstDigest = digest(sessionFile.readBytes()).toHexDigest()
        locked = true
        val active = HestiaActiveLoginStore(noBackup)
        val held = active.migrate(inspectUnchanged().login)
        locked = false
        val second = sessionBytes(other)
        val replacement = File(noBackup, "replacement").apply { writeBytes(second) }
        sessionKeyRead = {
            Files.move(replacement.toPath(), sessionFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            sessionKeyRead = {}
        }
        assertEquals(HestiaLegacyLogin.Session.Saved(account, firstDigest), inspector.inspect().login.session)
        val next = inspectUnchanged().login
        assertEquals(HestiaLegacyLogin.Session.Saved(otherAccount, digest(second).toHexDigest()), next.session)
        assertEquals(HestiaActiveLoginChange.Superseded, active.resolveLegacy(held, next))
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

        locked = true
        val active = HestiaActiveLoginStore(noBackup)
        val unresolved = inspectUnchanged().login
        assertTrue(unresolved.signOutUnresolved)
        assertEquals(HestiaActiveLogin.Unreadable, active.migrate(unresolved).login)
        assertNull(active.read())

        locked = false
        sessionFile.writeBytes(sessionBytes(actor, token = "new-fixture-session"))
        val newer = inspectUnchanged()
        assertEquals(
            HestiaLegacyRead.Found(HestiaLegacySignOut(HestiaSignOutDestination.Address, target.toHexDigest(), false)),
            newer.installation.noBackupMarker,
        )
        assertFalse(newer.login.signOutPending)
        val owner = active.migrate(newer.login).login as HestiaActiveLogin.Owner
        assertEquals(account, owner.account)
        assertFalse(owner.owns(loginId = null, account = account))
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
        assertEquals(HestiaActiveLogin.None, HestiaActiveLoginStore(noBackup).migrate(read.login).login)

        alertsFile.writeText(alertsXml(account, null, enabled = false))
        val withDebt = inspectUnchanged()
        assertEquals(read.alerts, withDebt.alerts)
        assertEquals(HestiaLegacyRead.Found(HestiaLegacyAlertDebts(true, account)), withDebt.alertDebts)
        assertFalse(withDebt.login.records)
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
        assertEquals(HestiaActiveLogin.None, HestiaActiveLoginStore(noBackup).migrate(read.login).login)
    }

    @Test
    fun aLockedLegacyCredentialOwedRevocationResolvesAsSignedOut() = runTest {
        writeInstall(old = true, revoking = true)
        listOf(sessionFile, homeFile, alertsFile).forEach { assertTrue(it.delete()) }
        val active = HestiaActiveLoginStore(noBackup)
        locked = true
        val held = active.migrate(inspectUnchanged().login)
        assertEquals(HestiaLegacyProof.Records, (held.login as HestiaActiveLogin.Unverified).proof)

        locked = false
        val unlocked = inspectUnchanged()
        assertEquals(HestiaLegacyRead.Inactive(HestiaLegacyRecordOwner(account, null)), unlocked.device)
        val direct = HestiaActiveLoginStore(folder.newFolder()).migrate(unlocked.login).login
        assertEquals(HestiaActiveLogin.None, direct)
        assertEquals(HestiaActiveLoginChange.Stored, active.resolveLegacy(held, unlocked.login))
        assertEquals(direct, active.read()?.login)
    }

    @Test
    fun aSupersededSessionFileLockedAtFirstStartResolvesAfterUnlocking() = runTest {
        writeInstall(old = true)
        val marker = File(noBackup, "hestia-installation-session.v1.superseded/fixture-write")
        assertTrue(checkNotNull(marker.parentFile).mkdirs())
        marker.writeBytes(ByteArray(0))
        val digest = digest(sessionFile.readBytes()).toHexDigest()

        locked = true
        val active = HestiaActiveLoginStore(noBackup)
        val held = active.migrate(inspectUnchanged().login)
        val unverified = held.login as HestiaActiveLogin.Unverified
        assertEquals(HestiaLegacyProof.SavedLogin(digest), unverified.proof)

        locked = false
        val unlocked = inspectUnchanged()
        assertEquals(HestiaLegacyLogin.Session.Superseded(digest), unlocked.login.session)
        val direct = HestiaActiveLoginStore(folder.newFolder()) { unverified.id }.migrate(unlocked.login).login
        assertEquals(HestiaActiveLogin.Owner(unverified.id, account, adoptsLegacy = true), direct)
        assertEquals(HestiaActiveLoginChange.Stored, active.resolveLegacy(held, unlocked.login))
        assertEquals(direct, active.read()?.login)

        listOf(homeFile, alertsFile, deviceFile).forEach { assertTrue(it.delete()) }
        val emptyDir = folder.newFolder()
        locked = true
        val emptyStore = HestiaActiveLoginStore(emptyDir)
        val heldEmpty = emptyStore.migrate(inspectUnchanged().login)
        assertEquals(HestiaLegacyProof.SavedLogin(digest), (heldEmpty.login as HestiaActiveLogin.Unverified).proof)

        locked = false
        val unlockedEmpty = inspectUnchanged()
        assertEquals(HestiaLegacyLogin.Session.Superseded(digest), unlockedEmpty.login.session)
        assertEquals(HestiaActiveLoginChange.Stored, emptyStore.resolveLegacy(heldEmpty, unlockedEmpty.login))
        assertEquals(HestiaActiveLogin.None, emptyStore.read()?.login)
    }

    @Test
    fun aTaggedSupersededSessionMarksTheActiveLoginLostInsteadOfAdoptingUntaggedAlerts() = runTest {
        sessionFile.writeBytes(sessionBytes(actor, tag = loginId))
        val marker = File(noBackup, "hestia-installation-session.v1.superseded/fixture-write")
        assertTrue(checkNotNull(marker.parentFile).mkdirs())
        marker.writeBytes(ByteArray(0))
        alertsFile.writeText(alertsXml(account, null))
        val digest = digest(sessionFile.readBytes()).toHexDigest()

        assertEquals(HestiaInstallationSessionRead.Missing, sessions.read())

        val directRead = inspectUnchanged()
        assertEquals(HestiaLegacyLogin.Session.Superseded(digest, loginId), directRead.login.session)
        assertTrue(directRead.login.tagged)
        val directStore = HestiaActiveLoginStore(folder.newFolder())
        assertEquals(HestiaActiveLogin.Unreadable, directStore.migrate(directRead.login).login)
        assertFalse(directStore.isRetired(loginId))

        locked = true
        val active = HestiaActiveLoginStore(noBackup)
        val held = active.migrate(inspectUnchanged().login)
        assertEquals(HestiaLegacyProof.SavedLogin(digest), (held.login as HestiaActiveLogin.Unverified).proof)

        locked = false
        val unlocked = inspectUnchanged()
        assertTrue(unlocked.login.tagged)
        assertEquals(HestiaActiveLoginChange.Stored, active.resolveLegacy(held, unlocked.login))
        assertEquals(HestiaActiveLogin.Unreadable, active.read()?.login)
        assertEquals(HestiaActiveLogin.Unreadable, HestiaActiveLoginStore(noBackup).read()?.login)
        assertFalse(active.isRetired(loginId))
    }

    @Test
    fun aLostActiveLoginWithOnlyALockedTaggedRecordBecomesUnreadableAfterUnlocking() = runTest {
        sessionFile.writeBytes(sessionBytes(actor, tag = loginId))
        locked = true
        val active = HestiaActiveLoginStore(noBackup)
        val held = active.migrate(inspectUnchanged().login)
        assertTrue(held.login is HestiaActiveLogin.Unverified)

        locked = false
        val unlocked = inspectUnchanged()
        assertTrue(unlocked.login.tagged)
        assertEquals(HestiaActiveLoginChange.Stored, active.resolveLegacy(held, unlocked.login))
        assertEquals(HestiaActiveLogin.Unreadable, active.read()?.login)
        assertEquals(HestiaActiveLogin.Unreadable, HestiaActiveLoginStore(noBackup).read()?.login)
        assertFalse(active.isRetired(loginId))

        assertTrue(sessionFile.delete())
        homeFile.writeBytes(seal(
            """{"reporting":true,"latitude":47.5,"longitude":19.0,"home_id":"fixture-home","account":"$account","fence_boot":4${tagField(loginId)}}""",
            homeKey,
        ))
        val secondDir = folder.newFolder()
        locked = true
        val homeActive = HestiaActiveLoginStore(secondDir)
        val heldHome = homeActive.migrate(inspectUnchanged().login)
        assertEquals(HestiaLegacyProof.Records, (heldHome.login as HestiaActiveLogin.Unverified).proof)

        locked = false
        val unlockedHome = inspectUnchanged()
        assertTrue(unlockedHome.login.tagged)
        assertEquals(HestiaActiveLoginChange.Stored, homeActive.resolveLegacy(heldHome, unlockedHome.login))
        assertEquals(HestiaActiveLogin.Unreadable, homeActive.read()?.login)
        assertEquals(HestiaActiveLogin.Unreadable, HestiaActiveLoginStore(secondDir).read()?.login)
        assertFalse(homeActive.isRetired(loginId))
    }

    @Test
    fun independentlyUnlockingSessionAndHomeKeysStillDetectsLostActiveLogin() = runTest {
        sessionFile.writeBytes(sessionBytes(actor, tag = null))
        homeFile.writeBytes(seal(
            """{"reporting":true,"latitude":47.5,"longitude":19.0,"home_id":"fixture-home","account":"$account","fence_boot":4${tagField(loginId)}}""",
            homeKey,
        ))
        val digest = digest(sessionFile.readBytes()).toHexDigest()

        // Both locked -> session unlocks (untagged) while Home stays locked -> Home unlocks (tagged) -> Unreadable.
        sessionLocked = true
        homeLocked = true
        val active = HestiaActiveLoginStore(noBackup)
        val held = active.migrate(inspectUnchanged().login)
        assertEquals(HestiaLegacyProof.SavedLogin(digest), (held.login as HestiaActiveLogin.Unverified).proof)

        sessionLocked = false
        val partial = inspectUnchanged()
        assertEquals(HestiaLegacyLogin.Session.Saved(account, digest), partial.login.session)
        assertEquals(HestiaLegacyRead.Unavailable, partial.home)
        assertEquals(HestiaActiveLoginChange.Superseded, active.resolveLegacy(held, partial.login))
        assertEquals(held, active.read())

        homeLocked = false
        val unlocked = inspectUnchanged()
        assertTrue(unlocked.login.tagged)
        assertEquals(HestiaActiveLoginChange.Stored, active.resolveLegacy(held, unlocked.login))
        assertEquals(HestiaActiveLogin.Unreadable, active.read()?.login)
        assertEquals(HestiaActiveLogin.Unreadable, HestiaActiveLoginStore(noBackup).read()?.login)
        assertFalse(active.isRetired(loginId))

        // First start with session already unlocked and Home locked also defers until Home unlocks.
        sessionLocked = false
        homeLocked = true
        val partialDir = folder.newFolder()
        val partialActive = HestiaActiveLoginStore(partialDir)
        val partialHeld = partialActive.migrate(inspectUnchanged().login)
        assertEquals(HestiaLegacyProof.SavedLogin(digest), (partialHeld.login as HestiaActiveLogin.Unverified).proof)

        homeLocked = false
        assertEquals(HestiaActiveLoginChange.Stored, partialActive.resolveLegacy(partialHeld, inspectUnchanged().login))
        assertEquals(HestiaActiveLogin.Unreadable, partialActive.read()?.login)

        // Reverse order: Home unlocks (tagged) while session stays locked -> marks lost at once.
        sessionLocked = true
        homeLocked = true
        val reverseDir = folder.newFolder()
        val reverseActive = HestiaActiveLoginStore(reverseDir)
        val reverseHeld = reverseActive.migrate(inspectUnchanged().login)
        homeLocked = false
        assertEquals(HestiaActiveLoginChange.Stored, reverseActive.resolveLegacy(reverseHeld, inspectUnchanged().login))
        assertEquals(HestiaActiveLogin.Unreadable, reverseActive.read()?.login)

        // When Home is untagged, unlocking session then Home resolves to Owner(adoptsLegacy = true).
        homeFile.writeBytes(seal(
            """{"reporting":true,"latitude":47.5,"longitude":19.0,"home_id":"fixture-home","account":"$account","fence_boot":4}""",
            homeKey,
        ))
        sessionLocked = true
        homeLocked = true
        val untaggedDir = folder.newFolder()
        val untaggedActive = HestiaActiveLoginStore(untaggedDir)
        val untaggedHeld = untaggedActive.migrate(inspectUnchanged().login)
        val expectedId = (untaggedHeld.login as HestiaActiveLogin.Unverified).id

        sessionLocked = false
        assertEquals(HestiaActiveLoginChange.Superseded, untaggedActive.resolveLegacy(untaggedHeld, inspectUnchanged().login))
        assertEquals(untaggedHeld, untaggedActive.read())

        homeLocked = false
        assertEquals(HestiaActiveLoginChange.Stored, untaggedActive.resolveLegacy(untaggedHeld, inspectUnchanged().login))
        assertEquals(HestiaActiveLogin.Owner(expectedId, account, adoptsLegacy = true), untaggedActive.read()?.login)
    }

    @Test
    fun homePairingStateSurvivingSignOutIsInactiveButKeepsItsTag() = runTest {
        val pairingState = """"reporting":false,"replaced":"fixture-previous-token","enroll_unsettled":true,"unpairing":true"""
        homeFile.writeBytes(seal("{$pairingState}", homeKey))
        val read = inspectUnchanged()
        assertEquals(HestiaActiveLogin.None, HestiaActiveLoginStore(noBackup).migrate(read.login).login)
        assertEquals(HestiaLegacyRead.Inactive(HestiaLegacyRecordOwner(null, null)), read.home)

        homeFile.writeBytes(seal("{$pairingState${tagField(loginId)}}", homeKey))
        val tagged = inspectUnchanged()
        assertEquals(HestiaLegacyRead.Inactive(HestiaLegacyRecordOwner(null, loginId)), tagged.home)
        assertTrue(tagged.login.tagged)
        assertFalse(tagged.login.records)

        homeFile.writeBytes(seal("""{$pairingState,"pairing_login_id":"$loginId"}""", homeKey))
        val pairingTagged = inspectUnchanged()
        assertEquals(HestiaLegacyRead.Inactive(HestiaLegacyRecordOwner(null, loginId)), pairingTagged.home)
        assertTrue(pairingTagged.login.tagged)
        assertFalse(pairingTagged.login.records)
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
        assertEquals(HestiaActiveLogin.None, HestiaActiveLoginStore(noBackup).migrate(read.login).login)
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
    fun corruptHomeOrDeviceCannotBeResolvedByRetrying() = runTest {
        for (index in 0..1) {
            writeInstall()
            assertTrue(sessionFile.delete())
            val damaged = listOf(homeFile, deviceFile)[index]
            damaged.writeText("damaged fixture")
            val read = inspectUnchanged()
            val active = HestiaActiveLoginStore(folder.newFolder())
            assertEquals(HestiaLegacyProof.Nothing, (active.migrate(read.login).login as HestiaActiveLogin.Unverified).proof)
        }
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
        val ownerB = HestiaActiveLogin.Owner(id, otherAccount, adoptsLegacy = true)
        val nothing = HestiaActiveLogin.Unverified(id, HestiaLegacyProof.Nothing)
        val waitingForRecords = HestiaActiveLogin.Unverified(id, HestiaLegacyProof.Records)
        val waitingForSession = HestiaActiveLogin.Unverified(id, HestiaLegacyProof.SavedLogin("fixture-session-digest"))
        val unreadable = HestiaActiveLogin.Unreadable
        val missing = HestiaLegacyRead.Missing
        val liveA = HestiaLegacyRead.Found(HestiaLegacyRecordOwner(account, null))
        val liveB = HestiaLegacyRead.Found(HestiaLegacyRecordOwner(otherAccount, null))
        val unnamed = HestiaLegacyRead.Found(HestiaLegacyRecordOwner(null, null))
        val lockedRecord = HestiaLegacyRead.Unavailable
        val corrupt = HestiaLegacyRead.Corrupt
        val records = listOf(missing, liveA, liveB, unnamed, HestiaLegacyRead.Inactive(liveB.value), lockedRecord, corrupt)
        fun whileLocked(record: HestiaLegacyRead<HestiaLegacyRecordOwner>) = if (record == missing) missing else lockedRecord

        // Columns are no marker, one-byte sign-out, matching target, and another target. Null uses the alarm records.
        val rows = listOf(
            HestiaLegacyLogin.Session.Missing to listOf(null, none, none, none),
            HestiaLegacyLogin.Session.Superseded("fixture-superseded-digest") to listOf(null, none, none, none),
            HestiaLegacyLogin.Session.Saved(account, "fixture-session-digest") to listOf(ownerA, none, none, ownerA.copy(adoptsLegacy = false)),
            HestiaLegacyLogin.Session.Locked("fixture-session-digest") to listOf(waitingForSession, waitingForSession, unreadable, unreadable),
            HestiaLegacyLogin.Session.Corrupt("fixture-corrupt-digest") to listOf(nothing, none, none, none),
        )
        for ((session, outcomes) in rows) {
            val saved = session is HestiaLegacyLogin.Session.Saved
            val lockedSession = when (session) {
                is HestiaLegacyLogin.Session.Saved -> HestiaLegacyLogin.Session.Locked(checkNotNull(session.digest))
                is HestiaLegacyLogin.Session.Corrupt -> HestiaLegacyLogin.Session.Locked(session.digest)
                is HestiaLegacyLogin.Session.Superseded -> HestiaLegacyLogin.Session.Locked(session.digest)
                else -> session
            }
            fun marker(target: String?, matches: Boolean?) =
                HestiaLegacyRead.Found(HestiaLegacySignOut(HestiaSignOutDestination.SignIn, target, matches))
            val markers = listOf(missing, marker(null, true.takeIf { saved }),
                marker("current", true.takeIf { saved }), marker("other", false.takeIf { saved }))
            for ((signOut, fixedOutcome) in markers.zip(outcomes)) {
                val lockedMarker = (signOut as? HestiaLegacyRead.Found)?.let {
                    HestiaLegacyRead.Found(it.value.copy(matchesSession = null))
                } ?: signOut
                for (home in records) for (alerts in records) for (device in records) {
                    val alarmRecords = listOf(home, alerts, device)
                    val expected = when {
                        fixedOutcome == unreadable -> unreadable
                        session is HestiaLegacyLogin.Session.Locked -> waitingForSession
                        lockedRecord in alarmRecords -> when (session) {
                            is HestiaLegacyLogin.Session.Saved -> waitingForSession
                            is HestiaLegacyLogin.Session.Corrupt ->
                                HestiaActiveLogin.Unverified(id, HestiaLegacyProof.SavedLogin(session.digest))
                            else -> waitingForRecords
                        }
                        fixedOutcome != null -> fixedOutcome
                        corrupt in alarmRecords || liveA in alarmRecords && liveB in alarmRecords -> nothing
                        liveA in alarmRecords -> ownerA
                        liveB in alarmRecords -> ownerB
                        unnamed in alarmRecords -> nothing
                        else -> none
                    }
                    val inspection = HestiaLegacyLoginInspection(
                        HestiaLegacySessionInspection(session, signOut, missing), home, alerts, device,
                    )
                    val row = "$session / $signOut / $alarmRecords"
                    val direct = freshStore().migrate(inspection.login).login
                    assertEquals(row, expected, direct)

                    val lockedInspection = inspection.copy(
                        installation = HestiaLegacySessionInspection(lockedSession, lockedMarker, missing),
                        home = whileLocked(home),
                        device = whileLocked(device),
                    )
                    val active = freshStore()
                    val held = active.migrate(lockedInspection.login)
                    val unlocked = when (held.login) {
                        unreadable -> active.migrate(inspection.login).login
                        is HestiaActiveLogin.Unverified -> {
                            active.resolveLegacy(held, inspection.login)
                            active.read()?.login
                        }
                        else -> held.login
                    }
                    assertEquals("Locked first: $row", direct, unlocked)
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
        alerts.loginId = loginId
        alerts.account = account
        alerts.turnOff(invalidate = true)
        assertEquals(loginId, SharedAlarmPushPreferences(context).loginId)
        val alertInspection = HestiaLegacyLoginInspector.open(context).inspect()
        assertEquals(
            HestiaLegacyRead.Inactive(HestiaLegacyRecordOwner(account, loginId)),
            alertInspection.alerts,
        )
        assertEquals(HestiaLegacyRead.Found(HestiaLegacyAlertDebts(true, null)), alertInspection.alertDebts)
    }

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
