package io.github.du10777.tropa.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.enums.Language
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.ui.base.BaseComponentActivity
import com.v2ray.ang.ui.main.MainActivity
import com.v2ray.ang.util.Utils
import io.github.du10777.tropa.data.AppUpdates
import io.github.du10777.tropa.data.BypassApps
import io.github.du10777.tropa.data.CheckSettings
import io.github.du10777.tropa.data.ConnectionLog
import io.github.du10777.tropa.data.Connections
import io.github.du10777.tropa.data.LocalProxy
import io.github.du10777.tropa.data.Roaming
import io.github.du10777.tropa.ui.log.TropaLogActivity
import io.github.du10777.tropa.data.TropaPrefs
import io.github.du10777.tropa.service.TropaServiceEventsReceiver
import io.github.du10777.tropa.service.TurnBypass
import io.github.du10777.tropa.service.WatchStateStore
import io.github.du10777.tropa.ui.common.TropaTopBar
import io.github.du10777.tropa.ui.permissions.TropaPermissionsActivity
import io.github.du10777.tropa.ui.theme.TropaColors
import io.github.du10777.tropa.ui.theme.TropaTheme

/** Tropa settings: the few things a family member may need; the rest lives in the advanced mode. */
class TropaSettingsActivity : BaseComponentActivity() {
    private var advancedMode by mutableStateOf(TropaPrefs.advancedMode)

    /** Changed on the log and proxy screens; read again when coming back. */
    private var logLevel by mutableStateOf(ConnectionLog.level)
    private var proxy by mutableStateOf(LocalProxy.userProxy)
    private var bypassApps by mutableStateOf(0)
    private var availableVersion by mutableStateOf(AppUpdates.available()?.version)
    private var roamingStop by mutableStateOf(Roaming.stopTraffic)
    private var checksSummary by mutableStateOf<Int?>(null)

    /** The white-list bypass row: shown when the server of the connection sends Tropa-Turn (design §6, §8 п. 3). */
    private var turnRow by mutableStateOf(turnBypassRow(TurnBypass.params() != null, TurnBypass.enabled))

    override fun onResume() {
        super.onResume()
        logLevel = ConnectionLog.level
        proxy = LocalProxy.userProxy
        bypassApps = if (BypassApps.reversed) 0 else BypassApps.packages().size
        availableVersion = AppUpdates.available()?.version
        roamingStop = Roaming.stopTraffic
        turnRow = turnBypassRow(TurnBypass.params() != null, TurnBypass.enabled)
        checksSummary = when {
            !CheckSettings.enabled -> R.string.tropa_checks_summary_off
            CheckSettings.server(Connections.activeId()) != null -> R.string.tropa_checks_summary_server
            else -> null
        }
    }

    @Composable
    override fun ScreenContent() {
        TropaTheme {
            var choosingLanguage by remember { mutableStateOf(false) }
            var killSwitch by remember { mutableStateOf(CheckSettings.killSwitch) }
            var explainKillSwitch by remember { mutableStateOf(false) }
            Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                Column(Modifier.systemBarsPadding()) {
                    TropaTopBar(stringResource(R.string.tropa_settings_title), onBack = ::finish)
                    TropaSettingsList(
                        values = SettingsValues(
                            language = currentLanguageLabel(),
                            apps = if (bypassApps == 0) stringResource(R.string.tropa_apps_none) else pluralStringResource(R.plurals.tropa_apps_count, bypassApps, bypassApps),
                            proxy = if (proxy.enabled) stringResource(R.string.tropa_proxy_address, proxy.port.toString()) else stringResource(R.string.tropa_proxy_off),
                            checks = checksSummary?.let { stringResource(it) },
                            roaming = stringResource(if (roamingStop) R.string.tropa_roaming_summary_stop else R.string.tropa_roaming_summary_off),
                            log = stringResource(logLevel.title),
                            turnBypass = turnRow,
                            killSwitch = killSwitch,
                            killSwitchStatus = killSwitchStatus(),
                            advanced = advancedMode,
                            about = availableVersion?.let { stringResource(R.string.tropa_settings_updates_available, BuildConfig.VERSION_NAME, it) }
                                ?: stringResource(R.string.tropa_about_version, BuildConfig.VERSION_NAME, BuildConfig.UPSTREAM_VERSION_NAME),
                        ),
                        onOpen = { target ->
                            when (target) {
                                SettingsTarget.LANGUAGE -> choosingLanguage = true
                                SettingsTarget.PERMISSIONS -> startActivity(Intent(this@TropaSettingsActivity, TropaPermissionsActivity::class.java))
                                SettingsTarget.APPS -> startActivity(Intent(this@TropaSettingsActivity, TropaAppsActivity::class.java))
                                SettingsTarget.PROXY -> startActivity(Intent(this@TropaSettingsActivity, TropaProxyActivity::class.java))
                                SettingsTarget.CHECKS -> startActivity(Intent(this@TropaSettingsActivity, TropaChecksActivity::class.java))
                                SettingsTarget.ROAMING -> startActivity(Intent(this@TropaSettingsActivity, TropaRoamingActivity::class.java))
                                SettingsTarget.LOG -> startActivity(Intent(this@TropaSettingsActivity, TropaLogActivity::class.java))
                                SettingsTarget.GEO -> startActivity(TropaGeoActivity.intent(this@TropaSettingsActivity))
                                SettingsTarget.KILL_SWITCH -> if (killSwitch) explainKillSwitch = true
                                SettingsTarget.ABOUT -> startActivity(Intent(this@TropaSettingsActivity, TropaAboutActivity::class.java))
                                SettingsTarget.SOURCE -> Utils.openUri(this@TropaSettingsActivity, TropaAboutActivity.REPOSITORY_URL)
                            }
                        },
                        onKillSwitch = { enabled ->
                            killSwitch = enabled
                            CheckSettings.killSwitch = enabled
                            if (enabled) explainKillSwitch = true
                        },
                        onAdvanced = { enabled ->
                            advancedMode = enabled
                            TropaPrefs.advancedMode = enabled
                            if (enabled) startActivity(Intent(this@TropaSettingsActivity, MainActivity::class.java))
                        },
                        onTurnBypass = { enabled ->
                            TurnBypass.enabled = enabled
                            turnRow = turnBypassRow(TurnBypass.params() != null, enabled)
                            // Review 29b п. 7: the watchdog leaves (or may enter) the bypass now, not on its next round.
                            TropaServiceEventsReceiver.wakeWatchdog(this@TropaSettingsActivity)
                        },
                    )
                }
            }
            if (explainKillSwitch) {
                AlertDialog(
                    onDismissRequest = { explainKillSwitch = false },
                    title = { Text(stringResource(R.string.tropa_settings_kill_switch)) },
                    text = { Text(stringResource(R.string.tropa_kill_switch_explain)) },
                    confirmButton = {
                        TextButton(onClick = {
                            explainKillSwitch = false
                            openVpnSettings()
                        }) { Text(stringResource(R.string.tropa_kill_switch_open)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { explainKillSwitch = false }) { Text(stringResource(R.string.tropa_cancel)) }
                    },
                )
            }
            if (choosingLanguage) {
                LanguageDialog(
                    onPick = { code ->
                        choosingLanguage = false
                        AppLocaleManager.setApplicationLanguage(code)
                    },
                    onDismiss = { choosingLanguage = false },
                )
            }
        }
    }

    private fun openVpnSettings() {
        try {
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
        } catch (e: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    /** What Android reports about always-on VPN with lockdown (only while the VPN runs, Android 10+). */
    @Composable
    private fun killSwitchStatus(): String = when (WatchStateStore.read()?.lockdown) {
        true -> stringResource(R.string.tropa_kill_switch_status_on)
        false -> stringResource(R.string.tropa_kill_switch_status_off)
        null -> stringResource(R.string.tropa_kill_switch_status_unknown)
    }

    @Composable
    private fun currentLanguageLabel(): String {
        val tag = AppCompatDelegate.getApplicationLocales().get(0)?.language
        return when (tag) {
            Language.RUSSIAN.languageTag -> stringResource(R.string.tropa_language_ru)
            Language.ENGLISH.languageTag -> stringResource(R.string.tropa_language_en)
            null -> stringResource(R.string.tropa_language_system)
            else -> tag
        }
    }

}

@Composable
private fun SettingsRow(@DrawableRes icon: Int, title: String, value: String?, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                if (value != null) Text(value, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(painterResource(R.drawable.tropa_ic_chevron_right), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun AdvancedModeRow(enabled: Boolean, onChange: (Boolean) -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onChange(!enabled) },
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(painterResource(R.drawable.ic_routing_24dp), contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.tropa_settings_advanced), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text(stringResource(R.string.tropa_settings_advanced_hint), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(
                checked = enabled,
                onCheckedChange = onChange,
                colors = SwitchDefaults.colors(checkedTrackColor = TropaColors.Brand, checkedThumbColor = Color.White),
            )
        }
    }
}

@Composable
private fun LanguageDialog(onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val current = AppCompatDelegate.getApplicationLocales().get(0)?.language
    val options = listOf(
        Language.RUSSIAN.code to stringResource(R.string.tropa_language_ru),
        Language.ENGLISH.code to stringResource(R.string.tropa_language_en),
        Language.AUTO.code to stringResource(R.string.tropa_language_system),
    )
    val selected = when (current) {
        Language.RUSSIAN.languageTag -> Language.RUSSIAN.code
        Language.ENGLISH.languageTag -> Language.ENGLISH.code
        null -> Language.AUTO.code
        else -> null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tropa_settings_language)) },
        text = {
            Column {
                options.forEach { (code, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(selected = code == selected, onClick = { onPick(code) }, role = Role.RadioButton)
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = code == selected,
                            onClick = null,
                            colors = RadioButtonDefaults.colors(selectedColor = TropaColors.Brand),
                        )
                        Text(label, fontSize = 16.sp, modifier = Modifier.padding(start = 12.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.tropa_cancel)) } },
    )
}

@Composable
private fun KillSwitchRow(enabled: Boolean, status: String, onChange: (Boolean) -> Unit, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(painterResource(R.drawable.ic_privacy_24dp), contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.tropa_settings_kill_switch), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text(stringResource(R.string.tropa_kill_switch_hint), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (enabled) Text(status, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
            }
            Switch(
                checked = enabled,
                onCheckedChange = onChange,
                colors = SwitchDefaults.colors(checkedTrackColor = TropaColors.Brand, checkedThumbColor = Color.White),
            )
        }
    }
}

/** What the settings list shows; the activity reads it, the screenshots make it up. */
internal data class SettingsValues(
    val language: String,
    val apps: String,
    val proxy: String,
    val checks: String?,
    val roaming: String,
    val log: String,
    val turnBypass: TurnBypassRow?,
    val killSwitch: Boolean,
    val killSwitchStatus: String,
    val advanced: Boolean,
    val about: String,
)

internal enum class SettingsTarget { LANGUAGE, PERMISSIONS, APPS, PROXY, CHECKS, ROAMING, LOG, GEO, KILL_SWITCH, ABOUT, SOURCE }

@Composable
internal fun TropaSettingsList(
    values: SettingsValues,
    onOpen: (SettingsTarget) -> Unit,
    onKillSwitch: (Boolean) -> Unit,
    onAdvanced: (Boolean) -> Unit,
    onTurnBypass: (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SettingsRow(R.drawable.ic_translate_24dp, stringResource(R.string.tropa_settings_language), values.language) { onOpen(SettingsTarget.LANGUAGE) }
        SettingsRow(R.drawable.ic_lock_24dp, stringResource(R.string.tropa_settings_permissions), null) { onOpen(SettingsTarget.PERMISSIONS) }
        SettingsRow(R.drawable.ic_per_apps_24dp, stringResource(R.string.tropa_settings_per_app), values.apps) { onOpen(SettingsTarget.APPS) }
        SettingsRow(R.drawable.ic_privacy_24dp, stringResource(R.string.tropa_proxy_title), values.proxy) { onOpen(SettingsTarget.PROXY) }
        SettingsRow(R.drawable.ic_check_update_24dp, stringResource(R.string.tropa_settings_checks), values.checks) { onOpen(SettingsTarget.CHECKS) }
        // Right after the checks, as on the owner's mock-up (question 2).
        values.turnBypass?.let { TurnBypassSettingsRow(it, onTurnBypass) }
        SettingsRow(R.drawable.ic_routing_24dp, stringResource(R.string.tropa_roaming_title), values.roaming) { onOpen(SettingsTarget.ROAMING) }
        SettingsRow(R.drawable.ic_description_24dp, stringResource(R.string.tropa_log_title), values.log) { onOpen(SettingsTarget.LOG) }
        SettingsRow(R.drawable.ic_routing_24dp, stringResource(R.string.tropa_settings_geo), null) { onOpen(SettingsTarget.GEO) }
        KillSwitchRow(
            enabled = values.killSwitch,
            status = values.killSwitchStatus,
            onChange = onKillSwitch,
            onClick = { onOpen(SettingsTarget.KILL_SWITCH) },
        )
        AdvancedModeRow(values.advanced, onAdvanced)
        // About: the version, its project page and the updates (a newer version known is named here).
        SettingsRow(R.drawable.ic_about_24dp, stringResource(R.string.tropa_settings_about), values.about) { onOpen(SettingsTarget.ABOUT) }
        SettingsRow(R.drawable.ic_source_code_24dp, stringResource(R.string.tropa_about_source), null) { onOpen(SettingsTarget.SOURCE) }
    }
}

@Composable
private fun TurnBypassSettingsRow(row: TurnBypassRow, onChange: (Boolean) -> Unit) {
    val supported = row != TurnBypassRow.UNSUPPORTED
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (supported) Modifier.clickable { onChange(row != TurnBypassRow.ON) } else Modifier),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val dim = if (supported) 1f else 0.45f
            Icon(
                painterResource(R.drawable.ic_routing_24dp), contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = dim), modifier = Modifier.size(24.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.tropa_bypass_title), fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = dim),
                )
                Text(
                    stringResource(R.string.tropa_bypass_hint), fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = dim),
                )
                if (!supported) Text(stringResource(R.string.tropa_bypass_unsupported), fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
            }
            Switch(
                checked = row == TurnBypassRow.ON,
                onCheckedChange = onChange,
                enabled = supported,
                colors = SwitchDefaults.colors(checkedTrackColor = TropaColors.Brand, checkedThumbColor = Color.White),
            )
        }
    }
}
