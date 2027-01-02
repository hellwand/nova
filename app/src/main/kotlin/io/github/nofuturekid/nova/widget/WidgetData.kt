package io.github.nofuturekid.nova.widget

import io.github.nofuturekid.nova.data.alerts.ProbeResult
import io.github.nofuturekid.nova.data.alerts.SERVER_CHECK_TIMEOUT_MS
import io.github.nofuturekid.nova.data.alerts.ServerProbe
import io.github.nofuturekid.nova.data.alerts.hasCleartextOnlyAddresses
import io.github.nofuturekid.nova.data.demo.DemoFixtures
import io.github.nofuturekid.nova.data.model.ArrayState
import io.github.nofuturekid.nova.data.model.AttentionSeverity
import io.github.nofuturekid.nova.data.model.AttentionSnapshot
import io.github.nofuturekid.nova.data.model.Server
import io.github.nofuturekid.nova.data.model.attentionItems
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/** The generation invalidates queued work when a widget, its profile or the lock changes. */
@Serializable
internal data class WidgetBinding(
    val serverId: String,
    val generation: String,
    val reading: WidgetReading? = null,
)

internal data class WidgetState(
    val locked: Boolean,
    val servers: List<Server>,
    val bindings: Map<Int, WidgetBinding>,
    val pins: Map<String, String>,
) {
    fun server(id: Int): Server? {
        if (locked) return null
        val selected = bindings[id]?.serverId ?: return null
        return servers.firstOrNull { it.id == selected }
    }
}

internal enum class WidgetStatus {
    Queued, Started, Partial, Attention, Stopped, Degraded, Parity,
    MissingArray, Unreachable, Certificate, Key, Refused, Http,
}

/** The only part of a check kept on disk. No notification text, endpoint or raw error. */
@Serializable
internal data class WidgetReading(
    val status: WidgetStatus,
    val checkedAt: Long? = null,
    val used: Double? = null,
    val total: Double? = null,
)

internal suspend fun checkWidget(
    server: Server,
    pin: String?,
    probe: ServerProbe,
    now: () -> Long = System::currentTimeMillis,
): WidgetReading {
    val result = when {
        server.isDemo -> ProbeResult.Ok(null, DemoFixtures.array)
        server.hasCleartextOnlyAddresses() -> ProbeResult.NotEncrypted
        else -> try {
            withTimeoutOrNull(SERVER_CHECK_TIMEOUT_MS) { probe.probe(server, pin) } ?: ProbeResult.Unreachable
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ProbeResult.Unreachable
        }
    }
    return result.widgetReading(now(), server.isDemo)
}

internal fun ProbeResult.widgetReading(time: Long, demo: Boolean = false): WidgetReading {
    val ok = when (this) {
        ProbeResult.Unreachable -> return WidgetReading(WidgetStatus.Unreachable)
        ProbeResult.NotEncrypted -> return WidgetReading(WidgetStatus.Http)
        ProbeResult.CertificateProblem -> return WidgetReading(WidgetStatus.Certificate)
        ProbeResult.KeyMissing, ProbeResult.KeyUndecryptable -> return WidgetReading(WidgetStatus.Key)
        is ProbeResult.Rejected -> return WidgetReading(WidgetStatus.Refused)
        is ProbeResult.Ok -> this
    }
    val array = ok.array ?: return WidgetReading(WidgetStatus.MissingArray)
    val status = when (array.state) {
        ArrayState.Offline -> return WidgetReading(WidgetStatus.MissingArray)
        ArrayState.Error -> WidgetStatus.Degraded
        ArrayState.Stopped -> WidgetStatus.Stopped
        ArrayState.Started, ArrayState.Parity -> when {
            // The Parity label already covers a rebuild without progress data.
            // Other warnings, such as a paused check or a disk error, take priority.
            attentionItems(AttentionSnapshot(array, ok.notifications, null))
                .any { it.severity != AttentionSeverity.Info && it.key != "array-rebuilding" } -> WidgetStatus.Attention
            array.state == ArrayState.Parity -> WidgetStatus.Parity
            ok.notifications == null && !demo -> WidgetStatus.Partial
            else -> WidgetStatus.Started
        }
    }
    val valid = array.totalTb.isFinite() && array.totalTb > 0 && array.usedTb in 0.0..array.totalTb
    return WidgetReading(status, time, array.usedTb.takeIf { valid }, array.totalTb.takeIf { valid })
}
