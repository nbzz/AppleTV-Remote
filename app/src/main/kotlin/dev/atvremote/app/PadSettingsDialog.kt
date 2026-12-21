package dev.atvremote.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun PadSettingsDialog(initial: PadSettings, save: (PadSettings) -> Unit, dismiss: () -> Unit) {
    var settings by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.pad_settings)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.pad_swipe_hint), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(20.dp))
                Text(stringResource(R.string.pad_sensitivity, (settings.sensitivity * 100).roundToInt()))
                Slider(
                    value = settings.sensitivity,
                    onValueChange = { settings = settings.copy(sensitivity = it) },
                    valueRange = .5f..2f,
                    steps = 14,
                )
                PadSwitch(stringResource(R.string.pad_protect), settings.protectPlayback) {
                    settings = settings.copy(protectPlayback = it)
                }
                Text(stringResource(R.string.pad_protect_hint), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { settings = PadSettings() }) {
                    Text(stringResource(R.string.pad_reset))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { save(settings); dismiss() }) { Text(stringResource(android.R.string.ok)) }
        },
        dismissButton = {
            TextButton(onClick = dismiss) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

@Composable
private fun PadSwitch(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onCheckedChange = null)
    }
}
