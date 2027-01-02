package io.github.nofuturekid.nova.data.lock

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nofuturekid.nova.data.alerts.StallWatch
import io.github.nofuturekid.nova.data.local.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** WHY: these rules decide whether somebody holding the unlocked phone sees the servers (ADR-0052). */
// Use Android's DataStore replacement path for repeated writes. JVM renameTo can fail on Windows.
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class AppLockTest {
    @get:Rule val stallWatch = StallWatch()
    @get:Rule val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.Default)
    private lateinit var store: SettingsStore
    private var now = 1_000_000L

    @Before fun setUp() {
        store = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("lock.preferences_pb") })
    }

    @After fun tearDown() = scope.cancel()

    private fun AppLock.await(state: LockState) = runBlocking { withTimeout(5_000) { this@await.state.first { it == state } } }

    /** A new process: nothing but the stored setting is left. */
    private fun newProcess() = AppLock(store, scope) { now }

    private fun unlocked(): AppLock {
        runBlocking { store.setAppLockEnabled(true) }
        return newProcess().apply {
            await(LockState.Locked)
            onStart()
            onAuthenticated()
            assertEquals(LockState.Unlocked, state.value)
        }
    }

    @Test fun offByDefaultAndNeverLocks() {
        val lock = newProcess()
        lock.await(LockState.Off)
        lock.onStart(); lock.onStop()
        now += 10 * LOCK_AFTER_MS
        lock.onStart(); lock.onFreshStart()
        assertEquals(LockState.Off, lock.state.value)
    }

    @Test fun aMinuteInTheBackgroundLocksAndLessDoesNot() {
        assertEquals("the maintainer's decision", 60_000L, LOCK_AFTER_MS)
        val lock = unlocked()
        lock.onStop()
        now += LOCK_AFTER_MS - 1
        lock.onStart()
        assertEquals(LockState.Unlocked, lock.state.value)

        lock.onStop() // counts from here again, not from the first time
        now += LOCK_AFTER_MS - 1
        lock.onStart()
        assertEquals(LockState.Unlocked, lock.state.value)

        lock.onStop()
        now += LOCK_AFTER_MS
        lock.onStart()
        assertEquals(LockState.Locked, lock.state.value)
    }

    @Test fun timeInTheForegroundDoesNotCount() {
        val lock = unlocked()
        now += 10 * LOCK_AFTER_MS
        lock.lockIfOverdue()
        lock.onStop(); lock.onStart()
        assertEquals(LockState.Unlocked, lock.state.value)
    }

    // A second window of NOVA is still in front of the user.
    @Test fun oneOfTwoWindowsLeavingDoesNotCount() {
        val lock = unlocked()
        lock.onStart()
        lock.onStop()
        now += LOCK_AFTER_MS
        lock.onStart()
        assertEquals(LockState.Unlocked, lock.state.value)
    }

    @Test fun openingTheAppAnewLocksAtOnce() {
        val lock = unlocked()
        lock.onStop()
        lock.onFreshStart()
        assertEquals(LockState.Locked, lock.state.value)
    }

    // Android's PIN screen stops the activity. Its answer must not be undone when the activity starts again.
    @Test fun aSlowPinEntryStillUnlocks() {
        val lock = unlocked()
        lock.onFreshStart()
        lock.onStop()
        now += 2 * LOCK_AFTER_MS
        lock.onAuthenticated()
        lock.onStart()
        assertEquals(LockState.Unlocked, lock.state.value)
    }

    @Test fun thePromptComesByItselfOncePerLock() {
        val lock = unlocked()
        lock.takePrompt()
        lock.onFreshStart()
        assertTrue(lock.takePrompt())
        assertFalse("a cancelled prompt would come back for ever", lock.takePrompt())
        lock.promptAgain()
        assertTrue(lock.takePrompt())
    }

    @Test fun theSwitchIsRememberedInBothDirections() {
        val lock = newProcess()
        lock.await(LockState.Off)
        lock.setEnabled(true)
        lock.await(LockState.Unlocked) // whoever switched it on has just authenticated
        // The launcher stays private even while the user is authenticated inside NOVA.
        assertTrue(runBlocking { store.widgetState.first().locked })
        newProcess().await(LockState.Locked)

        lock.setEnabled(false)
        lock.await(LockState.Off)
        assertFalse(runBlocking { store.widgetState.first().locked })
        newProcess().await(LockState.Off)
    }
}
