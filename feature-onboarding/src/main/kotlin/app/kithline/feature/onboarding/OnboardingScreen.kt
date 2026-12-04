package app.kithline.feature.onboarding

import android.app.KeyguardManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kithline.designsystem.ExpressTurnScreen
import app.kithline.designsystem.RelaySettingsForm
import app.kithline.designsystem.Screen
import app.kithline.designsystem.ScrollColumn
import app.kithline.designsystem.SwitchRow
import app.kithline.designsystem.rememberQrScanner
import app.kithline.designsystem.R as DesignR

@Composable
fun OnboardingScreen(viewModel: OnboardingViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val canGoBack = state.step in setOf(OnboardingStep.SERVER, OnboardingStep.PROFILE, OnboardingStep.RELAYS)
    BackHandler(enabled = canGoBack) { viewModel.back() }
    if (state.step == OnboardingStep.CALL_RELAY) {
        ExpressTurnScreen(onBack = viewModel::back, onCredentials = viewModel::useExpressTurn)
        return
    }
    val title = when (state.step) {
        OnboardingStep.LOADING, OnboardingStep.WELCOME -> R.string.onb_welcome_title
        OnboardingStep.SERVER -> R.string.onb_server_title
        OnboardingStep.PROFILE -> R.string.onb_profile_title
        OnboardingStep.RELAYS, OnboardingStep.CALL_RELAY -> R.string.onb_relays_title
        OnboardingStep.NUMBER -> R.string.onb_number_title
        OnboardingStep.SAFETY -> R.string.onb_safety_title
    }
    Screen(
        title = stringResource(title),
        onBack = if (canGoBack) viewModel::back else null,
    ) { modifier ->
        ScrollColumn(modifier, padding = 24.dp) {
            when (state.step) {
                OnboardingStep.LOADING -> CircularProgressIndicator()
                OnboardingStep.WELCOME -> Welcome(viewModel)
                OnboardingStep.SERVER -> Server(state, viewModel)
                OnboardingStep.PROFILE -> Profile(state, viewModel)
                OnboardingStep.RELAYS -> state.relays?.let {
                    RelaySettingsForm(it, viewModel::relayProblem, viewModel::saveRelays, viewModel::setUpCallRelay)
                }
                OnboardingStep.CALL_RELAY -> Unit
                OnboardingStep.NUMBER -> Number(state, viewModel)
                OnboardingStep.SAFETY -> Safety(state, viewModel)
            }
            state.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun Welcome(viewModel: OnboardingViewModel) {
    Box(Modifier.size(108.dp).background(Color(0xFF43337F), RoundedCornerShape(24.dp))) {
        androidx.compose.foundation.Image(painterResource(DesignR.drawable.ic_kithline_mark), contentDescription = null)
    }
    Text(stringResource(R.string.onb_welcome_body), style = MaterialTheme.typography.bodyLarge)
    Text(stringResource(R.string.onb_welcome_warning), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary)
    Button(onClick = viewModel::start, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.onb_get_started)) }
    TextButton(onClick = viewModel::useOwnServer, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.onb_own_server)) }
}

@Composable
private fun Server(state: OnboardingState, viewModel: OnboardingViewModel) {
    val scan = rememberQrScanner(viewModel::serverScanned)
    Text(stringResource(R.string.onb_server_body))
    OutlinedButton(onClick = scan, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.onb_scan)) }
    OutlinedTextField(
        value = state.server,
        onValueChange = { value -> viewModel.edit { it.copy(server = value) } },
        label = { Text(stringResource(R.string.onb_server_field)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth(),
        maxLines = 4,
    )
    if (!state.server.trim().startsWith("kithline://")) {
        OutlinedTextField(
            value = state.fingerprint,
            onValueChange = { value -> viewModel.edit { it.copy(fingerprint = value) } },
            label = { Text(stringResource(R.string.onb_fingerprint_field)) },
            modifier = Modifier.fillMaxWidth(),
            maxLines = 3,
        )
    }
    Primary(stringResource(R.string.onb_connect), state.busy, state.server.isNotBlank(), viewModel::connect)
}

@Composable
private fun Profile(state: OnboardingState, viewModel: OnboardingViewModel) {
    Text(stringResource(if (state.ownServer) R.string.onb_profile_body else R.string.onb_profile_body_relays))
    state.address?.let { address ->
        Text(stringResource(R.string.onb_server_confirmed, address.url), style = MaterialTheme.typography.bodySmall)
        Text(
            address.certificateSha256?.let { stringResource(R.string.onb_pin_confirmed, it.take(16)) }
                ?: stringResource(R.string.onb_pin_public),
            style = MaterialTheme.typography.bodySmall,
        )
    }
    OutlinedTextField(
        value = state.name,
        onValueChange = { value -> viewModel.edit { it.copy(name = value.take(64)) } },
        label = { Text(stringResource(R.string.onb_name_field)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = state.deviceName,
        onValueChange = { value -> viewModel.edit { it.copy(deviceName = value.take(64)) } },
        label = { Text(stringResource(R.string.onb_device_field)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Primary(
        stringResource(if (state.busy) R.string.onb_creating else R.string.onb_create),
        state.busy, state.name.isNotBlank(), viewModel::register,
    )
    if (!state.ownServer) {
        TextButton(onClick = viewModel::editRelays, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.onb_relays))
        }
    }
}

@Composable
private fun Number(state: OnboardingState, viewModel: OnboardingViewModel) {
    val region = LocalConfiguration.current.locales[0].country
    Text(stringResource(R.string.onb_number_body))
    OutlinedTextField(
        value = state.number,
        onValueChange = { value -> viewModel.edit { it.copy(number = value.take(32)) } },
        label = { Text(stringResource(R.string.onb_number_field)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    SwitchRow(stringResource(R.string.onb_number_discoverable), checked = state.discoverable) { on -> viewModel.edit { it.copy(discoverable = on) } }
    Primary(stringResource(R.string.onb_number_save), state.busy, state.number.isNotBlank()) { viewModel.saveNumber(region) }
    TextButton(onClick = viewModel::skipNumber, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.onb_skip))
    }
}

@Composable
private fun Safety(state: OnboardingState, viewModel: OnboardingViewModel) {
    val context = LocalContext.current
    val secure = context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
    var lock by rememberSaveable { mutableStateOf(false) }
    var understood by rememberSaveable { mutableStateOf(false) }
    Text(stringResource(R.string.onb_safety_recovery))
    Text(stringResource(R.string.onb_safety_verify))
    SwitchRow(stringResource(R.string.onb_safety_lock), checked = lock && secure, enabled = secure) { lock = it }
    Row(
        Modifier.fillMaxWidth()
            .toggleable(value = understood, role = Role.Checkbox, onValueChange = { understood = it })
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(checked = understood, onCheckedChange = null)
        Text(stringResource(R.string.onb_safety_acknowledge), modifier = Modifier.padding(end = 8.dp))
    }
    Primary(stringResource(R.string.onb_finish), state.busy, understood) { viewModel.finish(lock && secure) }
}

@Composable
private fun Primary(label: String, busy: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled && !busy, modifier = Modifier.fillMaxWidth()) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp).padding(end = 4.dp), strokeWidth = 2.dp)
        Text(label)
    }
}
