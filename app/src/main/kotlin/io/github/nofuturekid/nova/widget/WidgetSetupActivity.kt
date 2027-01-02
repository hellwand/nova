package io.github.nofuturekid.nova.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import io.github.nofuturekid.nova.R
import io.github.nofuturekid.nova.data.local.SettingsStore
import io.github.nofuturekid.nova.data.model.Server
import io.github.nofuturekid.nova.ui.UnraidApp
import io.github.nofuturekid.nova.ui.components.BtnVariant
import io.github.nofuturekid.nova.ui.components.UnraidButton
import io.github.nofuturekid.nova.ui.theme.UnraidTheme
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Launched by Android's widget host. Never accept a server id from the calling intent. */
@AndroidEntryPoint
class WidgetSetupActivity : ComponentActivity() {
    @Inject lateinit var store: SettingsStore
    @Inject lateinit var widgets: WidgetController
    private val saving = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        setResult(RESULT_CANCELED, result)
        if (intent.action != AppWidgetManager.ACTION_APPWIDGET_CONFIGURE || !widgets.owns(id)) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.filterTouchesWhenObscured = true
        enableEdgeToEdge()
        setContent {
            UnraidApp {
                val state by store.widgetState.collectAsState(initial = null)
                val colors = UnraidTheme.colors
                Column(
                    Modifier.fillMaxSize().background(colors.bg).safeDrawingPadding()
                        .verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Text(stringResource(R.string.widget_label), color = colors.text, style = MaterialTheme.typography.headlineSmall)
                    state?.let { current ->
                        val hint = when {
                            current.locked -> R.string.widget_lock_hint
                            current.servers.isEmpty() -> R.string.widget_add_server
                            else -> R.string.widget_explanation
                        }
                        Text(stringResource(hint), color = colors.muted, style = MaterialTheme.typography.bodyLarge)
                        for (server in current.servers) {
                            UnraidButton(
                                { choose(id, server, result) },
                                if (server.isDemo) stringResource(R.string.demo_server) else server.name,
                                enabled = !saving.value, fullWidth = true,
                            )
                        }
                    }
                    UnraidButton({ finish() }, stringResource(R.string.cancel), variant = BtnVariant.Text)
                }
            }
        }
    }

    private fun choose(id: Int, server: Server, result: Intent) {
        if (saving.value || !widgets.owns(id)) return
        saving.value = true
        lifecycleScope.launch {
            if (store.bindWidget(id, server) != null) {
                widgets.watch()
                widgets.render()
                widgets.request(id)
                setResult(RESULT_OK, result)
                finish()
            } else {
                saving.value = false
            }
        }
    }
}
