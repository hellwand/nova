package io.github.nofuturekid.nova.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.github.nofuturekid.nova.data.alerts.ServerProbe
import io.github.nofuturekid.nova.data.alerts.hasCleartextOnlyAddresses
import io.github.nofuturekid.nova.data.local.SettingsStore
import io.github.nofuturekid.nova.data.model.Server
import io.github.nofuturekid.nova.di.ApplicationScope
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface WidgetEntryPoint {
    fun controller(): WidgetController
    fun probe(): ServerProbe
}

internal fun Context.widgetEntry(): WidgetEntryPoint =
    EntryPointAccessors.fromApplication(applicationContext, WidgetEntryPoint::class.java)

private const val ID = "widget"
private const val GENERATION = "generation"

internal fun widgetRequest(id: Int, generation: String, server: Server) =
    OneTimeWorkRequestBuilder<WidgetWorker>()
        .setInputData(workDataOf(ID to id, GENERATION to generation))
        .apply {
            // Demo readings and the HTTPS requirement are both resolved locally.
            if (!server.isDemo && !server.hasCleartextOnlyAddresses()) {
                setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                // Battery Saver can withhold network access from ordinary background jobs.
                // Before Android 12 WorkManager would need a foreground service for this.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
            }
        }
        .build()

/** No timer. Only deliberate configuration or a refresh tap enqueues a one-off check. */
@Singleton
class WidgetController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: SettingsStore,
    @ApplicationScope internal val scope: CoroutineScope,
) {
    private val manager get() = AppWidgetManager.getInstance(context)
    private val component get() = ComponentName(context, HomeWidget::class.java)
    // Widget hosting is optional on Android. A device without it must still start NOVA.
    private fun ids() = manager?.getAppWidgetIds(component) ?: intArrayOf()
    internal fun owns(id: Int) = id > 0 && manager?.getAppWidgetInfo(id)?.provider == component
    private var observer: Job? = null
    private val rendering = Mutex()
    // Every repaint must account for other checks, including during a locale change.
    // Each binding has its own generation, even when two widgets share a server.
    private val refreshing = ConcurrentHashMap.newKeySet<String>()

    /** Existing widgets must forget data on profile or lock changes even with the launcher closed. */
    @Synchronized
    internal fun watch() {
        if (observer?.isActive == true || ids().isEmpty()) return
        observer = scope.launch {
            store.widgetState.distinctUntilChanged().collect { render() }
        }
    }

    @Synchronized
    internal fun stopWatching() {
        observer?.cancel()
        observer = null
    }

    @Synchronized
    internal fun localeChanged() {
        if (observer?.isActive == true) scope.launch { render() }
    }

    internal suspend fun removed(ids: IntArray) {
        store.removeWidgets(ids.toSet())
    }

    internal suspend fun render() = rendering.withLock {
        val installed = ids()
        if (installed.isEmpty()) return@withLock
        // Never paint a response carried by a worker directly. Read the current binding and
        // the lock together after taking the render lock, including when a previous check ends.
        val state = store.widgetState.first()
        installed.forEach { id ->
            val checking = state.bindings[id]?.generation?.let(refreshing::contains) == true
            manager?.updateAppWidget(id, widgetViews(context, id, state, checking))
        }
    }

    internal suspend fun request(id: Int) {
        if (!owns(id)) return
        val state = store.widgetState.first()
        val server = state.server(id) ?: return render()
        val binding = state.bindings.getValue(id)
        if (binding.generation in refreshing) return
        val work = widgetRequest(id, binding.generation, server)
        // The worker can wait for connectivity. Forget the last reading before enqueueing,
        // so even a launcher repaint or a process restart cannot bring back the old figures.
        store.putWidgetReading(id, binding.generation, WidgetReading(WidgetStatus.Queued))
        render()
        try {
            // Keep the broadcast alive until WorkManager has persisted the request.
            withContext(Dispatchers.IO) {
                // A probe in progress is guarded above. Once refresh() has published its
                // result, KEEP could still drop a tap while the old worker is returning.
                WorkManager.getInstance(context).enqueueUniqueWork(
                    "nova-widget-$id-" + binding.generation, ExistingWorkPolicy.REPLACE, work,
                ).await()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // No check was scheduled. Offer a retry.
            store.putWidgetReading(id, binding.generation, null)
            render()
        }
    }

    internal suspend fun refresh(id: Int, generation: String, probe: ServerProbe) {
        if (!owns(id) || !refreshing.add(generation)) return
        try {
            // A cancelled or interrupted check must not bring back the last successful reading.
            store.putWidgetReading(id, generation, null)
            render()
            val state = store.widgetState.first()
            val server = state.server(id) ?: return
            if (state.bindings[id]?.generation != generation || !owns(id)) return
            val result = checkWidget(server, state.pins[server.id], probe)
            if (owns(id)) store.putWidgetReading(id, generation, result)
        } finally {
            refreshing.remove(generation)
            withContext(NonCancellable) { render() }
        }
    }
}

class WidgetWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getInt(ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val generation = inputData.getString(GENERATION) ?: return Result.failure()
        val entry = applicationContext.widgetEntry()
        entry.controller().refresh(id, generation, entry.probe())
        return Result.success()
    }
}
