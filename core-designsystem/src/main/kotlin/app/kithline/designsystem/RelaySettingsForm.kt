package app.kithline.designsystem

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import app.kithline.engine.RelayProblem
import app.kithline.engine.RelaySettings

/**
 * Which public relays carry messages and call setup, and the optional relay for calls.
 * [onSetUpCallRelay] opens the provider's sign-up page.
 */
@Suppress("UnusedReceiverParameter") // Its children are spaced by the column they are placed in.
@Composable
fun ColumnScope.RelaySettingsForm(
    initial: RelaySettings,
    check: (RelaySettings) -> RelayProblem?,
    onSave: (RelaySettings) -> Unit,
    onSetUpCallRelay: () -> Unit,
) {
    // Keyed on what is saved, so that credentials fetched elsewhere appear here.
    var relays by rememberSaveable(initial) { mutableStateOf(initial.relays.joinToString("\n")) }
    var turn by rememberSaveable(initial) { mutableStateOf(initial.turnUrl) }
    var user by rememberSaveable(initial) { mutableStateOf(initial.turnUser) }
    var password by rememberSaveable(initial) { mutableStateOf(initial.turnPassword) }
    var enabled by rememberSaveable(initial) { mutableStateOf(initial.turnEnabled) }
    var forFiles by rememberSaveable(initial) { mutableStateOf(initial.turnForFiles) }
    var problem by rememberSaveable { mutableStateOf<RelayProblem?>(null) }
    val hideKeyboard = rememberKeyboardDismisser()
    val address = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false)

    fun typed(on: Boolean = enabled) = RelaySettings(
        relays = relays.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        turnUrl = turn.trim(), turnUser = user.trim(), turnPassword = password, turnEnabled = on, turnForFiles = forFiles,
    )

    fun save(settings: RelaySettings) {
        hideKeyboard()
        problem = check(settings)
        if (problem == null) onSave(settings)
    }

    Text(stringResource(R.string.ds_turn_title), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.ds_turn_help), style = MaterialTheme.typography.bodySmall)
    val configured = turn.isNotBlank() && user.isNotBlank() && password.isNotEmpty()
    SwitchRow(
        stringResource(R.string.ds_turn_use),
        stringResource(
            when {
                !configured -> R.string.ds_turn_state_none
                enabled -> R.string.ds_turn_state_on
                else -> R.string.ds_turn_state_off
            },
        ),
        checked = enabled && configured,
    ) { on ->
        // Switching on without credentials goes to get them; switching off keeps them.
        if (on && !configured) {
            hideKeyboard()
            onSetUpCallRelay()
        } else {
            enabled = on
            save(typed(on))
        }
    }
    SwitchRow(
        stringResource(R.string.ds_turn_files),
        stringResource(R.string.ds_turn_files_help),
        checked = forFiles && enabled && configured,
        enabled = enabled && configured,
    ) { on ->
        forFiles = on
        save(typed())
    }
    OutlinedButton(onClick = {
        hideKeyboard()
        onSetUpCallRelay()
    }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ds_turn_get)) }
    OutlinedTextField(
        turn, { turn = it.take(1000) }, label = { Text(stringResource(R.string.ds_turn_url)) },
        keyboardOptions = address, modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        user, { user = it.take(256) }, label = { Text(stringResource(R.string.ds_turn_user)) }, singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        password, { password = it.take(256) }, label = { Text(stringResource(R.string.ds_turn_password)) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth(),
    )

    Text(stringResource(R.string.ds_relays_title), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.ds_relays_help), style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(
        relays, { relays = it.take(2000) }, label = { Text(stringResource(R.string.ds_relays_label)) },
        keyboardOptions = address, minLines = 4, modifier = Modifier.fillMaxWidth(),
    )
    TextButton(onClick = { relays = RelaySettings.DEFAULT_RELAYS.joinToString("\n") }) {
        Text(stringResource(R.string.ds_relays_defaults))
    }
    problem?.let {
        val text = when (it) {
            RelayProblem.NO_RELAY -> R.string.ds_relays_none
            RelayProblem.BAD_RELAY -> R.string.ds_relays_bad
            RelayProblem.BAD_CALL_RELAY -> R.string.ds_turn_bad
        }
        Text(stringResource(text), color = MaterialTheme.colorScheme.error)
    }
    Button(onClick = { save(typed()) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ds_save)) }
}
