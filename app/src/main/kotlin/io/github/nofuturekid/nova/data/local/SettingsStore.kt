package io.github.nofuturekid.nova.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import io.github.nofuturekid.nova.data.alerts.AlertLevel
import io.github.nofuturekid.nova.data.alerts.AlertSettings
import io.github.nofuturekid.nova.data.alerts.DEFAULT_ALERT_LEVEL
import io.github.nofuturekid.nova.data.alerts.ServerAlertState
import io.github.nofuturekid.nova.data.alerts.normalizeAlertInterval
import io.github.nofuturekid.nova.data.model.AppSettings
import io.github.nofuturekid.nova.data.model.ConnectionMode
import io.github.nofuturekid.nova.data.model.OverviewLayout
import io.github.nofuturekid.nova.data.model.OverviewCard
import io.github.nofuturekid.nova.extensions.CardManifest
import io.github.nofuturekid.nova.extensions.MAX_INSTALLED
import io.github.nofuturekid.nova.extensions.parseManifest
import io.github.nofuturekid.nova.extensions.safeJsonUrl
import io.github.nofuturekid.nova.data.model.Server
import io.github.nofuturekid.nova.ui.theme.Density
import io.github.nofuturekid.nova.ui.theme.ThemeMode
import io.github.nofuturekid.nova.widget.WidgetBinding
import io.github.nofuturekid.nova.widget.WidgetReading
import io.github.nofuturekid.nova.widget.WidgetState
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore("unraid_prefs")

private object Keys {
    fun overviewLayout(serverId: String) = stringPreferencesKey("overview_layout_$serverId")
    fun enabledExtensions(serverId: String) = stringSetPreferencesKey("enabled_extensions_$serverId")
    fun importedCards(serverId: String) = stringSetPreferencesKey("imported_cards_$serverId")
    fun cardAddressPrefix(serverId: String) = "card_address_$serverId."
    fun cardAddress(serverId: String, card: CardManifest) =
        stringPreferencesKey("${cardAddressPrefix(serverId)}${card.id}.${card.revision}")
    val Servers             = stringPreferencesKey("servers_json")
    val ActiveServer        = stringPreferencesKey("active_server_id")
    val ConnMode            = stringPreferencesKey("connection_mode")
    val AccentHex           = longPreferencesKey("accent_hex")
    val ThemeMode           = stringPreferencesKey("theme_mode")
    val Density             = stringPreferencesKey("density")
    val DockerView          = stringPreferencesKey("docker_view")
    val VmsView             = stringPreferencesKey("vms_view")
    val ArrayView           = stringPreferencesKey("array_view")
    val IncludePrereleases  = booleanPreferencesKey("include_prereleases")
    val LastUpdateCheck     = longPreferencesKey("last_update_check")
    val DismissedUpdateTag  = stringPreferencesKey("dismissed_update_tag")
    val CertPins              = stringPreferencesKey("local_cert_pins_json")
    val AlertStates           = stringPreferencesKey("alert_state_json")
    val AlertsEnabled         = booleanPreferencesKey("alerts_enabled")
    val AlertsIntervalMin     = intPreferencesKey("alerts_interval_min")
    val AlertsLevel           = stringPreferencesKey("alerts_level")
    val AlertsUnmeteredOnly   = booleanPreferencesKey("alerts_unmetered_only")
    val AppLock               = booleanPreferencesKey("app_lock")
    val Widgets               = stringPreferencesKey("home_widgets")

    fun dockerFavorites(serverId: String) = stringSetPreferencesKey("docker_favorites_$serverId")
}

/** Shared layout mode for the Docker / VMs / Array list views. Each
 *  view persists its own choice; "Grouped" is interpreted per view
 *  (Docker → by status, VMs → by state, Array → by disk type).
 *  "Compose" exists for Docker only (grouped by Compose project); the
 *  VMs and Array settings never offer it and would show it as Grouped. */
enum class LayoutMode { List, Grid, Grouped, Compose }

/** One consistent read of the stored server selection; see [SettingsStore.serverSnapshot]. */
data class ServerSnapshot(
    val servers: List<Server>,
    val activeId: String?,
    val mode: ConnectionMode,
    val pins: Map<String, String>,
    /** The user left the choice of the address to NOVA; [mode] is then only the fallback (ADR-0053). */
    val automatic: Boolean = false,
)

/** Stored in place of a [ConnectionMode] name. */
private const val AUTOMATIC = "Automatic"

data class ExtensionPreferences(
    val enabled: Set<String> = emptySet(),
    val imported: List<CardManifest> = emptyList(),
    val layout: String? = null,
)

@Singleton
class SettingsStore internal constructor(private val ds: DataStore<Preferences>) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(context.dataStore)

    private val json = Json { ignoreUnknownKeys = true }

    val servers: Flow<List<Server>> = ds.data.map { decodeServers(it) }

    private fun decodeServers(prefs: Preferences): List<Server> =
        prefs[Keys.Servers]?.let {
            runCatching { json.decodeFromString<List<Server>>(it) }.getOrDefault(emptyList())
        } ?: emptyList()

    /**
     * The inputs the active server is derived from (list, active id, mode, pins), read
     * from ONE DataStore snapshot. Combining the separate flows above can pair the new
     * list with the pins of the previous snapshot, i.e. a new server without its pin,
     * even when both were written in one transaction (#292).
     */
    val serverSnapshot: Flow<ServerSnapshot> = ds.data.map {
        ServerSnapshot(decodeServers(it), it[Keys.ActiveServer], decodeMode(it), decodePins(it), it[Keys.ConnMode] == AUTOMATIC)
    }

    /** server id → pinned local-cert SHA-256 (colon-separated hex). */
    val certPins: Flow<Map<String, String>> = ds.data.map { decodePins(it) }

    private fun decodePins(prefs: Preferences): Map<String, String> =
        prefs[Keys.CertPins]?.let {
            runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrDefault(emptyMap())
        } ?: emptyMap()

    suspend fun pinFor(serverId: String): String? = certPins.first()[serverId]

    suspend fun setPin(serverId: String, sha256: String) {
        val next = certPins.first().toMutableMap().apply { put(serverId, sha256) }
        ds.edit { prefs ->
            prefs[Keys.CertPins] = json.encodeToString(next)
            prefs.resetWidgetReadings(serverId)
        }
    }

    suspend fun clearPin(serverId: String) {
        val next = certPins.first().toMutableMap().apply { remove(serverId) }
        ds.edit { prefs ->
            prefs[Keys.CertPins] = json.encodeToString(next)
            prefs.resetWidgetReadings(serverId)
        }
    }

    /**
     * The server list, the server's pin and (when none is set yet) the active
     * server in ONE DataStore transaction, so the flows built on them (the
     * polling streams) never see the new server without the pin the user
     * accepted for it. [pin] null with [dropPin] false keeps the stored pin.
     */
    suspend fun saveServer(list: List<Server>, serverId: String, pin: String?, dropPin: Boolean) {
        ds.edit { prefs ->
            val before = decodeServers(prefs)
            val activeId = prefs[Keys.ActiveServer]
            prefs[Keys.Servers] = json.encodeToString(list)
            val pins = decodePins(prefs).toMutableMap()
            when {
                dropPin -> pins.remove(serverId)
                pin != null -> pins[serverId] = pin
            }
            prefs[Keys.CertPins] = json.encodeToString(pins.toMap())
            prefs.resetWidgetReadings(serverId)
            // The first server becomes active. So does the first real server added while the demo
            // entry is the active one: the demo is a place to look around, not a server to stay on.
            val demoWasActive = before.any { it.id == activeId && it.isDemo }
            val addedRealServer = before.none { it.id == serverId } && list.any { it.id == serverId && !it.isDemo }
            // A new install starts with automatic mode. Whoever already has a server keeps what they have,
            // also when they never touched the switch and nothing is stored (that means Local).
            if (prefs[Keys.ConnMode] == null && before.none { !it.isDemo }) prefs[Keys.ConnMode] = AUTOMATIC
            if (activeId == null || (demoWasActive && addedRealServer)) prefs[Keys.ActiveServer] = serverId
        }
    }

    val activeServerId: Flow<String?> = ds.data.map { it[Keys.ActiveServer] }

    private fun decodeMode(prefs: Preferences): ConnectionMode =
        when (prefs[Keys.ConnMode]) {
            "Remote", AUTOMATIC -> ConnectionMode.Remote
            else     -> ConnectionMode.Local
        }

    private fun layoutFlow(key: androidx.datastore.preferences.core.Preferences.Key<String>): Flow<LayoutMode> =
        ds.data.map {
            when (it[key]) {
                "Grid"    -> LayoutMode.Grid
                "Grouped" -> LayoutMode.Grouped
                "Compose" -> LayoutMode.Compose
                else      -> LayoutMode.List
            }
        }

    val dockerView: Flow<LayoutMode> = layoutFlow(Keys.DockerView)
    val vmsView: Flow<LayoutMode>    = layoutFlow(Keys.VmsView)
    val arrayView: Flow<LayoutMode>  = layoutFlow(Keys.ArrayView)

    // Docker replaces the container ID on update. Names are unique within a server,
    // and saved server IDs stay the same when switching between local and remote.
    val dockerFavorites: Flow<Map<String, Set<String>>> = ds.data.map { prefs ->
        decodeServers(prefs).associate { it.id to prefs[Keys.dockerFavorites(it.id)].orEmpty() }
    }

    suspend fun toggleDockerFavorite(serverId: String, name: String) {
        ds.edit { prefs ->
            // A tap queued before server removal must not recreate its preferences.
            if (decodeServers(prefs).none { it.id == serverId }) return@edit
            val key = Keys.dockerFavorites(serverId)
            val current = prefs[key].orEmpty()
            val next = if (name in current) current - name else current + name
            if (next.isEmpty()) prefs.remove(key) else prefs[key] = next
        }
    }

    val settings: Flow<AppSettings> = ds.data.map { prefs ->
        AppSettings(
            accentHex = prefs[Keys.AccentHex] ?: 0xFF22D3A4,
            themeMode = when (prefs[Keys.ThemeMode]) {
                "Light" -> ThemeMode.Light
                "Dark"  -> ThemeMode.Dark
                else    -> ThemeMode.System
            },
            density   = when (prefs[Keys.Density]) {
                "Compact"  -> Density.Compact
                "Spacious" -> Density.Spacious
                else       -> Density.Balanced
            },
        )
    }

    suspend fun setServers(list: List<Server>) {
        ds.edit { prefs ->
            val retained = list.mapTo(mutableSetOf()) { it.id }
            prefs.updateWidgets { widgets -> widgets.filterValues { it.serverId in retained } }
            decodeServers(prefs).forEach {
                if (it.id !in retained) {
                    prefs.remove(Keys.overviewLayout(it.id))
                    prefs.remove(Keys.enabledExtensions(it.id))
                    prefs.remove(Keys.dockerFavorites(it.id))
                    // A previously accepted definition may no longer parse in this version.
                    val prefix = Keys.cardAddressPrefix(it.id)
                    for (key in prefs.asMap().keys.filter { key -> key.name.startsWith(prefix) }) {
                        prefs.remove(key)
                    }
                    prefs.remove(Keys.importedCards(it.id))
                }
            }
            prefs[Keys.Servers] = json.encodeToString(list)
        }
    }

    private fun imported(prefs: Preferences, serverId: String) =
        prefs[Keys.importedCards(serverId)].orEmpty().mapNotNull { raw ->
            runCatching { parseManifest(raw) }.getOrNull()
        }.distinctBy { it.id }.sortedBy { it.id }

    fun extensions(serverId: String): Flow<ExtensionPreferences> = ds.data.map { prefs ->
        ExtensionPreferences(
            prefs[Keys.enabledExtensions(serverId)].orEmpty(),
            imported(prefs, serverId),
            prefs[Keys.overviewLayout(serverId)],
        )
    }

    fun overviewLayout(serverId: String): Flow<OverviewLayout> = extensions(serverId).map {
        OverviewLayout.decode(it.layout, OverviewCard.entries + it.enabled.sorted().map(OverviewCard::extension))
    }

    suspend fun enableExtension(serverId: String, id: String, enabled: Boolean) {
        ds.edit { prefs ->
            if (decodeServers(prefs).none { it.id == serverId }) return@edit
            if (id.startsWith("json.") && imported(prefs, serverId).none { it.key == id }) return@edit
            val key = Keys.enabledExtensions(serverId)
            val current = prefs[key].orEmpty()
            val next = if (enabled) current + id else current - id
            if (next.isEmpty()) prefs.remove(key) else prefs[key] = next
            if (enabled) {
                // Turning a previously hidden card back on makes it visible at its old position.
                val layout = Keys.overviewLayout(serverId)
                val cardId = OverviewCard.extension(id).id
                prefs[layout]?.let { raw ->
                    prefs[layout] = raw.split(',').joinToString(",") { if (it == "-$cardId") cardId else it }
                }
            }
        }
    }

    /** User-entered destinations stay outside the shareable card definition. */
    internal fun cardAddress(serverId: String, card: CardManifest): Flow<String> = ds.data.map { prefs ->
        prefs[Keys.cardAddress(serverId, card)].orEmpty()
    }

    internal suspend fun setCardAddress(serverId: String, card: CardManifest, address: String?) {
        require(card.source == "https")
        val checked = address?.trim()?.also { safeJsonUrl(it) }
        ds.edit { prefs ->
            // A save can race with removal of a profile or replacement of a card.
            require(decodeServers(prefs).any { it.id == serverId && !it.isDemo })
            require(card in imported(prefs, serverId))
            val key = Keys.cardAddress(serverId, card)
            if (checked == null) prefs.remove(key) else prefs[key] = checked
        }
    }

    /** A first install stays off until explicitly enabled. Replacements must be newer. */
    suspend fun installExtension(serverId: String, manifest: CardManifest) {
        val checked = parseManifest(json.encodeToString(manifest))
        ds.edit { prefs ->
            require(decodeServers(prefs).any { it.id == serverId })
            val list = imported(prefs, serverId)
            val existing = list.find { it.id == checked.id }
            require(if (existing == null) list.size < MAX_INSTALLED else checked.revision > existing.revision)
            if (existing != null) prefs.remove(Keys.cardAddress(serverId, existing))
            prefs[Keys.importedCards(serverId)] = (list.filterNot { it.id == checked.id } + checked)
                .mapTo(mutableSetOf()) { json.encodeToString(it) }
            val key = Keys.enabledExtensions(serverId)
            prefs[key] = prefs[key].orEmpty() - checked.key
        }
    }

    suspend fun uninstallExtension(serverId: String, id: String) {
        ds.edit { prefs ->
            val list = imported(prefs, serverId)
            val removed = list.find { it.key == id } ?: return@edit
            prefs.remove(Keys.cardAddress(serverId, removed))
            val remaining = list.filterNot { it.key == id }.mapTo(mutableSetOf()) { json.encodeToString(it) }
            val key = Keys.importedCards(serverId)
            if (remaining.isEmpty()) prefs.remove(key) else prefs[key] = remaining
            val enabled = Keys.enabledExtensions(serverId)
            prefs[enabled] = prefs[enabled].orEmpty() - id
            val layout = Keys.overviewLayout(serverId)
            prefs[layout]?.let { raw ->
                prefs[layout] = raw.split(',').filterNot { it.removePrefix("-") == OverviewCard.extension(id).id }
                    .joinToString(",")
            }
        }
    }

    suspend fun setOverviewLayout(serverId: String, layout: OverviewLayout) {
        ds.edit { prefs ->
            if (decodeServers(prefs).none { it.id == serverId }) return@edit
            val key = Keys.overviewLayout(serverId)
            val encoded = layout.encodeKeepingDisabled(prefs[key])
            if (encoded == OverviewLayout().encode()) prefs.remove(key) else prefs[key] = encoded
        }
    }

    suspend fun setActiveServer(id: String?) {
        ds.edit { prefs ->
            if (id == null) prefs.remove(Keys.ActiveServer) else prefs[Keys.ActiveServer] = id
        }
    }

    /** [mode] null = automatic. */
    suspend fun setConnectionMode(mode: ConnectionMode?) {
        ds.edit { it[Keys.ConnMode] = mode?.name ?: AUTOMATIC }
    }

    suspend fun setDockerView(view: LayoutMode) {
        ds.edit { it[Keys.DockerView] = view.name }
    }

    suspend fun setVmsView(view: LayoutMode) {
        ds.edit { it[Keys.VmsView] = view.name }
    }

    suspend fun setArrayView(view: LayoutMode) {
        ds.edit { it[Keys.ArrayView] = view.name }
    }

    suspend fun setAccent(hex: Long) {
        ds.edit { it[Keys.AccentHex] = hex }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        ds.edit { it[Keys.ThemeMode] = mode.name }
    }

    suspend fun setDensity(density: Density) {
        ds.edit { it[Keys.Density] = density.name }
    }

    // ── Updater state ─────────────────────────────────────────────

    val includePrereleases: Flow<Boolean> = ds.data.map { it[Keys.IncludePrereleases] ?: false }
    val lastUpdateCheck: Flow<Long?> = ds.data.map { it[Keys.LastUpdateCheck] }
    val dismissedUpdateTag: Flow<String?> = ds.data.map { it[Keys.DismissedUpdateTag] }

    suspend fun setIncludePrereleases(value: Boolean) {
        ds.edit { it[Keys.IncludePrereleases] = value }
    }

    suspend fun setLastUpdateCheck(epochMs: Long) {
        ds.edit { it[Keys.LastUpdateCheck] = epochMs }
    }

    suspend fun setDismissedUpdateTag(tag: String?) {
        ds.edit { prefs ->
            if (tag == null) prefs.remove(Keys.DismissedUpdateTag)
            else prefs[Keys.DismissedUpdateTag] = tag
        }
    }

    // ── App lock ──────────────────────────────────────────────────

    /** Written by AppLock only. A home widget hides its contents while the setting is on. */
    val appLockEnabled: Flow<Boolean> = ds.data.map { it[Keys.AppLock] ?: false }

    suspend fun setAppLockEnabled(enabled: Boolean) {
        ds.edit { prefs ->
            prefs[Keys.AppLock] = enabled
            if (enabled) prefs.resetWidgetReadings()
        }
    }

    // Widget selection and deletion share the transaction that updates the profiles. The
    // preferences file is excluded from backup. Only the server id and a summary are saved.
    private fun widgets(prefs: Preferences): Map<Int, WidgetBinding> =
        prefs[Keys.Widgets]?.let {
            runCatching { json.decodeFromString<Map<Int, WidgetBinding>>(it) }.getOrNull()
        }.orEmpty()

    private fun MutablePreferences.updateWidgets(
        change: (Map<Int, WidgetBinding>) -> Map<Int, WidgetBinding>,
    ) {
        val next = change(widgets(this))
        if (next.isEmpty()) remove(Keys.Widgets) else this[Keys.Widgets] = json.encodeToString(next)
    }

    private fun MutablePreferences.resetWidgetReadings(serverId: String? = null) {
        updateWidgets { bindings ->
            bindings.mapValues { (_, widget) ->
                if (serverId == null || widget.serverId == serverId) {
                    WidgetBinding(widget.serverId, UUID.randomUUID().toString())
                } else widget
            }
        }
    }

    internal val widgetState: Flow<WidgetState> = ds.data.map { prefs ->
        if (prefs[Keys.AppLock] == true) {
            WidgetState(true, emptyList(), emptyMap(), emptyMap())
        } else WidgetState(false, decodeServers(prefs), widgets(prefs), decodePins(prefs))
    }

    internal suspend fun bindWidget(id: Int, server: Server): WidgetBinding? {
        var binding: WidgetBinding? = null
        ds.edit { prefs ->
            if (prefs[Keys.AppLock] == true || server !in decodeServers(prefs)) return@edit
            val new = WidgetBinding(server.id, UUID.randomUUID().toString())
            prefs.updateWidgets { it + (id to new) }
            binding = new
        }
        return binding
    }

    internal suspend fun removeWidgets(ids: Set<Int>) {
        ds.edit { prefs -> prefs.updateWidgets { it - ids } }
    }

    internal suspend fun putWidgetReading(id: Int, generation: String, reading: WidgetReading?) {
        ds.edit { prefs ->
            if (prefs[Keys.AppLock] == true) return@edit
            val binding = widgets(prefs)[id] ?: return@edit
            if (binding.generation != generation || decodeServers(prefs).none { it.id == binding.serverId }) return@edit
            prefs.updateWidgets { it + (id to binding.copy(reading = reading)) }
        }
    }

    // ── Alert state ───────────────────────────────────────────────

    /** server id → what was already reported for it. Unreadable data counts as empty. */
    private fun decodeAlertStates(prefs: Preferences): Map<String, ServerAlertState> =
        prefs[Keys.AlertStates]?.let {
            runCatching { json.decodeFromString<Map<String, ServerAlertState>>(it) }.getOrDefault(emptyMap())
        } ?: emptyMap()

    /** Every server's remembered alert state; the settings screen reads the last-check records from it. */
    val alertStates: Flow<Map<String, ServerAlertState>> = ds.data.map { decodeAlertStates(it) }

    suspend fun alertStateFor(serverId: String): ServerAlertState =
        decodeAlertStates(ds.data.first())[serverId] ?: ServerAlertState()

    suspend fun setAlertState(serverId: String, state: ServerAlertState) {
        ds.edit { prefs ->
            prefs[Keys.AlertStates] = json.encodeToString(decodeAlertStates(prefs) + (serverId to state))
        }
    }

    /**
     * [setAlertState] only while [serverId] is a saved server, the check and the write in one edit.
     * A delete that lands first wins: the state is not written and the result is false. Without this,
     * a check that already read the server list could write the state back after the delete removed it.
     */
    suspend fun setAlertStateIfServerSaved(serverId: String, state: ServerAlertState): Boolean {
        var written = false
        ds.edit { prefs ->
            if (decodeServers(prefs).any { it.id == serverId }) {
                prefs[Keys.AlertStates] = json.encodeToString(decodeAlertStates(prefs) + (serverId to state))
                written = true
            }
        }
        return written
    }

    suspend fun clearAlertState(serverId: String) {
        ds.edit { prefs ->
            val next = decodeAlertStates(prefs) - serverId
            if (next.isEmpty()) prefs.remove(Keys.AlertStates) else prefs[Keys.AlertStates] = json.encodeToString(next)
        }
    }

    suspend fun clearAllAlertStates() {
        ds.edit { it.remove(Keys.AlertStates) }
    }

    // ── Alert settings ────────────────────────────────────────────

    /** Off, every 30 minutes, alerts and warnings, any network, until the user changes it. */
    val alertSettings: Flow<AlertSettings> = ds.data.map { prefs ->
        AlertSettings(
            enabled = prefs[Keys.AlertsEnabled] ?: false,
            intervalMinutes = normalizeAlertInterval(prefs[Keys.AlertsIntervalMin] ?: 0),
            level = AlertLevel.entries.firstOrNull { it.name == prefs[Keys.AlertsLevel] } ?: DEFAULT_ALERT_LEVEL,
            unmeteredOnly = prefs[Keys.AlertsUnmeteredOnly] ?: false,
        )
    }

    suspend fun setAlertSettings(settings: AlertSettings) {
        ds.edit { prefs ->
            prefs[Keys.AlertsEnabled] = settings.enabled
            prefs[Keys.AlertsIntervalMin] = normalizeAlertInterval(settings.intervalMinutes)
            prefs[Keys.AlertsLevel] = settings.level.name
            prefs[Keys.AlertsUnmeteredOnly] = settings.unmeteredOnly
        }
    }

    /** Flips only the switch and keeps the interval, level and network choice. */
    suspend fun setAlertsEnabled(enabled: Boolean) {
        ds.edit { it[Keys.AlertsEnabled] = enabled }
    }
}
