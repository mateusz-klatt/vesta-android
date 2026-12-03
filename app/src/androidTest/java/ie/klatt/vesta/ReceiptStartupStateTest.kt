package ie.klatt.vesta

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.SavedStateViewModelFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReceiptStartupStateTest {
    @Test
    fun usesRegistryStateWithoutCopyingLaunchMetadata() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, MainActivity::class.java).putExtra(LaunchLabel, "Sample launch")

        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            lateinit var initial: ReceiptStateProbe
            scenario.onActivity { activity ->
                assertEquals("Sample launch", activity.intent.getStringExtra(LaunchLabel))
                initial = activity.stateProbe()
                assertNull(initial.state.get<Any>(LaunchLabel))
                initial.state[DraftLabel] = "Sample draft"
                // Force the replacement to read the registry instead of a retained ViewModel.
                activity.registerActivityLifecycleCallbacks(ClearStoreAfterSave(activity))
            }

            scenario.recreate()
            scenario.onActivity { activity ->
                val restored = activity.stateProbe()
                assertNotSame(initial, restored)
                assertEquals("Sample draft", restored.state.get<String>(DraftLabel))
                assertNull(restored.state.get<Any>(LaunchLabel))
            }
        }
    }

    private fun MainActivity.stateProbe(): ReceiptStateProbe = ViewModelProvider(
        viewModelStore,
        SavedStateViewModelFactory(),
        receiptStateCreationExtras(),
    )[ReceiptStateProbe::class.java]

    private class ClearStoreAfterSave(private val owner: MainActivity) : Application.ActivityLifecycleCallbacks {
        override fun onActivityPostSaveInstanceState(activity: Activity, outState: Bundle) {
            if (activity === owner) owner.viewModelStore.clear()
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    private companion object {
        const val LaunchLabel = "vestaTestLaunchLabel"
        const val DraftLabel = "vestaTestDraftLabel"
    }
}

class ReceiptStateProbe(val state: SavedStateHandle) : ViewModel()
