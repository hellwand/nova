package io.github.nofuturekid.nova.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.nofuturekid.nova.R
import io.github.nofuturekid.nova.data.alerts.EXTRA_SERVER_ID
import io.github.nofuturekid.nova.data.alerts.EXTRA_TARGET
import io.github.nofuturekid.nova.data.alerts.FakeServerProbe
import io.github.nofuturekid.nova.data.alerts.NavigationRequest
import io.github.nofuturekid.nova.data.alerts.ProbeResult
import io.github.nofuturekid.nova.data.alerts.ScriptedProbe
import io.github.nofuturekid.nova.data.alerts.StallWatch
import io.github.nofuturekid.nova.data.demo.DemoFixtures
import io.github.nofuturekid.nova.data.local.SettingsStore
import io.github.nofuturekid.nova.data.model.ArrayState
import io.github.nofuturekid.nova.data.model.AttentionTarget
import io.github.nofuturekid.nova.data.model.Notifications
import io.github.nofuturekid.nova.data.model.ParityCheck
import io.github.nofuturekid.nova.data.model.Server
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class HomeWidgetTest {
    @get:Rule val stallWatch = StallWatch()
    @get:Rule val folder = TemporaryFolder()

    private val first = Server("a", "Atlas", "atlas", "https://atlas.example", "")
    private val second = first.copy(id = "b", name = "Tower")
    private val ok = ProbeResult.Ok(Notifications(0, 0, items = emptyList()), DemoFixtures.array)
    private val reading = WidgetReading(WidgetStatus.Started, 123, 33.0, 48.0)

    private suspend fun withStore(block: suspend (SettingsStore) -> Unit) {
        val job = Job()
        val preferences = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) {
            folder.root.resolve("widgets.preferences_pb")
        }
        try {
            block(SettingsStore(preferences))
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun demoAndCleartextNeverProbe() = runBlocking {
        val probe = FakeServerProbe()
        assertEquals(reading, checkWidget(DemoFixtures.server, null, probe) { 123L })
        val http = first.copy(localUrl = "http://atlas.example")
        assertEquals(WidgetStatus.Http, checkWidget(http, null, probe).status)
        assertTrue(probe.probed.isEmpty())
    }

    @Test fun explicitReadPassesOnlyTheSelectedServerAndItsPin() = runBlocking {
        val probe = FakeServerProbe()
        probe.answer(second.id, ok)
        assertEquals(reading, checkWidget(second, "fingerprint", probe) { 123L })
        assertEquals(listOf(second.id to "fingerprint"), probe.probed)
    }

    @Test fun timeoutAndUnexpectedFailureDiscardTheReading() = runTest {
        val stalled = ScriptedProbe { awaitCancellation() }
        val failed = ScriptedProbe { throw java.io.IOException("private diagnostic") }
        for (probe in listOf(stalled, failed)) {
            assertEquals(WidgetReading(WidgetStatus.Unreachable), checkWidget(first, null, probe))
        }
    }

    @Test fun missingDataIsNeverHealthyAndErrorsCarryNoSensitiveDetails() {
        for (result in listOf(
            ok.copy(array = null), ok.copy(array = DemoFixtures.array.copy(state = ArrayState.Offline)),
            ProbeResult.CertificateProblem, ProbeResult.Unreachable, ProbeResult.KeyUndecryptable,
            ProbeResult.Rejected("private diagnostic"),
        )) {
            val failure = result.widgetReading(123)
            assertFalse(failure.toString().contains("private diagnostic"))
            assertNull(failure.checkedAt)
            assertNull(failure.total)
        }
        assertEquals(WidgetStatus.Partial, ok.copy(notifications = null).widgetReading(123).status)
        assertEquals(WidgetStatus.Attention, ok.copy(notifications = Notifications(1, 0, items = emptyList())).widgetReading(123).status)
        assertEquals(WidgetStatus.Degraded, ok.copy(array = DemoFixtures.array.copy(state = ArrayState.Error)).widgetReading(123).status)
        assertNull(ok.copy(array = DemoFixtures.array.copy(totalTb = 0.0)).widgetReading(123).used)
    }

    @Test fun parityStaysVisibleWithOrWithoutProgressUnlessAnotherWarningNeedsAttention() {
        val running = ParityCheck(progress = 0.5f, speedMbps = 120.0, paused = false)
        val rebuilding = DemoFixtures.array.copy(state = ArrayState.Parity)
        for (operation in listOf(null, running)) {
            val array = rebuilding.copy(parity = operation)
            val result = ok.copy(array = array)
            assertEquals(reading.copy(status = WidgetStatus.Parity), result.widgetReading(123))
            for (unread in listOf(Notifications(0, 1, items = emptyList()), Notifications(1, 0, items = emptyList()))) {
                assertEquals(WidgetStatus.Attention, result.copy(notifications = unread).widgetReading(123).status)
            }
            val diskError = array.disks.first().copy(numErrors = 1)
            val failed = result.copy(array = array.copy(disks = listOf(diskError)), notifications = null)
            assertEquals(reading.copy(status = WidgetStatus.Attention), failed.widgetReading(123))
        }
        val paused = rebuilding.copy(parity = running.copy(paused = true))
        assertEquals(WidgetStatus.Attention, ok.copy(array = paused).widgetReading(123).status)
    }

    @Test fun widgetsSurviveRestartAndForgetOnlyTheRemovedServer() = runBlocking {
        withStore { store ->
            store.setServers(listOf(first, second))
            val one = checkNotNull(store.bindWidget(1, first))
            val two = checkNotNull(store.bindWidget(2, second))
            store.putWidgetReading(2, two.generation, reading)
            store.setServers(listOf(second))
            store.putWidgetReading(1, one.generation, reading)
        }
        withStore { store ->
            val state = store.widgetState.first()
            assertNull(state.server(1))
            assertEquals(second, state.server(2))
            assertEquals(reading, state.bindings.getValue(2).reading)
            store.removeWidgets(setOf(2))
            store.putWidgetReading(2, state.bindings.getValue(2).generation, reading)
            assertTrue(store.widgetState.first().bindings.isEmpty())
        }
    }

    @Test fun reconfigurationAndEditingAProfileDiscardInFlightResults() = runBlocking {
        withStore { store ->
            store.setServers(listOf(first, second))
            val old = checkNotNull(store.bindWidget(1, first))
            val next = checkNotNull(store.bindWidget(1, second))
            store.putWidgetReading(1, old.generation, reading)
            assertNull(store.widgetState.first().bindings.getValue(1).reading)
            store.saveServer(listOf(first, second.copy(name = "New")), second.id, null, false)
            store.putWidgetReading(1, next.generation, reading)
            assertNull(store.widgetState.first().bindings.getValue(1).reading)
        }
    }

    @Test fun enablingAppLockForgetsDataAndInvalidatesRequestsEvenAfterUnlock() = runBlocking {
        withStore { store ->
            store.setServers(listOf(first))
            val binding = checkNotNull(store.bindWidget(1, first))
            store.putWidgetReading(1, binding.generation, reading)
            store.setAppLockEnabled(true)
            val state = store.widgetState.first()
            assertTrue(state.locked)
            assertTrue(state.servers.isEmpty())
            assertTrue(state.bindings.isEmpty())
            assertNull(store.bindWidget(2, first))
            store.setAppLockEnabled(false)
            store.putWidgetReading(1, binding.generation, reading)
            assertNull(store.widgetState.first().bindings.getValue(1).reading)
        }
    }

    @Test fun changingOrClearingThePinOnlyInvalidatesThatServersChecks() = runBlocking {
        withStore { store ->
            store.setServers(listOf(first, second))
            store.bindWidget(1, first)
            val other = checkNotNull(store.bindWidget(2, second))
            store.putWidgetReading(2, other.generation, reading)
            for (pin in listOf("new-pin", null)) {
                val old = store.widgetState.first().bindings.getValue(1)
                store.putWidgetReading(1, old.generation, reading)
                if (pin == null) store.clearPin(first.id) else store.setPin(first.id, pin)
                store.putWidgetReading(1, old.generation, reading)
                val state = store.widgetState.first()
                assertNull(state.bindings.getValue(1).reading)
                assertEquals(other.copy(reading = reading), state.bindings.getValue(2))
            }
        }
    }

    @Test fun refreshClearsTheLauncherAndStoredFiguresWhileWaitingForNetwork() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = shadowOf(AppWidgetManager.getInstance(context))
        host.addBoundWidget(1, AppWidgetProviderInfo().apply {
            provider = ComponentName(context, HomeWidget::class.java)
        })
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        try {
            withStore { store ->
                val controller = WidgetController(context, store, this)
                store.setServers(listOf(first))
                val generation = checkNotNull(store.bindWidget(1, first)).generation
                store.putWidgetReading(1, generation, reading)
                controller.render()
                assertEquals(View.VISIBLE, host.getViewFor(1).findViewById<View>(R.id.widget_capacity).visibility)

                // The test driver holds work until the constraint is explicitly met.
                controller.request(1)
                controller.request(1)
                val work = WorkManager.getInstance(context)
                    .getWorkInfosForUniqueWork("nova-widget-1-$generation").get().single()
                assertEquals(WorkInfo.State.ENQUEUED, work.state)
                assertEquals(NetworkType.CONNECTED, work.constraints.requiredNetworkType)
                assertNull(work.periodicityInfo)
                assertFalse(store.alertSettings.first().enabled)
                assertEquals(WidgetReading(WidgetStatus.Queued), store.widgetState.first().bindings.getValue(1).reading)
                controller.render()
                val view = host.getViewFor(1)
                assertNoFigures(view)
                assertEquals(context.getString(R.string.widget_queued), view.findViewById<TextView>(R.id.widget_health).text.toString())
            }
        } finally {
            WorkManagerImpl.setDelegate(null)
        }
    }

    @Test fun tapAfterRefreshReturnsButBeforeWorkManagerFinishesSchedulesANewCheck() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = shadowOf(AppWidgetManager.getInstance(context))
        host.addBoundWidget(1, AppWidgetProviderInfo().apply {
            provider = ComponentName(context, HomeWidget::class.java)
        })
        withStore { store ->
            val controller = WidgetController(context, store, this)
            store.setServers(listOf(first))
            val generation = checkNotNull(store.bindWidget(1, first)).generation
            val refreshed = CompletableDeferred<Unit>()
            val factory = object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                    object : CoroutineWorker(appContext, workerParameters) {
                        override suspend fun doWork(): Result {
                            controller.refresh(1, generation, ScriptedProbe {
                                controller.request(1) // A tap during the probe must leave it alone.
                                ok
                            })
                            // Keep the worker RUNNING after the controller has published its reading.
                            refreshed.complete(Unit)
                            awaitCancellation()
                        }
                    }
            }
            val config = Configuration.Builder().setWorkerFactory(factory).build()
            WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
            val manager = WorkManager.getInstance(context)
            try {
                fun activeWork() = manager.getWorkInfosForUniqueWork("nova-widget-1-$generation")
                    .get().single { !it.state.isFinished }

                controller.request(1)
                val original = activeWork().id
                checkNotNull(WorkManagerTestInitHelper.getTestDriver(context)).setAllConstraintsMet(original)
                withTimeout(5_000) { refreshed.await() }
                assertEquals(original, activeWork().id)
                assertEquals(WorkInfo.State.RUNNING, activeWork().state)
                assertEquals(WidgetStatus.Started, store.widgetState.first().bindings.getValue(1).reading?.status)

                controller.request(1)
                val next = activeWork()
                assertNotEquals(original, next.id)
                assertEquals(WorkInfo.State.ENQUEUED, next.state)
                assertEquals(WidgetReading(WidgetStatus.Queued), store.widgetState.first().bindings.getValue(1).reading)
            } finally {
                manager.cancelAllWork().result.get()
                WorkManagerImpl.setDelegate(null)
            }
        }
    }

    @Test fun localResultsDoNotWaitForConnectivity() {
        for (server in listOf(DemoFixtures.server, first.copy(localUrl = "http://atlas.example"))) {
            val work = widgetRequest(1, "test", server)
            assertEquals(NetworkType.NOT_REQUIRED, work.workSpec.constraints.requiredNetworkType)
            assertFalse(work.workSpec.expedited)
        }
    }

    @Test fun networkRefreshUsesTheExpeditedQuotaWithOrdinaryWorkAsFallback() {
        val work = widgetRequest(1, "test", first).workSpec
        assertTrue(work.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, work.outOfQuotaPolicy)
    }

    @Test @Config(sdk = [28])
    fun olderDevicesNeverNeedAForegroundServiceToRefresh() {
        val work = widgetRequest(1, "test", first).workSpec
        assertFalse(work.expedited)
        assertEquals(NetworkType.CONNECTED, work.constraints.requiredNetworkType)
    }

    @Test fun refreshingAnotherWidgetCannotRestoreAnInFlightOrCancelledReading() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = shadowOf(AppWidgetManager.getInstance(context))
        withStore { store ->
            val controller = WidgetController(context, store, this)
            store.setServers(listOf(first))
            // Same server, separate widget instances. Hold the first request open.
            val bindings = (1..2).associateWith { id ->
                host.addBoundWidget(id, AppWidgetProviderInfo().apply {
                    provider = ComponentName(context, HomeWidget::class.java)
                })
                checkNotNull(store.bindWidget(id, first))
            }
            val one = bindings.getValue(1).generation
            store.putWidgetReading(1, one, reading)
            controller.render()
            assertEquals(View.VISIBLE, host.getViewFor(1).findViewById<View>(R.id.widget_capacity).visibility)
            val started = CompletableDeferred<Unit>()
            val pending = launch {
                controller.refresh(1, one, ScriptedProbe {
                    started.complete(Unit)
                    awaitCancellation()
                })
            }
            withTimeout(5_000) { started.await() }
            controller.refresh(2, bindings.getValue(2).generation, ScriptedProbe { ok })
            val health = host.getViewFor(1).findViewById<TextView>(R.id.widget_health)
            assertEquals(context.getString(R.string.widget_loading), health.text.toString())
            assertNoFigures(host.getViewFor(1))
            assertEquals(View.VISIBLE, host.getViewFor(2).findViewById<View>(R.id.widget_capacity).visibility)
            pending.cancelAndJoin()
            assertEquals(context.getString(R.string.widget_prompt), health.text.toString())
            assertNoFigures(host.getViewFor(1))
            assertNull(store.widgetState.first().bindings.getValue(1).reading)
        }
    }

    private fun snapshot(value: WidgetReading = reading) =
        WidgetState(false, listOf(first), mapOf(1 to WidgetBinding(first.id, "abc", value)), emptyMap())

    private fun assertNoFigures(view: View) {
        val capacity = view.findViewById<TextView>(R.id.widget_capacity)
        val bar = view.findViewById<ProgressBar>(R.id.widget_bar)
        assertEquals(0, bar.progress)
        assertEquals("", view.findViewById<TextView>(R.id.widget_time).text.toString())
        assertEquals(view.context.getString(R.string.widget_no_capacity), capacity.text.toString())
        assertEquals(View.GONE, bar.visibility)
        assertEquals(View.GONE, capacity.visibility)
        assertEquals(View.GONE, view.findViewById<View>(R.id.widget_footer).visibility)
    }

    @Test fun refreshTargetStaysPutWhenFiguresDisappear() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = widgetViews(context, 1, snapshot(), now = 123).apply(context, FrameLayout(context)) as ViewGroup
        val refresh = root.findViewById<View>(R.id.widget_refresh)
        fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec(
            (dp * context.resources.displayMetrics.density).toInt(), View.MeasureSpec.EXACTLY,
        )
        fun target(): Rect {
            root.measure(exact(308), exact(180))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
            return Rect().also {
                refresh.getDrawingRect(it)
                root.offsetDescendantRectToMyCoords(refresh, it)
            }
        }
        val before = target()
        assertFalse(before.isEmpty)
        widgetViews(context, 1, snapshot(WidgetReading(WidgetStatus.Queued))).reapply(context, root)
        assertEquals(before, target())
        widgetViews(context, 1, snapshot(), refreshing = true).reapply(context, root)
        assertEquals(before, target())
    }

    @Test fun failedRefreshClearsThePreviousReadingAndTheNextSuccessRestoresIt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = widgetViews(context, 1, snapshot(), now = 123).apply(context, FrameLayout(context))
        val bar = view.findViewById<ProgressBar>(R.id.widget_bar)
        val capacity = view.findViewById<TextView>(R.id.widget_capacity)
        val health = view.findViewById<TextView>(R.id.widget_health)
        assertEquals(68, bar.progress)
        assertTrue(capacity.text.contains("48"))

        val failure = ProbeResult.Rejected("private diagnostic").widgetReading(124)
        widgetViews(context, 1, snapshot(failure), now = 124).reapply(context, view)
        assertEquals(context.getString(R.string.check_rejected), health.text.toString())
        assertNoFigures(view)

        val next = reading.copy(checkedAt = 125, used = 24.0)
        widgetViews(context, 1, snapshot(next), now = 125).reapply(context, view)
        assertEquals(context.getString(R.string.widget_started), health.text.toString())
        assertEquals(50, bar.progress)
        assertEquals(View.VISIBLE, bar.visibility)
        assertEquals(View.VISIBLE, capacity.visibility)
        assertTrue(capacity.text.contains("24"))
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_footer).visibility)
        assertTrue(view.findViewById<TextView>(R.id.widget_time).text.isNotBlank())
    }

    @Test fun lockImmediatelyHidesTheServerReadingAndRefreshButton() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val state = snapshot()
        val view = widgetViews(context, 1, state, now = 123).apply(context, FrameLayout(context))
        val name = view.findViewById<TextView>(R.id.widget_server)
        val refresh = view.findViewById<View>(R.id.widget_refresh)
        assertEquals(first.name, name.text.toString())
        assertEquals(View.VISIBLE, refresh.visibility)
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_capacity).visibility)
        widgetViews(context, 1, state.copy(locked = true), now = 123).reapply(context, view)
        assertEquals(context.getString(R.string.app_name), name.text.toString())
        assertEquals(View.GONE, refresh.visibility)
        val health = view.findViewById<TextView>(R.id.widget_health)
        assertEquals(context.getString(R.string.widget_locked), health.text.toString())
        assertNoFigures(view)
    }

    @Test fun movingTheClockBehindTheReadingHidesTheSnapshot() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = widgetViews(context, 1, snapshot(), now = 123).apply(context, FrameLayout(context))
        widgetViews(context, 1, snapshot(), now = 122).reapply(context, view)
        assertNoFigures(view)
    }

    @Test fun widgetTapsStayBoundToEachServerAndLoseTheirTargetOnLock() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val state = WidgetState(
            false, listOf(first, second),
            mapOf(1 to WidgetBinding(first.id, "a"), 2 to WidgetBinding(second.id, "b")), emptyMap(),
        )
        val one = widgetViews(app, 1, state).apply(app, FrameLayout(app))
        val two = widgetViews(app, 2, state).apply(app, FrameLayout(app))
        fun tap(view: View): Intent {
            assertTrue(view.performClick())
            return checkNotNull(shadowOf(app).nextStartedActivity)
        }
        assertEquals(NavigationRequest(first.id, AttentionTarget.Array), NavigationRequest.from(tap(one)))
        assertEquals(NavigationRequest(second.id, AttentionTarget.Array), NavigationRequest.from(tap(two)))
        widgetViews(app, 1, state.copy(locked = true)).reapply(app, one)
        val locked = tap(one)
        assertFalse(locked.hasExtra(EXTRA_SERVER_ID))
        assertFalse(locked.hasExtra(EXTRA_TARGET))
    }
}
