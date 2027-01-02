package io.github.nofuturekid.nova.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.toColorInt
import io.github.nofuturekid.nova.MainActivity
import io.github.nofuturekid.nova.R
import io.github.nofuturekid.nova.data.alerts.EXTRA_SERVER_ID
import io.github.nofuturekid.nova.data.alerts.EXTRA_TARGET
import io.github.nofuturekid.nova.data.model.AttentionTarget
import io.github.nofuturekid.nova.ui.util.formatArrayCapacity
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

private const val REFRESH = "io.github.nofuturekid.nova.widget.REFRESH"
private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

/** The receiver is private. Android lifecycle events only repaint local state. */
class HomeWidget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != REFRESH) {
            super.onReceive(context, intent)
            return
        }
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        runAsync(context) { request(id) }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        runAsync(context) {
            watch()
            render()
        }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        runAsync(context) { removed(ids) }
    }

    override fun onDisabled(context: Context) {
        context.widgetEntry().controller().stopWatching()
    }

    private fun runAsync(context: Context, block: suspend WidgetController.() -> Unit) {
        val controller = context.widgetEntry().controller()
        val pending = goAsync()
        controller.scope.launch {
            try {
                controller.block()
            } finally {
                pending?.finish()
            }
        }
    }
}

private val WidgetStatus.label: Int get() = when (this) {
    WidgetStatus.Queued -> R.string.widget_queued
    WidgetStatus.Started -> R.string.widget_started
    WidgetStatus.Partial -> R.string.widget_partial
    WidgetStatus.Attention -> R.string.widget_attention
    WidgetStatus.Stopped -> R.string.attention_array_stopped
    WidgetStatus.Degraded -> R.string.attention_array_degraded
    WidgetStatus.Parity -> R.string.widget_parity
    WidgetStatus.MissingArray -> R.string.widget_unknown
    WidgetStatus.Unreachable -> R.string.error_unreachable
    WidgetStatus.Certificate -> R.string.widget_certificate
    WidgetStatus.Key -> R.string.widget_key
    WidgetStatus.Refused -> R.string.check_rejected
    WidgetStatus.Http -> R.string.widget_http
}

internal fun widgetViews(
    context: Context,
    id: Int,
    state: WidgetState,
    refreshing: Boolean = false,
    now: Long = System.currentTimeMillis(),
): RemoteViews = RemoteViews(context.packageName, R.layout.home_widget).apply {
    val server = state.server(id)
    val reading = state.bindings[id]?.reading?.takeIf { server != null }
    val tap = Intent(context, MainActivity::class.java)
        .setAction("io.github.nofuturekid.nova.widget.OPEN")
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    if (server != null) {
        tap.putExtra(EXTRA_SERVER_ID, server.id).putExtra(EXTRA_TARGET, AttentionTarget.Array.name)
    }
    // Revoke the launcher's previous shortcut on lock or profile removal. The new
    // intent opens NOVA without a target, even if the host cached the previous one.
    val tapFlags = if (server == null) PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT else FLAGS
    setOnClickPendingIntent(R.id.widget_root, PendingIntent.getActivity(context, id, tap, tapFlags))
    val refresh = Intent(context, HomeWidget::class.java).setAction(REFRESH)
        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
    setOnClickPendingIntent(R.id.widget_refresh, PendingIntent.getBroadcast(context, id, refresh, FLAGS))
    setContentDescription(R.id.widget_refresh, context.getString(R.string.widget_refresh))
    setContentDescription(R.id.widget_age, context.getString(R.string.widget_age))
    setViewVisibility(R.id.widget_refresh, if (server != null) View.VISIBLE else View.GONE)
    val name = when {
        server == null -> context.getString(R.string.app_name)
        server.isDemo -> context.getString(R.string.demo_server)
        else -> server.name
    }
    setTextViewText(R.id.widget_server, name)
    // A snapshot remains dated even if the user never refreshes it. If the device clock
    // moved backwards past this reading, do not claim a negative age or current health.
    val dated = reading?.checkedAt?.let { it in 1L..now } == true && !refreshing
    val message = when {
        state.locked -> R.string.widget_locked
        server == null -> R.string.widget_configure
        refreshing -> R.string.widget_loading
        reading == null -> R.string.widget_prompt
        reading.checkedAt != null && !dated -> R.string.widget_prompt
        else -> reading.status.label
    }
    setTextViewText(R.id.widget_health, context.getString(message))
    val color = when {
        refreshing || reading == null || reading.status == WidgetStatus.Queued || reading.checkedAt != null && !dated -> "#ACC4BE"
        reading.status == WidgetStatus.Started -> "#39DBAF"
        reading.status == WidgetStatus.Degraded -> "#FF8686"
        else -> "#FFC168"
    }
    setTextColor(R.id.widget_health, color.toColorInt())
    val total = reading?.total
    val used = reading?.used
    setViewVisibility(R.id.widget_capacity, if (dated) View.VISIBLE else View.GONE)
    if (dated && used != null && total != null && total > 0) {
        setViewVisibility(R.id.widget_bar, View.VISIBLE)
        val formatted = formatArrayCapacity(used, total, context.resources)
        val percent = (used / total * 100).toInt().coerceIn(0, 100)
        val usedText = context.getString(R.string.used_percent, percent)
        setTextViewText(
            R.id.widget_capacity,
            context.getString(R.string.array_usage, usedText, formatted.used, formatted.total),
        )
        setProgressBar(R.id.widget_bar, 100, percent, false)
    } else {
        setProgressBar(R.id.widget_bar, 100, 0, false)
        setViewVisibility(R.id.widget_bar, View.GONE)
        setTextViewText(R.id.widget_capacity, context.getString(R.string.widget_no_capacity))
    }
    setViewVisibility(R.id.widget_footer, if (dated) View.VISIBLE else View.GONE)
    if (dated) {
        // The launcher advances the age without waking NOVA. Keep the actual local date and
        // time as well, so a sleeping launcher never presents an undated "online" indicator.
        val locale = context.resources.configuration.locales[0]
        val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
        setTextViewText(R.id.widget_time, date.format(Date(reading.checkedAt)))
        setChronometer(R.id.widget_age, SystemClock.elapsedRealtime() - (now - reading.checkedAt), "+%s", true)
    } else {
        setTextViewText(R.id.widget_time, "")
        setChronometer(R.id.widget_age, 0, null, false)
    }
}
