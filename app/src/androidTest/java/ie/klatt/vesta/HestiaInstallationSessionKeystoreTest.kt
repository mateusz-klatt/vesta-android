package ie.klatt.vesta

import android.content.Context
import android.content.ContextWrapper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HestiaInstallationSessionKeystoreTest {
    @Test
    fun productionKeystoreRoundTripsInstallationSessionAndFencesClears(): Unit = runBlocking {
        withIsolatedSessionStorage { isolated ->
            val origin = checkNotNull(HestiaOrigin.parse("https://session.example.test"))
            val otherOrigin = checkNotNull(HestiaOrigin.parse("https://other-session.example.test"))
            val first = HestiaSession(origin, "synthetic-user", "synthetic-installation-bearer")
            val replacement = HestiaSession(origin, first.user, "synthetic-replacement-bearer")
            val store = HestiaInstallationSessionStore(isolated)
            assertEquals(HestiaInstallationSessionRead.Missing, store.read())
            assertTrue(store.save(first))
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            assertTrue(keyStore.containsAlias("vesta.hestia.installation-session.v1"))

            val reopened = HestiaInstallationSessionStore(isolated)
            val restored = (reopened.read() as HestiaInstallationSessionRead.Found).session
            assertEquals(first.origin, restored.origin)
            assertEquals(first.user, restored.user)
            assertEquals(first.bearerToken, restored.bearerToken)

            assertTrue(reopened.save(replacement))
            val wrongSessions = listOf(
                first,
                HestiaSession(otherOrigin, replacement.user, replacement.bearerToken),
                HestiaSession(origin, "other-synthetic-user", replacement.bearerToken),
            )
            for (wrong in wrongSessions) {
                assertEquals(HestiaInstallationSessionRemoval.DifferentSession, store.clearIfCurrent(wrong))
            }
            val stillSaved = (reopened.read() as HestiaInstallationSessionRead.Found).session
            assertEquals(replacement.origin, stillSaved.origin)
            assertEquals(replacement.user, stillSaved.user)
            assertEquals(replacement.bearerToken, stillSaved.bearerToken)
            assertEquals(HestiaInstallationSessionRemoval.Cleared, reopened.clearIfCurrent(replacement))
            assertEquals(HestiaInstallationSessionRead.Missing, store.read())
        }
    }

    @Test
    fun coldStartRestoresTheServerAndVerifiedSessionWithoutAnotherLogin(): Unit = runBlocking {
        withIsolatedSessionStorage { isolated ->
            withContext(Dispatchers.Main) {
                val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
                val signedIn = HestiaConnectionPage.Home(origin, HestiaIdentity.User(Actor, HestiaRole.Viewer), null)
                val initialLaunch = ViewModelStore()
                try {
                    val model = initialLaunch.connection(isolated, HestiaTransport { request ->
                        assertEquals(origin, request.origin)
                        when (request.path) {
                            "/api/whoami" -> if (request.bearerToken == null) {
                                HestiaResponse(401)
                            } else {
                                assertTrue(request.bearerToken == Bearer)
                                HestiaResponse(200, Identity)
                            }
                            "/api/login" -> HestiaResponse(200, """{"ok":true,"user":"$Actor","token":"$Bearer"}""")
                            "/api/discovery" -> HestiaResponse(403)
                            else -> error("Unexpected sign-in request")
                        }
                    })
                    assertEquals(HestiaConnectionPage.Address, model.awaitIdle().page)
                    model.editAddress(origin.address)
                    model.connect()
                    assertEquals(HestiaConnectionPage.SignIn(origin), model.awaitIdle().page)
                    model.signIn(Actor, "fixture-password")
                    assertEquals(signedIn, model.awaitIdle().page)
                } finally {
                    initialLaunch.clear()
                }

                // Start with an empty ViewModelStore and reopen the encrypted session from disk.
                val coldLaunch = ViewModelStore()
                try {
                    val paths = mutableListOf<String>()
                    val model = coldLaunch.connection(isolated, HestiaTransport { request ->
                        assertEquals(origin, request.origin)
                        assertTrue(request.bearerToken == Bearer)
                        paths += request.path
                        when (request.path) {
                            "/api/whoami" -> HestiaResponse(200, Identity)
                            "/api/discovery" -> HestiaResponse(403)
                            else -> error("Unexpected cold-start request")
                        }
                    })
                    val restored = model.awaitIdle()
                    assertEquals(origin.address, restored.address)
                    assertEquals(signedIn, restored.page)
                    assertEquals(listOf("/api/whoami", "/api/discovery"), paths)
                } finally {
                    coldLaunch.clear()
                }
            }
        }
    }

    @Test
    fun pendingSignOutBlocksTheKeystoreSessionAfterReopening(): Unit = runBlocking {
        withIsolatedSessionStorage { isolated ->
            val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
            val session = HestiaSession(origin, Actor, Bearer)
            val store = HestiaInstallationSessionStore(isolated)
            assertTrue(store.save(session))
            assertTrue(store.beginSignOut(HestiaSignOutDestination.SignIn))

            val reopened = HestiaInstallationSessionStore(isolated)
            assertEquals(
                HestiaInstallationSessionRead.PendingSignOut(HestiaSignOutDestination.SignIn),
                reopened.read(),
            )
            assertTrue(reopened.finishSignOut(session))
            assertEquals(HestiaInstallationSessionRead.Missing, reopened.read())
        }
    }

    @Test
    fun savesAndReopensAReplacementWithAnIncompatibleAndroidKeystoreAlias(): Unit = runBlocking {
        withIsolatedAlias { context, keyStore, alias ->
            val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
            val store = context.sessionStore(alias)
            assertTrue(store.save(HestiaSession(origin, Actor, Bearer)))
            keyStore.deleteEntry(alias)
            val incompatibleKey = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, AndroidKeyStore).apply {
                initialize(incompatibleKey)
            }.generateKeyPair()
            assertTrue(keyStore.getKey(alias, null) is PrivateKey)

            val reopened = context.sessionStore(alias)
            assertEquals(HestiaInstallationSessionRead.Corrupt, reopened.read())
            assertTrue(reopened.save(HestiaSession(origin, Actor, ReplacementBearer)))
            assertEquals(KeyProperties.KEY_ALGORITHM_AES, keyStore.getKey(alias, null)?.algorithm)
            val restored = (context.sessionStore(alias).read() as HestiaInstallationSessionRead.Found).session
            assertEquals(origin, restored.origin)
            assertEquals(Actor, restored.user)
            assertTrue(ReplacementBearer == restored.bearerToken)
        }
    }

    @Test
    fun retriesPendingSignOutAfterAndroidKeystoreAliasIsLost(): Unit = runBlocking {
        withIsolatedAlias { context, keyStore, alias ->
            val origin = checkNotNull(HestiaOrigin.parse("https://hestia.example"))
            val store = context.sessionStore(alias)
            assertTrue(store.save(HestiaSession(origin, Actor, Bearer)))
            assertTrue(store.beginSignOut(HestiaSignOutDestination.SignIn))
            keyStore.deleteEntry(alias)
            assertFalse(keyStore.containsAlias(alias))

            withContext(Dispatchers.Main) {
                val coldLaunch = ViewModelStore()
                try {
                    val paths = mutableListOf<String>()
                    val model = coldLaunch.connection(context.sessionStore(alias), HestiaTransport {
                        paths += it.path
                        HestiaResponse(401)
                    })
                    assertEquals(
                        HestiaConnectionPage.SigningOut(HestiaSignOutDestination.SignIn),
                        model.awaitIdle().page,
                    )
                    model.retrySignOut()
                    assertEquals(HestiaConnectionPage.Address, model.awaitIdle().page)
                    assertEquals(emptyList<String>(), paths)
                } finally {
                    coldLaunch.clear()
                }
            }

            val reopened = context.sessionStore(alias)
            assertEquals(HestiaInstallationSessionRead.Missing, reopened.read())
            assertTrue(reopened.save(HestiaSession(origin, Actor, ReplacementBearer)))
            val replacement = (context.sessionStore(alias).read() as HestiaInstallationSessionRead.Found).session
            assertTrue(ReplacementBearer == replacement.bearerToken)
        }
    }

    private fun ViewModelStore.connection(context: Context, transport: HestiaTransport): HestiaConnectionViewModel =
        connection(HestiaInstallationSessionStore(context), transport)

    private fun ViewModelStore.connection(
        store: HestiaInstallationSessionStore,
        transport: HestiaTransport,
    ): HestiaConnectionViewModel =
        ViewModelProvider.create(this, viewModelFactory {
            initializer {
                HestiaConnectionViewModel(HestiaApi(transport), installationSessions = store)
            }
        })[HestiaConnectionViewModel::class]

    private suspend fun HestiaConnectionViewModel.awaitIdle(): HestiaConnectionUi =
        withTimeout(10_000) { ui.first { !it.isBusy } }

    private fun Context.sessionStore(alias: String): HestiaInstallationSessionStore =
        HestiaInstallationSessionStore(noBackupFilesDir, AndroidHestiaInstallationSessionKeys(alias), filesDir)

    private suspend fun withIsolatedAlias(test: suspend (Context, KeyStore, String) -> Unit) {
        withIsolatedSessionStorage { context ->
            val alias = "vesta.test.installation-session.${UUID.randomUUID()}"
            val keyStore = KeyStore.getInstance(AndroidKeyStore).apply { load(null) }
            try {
                test(context, keyStore, alias)
            } finally {
                keyStore.deleteEntry(alias)
            }
        }
    }

    private suspend fun withIsolatedSessionStorage(test: suspend (Context) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(target.noBackupFilesDir.toPath(), "vesta-installation-session-").toFile()
        val files = File(directory, "files").apply { check(mkdir()) }
        val isolated = object : ContextWrapper(target) {
            override fun getNoBackupFilesDir(): File = directory
            override fun getFilesDir(): File = files
        }
        try {
            test(isolated)
        } finally {
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val AndroidKeyStore = "AndroidKeyStore"
        const val Actor = "fixture-account"
        const val Bearer = "fixture-installation-token"
        const val ReplacementBearer = "fixture-replacement-token"
        const val Identity = """{"user":"$Actor","role":"viewer"}"""
    }
}
